package com.decisionoverlay.checker

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant

/**
 * Real-order foreground worker, never paper fills. One account-wide open position.
 * Exact minute observations from the authenticated bridge; no fabricated/backfilled quotes.
 * Missing or late observations skip an entry. All network writes follow a durable claim.
 */
internal class KalshiPatternLiveWorker(
    private val api:KalshiPhoneApi,
    private val ledger:KalshiPhoneLedger,
    private val stopped:()->Boolean,
    private val warning:(String)->Unit = {},
    private val settled:(String,Long)->Unit
) {
    private val catalog=KalshiPatternCatalog
    @Volatile private var trace:KalshiLivePriceTrace?=null
    private var traceEvaluation=true
    private val markets=linkedMapOf<String,KalshiPhoneApi.PatternMarket>()
    private val history=HashMap<String,MutableMap<Int,KalshiPhoneApi.PatternSample>>()
    private val discovered=HashMap<String,Long>()
    private val upcoming=linkedMapOf<String,KalshiPhoneApi.PatternMarket>()
    private val prefetched=HashMap<String,Long>()
    private var prefetchClose=0L
    private var lastMinute=Long.MIN_VALUE
    @Volatile private var liveStream:KalshiPatternStream?=null
    @Synchronized fun cancelManagedConnection(){liveStream?.close()}
    private var fastMarket:KalshiPhoneApi.PatternMarket?=null
    private var reviewMarket:KalshiPhoneApi.PatternMarket?=null
    private var nextReviewAt=0L
    private var liveStreamArmed=false
    private val fastEvents=java.util.concurrent.ConcurrentLinkedQueue<org.json.JSONObject>()
    private val fastArms=HashMap<Int,String>()
    private var streamRetryAt=0L
    private var streamBackoff=1000L
    private fun closeLiveStream(){
        val failure=liveStream?.failure
        liveStream?.close()
        liveStream=null
        drainFastEvents()
        fastMarket?.let{m->
            when(failure){
                "STREAM_HTTP_409_FAST_ARM_TOO_EARLY"->{
                    ledger.releaseUnsubmittedFastClaim(m.ticker,failure)
                }
                "STREAM_HTTP_409_FAST_ARM_INVALID","STREAM_HTTP_409_FAST_ENTRY_DISABLED",
                "STREAM_HTTP_409_PATTERN_NOT_MATCHED","STREAM_HTTP_400_INVALID_PATTERN_MARKETS"->{
                    ledger.patternNoFill(m.ticker,failure)
                    fastArms.remove(m.exchangeIndex);fundedShards.remove(m.exchangeIndex)
                    if(failure=="STREAM_HTTP_409_FAST_ENTRY_DISABLED"||failure=="STREAM_HTTP_409_PATTERN_NOT_MATCHED"){
                        ledger.stop("FAST_ENTRY_DISABLED_BY_SERVER")
                    }
                }
                else->{
                    if(active()){
                        // Silence is not proof of no order. Preserve the claim
                        // and block all entries until a closed-market review.
                        reviewMarket=m;nextReviewAt=0L
                        ledger.pendingAccounting("FAST_ENTRY_VERIFYING")
                        ledger.log("FAST_STREAM_VERIFY","market=${m.ticker} reason=${failure?:"NO_TERMINAL_FRAME"}; no new orders until exchange review")
                    }else force("FAST_ENTRY_REVIEW: STREAM_ENDED_WITHOUT_RESULT")
                }
            }
            fastMarket=null
        }
        liveStreamArmed=false
        trace?.contractDisconnected()
        reversalAnchors.clear()
    }
    @Synchronized private fun maintainLiveStream(now:Long){
        drainFastEvents()
        // Stop revokes this stream's new-order authority. Keep the durable
        // position until its actual orders and settlement reconcile.
        if(!active()&&liveStreamArmed){closeLiveStream();return}
        // Warm up 15s early; server allows 30s margin for clock skew, but evaluates only the last 240s.
        val candidates=markets.values.filter{ now in (it.close.toEpochMilli()-255_000L) until it.close.toEpochMilli() }
        val earliest=candidates.minOfOrNull{it.close}
        val eligible=candidates.filter{it.close==earliest}
        val current=liveStream
        if(fastMarket!=null&&current!=null&&!current.closed&&now>=fastMarket!!.close.toEpochMilli())return
        val armCandidate=eligible.singleOrNull()?.takeIf{entryAllowed()&&!exposure()&&!balanceRefreshNeeded&&desiredBudget()>0L&&
            ledger.fundingPending()==null&&!ledger.hasPatternMarket(it.ticker)&&!ledger.hasMarket(it.ticker)&&fastArms.containsKey(it.exchangeIndex)}
        if(current!=null&&(current.closed||current.markets.map{it.ticker}.toSet()!=eligible.map{it.ticker}.toSet()||(!liveStreamArmed&&armCandidate!=null))){
            val failed=current.closed&&eligible.isNotEmpty()&&current.failure !in setOf("STREAM_ROTATE","MARKET_CLOSED")
            ledger.log("PATTERN_STREAM_END","reason="+(current.failure?:"MARKET_ROLL_OR_EXPOSURE"))
            if(failed&&liveStreamArmed&&exposure()&&now<((position?.market?.close?:pendingEntry?.market?.close)?.toEpochMilli()?:0L))alert("Managed order stream interrupted; stop/reentry no longer guaranteed. Existing exposure will be reconciled at settlement.")
            closeLiveStream()
            if(failed){
                streamRetryAt=now+streamBackoff
                streamBackoff=(streamBackoff*2).coerceAtMost(8000L)
            }else {streamRetryAt=0L;streamBackoff=1000L}
        }
        if(eligible.isEmpty()){streamRetryAt=0L;streamBackoff=1000L;return}
        if(!active()&&!exposure())return
        val evaluate=active()&&!exposure()
        // Previously the entry stream was closed throughout exposure. After an
        // exit, preserve the fresh-snapshot requirement before trading again.
        // The read-only trace stays connected even when entries are paused.
        if(liveStream==null&&now>=streamRetryAt){
            // All simultaneous markets use one subscription and one exchange sequence.
            eligible.forEach{trace?.window(it.ticker,it.close.toEpochMilli())}
            var arm:String?=null
            if(armCandidate!=null&&entryAllowed()&&ledger.claimFastMarket(armCandidate.ticker)){
                fastMarket=armCandidate
                arm=fastArms[armCandidate.exchangeIndex]
            }
            liveStreamArmed=arm!=null
            liveStream=api.patternLiveStream(eligible,arm,{event->fastEvents.offer(event)},
                {detail->ledger.log("STREAM_TIMESTAMP_DIAGNOSTIC",detail)}){frame,close->trace?.quote(frame,close)}
            if(arm!=null&&!active()){closeLiveStream();return}
            traceEvaluation=true
            ledger.log("PATTERN_STREAM_START","markets="+eligible.joinToString(","){it.ticker}+" mode=orderbook_delta intervalMs=0 serverArmed=$liveStreamArmed")
        }
        if(traceEvaluation!=evaluate){
            reversalAnchors.clear()
            traceEvaluation=evaluate
        }
        liveStream?.setEvaluationEnabled(evaluate)
    }
    private var lastCooldownLogAt=0L
    private val minuteRanges=HashMap<String,KalshiLiveMinuteRange>()
    private fun flushMinute(now:Long,force:Boolean=false){
        for((ticker,r) in minuteRanges.toMap()){
            if(force||now>=r.minuteStart+60_000L){
                ledger.log("PATTERN_MINUTE_RANGE",r.summary())
                minuteRanges.remove(ticker)
            }
        }
    }
    private fun rangeFor(ticker:String,at:Long):KalshiLiveMinuteRange{
        val minute=at/60_000L*60_000L
        val old=minuteRanges[ticker]
        if(old!=null&&old.minuteStart!=minute){
            ledger.log("PATTERN_MINUTE_RANGE",old.summary())
            minuteRanges.remove(ticker)
        }
        return minuteRanges.getOrPut(ticker){KalshiLiveMinuteRange(ticker,minute)}
    }
    private var lastDiscoveryCheck=0L
    private val reversalAnchors=HashMap<String,MutableMap<String,KalshiPhoneApi.PatternSample>>()
    private val fundedShards=HashMap<Int,Long>()
    private val unavailableShards=HashSet<Int>()
    private var fundingPlan:org.json.JSONObject?=null
    private var lastFundingCheck=0L
    private var balanceRefreshNeeded=false
    private var lastBalanceAttempt=0L
    private var wager:Long?=ledger.status().let{s->
        s.wager.takeIf{s.active&&!s.locked&&s.anchor>0L&&(s.equity?:0L)>s.anchor/2L&&it>=KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS&&(s.cash?:0L)>=KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS}
    }
    private var lastSettlement=0L
    private val exitPollMs=KalshiAdaptiveBtcStrategy.MONITOR_MS // Best effort; actual network latency can exceed this.
    private var nextExitPoll=0L
    private data class Position(
        val market:KalshiPhoneApi.PatternMarket,val rule:KalshiPatternCatalog.Rule,
        val receipt:KalshiPhoneApi.PatternReceipt,val exit:KalshiPatternCatalog.PaperPosition,
        var remaining:BigDecimal,var attempt:Int=0,var exitReason:String?=null
    )
    private var position:Position?=null
    private data class PendingEntry(val market:KalshiPhoneApi.PatternMarket,val rule:KalshiPatternCatalog.Rule,val receipt:KalshiPhoneApi.PatternReceipt)
    private var pendingEntry:PendingEntry?=null
    private var pendingExit:KalshiPhoneApi.PatternReceipt?=null
    private var lastFillRead=0L
    private var uncertainExit=false
    private var lastWarning=""
    private var lastWarningAt=0L
    private fun exposure()=position!=null || pendingEntry!=null || pendingExit!=null || reviewMarket!=null
    private fun alert(reason:String){
        val now=KalshiServerClock.nowMs()
        if(reason!=lastWarning || now-lastWarningAt>=60_000L){
            lastWarning=reason;lastWarningAt=now
            ledger.log("POSITION_WARNING",reason)
            runCatching{warning(reason)}
        }
    }
    private fun temporaryRead(e:Exception)=KalshiPositionSafety.mayRetryRead(errorCode(e),e is java.io.IOException)
    private fun active()=!stopped() && ledger.status().active && !ledger.status().locked
    private fun entryAllowed()=active()&&reviewMarket==null&&!ledger.dailyProfitReached()&&api.canOpenNewPosition()
    private fun reviewLostStream(now:Long){
        val m=reviewMarket?:return
        val close=m.close.toEpochMilli()
        if(!api.hasSession()||now>close+900_000L){
            force("FAST_ENTRY_REVIEW: EXCHANGE_VERIFICATION_TIMEOUT");reviewMarket=null;return
        }
        if(now<close+60_000L||now<nextReviewAt)return
        nextReviewAt=now+20_000L
        val result=try{api.reviewFastClaim(m.ticker)}catch(e:Exception){
            ledger.log("FAST_STREAM_VERIFY_WAIT","market=${m.ticker} reason=${errorCode(e)}");return
        }
        when(result.getString("state")){
            "NO_FILL"->{
                ledger.confirmLiveFastNoOrder(m.ticker)
                reviewMarket=null
                fundedShards.clear();fastArms.clear();unavailableShards.clear();fundingPlan=null;lastFundingCheck=0L
                balanceRefreshNeeded=true;lastBalanceAttempt=0L
                ledger.pendingAccounting("TRADING_ACTIVE")
                ledger.log("FAST_STREAM_RESUMED","market=${m.ticker} exchange confirmed no fill; automatic monitoring resumed if active")
            }
            "ORDER_EXISTS"->{
                force("FAST_ENTRY_REVIEW: EXCHANGE_ORDER_FOUND");reviewMarket=null
            }
            else->{force("FAST_ENTRY_REVIEW: EXCHANGE_VERIFICATION_INVALID");reviewMarket=null}
        }
    }
    private fun drainFastEvents(){
        while(true){
            val event=fastEvents.poll()?:return
            if(event.optString("type")=="fast_cycle"){
                val ticker=event.optString("ticker")
                val expected=position?.market?.ticker?:pendingEntry?.market?.ticker?:fastMarket?.ticker
                if(expected!=ticker){force("FAST_ENTRY_REVIEW: MANAGED_EVENT_MISMATCH");continue}
                val stage=event.optString("stage").take(80)
                ledger.log("BTC85_MANAGED","market=$ticker stage=$stage side=${event.optString("side")} limitUnits=${event.optInt("limitUnits",0)} bidUnits=${event.optInt("bidUnits",0)} requested=${event.optString("requested")} filled=${event.optString("filled")} order=${event.optString("orderId")} phase=${event.optString("phase")}")
                if(stage=="MANAGED_WRITE_UNCERTAIN")force("FAST_ENTRY_REVIEW: MANAGED_WRITE_UNCERTAIN")
                continue
            }
            val m=fastMarket?:continue
            try{
                require(event.getString("ticker")==m.ticker)
                when(event.getString("type")){
                    "fast_idle"->{
                        // This terminal message follows server disarming with no
                        // submitted entry. Only that explicit result can rearm.
                        val reason=event.optString("reason")
                        val retryable=reason in setOf("UPSTREAM_CLOSED","UPSTREAM_ERROR","UPSTREAM_TIMEOUT","UPSTREAM_CONNECT_FAILED","SEQUENCE_GAP","SUBSCRIPTION_ERROR","STREAM_ROTATE")
                        if(active()&&retryable&&event.getLong("at")<m.close.toEpochMilli()&&KalshiServerClock.nowMs()<m.close.toEpochMilli()){
                            ledger.releaseUnsubmittedFastClaim(m.ticker,"SERVER_CONFIRMED_IDLE")
                        }else ledger.patternNoFill(m.ticker,"SERVER_NO_SIGNAL")
                        fastMarket=null
                    }
                    "fast_unknown"->{ledger.bindFastSide(m.ticker,event.getString("side"));force("FAST_ENTRY_REVIEW: ORDER_UNCERTAIN");fastMarket=null}
                    "fast_result"->{
                        val side=event.getString("side")
                        val result=event.getJSONObject("result")
                        val receipt=api.patternReceipt(result)
                        require(result.getJSONObject("rule").getInt("id")==KalshiAdaptiveBtcStrategy.RULE_ID&&
                            result.getJSONObject("rule").getString("side")==side&&receipt.limitUnits==8500)
                        val rule=KalshiPatternCatalog.Rule(KalshiAdaptiveBtcStrategy.RULE_ID,side=="NO",85,85,0,4,side,0,24,0,0,0,KalshiAdaptiveBtcStrategy.coins)
                        ledger.bindFastSide(m.ticker,side)
                        ledger.patternReceiptRecorded(m.ticker,receipt)
                        ledger.log("PATTERN_ENTRY_RECEIPT","market=${m.ticker} order=${receipt.orderId} requested=${receipt.requested} filled=${receipt.filled} serverTiming=${result.optJSONObject("timing")}")
                        fastMarket=null
                        if(receipt.filled.signum()==0){ledger.patternNoFill(m.ticker,"IOC_NO_FILL");continue}
                        fundedShards.clear();fastArms.clear();unavailableShards.clear();fundingPlan=null
                        pendingEntry=PendingEntry(m,rule,receipt)
                        liveStream?.setEvaluationEnabled(false)
                        traceEvaluation=false
                        ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING")
                        lastFillRead=0L
                    }
                }
            }catch(e:Exception){force("FAST_ENTRY_REVIEW: INVALID_SERVER_RESULT");fastMarket=null}
        }
    }
    private var lastEntryDiagnostic=0L
    private fun captureAdaptive(){
        val stream=liveStream?:return
        val frame=stream.next(KalshiAdaptiveBtcStrategy.MONITOR_MS)?:return
        val sample=frame.sample?:return
        val m=markets.values.singleOrNull{it.ticker==frame.ticker}?:return
        val at=sample.quote.observedAt.toEpochMilli()
        val now=KalshiServerClock.nowMs()
        val rule=KalshiAdaptiveBtcStrategy.match(m.ticker,m.close,sample.quote,sample.quote)
        val reason=when {
            rule==null->"NO_85C_ENTRY"
            ledger.dailyCutoffReason()!=null->ledger.dailyCutoffReason()!!
            !entryAllowed()->"ENTRY_PAUSED"
            exposure()->"EXPOSURE_PENDING"
            ledger.dailyStake()<KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS->"INSUFFICIENT_STAKE"
            balanceRefreshNeeded||desiredBudget()<=0L->"BUDGET_OR_BALANCE_NOT_READY"
            stream.closed->"STREAM_CLOSED"
            liveStreamArmed&&fastMarket?.ticker==m.ticker->"SERVER_ARMED_85C_OBSERVED"
            ledger.hasPatternMarket(m.ticker)||ledger.hasMarket(m.ticker)->"MARKET_ALREADY_ATTEMPTED"
            ledger.fundingPending()!=null->"FUNDING_PENDING"
            now-at !in 0L..6000L->"STALE_QUOTE"
            desiredBudget()<KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS->"INSUFFICIENT_STAKE"
            else->"SERVER_NOT_ARMED"
        }
        trace?.decision(frame,rule?.side,null,ledger.dailyStake(),KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS,reason)
        if(reason=="MATCH"||(rule!=null&&now-lastEntryDiagnostic>=5000L)||now-lastEntryDiagnostic>=30_000L){
            lastEntryDiagnostic=now
            ledger.log("BTC85_SCAN","market=${m.ticker} yesAsk=${sample.quote.ask("YES")} noAsk=${sample.quote.ask("NO")} remainingMs=${m.close.toEpochMilli()-at} quoteAgeMs=${now-at} stakeCents=${ledger.dailyStake()} availableStakeCents=${desiredBudget()} reason=$reason")
        }
        // Diagnostic only. The server has already evaluated the exact same quote.
    }
    private fun errorCode(ex:Exception)=ex.message.orEmpty().take(120)
    // Entry lock is not permission to abandon known exposure.
    private fun force(reason:String){
        val s=ledger.status()
        if(!s.locked || s.reason!=reason.take(100))ledger.forceStop(reason)
        wager=null
        if(exposure()||ledger.hasUnresolvedPattern())alert(reason)
    }
    private fun sleep(ms:Long){try{Thread.sleep(ms)}catch(_:InterruptedException){throw IllegalStateException("WORKER_INTERRUPTED")}}
    private fun rollMarkets(now:Long){
        val instant=Instant.ofEpochMilli(now)
        markets.entries.removeAll{!instant.isBefore(it.value.close)}
        for((coin,m) in upcoming.toMap()){
            if(!instant.isBefore(m.close)){upcoming.remove(coin);continue}
            if(!instant.isBefore(m.close.minusSeconds(900))){
                if(coin !in markets){
                    markets[coin]=m
                    ledger.log("PATTERN_WATCH","coin=$coin market=${m.ticker} close=${m.close} prefetched=true")
                }
                upcoming.remove(coin)
            }
        }
        history.keys.retainAll((markets.values+upcoming.values).map{it.ticker}.toSet())
        reversalAnchors.keys.retainAll(markets.values.map{it.ticker}.toSet())
    }
    private fun refreshOneMarket(now:Long){
        rollMarkets(now)
        val coin=KalshiDailyBtcStrategy.coins.firstOrNull{
            it !in markets && now-(discovered[it]?:0L)>=15_000L
        }
        if(coin!=null){
            discovered[coin]=now
            val m=api.patternCurrentMarket(coin)
            if(m!=null && KalshiServerClock.instant().isBefore(m.close) && !KalshiServerClock.instant().isBefore(m.close.minusSeconds(900))){
                markets[coin]=m
                ledger.log("PATTERN_WATCH","coin=$coin market=${m.ticker} close=${m.close}")
            }
            return
        }
        // Prepare next-quarter identities throughout the current market, using
        // the same paced read path. Never use future market quotes early.
        val nextClose=(now/900_000L+2L)*900_000L
        if(prefetchClose!=nextClose){prefetchClose=nextClose;prefetched.clear()}
        val nextCoin=KalshiDailyBtcStrategy.coins.firstOrNull{
            upcoming[it]?.close?.toEpochMilli()!=nextClose &&
                now-(prefetched[it]?:0L)>=60_000L
        }?:return
        prefetched[nextCoin]=now
        // A prefetch started near rollover can arrive after it. Retry discovery for the new quarter.
        if(KalshiServerClock.nowMs()/900_000L!=now/900_000L)return
        val m=try{api.patternCurrentMarket(nextCoin,nextClose)}catch(ex:Exception){
            if(errorCode(ex)=="HTTP_400_INVALID_PATTERN_DISCOVERY_WINDOW"){prefetched.remove(nextCoin);ledger.log("PREFETCH_ROLLOVER","market changed during discovery; retrying current quarter");return}
            throw ex
        }
        if(m!=null && m.close.toEpochMilli()==nextClose && KalshiServerClock.instant().isBefore(m.close.minusSeconds(900))){
            upcoming[nextCoin]=m
            ledger.log("PATTERN_PREFETCH","coin=$nextCoin market=${m.ticker} close=${m.close}")
        }
    }
    private fun fill(receipt:KalshiPhoneApi.PatternReceipt):KalshiPhoneApi.PatternFill {
        if(receipt.filled.signum()==0)return KalshiPhoneApi.PatternFill(BigDecimal.ZERO,0,0)
        return api.patternFills(receipt)
    }
    private fun recoverAccounting(now:Long){
        if(now-lastFillRead<(if(ledger.status().locked)10_000L else 3000L))return
        lastFillRead=now
        val e=pendingEntry
        val x=pendingExit
        try{
            if(e!=null){
                val f=fill(e.receipt)
                val cents=BigDecimal(f.notionalMicros).movePointLeft(4).divide(f.quantity,8,RoundingMode.HALF_UP)
                require(cents>BigDecimal.ZERO && cents<BigDecimal(100))
                ledger.patternOpen(e.market.ticker,e.receipt,f)
                position=Position(e.market,e.rule,e.receipt,catalogPosition(e.rule,e.market.ticker,cents),f.quantity)
                pendingEntry=null
                nextExitPoll=0L
                wager=null
            }else if(x!=null){
                val p=checkNotNull(position)
                val f=fill(x)
                val remaining=p.remaining.subtract(f.quantity)
                require(remaining.signum()>=0)
                ledger.patternExitApplied(p.market.ticker,x,f,remaining)
                p.remaining=remaining
                pendingExit=null
                if(remaining.signum()==0)finish(p,0)
                else {
                    ledger.log("PATTERN_EXIT_REMAINING","market=${p.market.ticker} remaining=$remaining; retrying on fresh bid")
                    nextExitPoll=if(f.quantity.signum()>0)0L else KalshiServerClock.nowMs()+exitPollMs
                }
            }
            ledger.pendingAccounting("TRADING_ACTIVE")
        }catch(ex:Exception){
            ledger.log("PATTERN_FILL_READ",errorCode(ex))
            if(temporaryRead(ex)){
                ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING")
                alert("Confirmed order awaiting fill details; exits may be delayed. Check Kalshi.")
            }else force("PATTERN_ACCOUNTING_REVIEW: "+errorCode(ex))
        }
    }
    private fun finish(p:Position,settlementMicros:Long,settledAt:Long=KalshiServerClock.nowMs()){
        val pnl=ledger.patternFinish(p.market.ticker,settlementMicros,settledAt)
        afterFinish(p,pnl)
    }
    private fun afterFinish(p:Position,pnl:Long){
        position=null
        wager=null;balanceRefreshNeeded=true;lastBalanceAttempt=0L
        fundedShards.clear();fastArms.clear();unavailableShards.clear();fundingPlan=null;lastFundingCheck=0L
        settled(p.market.ticker,pnl)
    }
    private var nextMissedReview=0L
    private var lastMissedTicker=""
    private fun reviewMissedEntries(now:Long){
        // Keep this optional read out of the final trading window and away from real exposure.
        if(now<nextMissedReview||exposure()||fastMarket!=null||liveStream!=null||
            (markets.values+upcoming.values).any{it.close.toEpochMilli()-now in 0L..300_000L})return
        nextMissedReview=now+20_000L
        val pending=ledger.unresolvedMissedEntries()
        if(pending.isEmpty())return
        val index=pending.indexOfFirst{it.ticker==lastMissedTicker}
        val entry=pending[(index+1)%pending.size]
        lastMissedTicker=entry.ticker
        try{
            val m=api.market(entry.ticker)
            if(m.optString("ticker")!=entry.ticker)return
            val result=m.optString("result").uppercase()
            if(m.optString("status").lowercase() !in setOf("settled","finalized")||result !in setOf("YES","NO"))return
            ledger.missedEntrySettlement(entry,result,Instant.parse(m.getString("close_time")).toEpochMilli())
        }catch(e:Exception){
            ledger.log("MISSED_ENTRY_REVIEW_WAIT","market=${entry.ticker} reason=${errorCode(e)}")
        }
    }
    private fun checkSettlement(now:Long){
        val p=position?:return
        val wait=if(p.rule.id==KalshiAdaptiveBtcStrategy.RULE_ID)60_000L else 0L
        if(now<p.market.close.toEpochMilli()+wait||now-lastSettlement<20_000L)return
        lastSettlement=now
        val market=api.patternStatus(p.market.ticker)
        val status=market.optString("status").lowercase()
        val result=market.optString("result").lowercase()
        if(status !in setOf("settled","finalized")){
            ledger.log("SETTLEMENT_WAIT","market=${p.market.ticker} status=$status")
            return
        }
        if(uncertainExit){
            alert("Market settled after uncertain exit; verify actual fills and P&L manually.")
            position=null
            return
        }
        if(result !in setOf("yes","no")){force("PATTERN_SETTLEMENT_REVIEW");return}
        if(p.rule.id==KalshiAdaptiveBtcStrategy.RULE_ID){
            // Verify every actual order and fee, including any server stop and flip.
            val verified=try{api.recoverSettledEntry(p.market.ticker,p.receipt.orderId,p.rule.side)}
                catch(ex:Exception){
                    ledger.log("SETTLEMENT_CONFIRMATION_PENDING","market=${p.market.ticker} reason=${errorCode(ex)}")
                    return
                }
            if(verified.fill.quantity.compareTo(p.receipt.filled)!=0){
                force("FAST_ENTRY_REVIEW: SETTLEMENT_CONFIRMATION_MISMATCH");return
            }
            val pnl=ledger.patternFinishManaged(p.market.ticker,verified)
            ledger.log("SETTLEMENT_VERIFIED","market=${p.market.ticker} result=$result saleMicros=${verified.saleMicros} payoutMicros=${verified.settlementMicros} feesMicros=${verified.fill.feeMicros} exited=${verified.exitQuantity} reentered=${verified.reentryQuantity} settledAt=${verified.settledAt}")
            afterFinish(p,pnl)
        }else{
            val paid=if(result==p.rule.side.lowercase())p.remaining.movePointRight(6).longValueExact() else 0L
            ledger.log("SETTLEMENT_RESULT","market=${p.market.ticker} result=$result side=${p.rule.side} quantity=${p.remaining} payoutMicros=$paid")
            finish(p,paid)
        }
    }
    private fun managePosition(q:KalshiPhoneApi.PatternSample){
        val p=position?:return
        if(q.quote.market!=p.market.ticker || !q.quote.observedAt.isBefore(p.market.close))return
        if(pendingExit!=null || pendingEntry!=null || uncertainExit)return
        val reason=p.exitReason ?: p.exit.observe(q.quote) ?: return
        p.exitReason=reason
        p.attempt++
        ledger.log("PATTERN_EXIT_TRIGGER","market=${p.market.ticker} side=${p.rule.side} heldBidCents=${q.quote.bid(p.rule.side)} quoteMs=${q.quote.observedAt.toEpochMilli()} reason=$reason")
        ledger.patternExitPending(p.market.ticker,reason)
        try {
            val receipt=api.patternSell(p.receipt,q,p.attempt)
            ledger.log("PATTERN_EXIT_RECEIPT","market=${p.market.ticker} order=${receipt.orderId} filled=${receipt.filled}")
            ledger.patternReceiptRecorded(p.market.ticker,receipt,exit=true)
            pendingExit=receipt
            ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING")
            lastFillRead=0L
            recoverAccounting(KalshiServerClock.nowMs())
        } catch(ex:Exception){
            val code=errorCode(ex)
            // These exact errors originate before the gateway submits an order.
            if(KalshiPositionSafety.exitDefinitelyNotSubmitted(code)){
                ledger.patternExitRejected(p.market.ticker,code)
                if(code!="HTTP_409_PATTERN_MARKET_CLOSED")alert("Exit not submitted; fresh quote or position read required.")
            }else{
                // Unknown writes are not retried blindly. Keep monitoring and alert.
                uncertainExit=true
                force("PATTERN_EXIT_REVIEW: "+code)
            }
        }
    }
    private fun pollPosition(now:Long){
        val p=position?:return
        if(pendingEntry!=null||pendingExit!=null||uncertainExit||now>=p.market.close.toEpochMilli())return
        // Pace reads; after an accounted partial exit immediately request a fresh bid.
        nextExitPoll=now+exitPollMs
        val range=rangeFor(p.market.ticker,now)
        range.exitChecks++
        val q=api.patternExitSample(p.market,p.rule.side,p.receipt)
        if(q!=null)trace?.snapshot(p.market.ticker,p.market.close.toEpochMilli(),q.quote.ask("YES"),q.quote.ask("NO"),"EXIT_MONITOR",q.quote.observedAt.toEpochMilli())
        if(q==null){
            if(KalshiServerClock.nowMs()>=p.market.close.toEpochMilli())return
            range.reject("NO_HELD_SIDE_BID")
            alert("No fresh executable bid for ${p.market.ticker}; position remains open.")
            return
        }
        if(KalshiServerClock.nowMs()-q.quote.observedAt.toEpochMilli() !in 0L..6000L){range.reject("PHONE_STALE_QUOTE");return}
        range.addHeldBid(p.rule.side,q.quote.bid(p.rule.side))
        KalshiPhoneTradingService.recordPositionQuote(p.market.ticker,q.quote.bid("YES"),q.quote.bid("NO"),
            q.quote.observedAt.toEpochMilli(),p.market.close.toEpochMilli())
        managePosition(q)
    }
    private fun desiredBudget():Long {
        val s=ledger.status()
        val equity=s.equity?:return 0L
        val cash=s.cash?:return 0L
        if(wager==null||s.anchor<=0L||equity<=s.anchor/2L||!entryAllowed())return 0L
        return minOf(s.wager,cash,ledger.liveBalance()).takeIf{it>=KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS}?:0L
    }
    private fun needsFunding(m:KalshiPhoneApi.PatternMarket):Boolean {
        val budget=desiredBudget()
        return m.exchangeIndex>=0&&budget>0L&&m.exchangeIndex !in unavailableShards&&
            !fundedShards.containsKey(m.exchangeIndex)
    }
    /** Only run without exposure, outside the minute observation/exit path.
     * The journal is written before an internal transfer and survives restart.
     * An ambiguous write is reconciled by client ID, never repeated automatically. */
    private fun prepareFunding(now:Long){
        if(!entryAllowed()||exposure()||ledger.hasUnresolvedPattern()||ledger.pending().isNotEmpty())return
        lastFundingCheck=now
        val pending=ledger.fundingPending()
        if(pending!=null){
            fundedShards.remove(pending.destination);fastArms.remove(pending.destination)
            ledger.pendingAccounting("FUNDING_PENDING")
            val status=api.patternFundingStatus(pending.clientId)
            val state=status.getString("state")
            require(status.getString("clientId")==pending.clientId)
            if(state=="unknown"){
                ledger.log("FUNDING_WAIT","Transfer result not yet visible; no repeat transfer or new purchase")
                return
            }
            require(status.getInt("source")==pending.source && status.getInt("destination")==pending.destination &&
                status.getLong("amountCents")==pending.amountCents)
            if(state=="complete"||state=="failed"){
                ledger.clearFundingPending(pending,state)
                if(state=="failed")unavailableShards.add(pending.destination)
                if(state=="complete"){fundedShards.remove(pending.source);fastArms.remove(pending.source)}
                lastFundingCheck=now
            }else require(state=="pending")
            return
        }
        if(desiredBudget()<=0L)return
        val m=markets.values.firstOrNull{it.exchangeIndex>=0 && KalshiServerClock.instant().isBefore(it.close) && needsFunding(it)}?:return
        ledger.pendingAccounting("FUNDING_PENDING")
        val prepared=fundingPlan
        if(prepared!=null){
            fundingPlan=null
            val p=prepared.getJSONObject("plan")
            if(p.getLong("expiresAt")<=now||p.getInt("destination")!=m.exchangeIndex)return
            val record=KalshiPhoneLedger.FundingPending(p.getString("clientId"),p.getInt("source"),
                p.getInt("destination"),p.getLong("amountCents"))
            val proof=prepared.getString("proof")
            require(proof.length in 40..8192 && record.amountCents<=desiredBudget()*2L)
            ledger.recordFundingPending(record)
            if(!active()){
                ledger.clearFundingPending(record,"NOT_SUBMITTED")
                return
            }
            try{
                val receipt=api.patternFundingSubmit(proof)
                ledger.log("FUNDING_ACCEPTED","transferId=${receipt.getString("transferId")} amountCents=${record.amountCents}")
            }catch(e:Exception){
                val code=errorCode(e)
                if(code in setOf("HTTP_409_FUNDING_PLAN_STALE","HTTP_409_FUNDING_OPEN_POSITION",
                    "HTTP_400_FUNDING_INVALID_PLAN","HTTP_409_PATTERN_EXECUTION_DISABLED")){
                    ledger.clearFundingPending(record,code)
                    unavailableShards.add(record.destination)
                }else ledger.log("FUNDING_WAIT","Transfer outcome uncertain; checking history only: $code")
            }
            return
        }
        val s=ledger.status()
        val result=api.patternFundingPlan(m,s.anchor,desiredBudget(),fast=true)
        require(result.getInt("destination")==m.exchangeIndex)
        val budget=result.getLong("budgetCents")
        val local=result.getLong("localCents")
        when(result.getString("state")){
            "ready"->{
                require(budget>0 && local>=budget)
                val proof=result.getString("armProof")
                require(proof.length in 40..8192)
                fastArms[m.exchangeIndex]=proof
                fundedShards[m.exchangeIndex]=budget
                ledger.pendingAccounting("TRADING_ACTIVE")
            }
            "transfer"->fundingPlan=result
            "unavailable"->{
                unavailableShards.add(m.exchangeIndex)
                ledger.log("FUNDING_UNAVAILABLE","shard=${m.exchangeIndex} budgetCents=$budget localCents=$local")
                ledger.pendingAccounting("TRADING_ACTIVE")
            }
            else->error("INVALID_FUNDING_STATE")
        }
    }
    private fun enter(m:KalshiPhoneApi.PatternMarket,rule:KalshiPatternCatalog.Rule,
                      prior:KalshiPhoneApi.PatternSample,entry:KalshiPhoneApi.PatternSample){
        if(!entryAllowed()||exposure())return
        // A cached funding plan is only a preparation hint, never an entry authorization.
        // The bridge re-reads total equity, total cash and the destination cash before any buy.
        if(ledger.fundingPending()!=null){
            ledger.log("PATTERN_SKIP","market=${m.ticker} reason=TRANSFER_UNRESOLVED")
            return
        }
        // Persisted risk policy is sent to the bridge; cached balances are not
        // purchase authorization. The bridge validates the actual account before writing.
        if(KalshiServerClock.nowMs()-entry.quote.observedAt.toEpochMilli() !in 0L..6000L){
            ledger.log("PATTERN_SKIP","market=${m.ticker} reason=ENTRY_QUOTE_STALE")
            return
        }
        val state=ledger.status()
        val budget=desiredBudget()
        if(state.anchor<=0L||budget<=0L){
            force("INVALID_RISK_POLICY")
            return
        }
        if(!ledger.claimPattern(m.ticker,rule))return
        try {
            if(!entryAllowed()){ledger.patternNoFill(m.ticker,"STOPPED_BEFORE_SEND");return}
            val receipt=api.patternBuy(rule,prior,entry,state.anchor,budget)
            ledger.log("PATTERN_ENTRY_RECEIPT","market=${m.ticker} order=${receipt.orderId} requested=${receipt.requested} filled=${receipt.filled}")
            ledger.log("PATTERN_ORDER_BUDGET","market=${m.ticker} budgetCents=${receipt.budgetCents} equityCents=${receipt.equityCents} cashCents=${receipt.cashCents} shardCashCents=${receipt.exchangeCashCents} limitUnits=${receipt.limitUnits}")
            if(receipt.filled.signum()==0){ledger.patternNoFill(m.ticker,"IOC_NO_FILL");return}
            ledger.patternReceiptRecorded(m.ticker,receipt)
            fundedShards.clear();unavailableShards.clear();fundingPlan=null
            pendingEntry=PendingEntry(m,rule,receipt)
            liveStream?.setEvaluationEnabled(false)
            traceEvaluation=false
            reversalAnchors.clear()
            ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING")
            lastFillRead=0L
            recoverAccounting(KalshiServerClock.nowMs())
        } catch(ex:Exception){
            val code=errorCode(ex)
            val definite=code in setOf("HTTP_409_KALSHI_ORDER_REJECTED_409_FILL_OR_KILL_INSUFFICIENT_RESTING_VOLUME",
                "HTTP_429_KALSHI_RATE_LIMITED","HTTP_429_KALSHI_ORDER_REJECTED_429_TOO_MANY_REQUESTS",
                "HTTP_409_PATTERN_QUOTE_STALE","HTTP_409_PATTERN_NOT_MATCHED",
                "HTTP_409_PATTERN_ENTRY_MOMENTUM_LOST","HTTP_409_PATTERN_ENTRY_PRICE_MOVED","HTTP_409_PATTERN_ENTRY_BOOK_UNAVAILABLE",
                "HTTP_409_PATTERN_BUDGET_UNAVAILABLE","HTTP_409_PATTERN_FUNDING_REQUIRED","HTTP_409_PATTERN_EXECUTION_DISABLED",
                "HTTP_409_OPEN_POSITION_EXISTS","HTTP_409_PATTERN_DRAWDOWN_LOCK")
            if(definite){
                ledger.patternNoFill(m.ticker,code)
                if(code=="HTTP_409_PATTERN_FUNDING_REQUIRED"){fundedShards.remove(m.exchangeIndex);unavailableShards.remove(m.exchangeIndex)}
                if(code in setOf("HTTP_409_OPEN_POSITION_EXISTS","HTTP_409_PATTERN_DRAWDOWN_LOCK","HTTP_409_PATTERN_EXECUTION_DISABLED"))
                    force(code)
            } else force("PATTERN_ENTRY_REVIEW: "+code)
        }
    }
    private fun catalogPosition(rule:KalshiPatternCatalog.Rule,ticker:String,cents:BigDecimal)=
        KalshiPatternCatalog.PaperPosition(rule,ticker,cents)
    private fun capture(targetMs:Long){
        val target=Instant.ofEpochMilli(targetMs)
        // At a quarter boundary, the advance read can use the next market's
        // verified proof before rollover; the server still waits for open time.
        val list=KalshiPatternMonitorTiming.marketsForTarget(markets.values+upcoming.values,target)
        KalshiPhoneTradingService.recordMarketCount(list.size)
        if(list.isEmpty()){
            ledger.log("PATTERN_SCAN","target=$target markets=0 reason=NO_DISCOVERED_MARKETS")
            return
        }
        val batch=api.patternSamples(list,targetMs)
        val samples=batch.samples
        val d=batch.diagnostics
        var accepted=0
        var late=0
        var eligible=0
        var missingAnchors=0
        var matched=0
        var blockedMatches=0
        val candidates=mutableListOf<Triple<KalshiPhoneApi.PatternMarket,KalshiPatternCatalog.Rule,KalshiPhoneApi.PatternSample>>()
        for(s in samples){
            val m=list.singleOrNull{it.ticker==s.quote.market}?:continue
            val elapsed=m.close.toEpochMilli()-s.quote.observedAt.toEpochMilli()
            val left=((elapsed+59_999L)/60_000L).toInt()
            if(left !in 1..15)continue
            val target=m.close.minusSeconds(left*60L)
            if(s.quote.observedAt.isBefore(target)||s.quote.observedAt.isAfter(target.plusSeconds(2))||
                target.toEpochMilli()!=targetMs){late++;continue}
            val h=history.getOrPut(m.ticker){HashMap()}
            if(h.putIfAbsent(left,s)!=null)continue
            accepted++
            KalshiPhoneTradingService.recordPositionQuote(m.ticker,s.quote.bid("YES"),s.quote.bid("NO"),s.quote.observedAt.toEpochMilli(),m.close.toEpochMilli())
            if(position?.market?.ticker==m.ticker){managePosition(s);continue}
            if(ledger.hasPatternMarket(m.ticker)||ledger.hasMarket(m.ticker))continue
            if(position!=null||pendingEntry!=null||pendingExit!=null){
                blockedMatches+=catalog.matches(m.ticker,m.close,s.quote.observedAt,h.mapValues{it.value.quote}).size
                continue
            }
            val rules=catalog.eligibleRules(m.ticker,m.close,s.quote.observedAt)
            eligible+=rules.size
            missingAnchors+=rules.count{h[it.left+it.duration]==null}
            val matches=catalog.matches(m.ticker,m.close,s.quote.observedAt,h.mapValues{it.value.quote})
            matched+=matches.size
            for(r in matches)candidates.add(Triple(m,r,s))
        }
        ledger.log("PATTERN_SCAN","target=$target markets=${list.size} quotes=${samples.size} accepted=$accepted late=$late eligible=$eligible missingAnchors=$missingAnchors matched=$matched blockedMatches=$blockedMatches distinctCandidateMarkets=${candidates.map{it.first.ticker}.distinct().size} reason=${d?.optString("reason","UNKNOWN")?: "NO_SERVER_DIAGNOSTICS"} requestMs=${d?.optLong("requestMs",-1L)?: -1L} missing=${d?.optJSONArray("missing")?: "[]"} empty=${d?.optJSONArray("empty")?: "[]"}")
        if(position!=null||pendingEntry!=null||pendingExit!=null||!active())return
        // Deterministic tie break, no stacking simultaneous 30% trades.
        val choice=candidates.sortedWith(compareBy<Triple<KalshiPhoneApi.PatternMarket,KalshiPatternCatalog.Rule,KalshiPhoneApi.PatternSample>>
            {it.second.id}.thenBy{it.second.mirrored}.thenBy{it.first.ticker}).firstOrNull()?:return
        val (m,r,s)=choice
        val prior=history[m.ticker]?.get(r.left+r.duration)?:return
        ledger.log("PATTERN_SIGNAL","market=${m.ticker} rule=${r.id} mirrored=${r.mirrored} side=${r.side}")
        enter(m,r,prior,s)
    }
    private fun captureLive(){
        val stream=liveStream?:return
        if(!active()||exposure())return
        val frame=stream.next(50L)?:return
        val m=stream.markets.singleOrNull{it.ticker==frame.ticker}?:return
        val now=KalshiServerClock.nowMs()
        if(now>=m.close.toEpochMilli()||stream.closed){trace?.decision(frame,null,null,null,null,"CLOSED_OR_DISCONNECTED");return}
        val range=rangeFor(m.ticker,frame.at)
        range.entryChecks++
        val s=frame.sample
        if(s==null){range.reject("NO_EXECUTABLE_ASK");trace?.decision(frame,null,null,null,null,"NO_EXECUTABLE_ASK");return}
        if(now-s.quote.observedAt.toEpochMilli() !in 0L..6000L){range.reject("PHONE_STALE_QUOTE");trace?.decision(frame,null,null,null,null,"PHONE_STALE_QUOTE");return}
        if(s.quote.observedAt.isBefore(m.close.minusSeconds(120))||!s.quote.observedAt.isBefore(m.close)){
            range.reject("OUTSIDE_MARKET_WINDOW");trace?.decision(frame,null,null,null,null,"OUTSIDE_MARKET_WINDOW");return
        }
        streamBackoff=1000L
        if(range.entryChecks==1)ledger.log("PATTERN_STREAM_QUOTE","market="+m.ticker+" deliveryMs="+(now-frame.at))
        range.addAsks(s.quote.ask("YES"),s.quote.ask("NO"))
        val anchors=reversalAnchors.getOrPut(m.ticker){HashMap()}
        for(side in listOf("YES","NO")){
            val ask=s.quote.ask(side)
            if(ask>BigDecimal.ZERO&&ask<=BigDecimal(10))anchors[side]=s
        }
        if(s.quote.observedAt.isBefore(m.close.minusSeconds(60))){
            trace?.decision(frame,null,null,null,null,"OBSERVE_ANCHORS")
            return
        }
        for(side in listOf("YES","NO")){
            val prior=anchors[side]
            if(prior==null){trace?.decision(frame,side,null,null,null,"NO_ANCHOR");continue}
            val rule=Kalshi60LiveStrategy.matches(m.ticker,m.close,prior.quote,s.quote).firstOrNull{it.side==side}
            if(rule==null){trace?.decision(frame,side,prior.quote.ask(side),null,null,"NO_MATCH");continue}
            range.matches++
            val state=ledger.status()
            val ask=s.quote.ask(side)
            val cost=Kalshi60LiveStrategy.entryCostCents(ask)
            if(state.wager>=cost&&(state.cash?:0L)>=cost)range.affordableMatch()
            val block=when{
                ledger.hasPatternMarket(m.ticker)||ledger.hasMarket(m.ticker) -> "ALREADY_ATTEMPTED"
                ledger.fundingPending()!=null -> "FUNDING_PENDING"
                state.wager<cost -> "BUDGET_BELOW_ORDER_COST"
                (state.cash?:0L)<cost -> "INSUFFICIENT_CASH"
                balanceRefreshNeeded||wager==null||desiredBudget()<=0L -> "RISK_NOT_READY"
                else -> null
            }
            if(block!=null){
                trace?.decision(frame,side,prior.quote.ask(side),state.wager,cost,block)
                if(block=="BUDGET_BELOW_ORDER_COST"){
                    if(range.budgetBlock(side,ask,state.wager,cost))
                        ledger.log("PATTERN_BUDGET_BLOCK","market=${m.ticker} side=$side askCents=$ask stakeCents=${state.wager} requiredCents=$cost feeReserveCents=${Kalshi60LiveStrategy.FEE_RESERVE_CENTS}")
                }else range.block(block)
                continue
            }
            if(KalshiServerClock.nowMs()-s.quote.observedAt.toEpochMilli() !in 0L..6000L){range.block("STALE");trace?.decision(frame,side,prior.quote.ask(side),state.wager,cost,"STALE");continue}
            ledger.log("PATTERN_SIGNAL","market=${m.ticker} rule=${rule.id} side=${rule.side} priorAsk=${prior.quote.ask(side)} ask=${s.quote.ask(side)} stakeCents=${state.wager} requiredCents=$cost stopDistance=5c")
            if(stream.closed){range.block("STREAM_DISCONNECTED");trace?.decision(frame,side,prior.quote.ask(side),state.wager,cost,"STREAM_DISCONNECTED");return}
            trace?.decision(frame,side,prior.quote.ask(side),state.wager,cost,"ENTRY_ATTEMPT")
            enter(m,rule,prior,s)
            return
        }

    }
    private fun captureMinute(minute:Long){
        val missed=KalshiPatternMonitorTiming.missedMinutes(lastMinute,minute)
        if(missed>0L){
            ledger.log("PATTERN_SCAN_GAP","missedMinutes=$missed first=${Instant.ofEpochMilli((lastMinute+1L)*60_000L)} next=${Instant.ofEpochMilli(minute*60_000L)}")
        }
        lastMinute=minute
        capture(minute*60_000L)
    }

    private var lastAuditMinute=Long.MIN_VALUE
    private var lastAuditQuote=0L
    private fun auditHours(now:Long)=Instant.ofEpochMilli(now).atZone(java.time.ZoneId.of("America/New_York")).hour in 8..19
    private fun auditHeartbeat(now:Long){
        if(now/60000L==lastAuditMinute)return
        lastAuditMinute=now/60000L
        val m=markets.values.firstOrNull()
        ledger.log("PATTERN_HEARTBEAT","active=${active()} exposure=${exposure()} market=${m?.ticker?:"NONE"} stakeCents=${ledger.dailyStake()} availableStakeCents=${desiredBudget()} balanceCents=${ledger.liveBalance()} cooldown=${KalshiPhoneApi.inRateLimitCooldown()} entryWindowStart=${m?.close?.minusSeconds(240)} feed=${if(liveStream?.closed==false)"CONNECTED" else "WAITING"}")
    }
    private fun auditQuote(now:Long){
        if(!auditHours(now)||exposure()||now-lastAuditQuote<15000L)return
        val m=markets.values.firstOrNull()?:return
        val target=KalshiDailyBtcStrategy.target(m.close).toEpochMilli()
        // Do not start a diagnostic request near the exact entry checkpoint.
        if(now in (target-30000L)..(target+3000L))return
        lastAuditQuote=now
        try{
            val q=api.asks(m.ticker)
            trace?.snapshot(m.ticker,m.close.toEpochMilli(),q.yes,q.no,if(q.yes==null||q.no==null)"MISSING_QUOTE" else "OBSERVE")
        }catch(e:Exception){
            ledger.log("PATTERN_AUDIT","market=${m.ticker} reason=QUOTE_ERROR code=${errorCode(e)}")
        }
    }
    private var lastDailyTarget=Long.MIN_VALUE
    private fun dailyMarket(now:Long):KalshiPhoneApi.PatternMarket? =
        markets.values.singleOrNull { m ->
            val target=KalshiDailyBtcStrategy.target(m.close).toEpochMilli()
            KalshiDailyBtcStrategy.allowed(m.close)&&target!=lastDailyTarget&&now in (target-3000L)..(target+2000L)
        }
    private fun captureDaily(m:KalshiPhoneApi.PatternMarket){
        val target=KalshiDailyBtcStrategy.target(m.close).toEpochMilli()
        lastDailyTarget=target
        fun skip(reason:String){ledger.log("PATTERN_AUDIT","market=${m.ticker} target=$target reason=$reason")}
        if(!active()||exposure()||desiredBudget()<=0L){skip("INACTIVE_EXPOSURE_OR_BUDGET");return}
        if(ledger.hasPatternMarket(m.ticker)||ledger.hasMarket(m.ticker)||ledger.fundingPending()!=null){skip("CLAIM_OR_FUNDING_PENDING");return}
        val sample=api.patternSamples(listOf(m),target).samples.singleOrNull()
        if(sample==null){skip("NO_CHECKPOINT_QUOTE");return}
        val rule=KalshiDailyBtcStrategy.match(m.ticker,m.close,sample.quote)
        trace?.snapshot(m.ticker,m.close.toEpochMilli(),sample.quote.ask("YES"),sample.quote.ask("NO"),if(rule==null)"NO_MATCH" else "MATCH_${rule.side}",sample.quote.observedAt.toEpochMilli())
        if(rule==null){skip("NO_MATCH");return}
        if(ledger.status().wager<sample.quote.ask(rule.side).add(BigDecimal(2)).setScale(0,RoundingMode.CEILING).longValueExact()){skip("INSUFFICIENT_STAKE");return}
        ledger.log("PATTERN_SIGNAL","market=${m.ticker} rule=${rule.id} side=${rule.side} ask=${sample.quote.ask(rule.side)} dailyStake=${ledger.status().wager}")
        enter(m,rule,sample,sample)
    }
    fun run(){
        if(ledger.hasUnresolvedPattern()||ledger.pending().isNotEmpty()){
            force("UNRESOLVED_POSITION_REVIEW");return
        }
        ledger.log("PATTERN_LIVE","BTC 85c executable ask; final 4m; at 45s left sell if held bid <=50c; one opposite 80c reentry after full confirmed sale; hold to settlement; 7% per-trade compounding; 100 contracts maximum; -10%/+25% realized daily cutoffs; midnight Eastern; 24h")
        trace=KalshiLivePriceTrace(ledger.traceDirectory){name,message->ledger.log(name,message)}
        ledger.liveTrace=trace
        val brti=KalshiBrtiRecorder(api,checkNotNull(trace),ledger).apply{start()}
        ledger.log("SERVER_CLOCK_SYNC",KalshiServerClock.diagnostic())
        ledger.log("RECORDER_START","contract quotes final 4m plus BRTI; 250ms snapshots, one-second samples and raw quote updates; missed entries checked against official settlement; missing values are blank")
        try {
        while(active()||exposure()||fastMarket!=null){
            try{
                if(!exposure()&&!api.canOpenNewPosition()){
                    ledger.stop("TRADING_SESSION_REAUTH_REQUIRED")
                    ledger.log("SESSION_REAUTH_REQUIRED","Authorization expires soon; press Start to authorize again. No new order sent.")
                    break
                }
                auditHeartbeat(KalshiServerClock.nowMs())
                if(KalshiPhoneApi.inRateLimitCooldown()){
                    if(exposure())alert("API cooldown with open or unverified position; check Kalshi directly.")
                    val cooldownNow=KalshiServerClock.nowMs()
                    if(cooldownNow-lastCooldownLogAt>=30_000L){
                        ledger.log("PATTERN_LIVE_SCAN","reason=API_RATE_LIMIT_COOLDOWN")
                        lastCooldownLogAt=cooldownNow
                    }
                    sleep(1000);continue
                }
                val now=KalshiServerClock.nowMs()
                rollMarkets(now)
                flushMinute(now)
                trace?.market(markets.values.firstOrNull()?.ticker,markets.values.firstOrNull()?.close?.toEpochMilli())
                trace?.policy(ledger.dailyStake(),when{!active()->"STOPPED"; exposure()->"EXPOSURE_PENDING";ledger.dailyCutoffReason()!=null->ledger.dailyCutoffReason()!!;ledger.dailyStake()<KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS->"INSUFFICIENT_STAKE";balanceRefreshNeeded->"BALANCE_PENDING";else->"MONITORING"})
                if(!exposure()&&ledger.refreshDailyStake(Instant.ofEpochMilli(now))){
                    // Midnight resets the daily cutoff, not the last verified account balance.
                    if(!balanceRefreshNeeded)wager=ledger.status().wager.takeIf{it>=KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS}
                    if(active())ledger.pendingAccounting("TRADING_ACTIVE")
                    ledger.log("DAILY_RESET","Eastern day=${KalshiAdaptiveBtcStrategy.day()} openingBalanceCents=${ledger.liveBalance()}")
                }
                if(!exposure()&&ledger.dailyProfitReached()&&active())ledger.pendingAccounting(ledger.dailyCutoffReason()?:"DAILY_CUTOFF")
                maintainLiveStream(now)
                when{
                    reviewMarket!=null -> reviewLostStream(now)
                    pendingEntry!=null || pendingExit!=null -> recoverAccounting(now)
                    position?.let{now>=it.market.close.toEpochMilli()}==true -> checkSettlement(now)
                    // An open position must not wait at the minute boundary for an exit.
                    // Preserve minute entry history when possible, but do not pre-wait six seconds.
                    position?.rule?.id!=KalshiAdaptiveBtcStrategy.RULE_ID && position!=null && now>=nextExitPoll && !uncertainExit -> pollPosition(now)
                    !exposure() && balanceRefreshNeeded && now-lastBalanceAttempt>=5000L -> {
                        lastBalanceAttempt=now
                        wager=ledger.checkRisk(api.balance())
                        balanceRefreshNeeded=false
                    }
                    active() && now-lastDiscoveryCheck>=5000L && (markets.size<KalshiDailyBtcStrategy.coins.size||upcoming.isEmpty()) -> {
                        lastDiscoveryCheck=now
                        refreshOneMarket(now)
                    }
                    entryAllowed() && !exposure() && now-lastFundingCheck>=5000L &&
                        (ledger.fundingPending()!=null || fundingPlan!=null ||
                         markets.values.any{needsFunding(it)}) -> prepareFunding(now)
                    active() && !exposure() && liveStream!=null && markets.isNotEmpty() -> captureAdaptive()
                    !exposure() && now-lastDiscoveryCheck>=5000L -> {
                        lastDiscoveryCheck=now
                        refreshOneMarket(now)
                    }
                    else -> {reviewMissedEntries(now);sleep(KalshiAdaptiveBtcStrategy.MONITOR_MS)}
                }
            }catch(ex:Exception){
                ledger.log("PATTERN_WORKER_ERROR",errorCode(ex))
                if(exposure()){
                    wager=null
                    if(temporaryRead(ex)){
                        alert("Temporary read failure with open position; retrying. Check Kalshi if exits are urgent.")
                    }else{
                        force("PATTERN_WORKER_REVIEW: "+errorCode(ex))
                    }
                    sleep(3000);continue
                }
                if(ledger.hasUnresolvedPattern()||errorCode(ex).contains("TRADING_SESSION_")||
                    errorCode(ex).contains("TRADING_PASSWORD_REQUIRED")){force("PATTERN_WORKER_REVIEW");break}
                sleep(1000)
            }
            // While receiving events, the blocking FIFO wakes immediately on a quote.
            if(exposure()||liveStream==null) sleep(50)
        }
        } finally { brti.close();closeLiveStream();flushMinute(KalshiServerClock.nowMs(),true);ledger.liveTrace=null;trace?.close();trace=null }
    }
}
