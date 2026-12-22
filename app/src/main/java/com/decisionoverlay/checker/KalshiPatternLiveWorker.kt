package com.decisionoverlay.checker

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant

/** Stream reconnect delay: ordinary failures back off to an 8s cap, but a
 * rate-limited stream waits the full 60s cooldown before reconnecting —
 * reconnecting at 8s into a sealed 429 just earns another 429. */
internal fun streamRetryDelayMs(failure:String?,backoffMs:Long):Long=
    if(KalshiApiErrors.isRateLimitedMessage(failure))60_000L
    // Wifi/DNS outage (live 2026-12-21 20:38-20:53): 8s cap churned
    // stream start/end + arm-blocked spam for 15 minutes while the
    // server traded autonomously. Back off to 60s; a healthy stream
    // resets the backoff, so one transient drop still retries at 1s.
    else backoffMs.coerceAtMost(60_000L)

/** Review of a CLOSED market must not block arming the next market
 * (live 2026-12-21 wifi: review/exposure blocked every entry and
 * zeroed the budget). Same-market review and any review before that
 * market closes still block; phone-side buys keep the global gate. */
internal fun reviewBlocksEntry(reviewTicker:String?,reviewCloseMs:Long,
    ticker:String?,nowMs:Long):Boolean=
    reviewTicker!=null&&(ticker==null||reviewTicker==ticker||nowMs<reviewCloseMs)

/** Planned stream ends (rotation at ~285s, market close) end the server
 * arm with definite proof no order was sent (fast_idle). Those must
 * re-arm on the replacement stream, not suppress the fast trigger for
 * the rest of the market (live 2026-12-18: arm died at first rotation,
 * every buy that market was phone-side). Fault ends keep the old
 * phone-side fallback + suppression for that market. */
internal fun fastIdleRearms(reason:String):Boolean=
    reason in setOf("STREAM_ROTATE","MARKET_CLOSED","MARKET_ROLL_OR_EXPOSURE")

/** Phone-side queue overflow is a local backlog, not an unknown order:
 * control frames are read in order before quotes, and re-arming reuses
 * the same cycle/attempt client-order id, so even if the arm fired in
 * the disconnect gap the retry is idempotent, never a double trade.
 * Overflow must re-arm (buy or sell), never review-lock/force-stop
 * (live 2026-12-18 22:43 sell-armed overflow force-stopped holding). */
internal fun streamOverflowRearms(failure:String?):Boolean=failure=="STREAM_OVERFLOW"

/** Bad/unknown stream message is a LOCAL parse failure: frames are
 * ordered, so every order outcome before it was already processed and
 * position state is known. Reconnect and re-arm the sell (same
 * attempt, idempotent client order id), never force-stop holding.
 * Live 2026-12-22 10:09: new server fill_corrected frame hit the
 * 1050 phone, STREAM_BAD_MESSAGE -> FORCE_STOP with 2 NO @39 left
 * unmanaged. Unknown frames are now ignored in the stream reader;
 * this is the belt-and-braces path if one still ends the stream. */
internal fun streamBadMessageRearms(failure:String?):Boolean=failure=="STREAM_BAD_MESSAGE"

/** Sell-arm stream end while holding (live 2026-12-19 04:44): market
 * rollover at close ended the stream (failure=null, markets set changed)
 * and force-stopped a position that then settled a winner. Planned
 * ends (rotate/close/roll/overflow) and any end at/after market close
 * are NOT unknown orders: re-arm sell on the replacement stream while
 * the market is open, else hold to settlement and resume next market.
 * Only an unplanned end while the market is still open can lock. */
internal fun sellStreamEndHolds(failure:String?,marketCloseMs:Long,nowMs:Long):Boolean=
    failure==null||fastIdleRearms(failure)||streamOverflowRearms(failure)||
    streamBadMessageRearms(failure)||nowMs>=marketCloseMs

/** Claimed-but-never-bought market may release its claim at close (not
 * close+60s) only with server proof no order was sent (fast_idle).
 * Live 2026-12-18 19:29: prior no-trade claim blocked the next
 * market's first-minute 20->40 cross until settlement at close+60. */
internal fun noBuyClaimReleasable(claimed:Boolean,boughtZero:Boolean,receiptNull:Boolean,
    armNoOrder:Boolean,pending:Boolean,nowMs:Long,closeMs:Long):Boolean=
    claimed&&boughtZero&&receiptNull&&armNoOrder&&!pending&&nowMs>=closeMs

/** Stream-disconnect review owns its market until exchange review
 * confirms no fill. Settlement must not release that claim first
 * (live 2026-12-20 18:45: takeover arm, stream disconnect, settlement
 * deleted the claimed-no-buy row, then confirmLiveFastNoOrder check()
 * failed every 20s forever; reviewMarket never cleared, phantom
 * exposure, availableStake=0, no trades). */
internal fun settlementOwnsClaim(reviewTicker:String?,ticker:String):Boolean=
    reviewTicker!=ticker

/** Review is phantom once its claim row is gone and nothing is held or
 * pending: exchange NO_FILL (or settlement) already accounted it, so
 * clearing reviewMarket cannot orphan an order. */
internal fun phantomReviewClearable(reviewTicker:String?,claimRowExists:Boolean,
    hasPositionOrPending:Boolean):Boolean=
    reviewTicker!=null&&!claimRowExists&&!hasPositionOrPending

/** A definite buy rejection (momentum lost / price moved / 429) or a
 * cooldown-blocked cross should hand the next cross back to the
 * server trigger instead of retrying phone-side into the same wall. */
internal fun buyRejectionRearms(code:String):Boolean=
    "PATTERN_ENTRY_MOMENTUM_LOST" in code||"PATTERN_ENTRY_PRICE_MOVED" in code||
    KalshiPositionSafety.isRateLimited(code)

/** Andrew sequence audit 2026-12-18: every transition hands the next
 * trigger back to the server immediately. A zero-fill sell still holds
 * the position, so it re-arms the server sell (attempt-bounded) instead
 * of dropping to phone-side retries for the rest of the market. */
internal fun exitRearmsServerSell(remainingSignum:Int,stopped:Boolean):Boolean=
    remainingSignum>0&&!stopped

/** Extra-position verdict (live 2026-12-19 12:35: buy1@40, sell1@35
 * flat, cycle2 cross rejected OPEN_POSITION_EXISTS, one positions read
 * 22s after the sell still showed 1.00 -> standdown + alert, no second
 * buy in log). One positions read cannot tell Kalshi lag after a sell
 * from a hidden extra fill. Verify first, arm suppressed throughout:
 * fills proving an unmatched buy = real, stand down now; positions
 * clearing on a delayed recheck = stale, resume; position persisting
 * through both rechecks = real, stand down. */
internal fun extraPositionVerdict(openEmpty:Boolean,fillsExcess:Boolean,rechecksDone:Int):String=when{
    fillsExcess->"STANDDOWN"
    openEmpty->"RESUME"
    rechecksDone>=2->"STANDDOWN"
    else->"RECHECK"}

/** Phone-watch stream-off must not close a live-armed stream instantly
 * (live 2026-12-19 16:27: NO crossed 40, buy filled 2, price fell below
 * 34, phone closed the stream while the order was in flight, the
 * fast_result frame was lost, ledger stayed flat and the real -2.00
 * position (long NO) stood the market down). Defer the close a few
 * seconds while the arm is live so a terminal frame can land; a fill
 * then keeps the stream on for the sell. */
internal fun streamOffDeferred(armed:Boolean,nowMs:Long,deadlineMs:Long):Boolean=
    armed&&deadlineMs>0L&&nowMs<deadlineMs

/** STREAM_HTTP_400_INVALID_PATTERN_MARKETS at/just before close is the
 * server rejecting a stream opened in the last second (phone log clock
 * lags server ~55s; live 15:14/16:59). Planned end, not a fault: no
 * no-fill block, settlement reconciles as usual. */
internal fun invalidMarketsAtClose(failure:String?,nowMs:Long,closeMs:Long):Boolean=
    failure=="STREAM_HTTP_400_INVALID_PATTERN_MARKETS"&&nowMs>=closeMs-2_000L

/** Settlement confirmation retry backoff: 20s, 60s, 3m, then 5m cap.
 * A permanent mismatch (live 2026-12-18: own server sell misread as
 * external) must not burn a Vercel call + log line every 20s forever. */
internal fun settlementRetryDelayMs(failures:Int):Long=when{
    failures<=1->20_000L;failures==2->60_000L;failures==3->180_000L;else->300_000L}

/** Heartbeat feed label: WAITING hid whether phone-watch polling was
 * alive (live 2026-12-18 17:53-18:06, WAITING + zero quotes all run). */
/** Balance-too-low only when stake itself is too small and entries are
 * otherwise allowed: desiredBudget()=0 during review/exposure fired a
 * false alert live 2026-12-18 after a Wi-Fi disconnect. */
internal fun balanceTooLowAlert(active:Boolean,exposure:Boolean,entryAllowed:Boolean,stakeCents:Long):Boolean=
    active&&!exposure&&entryAllowed&&stakeCents<KalshiDeadZoneStrategy.MIN_BUDGET_CENTS

/** Manual switch: Server Only keeps the server stream armed the whole
 * market (server detects first hit-20 itself, no phone-watch gating,
 * no below-34 shutoff). Regular: stream only after hit-20 + recovery
 * to 35, or while exposure/pending/review needs the sell trigger. */
internal fun streamWanted(serverTakeover:Boolean,exposure:Boolean,pending:Boolean,
    review:Boolean,sideLocked:Boolean,phoneWatchOn:Boolean,chopActive:Boolean=false):Boolean=
    serverTakeover||exposure||pending||review||chopActive||(sideLocked&&phoneWatchOn)

/** Server Only means server only: phone fallback buys never fire (live
 * 2026-12-18 build 1009: after each flat, queued stale crosses made
 * phone BUY_ATTEMPTs that momentum/429-rejected and sealed cooldowns).
 * Phone sell fallback only if server sell arm fault-suppressed. */
internal fun phoneBuyAllowed(serverTakeover:Boolean):Boolean=!serverTakeover
internal fun phoneSellAllowed(serverTakeover:Boolean,sellArmSuppressed:Boolean):Boolean=
    !serverTakeover||sellArmSuppressed
/** Server auto-arms the buyback in-stream after a full trail sell
 * (live 2026-12-20 17:15 missed rebuy: phone drain+rotation ~1s).
 * While that arm is live or its frame is still expected, the phone
 * must not rotate the stream for the old re-arm path or it kills
 * the buyback it just gained. */
internal fun autoBuybackBlocksRotation(armedTicker:String?,deadlineMs:Long,nowMs:Long,ticker:String):Boolean=
    armedTicker==ticker||(deadlineMs>nowMs)

internal fun feedLabel(streamOpen:Boolean,lastPollOkAgeMs:Long,serverTakeover:Boolean=false):String=when{
    streamOpen->"CONNECTED"
    serverTakeover->"SERVER_TAKEOVER"
    lastPollOkAgeMs in 0L..5_000L->"PHONE_WATCH"
    lastPollOkAgeMs in 5_001L..120_000L->"PHONE_WATCH_STALE"
    else->"WAITING"}

/** Phone-watch latch (live 2026-12-18 thrash): only a FRESH phone-watch
 * sample at/above 35 may turn the server stream on. Server/drained
 * samples can turn it off (below 34) but never on — stale queued quotes
 * at 35+ reopened the stream every ~400ms while price sat at 28,
 * defeating the hosting-usage cut. Symmetrically (live 15:06, build
 * 1000): a STALE queued server sample at 28-33 must not turn it off
 * while the live ask is 35-39 — that off + fresh phone poll on
 * oscillated 24 stream starts in ~40s. Latch moves only on samples
 * observed within 2.5s of processing. */
internal fun phoneWatchLatch(current:Boolean,sideAsk:java.math.BigDecimal?,phoneSample:Boolean,
    sampleAgeMs:Long=0L):Boolean=
    when{
        sideAsk==null||sampleAgeMs>2_500L||sampleAgeMs<-2_000L->current
        sideAsk<java.math.BigDecimal(34)->false
        phoneSample&&sideAsk>=java.math.BigDecimal(35)->true
        else->current
    }

/** Stale public-quote gate (live 2026-12-19 00:39 thrash): Kalshi's
 * public market quote updates ~every 10s, so phone polls kept reporting
 * NO ask 43 while the stream book sat at 28: latch on (phone 43) ->
 * stream start -> fresh stream sample 28 -> latch off -> repeat dozens
 * of times. After a below-34 stream-off, restart only when the phone
 * ask VALUE changes (a genuinely new public quote) and is >=35. An
 * unchanged stale value never restarts the stream. */
internal fun phoneWatchRestartAllowed(latchOn:Boolean,lastPhoneAsk:java.math.BigDecimal?,
    offPhoneAsk:java.math.BigDecimal?,nowMs:Long=Long.MAX_VALUE,offAtMs:Long=0L):Boolean=
    latchOn&&(offPhoneAsk==null||lastPhoneAsk==null||
        lastPhoneAsk.compareTo(offPhoneAsk)!=0)&&
    // Minor thrash 2026-12-19: phone ask oscillated 35-38 (stale public
    // quote) vs stream 33-34, restarting 2-3x in seconds. After a
    // stream-off, a 35-37 restart waits 5s; >=38 (fast recovery toward
    // the 40 cross) restarts immediately, so >=35 wake is not broken.
    (offAtMs==0L||nowMs-offAtMs>=5_000L||
        (lastPhoneAsk!=null&&lastPhoneAsk>=java.math.BigDecimal(38)))

/** Unknown buy outcome with no exposure: stand down that market only,
 * never force-stop the whole trader (live 2026-12-19 00:43 flat). */
internal fun fastUnknownDegrades(exposure:Boolean):Boolean=!exposure

/** fast_result for a market the phone cannot resolve (live 2026-12-21
 * 12:41 build 1044: buyback filled 1 @63, result frame force-stopped
 * NO_MARKET, contract held unrecorded to settlement +$1). Flat with no
 * exposure: stand that market down, settlement verifies; never lock
 * the whole trader. With exposure the order outcome is truly unknown
 * against a live position: force. */
internal fun fastResultNoMarketDegrades(exposure:Boolean):Boolean=!exposure

/** One exit owner per cycle (live 2026-12-22 08:26 build 1049): the
 * server sell filled, its accounting was discarded (see below), the
 * phone then sold the same contract again and force-stopped on 409
 * POSITION_NOT_FOUND. While the server owns the exit for a ticker the
 * phone must not attempt, skip-alert, or record an exit for it; the
 * owner clears only when flat accounting completes, a definite
 * no-order sell frame arrives, or a new buy cycle fills. */
internal fun serverOwnsExit(ownerTicker:String?,ticker:String):Boolean=
    ownerTicker!=null&&ownerTicker==ticker

/** Exit accounting order (live 2026-12-22 08:26): buyback cycle4 filled
 * 1@63 but its fill-history read was 409-pending, so position==null and
 * ledger remaining was still 0 when the server trail sell filled.
 * Exit-first accounting threw SELL_EXCEEDS_HELD, the pending exit was
 * cleared anyway, entry accounting then created a phantom position the
 * phone tried to sell. When the pending entry is the very buy the exit
 * sold (ledger remaining cannot cover the exit, entry fill covers the
 * shortfall) the entry must account first. A buyback filled after an
 * older sell has ledger remaining covering that sell: exit first. */
internal fun exitNeedsEntryFirst(positionOpen:Boolean,entrySameTicker:Boolean,
    ledgerRemaining:java.math.BigDecimal,exitFilled:java.math.BigDecimal,
    entryFilled:java.math.BigDecimal):Boolean=
    !positionOpen&&entrySameTicker&&exitFilled.signum()>0&&
    ledgerRemaining<exitFilled&&ledgerRemaining+entryFilled>=exitFilled

/** A phone sell rejected POSITION_NOT_FOUND was never submitted (the
 * gateway checks held quantity before building the order). If the
 * exchange then confirms flat for that ticker, the position is already
 * sold: degrade to flat accounting, never force-stop. Still holding on
 * the exchange (stale read) keeps the normal retry path. */
internal fun flatExitDegrades(code:String,exchangeFlat:Boolean):Boolean=
    code=="HTTP_409_PATTERN_POSITION_NOT_FOUND"&&exchangeFlat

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
    private val noTradeAlert:(String)->Unit = {},
    private val plainAlert:(String,String)->Unit = {_,_->},
    // (ticker, pnlCents, marketCloseMs): fired once when a market's
    // settlement accounting finalizes; drives the per-market net notice.
    private val settled:(String,Long,Long)->Unit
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
    private var sellStreamArmed=false
    private var sellArmedTicker:String?=null
    private var sellArmSuppressedTicker:String?=null
    private var sellArmedAttempt=0
    private var exitOwnerTicker:String?=null // server owns exit until flat accounting / definite no-order frame
    private var autoSellDeadlineMs=0L // server auto-arms sell on buy fill; fallback rotate after this
    private var autoBuybackArmedTicker:String?=null // server auto-armed buyback in-stream after trail sell
    private var autoBuybackDeadlineMs=0L // buyback_armed frame expected; fallback rotate after this
    private var pendingBuyPeak:java.math.BigDecimal?=null // buyback fill landed before sell accounting
    private var pendingFillCorrection:java.math.BigDecimal?=null // actual avg fill for buyback landed before sell accounting
    private var sellRotationSuppress=false
    private var armedTicker:String?=null
    private var armSuppressedTicker:String?=null
    private var rearmPendingTicker:String?=null
    private var armedCycle=0
    private val fastEvents=java.util.concurrent.ConcurrentLinkedQueue<org.json.JSONObject>()
    private val fastArms=HashMap<Int,String>()
    private var plannedStreamClose=false
    private var lastPhonePollMs=0L
    private var lastPhonePollOkMs=0L
    private var phonePollFailures=0
    private var lastPhonePollFailLogMs=0L
    private var lastPhonePollError:String?=null
    private var phonePollSeq=0L
    private var phoneWatchServerOn=false
    private var lastPhoneAsk:java.math.BigDecimal?=null
    private var offPhoneAsk:java.math.BigDecimal?=null
    private var phoneWatchOffAtMs=0L
    @Volatile private var serverTakeover=false
    private var takeoverProbeOk=0
    private var lastTakeoverProbeMs=0L
    private var rearmNotBeforeMs=0L
    private var streamOffDeadlineMs=0L
    private var streamRetryAt=0L
    private var streamBackoff=1000L
    private val throttledLogAt=HashMap<String,Long>()
    /** Same line at most once a minute (wifi outage spam, 2026-12-21). */
    private fun logThrottled(key:String,name:String,message:String){
        val now=KalshiServerClock.nowMs()
        if(now-(throttledLogAt[key]?:0L)<60_000L)return
        throttledLogAt[key]=now;ledger.log(name,message)
    }
    private fun closeLiveStream(){
        val failure=if(plannedStreamClose)"STREAM_ROTATE" else liveStream?.failure
        liveStream?.close()
        liveStream=null
        drainFastEvents()
        fastMarket?.let{m->
            when(failure){
                "STREAM_ROTATE","MARKET_CLOSED","MARKET_ROLL_OR_EXPOSURE","STREAM_OVERFLOW","STREAM_BAD_MESSAGE"->{
                    // STREAM_BAD_MESSAGE with a known fill/position:
                    // buy outcome already delivered in order; claim
                    // stays, replacement stream re-arms the sell.
                    // Server arm dies with the stream; a fired order would
                    // have delivered fast_result/fast_unknown before end
                    // (submit defers stream finish). Claim stays for re-arm.
                    ledger.log("DEADZONE_FAST_DISARM","market=${m.ticker} reason=$failure")
                }
                "STREAM_HTTP_409_FAST_ARM_TOO_EARLY"->{
                    ledger.releaseUnsubmittedFastClaim(m.ticker,failure)
                }
                "STREAM_HTTP_400_INVALID_PATTERN_MARKETS"->{
                    if(invalidMarketsAtClose(failure,KalshiServerClock.nowMs(),m.close.toEpochMilli())){
                        ledger.log("DEADZONE_FAST_DISARM","market=${m.ticker} reason=$failure at close; planned end, settlement reconciles")
                    }else ledger.patternNoFill(m.ticker,failure)
                    fastArms.remove(m.exchangeIndex);fundedShards.remove(m.exchangeIndex)
                }
                "STREAM_HTTP_409_FAST_ARM_INVALID","STREAM_HTTP_409_FAST_ENTRY_DISABLED",
                "STREAM_HTTP_409_PATTERN_NOT_MATCHED"->{
                    ledger.patternNoFill(m.ticker,failure)
                    fastArms.remove(m.exchangeIndex);fundedShards.remove(m.exchangeIndex)
                    if(failure=="STREAM_HTTP_409_FAST_ENTRY_DISABLED"||failure=="STREAM_HTTP_409_PATTERN_NOT_MATCHED"){
                        ledger.stop("FAST_ENTRY_DISABLED_BY_SERVER")
                    }
                }
                else->{
                    if(stopped()){
                        ledger.log("STOP_STREAM_CLOSED","market=${m.ticker} stream closed by STOP; claim/position record kept for next START reconcile")
                    }else if(active()){
                        // Silence is not proof of no order. Preserve the claim
                        // and block all entries until a closed-market review.
                        reviewMarket=m;nextReviewAt=0L
                        ledger.pendingAccounting("FAST_ENTRY_VERIFYING")
                        ledger.log("FAST_STREAM_VERIFY","market=${m.ticker} reason=${failure?:"NO_TERMINAL_FRAME"}; no new orders until exchange review")
                        plainNotify("stream-lost:${m.ticker}","Connection lost",
                            "Connection lost while watching for a trade — check Wi-Fi. Checking whether any order went through; trading resumes automatically once confirmed.")
                    }else force("FAST_ENTRY_REVIEW: STREAM_ENDED_WITHOUT_RESULT")
                }
            }
            fastMarket=null
        }
        if(sellStreamArmed){
            // sell_idle/result/rejected drain above clears this. Still
            // armed at close with a position open = outcome unknown.
            sellStreamArmed=false
            val t=sellArmedTicker;sellArmedTicker=null
            if(!stopped()&&position!=null&&pendingExit==null&&
                sellStreamEndHolds(failure,position!!.market.close.toEpochMilli(),KalshiServerClock.nowMs())){
                // Planned roll/rotate/close/overflow, or market already
                // closed: no order uncertainty. Replacement stream
                // re-arms the sell trigger (same attempt id, peak state
                // kept, first sample level-triggers) while the market
                // is open; at/after close the position holds to
                // settlement, reconciles, and trading resumes next
                // market automatically. Never force-stop for rollover.
                val closed=KalshiServerClock.nowMs()>=position!!.market.close.toEpochMilli()
                ledger.log("DEADZONE_SELL_DISARM","market=$t reason=${failure?:"MARKET_ROLL_OR_EXPOSURE"} no order uncertainty; "+if(closed)"market closed, hold to settlement then resume" else "re-arm sell trigger on next stream")
            }else if(!stopped()&&position!=null&&pendingExit==null){
                uncertainExit=true;force("DEADZONE_SELL_STREAM_LOST market=$t")
            }else{ledger.log("DEADZONE_SELL_DISARM","market=$t stream closed; no sell order confirmed sent")
                if(position==null&&pendingExit==null&&exitOwnerTicker==t)exitOwnerTicker=null}
        }
        liveStreamArmed=false;armedTicker=null
        autoBuybackArmedTicker=null;autoBuybackDeadlineMs=0L
        trace?.contractDisconnected()
        reversalAnchors.clear()
    }
    @Synchronized private fun maintainLiveStream(now:Long){
        drainFastEvents()
        if(liveStream==null||!liveStreamArmed)streamOffDeadlineMs=0L
        if(autoSellDeadlineMs>0L&&now>=autoSellDeadlineMs&&!sellStreamArmed&&
            (position!=null||pendingEntry!=null)&&pendingExit==null&&!stopped()){
            // Older server never auto-armed: old rotation path arms sell.
            autoSellDeadlineMs=0L
            ledger.log("DEADZONE_SELL_ARM_FALLBACK","no sell_armed frame; rotating stream to arm sell trigger")
            rotateStreamForRearm()
        }
        if(autoBuybackDeadlineMs>0L&&now>=autoBuybackDeadlineMs&&autoBuybackArmedTicker==null&&
            position==null&&pendingEntry==null&&pendingExit==null&&!stopped()){
            // Older server never auto-armed buyback: old rotation path.
            autoBuybackDeadlineMs=0L
            ledger.log("DEADZONE_BUYBACK_ARM_FALLBACK","no buyback_armed frame; rotating stream to arm buyback trigger")
            rotateStreamForRearm()
        }
        // Stop revokes this stream's new-order authority. Keep the durable
        // position until its actual orders and settlement reconcile.
        if(!active()&&liveStreamArmed){closeLiveStream();return}
        // Warm up 15s early; server allows 30s margin for clock skew, but evaluates only the last 240s.
        val candidates=markets.values.filter{ now in (it.close.toEpochMilli()-900_000L) until it.close.toEpochMilli() } // dead-zone full window
        val earliest=candidates.minOfOrNull{it.close}
        // While holding, the stream must stay on the position's market
        // until its close so the sell trigger can re-arm there; switching
        // to the next market early strands the exit (rollover bug).
        val heldMarket=(position?.market?:pendingEntry?.market)
            ?.takeIf{now<it.close.toEpochMilli()}
        val eligible=if(heldMarket!=null)listOf(heldMarket)
            else candidates.filter{it.close==earliest}
        val current=liveStream
        if(fastMarket!=null&&current!=null&&!current.closed&&now>=fastMarket!!.close.toEpochMilli())return
        // Pending re-arm (definite rejection / cooldown-blocked cross /
        // fast_rejected): rotate the unarmed stream so the replacement
        // stream carries a fresh server arm seeded with locked side,
        // hit evidence, cycle and stake. Flat only; a phone fill during
        // the drain cancels the rotation (position blocks arming).
        if(rearmPendingTicker!=null&&liveStream!=null&&!liveStreamArmed&&
            !KalshiPhoneApi.inRateLimitCooldown()&&position==null&&pendingEntry==null&&pendingExit==null&&
            eligible.singleOrNull()?.ticker==rearmPendingTicker&&rearmPendingTicker!=armSuppressedTicker&&
            now>=rearmNotBeforeMs&&(serverTakeover||phoneWatchServerOn||exposure())){
            val ticker=rearmPendingTicker;rearmPendingTicker=null
            ledger.log("DEADZONE_FAST_REARM_ROTATE","market=$ticker rotating stream to re-arm server trigger")
            drainQueuedQuotes(liveStream!!)
            if(position==null&&pendingEntry==null&&pendingExit==null){
                fastMarket=null;closeLiveStream();streamRetryAt=0L;streamBackoff=1000L
            }
        }
        if(current!=null&&(current.closed||current.markets.map{it.ticker}.toSet()!=eligible.map{it.ticker}.toSet())){
            val failed=current.closed&&eligible.isNotEmpty()&&current.failure !in setOf("STREAM_ROTATE","MARKET_CLOSED")&&!streamOverflowRearms(current.failure)&&!streamBadMessageRearms(current.failure)
            logThrottled("stream-end:"+(current.failure?:"ROLL"),"PATTERN_STREAM_END","reason="+(current.failure?:"MARKET_ROLL_OR_EXPOSURE"))
            if(failed&&liveStreamArmed&&exposure()&&now<((position?.market?.close?:pendingEntry?.market?.close)?.toEpochMilli()?:0L))alert("Managed order stream interrupted; stop/reentry no longer guaranteed. Existing exposure will be reconciled at settlement.")
            // Rotation/market-close must not lose quotes already received:
            // drain the old queue through the dead-zone state machine
            // (bounded) before close() discards whatever remains. STOP
            // is the exception: explicit stop discards, no orders after.
            drainQueuedQuotes(current)
            closeLiveStream()
            if(failed){
                val delay=streamRetryDelayMs(current.failure,streamBackoff)
                streamRetryAt=now+delay
                streamBackoff=if(delay>=60_000L)60_000L else (streamBackoff*2).coerceAtMost(60_000L)
            }else {streamRetryAt=0L;streamBackoff=1000L}
        }
        if(eligible.isEmpty()){
            if(!KalshiPhoneApi.inRateLimitCooldown()){streamRetryAt=0L;streamBackoff=1000L}
            return
        }
        if(!active()&&!exposure())return
        // Phone-watch (2026-12-18, hosting usage): server stream OFF until
        // a side first hits 20 (phone public-quote poll) AND that same side
        // recovers to 35+. Off again below 34 (hysteresis vs flapping).
        // Holding/pending/review always keeps the server on for the sell.
        // Adaptive takeover (Andrew 2026-12-20): phone quotes stale/no
        // Wi-Fi -> server takes over full watching/trading automatically;
        // hand back after 3 clean phone probes. No double orders: phone
        // fallback blocked during takeover, probes never feed state.
        if(!serverTakeover&&active()&&liveStream==null&&markets.isNotEmpty()&&
            lastPhonePollOkMs>0L&&now-lastPhonePollOkMs>8_000L&&phonePollFailures>=2){
            serverTakeover=true;takeoverProbeOk=0;streamRetryAt=0L
            ledger.log("SERVER_TAKEOVER","phone quotes stale ageMs=${now-lastPhonePollOkMs} failures=$phonePollFailures; server watching/trading")
            alert("Phone lost quotes (Wi-Fi?). Server took over watching and trading. No action needed.")
        }
        if(serverTakeover&&phonePollFailures==0&&lastPhonePollOkMs>0L&&now-lastPhonePollOkMs<3_000L&&takeoverProbeOk>=3){
            serverTakeover=false;takeoverProbeOk=0
            ledger.log("SERVER_HANDBACK","phone quotes recovered; back to phone watch")
        }
        val gateDz=eligible.singleOrNull()?.let{dzMarkets[it.ticker]}
        val gateAsk=gateDz?.watchAsk
        val latchOpen=phoneWatchRestartAllowed(phoneWatchServerOn,lastPhoneAsk,offPhoneAsk,now,phoneWatchOffAtMs)
        val wantStream=streamWanted(serverTakeover,exposure(),
            pendingEntry!=null||pendingExit!=null,reviewMarket!=null,
            gateDz?.state?.side!=null,phoneWatchServerOn,
            gateDz?.state?.everBought==true)&&
            (serverTakeover||exposure()||pendingEntry!=null||pendingExit!=null||reviewMarket!=null||
             gateDz?.state?.everBought==true||latchOpen)
        if(wantStream)streamOffDeadlineMs=0L
        if(liveStream!=null&&!wantStream&&position==null&&pendingEntry==null&&pendingExit==null){
            if(liveStreamArmed){
                if(streamOffDeadlineMs==0L){streamOffDeadlineMs=now+4_000L
                    ledger.log("DEADZONE_STREAM_OFF_DEFERRED","market=${eligible.singleOrNull()?.ticker} arm live; holding stream up to 4s for terminal frame before phone-watch off")}
                if(streamOffDeferred(true,now,streamOffDeadlineMs)){drainFastEvents();return}
            }
            streamOffDeadlineMs=0L
            offPhoneAsk=lastPhoneAsk;phoneWatchOffAtMs=now
            ledger.log("PHONE_WATCH_STREAM_OFF","market=${eligible.singleOrNull()?.ticker} sideAsk=$gateAsk server off below 34, phone watching")
            drainQueuedQuotes(liveStream!!)
            plannedStreamClose=true;closeLiveStream();plannedStreamClose=false
            streamRetryAt=0L;streamBackoff=1000L
            return
        }
        if(liveStream==null&&!wantStream)return // phone watches; no server function time
        // Stream opened unarmed (claim blocked by a stuck prior market)
        // and the block has now cleared: rotate so the replacement stream
        // carries the phoneSeed arm and the level-triggered buy can fire.
        // Without this the market stays unarmed even after settlement
        // clears (live 2026-12-18 17:45 cross missed).
        if(liveStream!=null&&wantStream&&!liveStreamArmed&&!sellStreamArmed&&
            !KalshiPhoneApi.inRateLimitCooldown()&&
            position==null&&pendingEntry==null&&pendingExit==null&&
            (serverTakeover||gateDz?.state?.side!=null)&&eligible.singleOrNull()?.ticker!=armSuppressedTicker&&
            entryAllowed(eligible.single().ticker)&&desiredBudget(eligible.single().ticker)>0L&&ledger.dailyCutoffReason()==null&&
            (gateDz?.claimed==true||ledger.canClaimFastMarket(eligible.single().ticker))&&
            now>=rearmNotBeforeMs){
            rearmNotBeforeMs=now+15_000L
            ledger.log("DEADZONE_FAST_REARM_ROTATE","market=${eligible.single().ticker} unarmed stream rotating to arm server trigger")
            drainQueuedQuotes(liveStream!!)
            if(position==null&&pendingEntry==null&&pendingExit==null){
                fastMarket=null;closeLiveStream();streamRetryAt=0L;streamBackoff=1000L
            }
        }
        // Keep queueing quotes while exposure is open even if entries are
        // locked/paused: the exit state machine still needs every quote.
        // dzBuy itself gates new entries on entryAllowed().
        val evaluate=active()||exposure()
        // Previously the entry stream was closed throughout exposure. After an
        // exit, preserve the fresh-snapshot requirement before trading again.
        // The read-only trace stays connected even when entries are paused.
        if(liveStream==null&&now>=streamRetryAt&&!KalshiPhoneApi.inRateLimitCooldown()){
            // All simultaneous markets use one subscription and one exchange sequence.
            eligible.forEach{trace?.window(it.ticker,it.close.toEpochMilli())}
            val arm=buildFastArm(eligible)
            val sellArm=if(arm==null)buildSellArm(eligible) else null
            liveStreamArmed=arm!=null
            sellStreamArmed=sellArm!=null
            liveStream=api.patternLiveStream(eligible,arm,sellArm,serverTakeover||sellArm!=null||exposure(),{event->fastEvents.offer(event)},
                {detail->ledger.log("STREAM_TIMESTAMP_DIAGNOSTIC",detail)},
                {frame,close->trace?.quote(frame,close)},
                {lastQuoteMs=KalshiServerClock.nowMs()})
            traceEvaluation=true;streamStartedAtMs=now
            logThrottled("stream-start:"+eligible.joinToString(","){it.ticker}+liveStreamArmed+sellStreamArmed,"PATTERN_STREAM_START","markets="+eligible.joinToString(","){it.ticker}+" mode=orderbook_delta intervalMs=0 serverArmed=$liveStreamArmed sellArmed=$sellStreamArmed")
        }
        if(liveStream!=null&&liveStream?.closed==false&&now-lastQuoteMs in 0L..15_000L)streamBackoff=1000L
        if(traceEvaluation!=evaluate){
            reversalAnchors.clear()
            traceEvaluation=evaluate
        }
        liveStream?.setEvaluationEnabled(evaluate)
    }
    private var lastCooldownLogAt=0L
    private var streamStartedAtMs=0L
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
        s.wager.takeIf{s.active&&!s.locked&&s.anchor>0L&&(s.equity?:0L)>s.anchor/2L&&it>=KalshiDeadZoneStrategy.MIN_BUDGET_CENTS&&(s.cash?:0L)>=KalshiDeadZoneStrategy.MIN_BUDGET_CENTS}
    }
    private var lastSettlement=0L
    private var settlementFailures=0;private var nextSettlementAt=0L
    private fun settlementFailed(ticker:String,reason:String){
        settlementFailures++
        val delay=settlementRetryDelayMs(settlementFailures)
        nextSettlementAt=KalshiServerClock.nowMs()+delay
        if(settlementFailures<=3||settlementFailures%10==0)
            ledger.log("SETTLEMENT_CONFIRMATION_PENDING","market=$ticker reason=$reason failures=$settlementFailures nextRetryInMs=$delay")
    }
    private fun settlementCleared(){settlementFailures=0;nextSettlementAt=0L}
    private val exitPollMs=KalshiDeadZoneStrategy.MONITOR_MS // Best effort; actual network latency can exceed this.
    private var nextExitPoll=0L
    private data class Position(
        val market:KalshiPhoneApi.PatternMarket,val rule:KalshiPatternCatalog.Rule,
        val receipt:KalshiPhoneApi.PatternReceipt,val exit:KalshiPatternCatalog.PaperPosition,
        var remaining:BigDecimal,var attempt:Int=0,var exitReason:String?=null
    )
    private var position:Position?=null
    private class Dz(val market:KalshiPhoneApi.PatternMarket){
        val state=KalshiDeadZoneStrategy.State()
        var prev:KalshiPhoneApi.PatternSample?=null
        var hitPrior:KalshiPhoneApi.PatternSample?=null
        var hit:KalshiPhoneApi.PatternSample?=null
        var claimed=false; var cycle=0; var attempt=0; var rejectedAttempts=0; var stoodDown=false
        var receipt:KalshiPhoneApi.PatternReceipt?=null
        var hitAtMs=0L; var watchAsk:java.math.BigDecimal?=null
        var totalBought=BigDecimal.ZERO
        var pendingSell:KalshiDeadZoneStrategy.Signal?=null
        var armNoOrder=false // server fast_idle proof: arm never fired
        var unknownOrder=false; var maxBuysLogged=false // fast_unknown while flat: stand down, settle-verify
        var nextSellAt=0L
    }
    private val dzMarkets=linkedMapOf<String,Dz>()
    private val marketStakes=hashMapOf<String,Long>() // stake $ pinned per market
    private data class PendingEntry(val market:KalshiPhoneApi.PatternMarket,val rule:KalshiPatternCatalog.Rule,val receipt:KalshiPhoneApi.PatternReceipt)
    private var pendingEntry:PendingEntry?=null
    private var pendingExit:KalshiPhoneApi.PatternReceipt?=null
    private var pendingExitTicker:String?=null
    // A buyback can fill while the prior cycle's entry/exit accounting
    // is still fill-history-pending; overwriting the single pending
    // slot would lose that cycle's accounting entirely. Queue one
    // deep (cycles are sequential; a second queue would mean two
    // unaccounted cycles, which the arm gates prevent).
    private var queuedEntry:PendingEntry?=null
    private var queuedExit:Pair<KalshiPhoneApi.PatternReceipt,String>?=null
    private var fillReadFailures=0
    private var lastFillRead=0L
    private val noTradeTimer=KalshiDeadZoneStrategy.NoTradeAlertTimer(KalshiServerClock.nowMs())
    private var noTradeRejected=0; private var noTradeErrors=0
    private val alertDeduper=KalshiDeadZoneStrategy.AlertDeduper()
    private var lastQuoteMs=KalshiServerClock.nowMs(); private var cooldownSinceMs=0L; private var armFailures=0
    private fun plainNotify(key:String,title:String,text:String){
        if(!alertDeduper.shouldAlert(key))return
        val n=alertDeduper.count(key)
        val body=if(n>=3)"$text (repeated $n times)" else text
        ledger.log("PLAIN_ALERT","key=$key title=$title text=$body")
        runCatching{plainAlert(title,body)}
    }
    private fun missed(action:String,ticker:String,code:String){
        if(action=="buy")plainNotify("missed-buy:$ticker","Missed buy",
            "Buy trigger fired but did not buy — ${KalshiDeadZoneStrategy.plainReason(code)}")
        else plainNotify("missed-sell:$ticker","Missed sell",
            "Trailing sell fired but did not sell — ${KalshiDeadZoneStrategy.plainReason(code)}")
    }
    private fun armFailure(){armFailures++;if(armFailures>=3)plainNotify("arm-fallback","Server trigger failing",
        "Server buy/sell trigger failed $armFailures times; using slower phone fallback")}
    private fun noteFill(){noTradeTimer.onFill(KalshiServerClock.nowMs());noTradeRejected=0;noTradeErrors=0}
    private var uncertainExit=false
    private var lastWarning=""
    private var lastWarningAt=0L
    private fun exposure()=position!=null || pendingEntry!=null || pendingExit!=null || queuedEntry!=null || queuedExit!=null || reviewMarket!=null
    private fun alert(reason:String){
        val now=KalshiServerClock.nowMs()
        if(reason!=lastWarning || now-lastWarningAt>=60_000L){
            lastWarning=reason;lastWarningAt=now
            ledger.log("POSITION_WARNING",reason)
            runCatching{warning(reason)}
        }
    }
    private fun temporaryRead(e:Exception)=KalshiPositionSafety.mayRetryRead(e.message.orEmpty(),e is java.io.IOException) ||
        // Ledger invariant check() during settlement/accounting (e.g. aggregate
        // quantity not yet matching verified fills) is retryable: settlement
        // data can lag, and force-stopping with exposure strands the position.
        e is IllegalStateException
    private fun active()=!stopped() && ledger.status().active && !ledger.status().locked
    private fun entryAllowed(ticker:String?=null)=active()&&
        !reviewBlocksEntry(reviewMarket?.ticker,reviewMarket?.close?.toEpochMilli()?:0L,ticker,KalshiServerClock.nowMs())&&
        !ledger.dailyProfitReached()&&api.canOpenNewPosition()
    private fun reviewLostStream(now:Long){
        if(stopped())return
        val m=reviewMarket?:return
        val close=m.close.toEpochMilli()
        if(!api.hasSession()||now>close+900_000L){
            force("FAST_ENTRY_REVIEW: EXCHANGE_VERIFICATION_TIMEOUT");reviewMarket=null;return
        }
        if(now<close+60_000L||now<nextReviewAt)return
        nextReviewAt=now+20_000L
        val result=try{api.reviewFastClaim(m.ticker)}catch(e:Exception){
            logThrottled("verify-wait:${m.ticker}","FAST_STREAM_VERIFY_WAIT","market=${m.ticker} reason=${errorCode(e)}");return
        }
        when(result.getString("state")){
            "NO_FILL"->{
                // Idempotent: settlement may already have released the
                // claimed-no-buy row; that is accounted, not an error.
                val confirmed=ledger.confirmLiveFastNoOrder(m.ticker)
                if(!confirmed&&!phantomReviewClearable(m.ticker,ledger.hasPatternMarket(m.ticker),
                        position!=null||pendingEntry!=null||pendingExit!=null)){
                    force("FAST_ENTRY_REVIEW: CLAIM_ROW_STATE_UNKNOWN");reviewMarket=null;return
                }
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
    private fun chopJson(st:KalshiDeadZoneStrategy.State)=org.json.JSONObject()
        .put("firstBuyAtMs",st.firstBuyAtMs).put("crossings",st.crossings)
        .put("above40",st.above40?:org.json.JSONObject.NULL).put("chopActive",st.chopActive)
    private fun seedChopFrame(st:KalshiDeadZoneStrategy.State,j:org.json.JSONObject?){
        val c=j?.optJSONObject("chop")?:return
        st.seedChop(c.optLong("firstBuyAtMs",0L),c.optInt("crossings",0),
            if(c.isNull("above40"))null else c.optBoolean("above40"),c.optBoolean("chopActive",false))
    }
    /** Pre-arm the server-side buy trigger for this stream. Size is the
     * phone's percent stake now; balance is rechecked after the trade,
     * never in the trigger path (Andrew 2026-12-18). */
    private fun buildFastArm(eligible:List<KalshiPhoneApi.PatternMarket>):org.json.JSONObject?{
        val m=eligible.singleOrNull()?:return null
        fun blocked(reason:String):org.json.JSONObject?{
            logThrottled("arm-blocked:${m.ticker}:$reason","DEADZONE_ARM_BLOCKED","market=${m.ticker} reason=$reason")
            // Only alert when actually recovering (>=35 on locked side):
            // prior market just closing at rollover false-alerted live
            // 2026-12-18 18:59, recovered/armed a minute later.
            val recovering=(dzMarkets[m.ticker]?.watchAsk?:java.math.BigDecimal.ZERO)>=java.math.BigDecimal(35)
            if(reason.startsWith("CLAIM_BLOCKED")&&recovering)plainNotify("arm-blocked:${m.ticker}",
                "Server trigger not armed",
                "Price is recovering but the fast buy trigger could not arm — an old market's settlement/accounting is stuck. Check the app.")
            return null}
        if(m.ticker==armSuppressedTicker)return blocked("ARM_SUPPRESSED")
        if(!entryAllowed(m.ticker)||position!=null||pendingEntry!=null||pendingExit!=null)
            return blocked("ENTRY_NOT_ALLOWED active=${active()} review=${reviewMarket!=null} exposure=${exposure()}")
        if(ledger.fundingPending()!=null||m.exchangeIndex in unavailableShards)return blocked("FUNDING_PENDING")
        if(ledger.dailyCutoffReason()!=null)return blocked("DAILY_CUTOFF")
        val budget=desiredBudget(m.ticker);val anchor=ledger.status().anchor
        if(budget<=0L||anchor<=0L)return blocked("BUDGET_NOT_READY budget=$budget")
        val dz=dzMarkets.getOrPut(m.ticker){Dz(m)}
        if(KalshiDeadZoneStrategy.buyCapReached(dz.cycle)){
            if(!dz.maxBuysLogged){dz.maxBuysLogged=true
                ledger.log("DEADZONE_MAX_BUYS","market=${m.ticker} buys=${dz.cycle} max=${KalshiDeadZoneStrategy.MAX_BUYS_PER_MARKET}; no more buys this market, sell/settlement unchanged")}
            return blocked("MAX_BUYS buys=${dz.cycle}")}
        if(dz.state.holding||dz.rejectedAttempts>=3)return blocked("HOLDING_OR_STOOD_DOWN")
        if(dz.state.everBought&&dz.state.buybackLevel==null)return blocked("DONE_NO_BUYBACK everBought, no reset to 40")
        if(!dz.claimed){
            if(!ledger.claimFastMarket(m.ticker))
                return blocked("CLAIM_BLOCKED unresolved=${ledger.hasUnresolvedPattern()}")
            dz.claimed=true
        }
        armedTicker=m.ticker;armedCycle=dz.cycle+1;fastMarket=m
        if(rearmPendingTicker==m.ticker)rearmPendingTicker=null
        val arm=org.json.JSONObject().put("anchorCents",anchor).put("wagerCents",budget)
            .put("percent",ledger.selectedPercent()).put("cycle",armedCycle).put("autoSell",true)
            .put("autoBuyback",true).put("bounces",dz.state.bounces)
        val side=dz.state.side
        arm.put("chop",chopJson(dz.state))
        arm.put("rebuyUnits",dz.state.rebuyLevel.movePointRight(2).toInt())
        val level=dz.state.buybackLevel
        if(level!=null&&side!=null){
            // Chop buyback arm: seed locked side + old peak-2 level.
            arm.put("mode","buyback").put("side",side)
                .put("levelUnits",level.movePointRight(2).toInt())
        }else if(side!=null&&dz.hitPrior!=null&&dz.hit!=null&&dz.hit!!.proof!="PHONE_WATCH")
            arm.put("side",side).put("hitPrior",dz.hitPrior!!.proof).put("hit",dz.hit!!.proof)
        else if(side!=null&&dz.hitAtMs>0L)
            arm.put("phoneSeed",org.json.JSONObject().put("side",side).put("hitAtMs",dz.hitAtMs))
        ledger.log("DEADZONE_FAST_ARM","market=${m.ticker} cycle=$armedCycle side=${side?:"detect"} mode=${if(level!=null)"buyback level=$level" else "initial"} rebuyLevel=${dz.state.rebuyLevel} bounces=${dz.state.bounces} chop=${dz.state.chopActive} crossings=${dz.state.crossings} stakeCents=$budget")
        return arm
    }
    /** Pre-arm the server-side sell trigger while holding. Seeded with
     * side, remaining qty, peak bid and the signed buy receipt; the
     * server fires the chop/dead-zone exit with no reads
     * before the order. Phone dzSell is suppressed while armed. */
    private fun buildSellArm(eligible:List<KalshiPhoneApi.PatternMarket>):org.json.JSONObject?{
        val m=eligible.singleOrNull()?:return null
        if(stopped()||m.ticker==sellArmSuppressedTicker)return null
        if(pendingExit!=null||uncertainExit)return null
        // Provisional arm from the signed buy receipt while fill-history
        // accounting is still pending: sell35 must be server-armed right
        // after the buy fills, not seconds later when accounting lands.
        val p=position;val pending=pendingEntry
        val token:String;val side:String;val qty:java.math.BigDecimal
        when{
            p!=null&&p.market.ticker==m.ticker&&pending==null->{
                if(p.remaining.signum()<=0)return null
                token=p.receipt.token;side=p.rule.side;qty=p.remaining}
            p==null&&pending!=null&&pending.market.ticker==m.ticker->{
                if(pending.receipt.filled.signum()<=0)return null
                token=pending.receipt.token;side=pending.rule.side;qty=pending.receipt.filled}
            else->return null
        }
        val dz=dzMarkets[m.ticker]?:return null
        if(!dz.state.holding||dz.attempt>=KalshiDeadZoneStrategy.MAX_SELL_ATTEMPTS)return null
        sellArmedTicker=m.ticker;exitOwnerTicker=m.ticker;sellArmedAttempt=dz.attempt+1
        val arm=org.json.JSONObject().put("position",token)
            .put("side",side).put("qty",qty.toPlainString())
            .put("mode","chop").put("guardPassed",dz.state.guardPassed).put("fillUnits",dz.state.fillPrice.movePointRight(2).toInt())
            .put("peakUnits",(dz.state.peakAsk?:java.math.BigDecimal(40)).movePointRight(2).toInt()).put("floorUnits",dz.state.sellFloor().movePointRight(2).toInt())
            .put("chop",chopJson(dz.state))
            .put("cycle",dz.cycle)
            .put("attempt",sellArmedAttempt)
            .put("autoBuyback",true).put("anchorCents",ledger.status().anchor)
            .put("wagerCents",marketStakes[m.ticker]?:ledger.dailyStake())
            .put("percent",ledger.selectedPercent()).put("bounces",dz.state.bounces)
        ledger.log("DEADZONE_SELL_ARM","market=${m.ticker} side=$side qty=$qty peak=${dz.state.peakAsk} guard=${dz.state.guardPassed} chop=${dz.state.chopActive} attempt=$sellArmedAttempt provisional=${p==null}")
        return arm
    }
    /** Zero-fill verification with delayed recheck: fills reads lag
     * (live 2026-12-19 16:56 cycle3 zero-fill, 2467ms round trip, really
     * filled 2; one immediate fills read still said 0, phone re-bought
     * over the hidden position, settlement mismatch 12 vs 14). A first
     * zero is re-read after 3s before it is believed; arm stays
     * suppressed throughout because this blocks the worker loop. */
    private fun verifyZeroFill(receipt:KalshiPhoneApi.PatternReceipt):KalshiPhoneApi.PatternFill?{
        val first=runCatching{api.patternFills(receipt)}.getOrNull()?:return null
        if(first.quantity.signum()>0)return first
        sleep(3_000L)
        val second=runCatching{api.patternFills(receipt)}.getOrNull()
        ledger.log("DEADZONE_ZERO_FILL_RECHECK","order=${receipt.orderId} first=0 recheck=${second?.quantity}")
        return second
    }
    /** Adopt a real open position whose buy receipt frame was lost
     * (live 2026-12-20 14:30: server buy filled, phone closed the armed
     * stream mid-submit, ledger flat, -5 NO stood down to settlement).
     * Server rebuilds the signed receipt from the filled order; record
     * it like a normal fill and arm the sell. False = keep standdown. */
    /** markets/upcoming are keyed by COIN, not ticker: markets[ticker]
     * always missed (root cause of the 2026-12-21 NO_MARKET force-stop
     * after the auto-buyback fill, fastMarket having been cleared on
     * sell rotation). Resolve by ticker value, then per-market state. */
    private fun marketForTicker(ticker:String):KalshiPhoneApi.PatternMarket?=
        markets.values.firstOrNull{it.ticker==ticker}
            ?:upcoming.values.firstOrNull{it.ticker==ticker}
            ?:dzMarkets[ticker]?.market
            ?:fastMarket?.takeIf{it.ticker==ticker}
    private fun adoptExtraPosition(ticker:String):Boolean{
        val m=marketForTicker(ticker)?:return false
        val dz=dzMarkets[ticker]?:return false
        if(position!=null||pendingEntry!=null||pendingExit!=null)return false
        val adopted=runCatching{api.patternAdoptPosition(ticker)}.getOrElse{
            ledger.log("DEADZONE_ADOPT_FAILED","market=$ticker reason=${it.message?.take(120)}");return false}
        if(dz.receipt?.orderId==adopted.receipt.orderId){
            ledger.log("DEADZONE_ADOPT_FAILED","market=$ticker order already recorded; keeping standdown");return false}
        return runCatching{
            val rule=KalshiPatternCatalog.Rule(KalshiDeadZoneStrategy.RULE_ID,adopted.side=="NO",20,40,0,15,adopted.side,0,24,0,0,0,KalshiDeadZoneStrategy.coins)
            if(!dz.claimed){check(ledger.claimFastMarket(ticker)){"ADOPT_CLAIM_BLOCKED"};dz.claimed=true}
            ledger.deadZoneFastOutcome(ticker,adopted.side)
            ledger.patternReceiptRecorded(ticker,adopted.receipt)
            dz.cycle=adopted.cycle;dz.receipt=adopted.receipt
            dz.totalBought+=adopted.receipt.filled;dz.attempt=0;dz.rejectedAttempts=0;dz.unknownOrder=false;noteFill()
            dz.state.seedSide(adopted.side)
            dz.state.onBuyFilled(java.math.BigDecimal(40),KalshiServerClock.nowMs())
            queueEntry(PendingEntry(m,rule,adopted.receipt))
            ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING");lastFillRead=0L
            autoSellDeadlineMs=KalshiServerClock.nowMs()+2500L
            if(armSuppressedTicker==ticker)armSuppressedTicker=null
            ledger.log("DEADZONE_POSITION_ADOPTED","market=$ticker side=${adopted.side} qty=${adopted.receipt.filled} cycle=${adopted.cycle} order=${adopted.receipt.orderId}; sell arm next stream")
            plainNotify("adopted:$ticker","Position recovered",
                "Found a filled buy the app had not recorded — it is adopted now and the sell trigger is armed.")
            recoverAccounting(KalshiServerClock.nowMs())
            true
        }.getOrElse{ledger.log("DEADZONE_ADOPT_FAILED","market=$ticker reason=${it.message?.take(120)}");false}
    }
    private fun queueEntry(e:PendingEntry){
        if(pendingEntry==null)pendingEntry=e
        else if(queuedEntry==null){queuedEntry=e
            ledger.log("DEADZONE_ENTRY_QUEUED","market=${e.market.ticker} order=${e.receipt.orderId}; prior cycle accounting still pending, queued not overwritten")}
        else ledger.log("DEADZONE_ENTRY_QUEUE_FULL","market=${e.market.ticker} order=${e.receipt.orderId}; settlement aggregate will verify")
    }
    private fun queueExit(receipt:KalshiPhoneApi.PatternReceipt,ticker:String){
        if(pendingExit==null){pendingExit=receipt;pendingExitTicker=ticker}
        else if(queuedExit==null){queuedExit=receipt to ticker
            ledger.log("DEADZONE_EXIT_QUEUED","market=$ticker order=${receipt.orderId}; prior exit accounting still pending, queued not overwritten")}
        else ledger.log("DEADZONE_EXIT_QUEUE_FULL","market=$ticker order=${receipt.orderId}; settlement aggregate will verify")
    }
    private fun promoteQueuedAccounting(){
        if(pendingEntry==null&&queuedEntry!=null){pendingEntry=queuedEntry;queuedEntry=null;lastFillRead=0L}
        if(pendingExit==null&&queuedExit!=null){pendingExit=queuedExit!!.first;pendingExitTicker=queuedExit!!.second;queuedExit=null;lastFillRead=0L}
    }
    private fun drainFastEvents(){
        while(true){val e=fastEvents.poll()?:return;handleFastEvent(e)}
    }
    private fun handleFastEvent(e:org.json.JSONObject){
        val ticker=e.optString("ticker")
        when(e.optString("type")){
            "fast_result"->{
                val m=marketForTicker(ticker)?:run{
                    if(fastResultNoMarketDegrades(exposure())){
                        dzMarkets[ticker]?.unknownOrder=true;armSuppressedTicker=ticker
                        liveStreamArmed=false;armedTicker=null
                        ledger.log("DEADZONE_FAST_RESULT_NO_MARKET_DEGRADED","market=$ticker flat, no exposure; standing down this market only, settlement will verify any order, trading continues")
                        plainNotify("fast-result-no-market:$ticker","Trade needs checking",
                            "A buy result could not be matched to its market — no new buys in this market; it will be checked at settlement.")
                    }else force("DEADZONE_FAST_RESULT_NO_MARKET")
                    return}
                val dz=dzMarkets.getOrPut(ticker){Dz(m)}
                try{
                    val result=e.getJSONObject("result")
                    val receipt=api.patternReceipt(result)
                    if(dz.receipt?.orderId==receipt.orderId){
                        ledger.log("DEADZONE_FAST_BUY_DUPLICATE","market=$ticker order=${receipt.orderId} already recorded; ignoring duplicate result frame")
                        return}
                    val side=e.getString("side")
                    val rule=KalshiPatternCatalog.Rule(KalshiDeadZoneStrategy.RULE_ID,side=="NO",20,40,0,15,side,0,24,0,0,0,KalshiDeadZoneStrategy.coins)
                    dz.cycle=armedCycle;dz.armNoOrder=false
                    if(autoBuybackArmedTicker==ticker){autoBuybackArmedTicker=null;autoBuybackDeadlineMs=0L}
                    if(pendingExit!=null&&e.optInt("peakUnits",0)>0)
                        pendingBuyPeak=java.math.BigDecimal(e.optInt("peakUnits")).movePointLeft(2)
                    val timing=result.optJSONObject("timing")
                    ledger.log("DEADZONE_FAST_BUY","market=$ticker side=$side cycle=${dz.cycle} order=${receipt.orderId} filled=${receipt.filled} limitUnits=${receipt.limitUnits} triggerToOrderMs=${timing?.optLong("triggerToOrderMs")} orderRoundTripMs=${timing?.optLong("orderRoundTripMs")}")
                    result.optJSONObject("fillLog")?.let{ledger.log("DEADZONE_FILL","market=$ticker triggerAskUnits=${it.optInt("triggerAskUnits")} triggerUnits=${it.optInt("triggerUnits")} limitUnits=${it.optInt("limitUnits")} filled=${it.optString("filled")} zeroFill=${it.optBoolean("zeroFill")}")}
                    liveStreamArmed=false;armedTicker=null
                    if(receipt.filled.signum()==0){
                        // Zero-fill receipt can lie (live cycle7 really
                        // filled 1). Verify actual fills before rebuying;
                        // adopt a real fill, stand down if unverifiable.
                        val verified=verifyZeroFill(receipt)
                        if(verified==null){
                            dz.unknownOrder=true;armSuppressedTicker=ticker
                            ledger.log("DEADZONE_ZERO_FILL_UNVERIFIED","market=$ticker order=${receipt.orderId}; no new buys this market, settlement will verify")
                            plainNotify("zero-fill:$ticker","Trade needs checking",
                                "A buy reported no fill but could not be verified — no new buys in this market; it will be checked at settlement.")
                            return
                        }
                        if(verified.quantity.signum()>0){
                            ledger.log("DEADZONE_ZERO_FILL_CORRECTED","market=$ticker order=${receipt.orderId} actualFilled=${verified.quantity}; adopting position")
                            val adopted=receipt.copy(filled=verified.quantity)
                            ledger.deadZoneFastOutcome(ticker,side)
                            ledger.patternReceiptRecorded(ticker,adopted)
                            dz.receipt=adopted;dz.totalBought+=verified.quantity;dz.attempt=0;dz.rejectedAttempts=0;noteFill();exitOwnerTicker=null
                            queueEntry(PendingEntry(m,rule,adopted))
                            ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING");lastFillRead=0L
                            dz.state.seedSide(side);seedChopFrame(dz.state,result);dz.state.onBuyFilled(if(e.optInt("peakUnits",0)>0)java.math.BigDecimal(e.optInt("peakUnits")).movePointLeft(2) else dz.state.lastTrigger,KalshiServerClock.nowMs())
                            autoSellDeadlineMs=KalshiServerClock.nowMs()+2500L
                            recoverAccounting(KalshiServerClock.nowMs())
                            return
                        }
                        dz.state.onBuyNoFill(dz.watchAsk)
                        if(dz.totalBought.signum()==0){ledger.deadZoneNoFill(ticker);dz.claimed=false}
                        // Buyback zero-fill before sell accounting: re-arm
                        // only once flat, never rotate over pending exit.
                        if(KalshiDeadZoneStrategy.buyCapReached(dz.cycle)){if(!dz.maxBuysLogged){dz.maxBuysLogged=true;ledger.log("DEADZONE_MAX_BUYS","market=$ticker buys=${dz.cycle} max=${KalshiDeadZoneStrategy.MAX_BUYS_PER_MARKET}; zero-fill attempt counts, no more buys this market")}}else if(pendingExit!=null)rearmPendingTicker=ticker else rotateStreamForRearm()
                        return
                    }
                    ledger.deadZoneFastOutcome(ticker,side)
                    ledger.patternReceiptRecorded(ticker,receipt)
                    dz.receipt=receipt;dz.totalBought+=receipt.filled;dz.attempt=0;dz.rejectedAttempts=0;noteFill();exitOwnerTicker=null
                    queueEntry(PendingEntry(m,rule,receipt))
                    ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING");lastFillRead=0L
                    dz.state.seedSide(side);seedChopFrame(dz.state,result);dz.state.onBuyFilled(if(e.optInt("peakUnits",0)>0)java.math.BigDecimal(e.optInt("peakUnits")).movePointLeft(2) else dz.state.lastTrigger,KalshiServerClock.nowMs()) // peak tracking starts at fill, not accounting
                    // Server auto-arms the sell trigger in the same stream
                    // on fill (sell_armed frame follows). Rotating here
                    // would kill it; only fall back if it never arrives
                    // (older server), via maintainLiveStream deadline.
                    autoSellDeadlineMs=KalshiServerClock.nowMs()+2500L
                    recoverAccounting(KalshiServerClock.nowMs())
                }catch(ex:Exception){force("DEADZONE_FAST_RESULT_REVIEW: "+errorCode(ex))}
            }
            "fast_rejected"->{
                if(autoBuybackArmedTicker==ticker){autoBuybackArmedTicker=null;autoBuybackDeadlineMs=0L}
                val reason=e.optString("reason")
                ledger.log("DEADZONE_FAST_REJECTED","market=$ticker reason=$reason")
                if(reason.contains("OPEN_POSITION")&&position==null&&pendingEntry==null&&pendingExit==null){
                    // Verify before standdown (live 2026-12-19 12:35):
                    // arm suppressed throughout, so no double-buy while
                    // checking. Fills first: an unmatched buy fill on
                    // the last buy order is real. Otherwise recheck
                    // positions after delays (paced server-side, one
                    // read each): clearing = Kalshi lag after the
                    // recorded sell, resume; persisting = real.
                    armSuppressedTicker=ticker
                    val dz0=dzMarkets[ticker]
                    val fillsExcess=dz0?.receipt?.let{rcpt->
                        runCatching{api.patternFills(rcpt)}.getOrNull()
                            ?.let{it.quantity>rcpt.filled}}?:false
                    var open=runCatching{api.patternOpenPositions()}.getOrNull()
                    var rechecks=0
                    while(extraPositionVerdict(open?.isEmpty()==true,fillsExcess,rechecks)=="RECHECK"){
                        sleep(if(rechecks==0)5_000L else 10_000L);rechecks++
                        open=runCatching{api.patternOpenPositions()}.getOrNull()
                        ledger.log("DEADZONE_POSITION_RECHECK","market=$ticker recheck=$rechecks open=$open")
                    }
                    when{
                        fillsExcess&&adoptExtraPosition(ticker)->Unit
                        fillsExcess->{dzMarkets[ticker]?.unknownOrder=true
                            ledger.log("DEADZONE_POSITION_RECONCILE","market=$ticker unmatched buy fill on last order while ledger flat; no new buys this market, held to settlement")
                            plainNotify("extra-position:$ticker","Extra position found",
                                "Kalshi shows a position the app did not record — no new buys in this market; it will be checked at settlement.")}
                        open?.isEmpty()==true->{if(armSuppressedTicker==ticker)armSuppressedTicker=null
                            ledger.log("DEADZONE_POSITION_RECONCILE","market=$ticker no real position after $rechecks recheck(s); stale read after sell cleared, re-arm after backoff")}
                        open==null->
                            ledger.log("DEADZONE_POSITION_RECONCILE","market=$ticker check failed; standing down this market, no missed-buy alert")
                        open!=null&&adoptExtraPosition(ticker)->Unit
                        else->{dzMarkets[ticker]?.unknownOrder=true
                            ledger.log("DEADZONE_POSITION_RECONCILE","market=$ticker real position $open persisted through $rechecks recheck(s) while ledger flat; no new buys this market, held to settlement")
                            plainNotify("extra-position:$ticker","Extra position found",
                                "Kalshi shows a position the app did not record — no new buys in this market; it will be checked at settlement.")}
                    }
                }else missed("buy",ticker,reason)
                if(reason.startsWith("FAST_DISARMED"))armFailure()
                liveStreamArmed=false;armedTicker=null
                if(reason.startsWith("FAST_DISARMED")){armSuppressedTicker=ticker;if(fastMarket?.ticker==ticker)fastMarket=null}
                val dz=dzMarkets[ticker]
                if(dz!=null&&dz.totalBought.signum()==0){ledger.deadZoneNoFill(ticker);dz.claimed=false}
                if(reason.contains("PATTERN_NOT_MATCHED"))dz?.let{it.rejectedAttempts++};noTradeRejected++
                if(reason.contains("PATTERN_FUNDING_REQUIRED"))fastMarket?.let{fundedShards.remove(it.exchangeIndex)}
                // Definite rejection, no order placed: re-arm server-side
                // for the next fresh cross (same cycle idempotency key if
                // no buy was recorded). FAST_DISARMED faults suppress.
                if(!reason.startsWith("FAST_DISARMED")&&armSuppressedTicker!=ticker&&armedCycle<KalshiDeadZoneStrategy.MAX_BUYS_PER_MARKET){rearmPendingTicker=ticker
                    // Position-cache rejections must not re-arm every second
                    // (live thrash + missed-buy spam); wait for cache refresh.
                    if(reason.contains("OPEN_POSITION"))rearmNotBeforeMs=KalshiServerClock.nowMs()+15_000L}
            }
            "fast_unknown"->{liveStreamArmed=false;armedTicker=null
                if(autoBuybackArmedTicker==ticker){autoBuybackArmedTicker=null;autoBuybackDeadlineMs=0L}
                if(fastUnknownDegrades(exposure())){
                    dzMarkets[ticker]?.unknownOrder=true;armSuppressedTicker=ticker
                    ledger.log("DEADZONE_FAST_UNKNOWN_DEGRADED","market=$ticker no exposure; standing down this market only, settlement will verify any order")
                    plainNotify("fast-unknown:$ticker","Trade needs checking",
                        "A buy outcome could not be confirmed — no new buys in this market; trading continues next market and this one is checked at settlement.")
                }else force("DEADZONE_FAST_UNKNOWN")}
            "fast_idle"->{
                if(autoBuybackArmedTicker==ticker){autoBuybackArmedTicker=null;autoBuybackDeadlineMs=0L}
                // Server emits fast_idle only when the arm never fired:
                // definite proof no order was sent. Never review-lock or
                // force-stop over a no-order stream end.
                val reason=e.optString("reason")
                liveStreamArmed=false;armedTicker=null
                dzMarkets[ticker]?.armNoOrder=true
                if(fastIdleRearms(reason)){
                    // Planned rotation/close: keep the claim and locked
                    // side/hit evidence; buildFastArm re-arms on the
                    // replacement stream (seeded, same cycle until a buy
                    // is recorded, so the client-order id is unchanged
                    // and a double-buy cannot slip through). Phone buys
                    // stay suppressed only while an arm is live; between
                    // idle and re-arm a phone cross may still trade, and
                    // a fill then blocks arming (flat-only gate).
                    ledger.log("DEADZONE_FAST_DISARM","market=$ticker reason=$reason no order sent; re-arm on next stream")
                }else{
                    ledger.log("DEADZONE_FAST_IDLE","market=$ticker reason=$reason no order sent; phone-side fallback")
                    if(fastMarket?.ticker==ticker)fastMarket=null
                    armSuppressedTicker=ticker
                    val dz=dzMarkets[ticker]
                    if(dz!=null&&dz.totalBought.signum()==0&&dz.receipt==null){
                        runCatching{ledger.releaseUnsubmittedFastClaim(ticker,"SERVER_CONFIRMED_IDLE")}
                        dz.claimed=false
                    }
                }
            }
            "buyback_armed"->{
                if(ledger.status().locked){ledger.log("DEADZONE_ARM_IGNORED_LOCKED","market=$ticker mode=buyback; force-stopped, no post-force trades");return}
                // Server auto-armed buyback in-stream after trail/stop sell:
                // same stream, no drain/rotation gap. Sell accounting
                // may still be pending; fast_result can follow at once.
                autoBuybackArmedTicker=ticker;autoBuybackDeadlineMs=0L
                liveStreamArmed=true;armedTicker=ticker;armedCycle=e.optInt("cycle",armedCycle+1)
                if(fastMarket?.ticker!=ticker)fastMarket=marketForTicker(ticker)?:fastMarket
                ledger.log("DEADZONE_FAST_ARM","market=$ticker cycle=$armedCycle side=${e.optString("side")} mode=buyback level=${java.math.BigDecimal(e.optInt("levelUnits")).movePointLeft(2)} rebuyLevel=${java.math.BigDecimal(e.optInt("rebuyUnits")).movePointLeft(2)} bounces=${e.optInt("bounces")} auto=true same-stream, no rotation gap")
            }
            "fill_corrected"->{
                // Actual average fill confirmed server-side; stop and
                // trail-arm move to wherever it really bought.
                val units=e.optInt("fillUnits",0)
                val st=dzMarkets[ticker]?.state
                if(units>0&&st!=null){
                    val cents=java.math.BigDecimal(units).movePointLeft(2)
                    if(pendingExit!=null&&pendingEntry!=null)pendingFillCorrection=cents
                    else if(st.correctFillPrice(cents))
                        ledger.log("DEADZONE_FILL_CORRECTED","market=$ticker fill=$cents stop=${st.stopLevel} trailArm=${st.trailArmLevel} peak=${st.peakAsk}")
                }
            }
            "sell_armed"->{
                if(ledger.status().locked){ledger.log("DEADZONE_ARM_IGNORED_LOCKED","market=$ticker mode=sell; force-stopped");return}
                sellStreamArmed=true;sellArmedTicker=ticker;exitOwnerTicker=ticker
                sellArmedAttempt=e.optInt("attempt",1);autoSellDeadlineMs=0L
                dzMarkets[ticker]?.state?.let{st->if(e.optInt("peakUnits",0)>0)st.seedPeak(java.math.BigDecimal(e.optInt("peakUnits")).movePointLeft(2));st.seedGuard(e.optBoolean("guardPassed",false));seedChopFrame(st,e)}
                ledger.log("DEADZONE_SELL_ARM","market=$ticker side=${e.optString("side")} peakUnits=${e.optInt("peakUnits")} attempt=$sellArmedAttempt auto=true same-stream, no rotation gap")
            }
            "sell_result"->{
                autoSellDeadlineMs=0L;sellStreamArmed=false;sellArmedTicker=null
                var definiteReceipt:KalshiPhoneApi.PatternReceipt?=null
                var sellReason="CHOP_TRAIL_SELL"
                try{
                    val result=e.getJSONObject("result")
                    val receipt=api.patternReceipt(result);definiteReceipt=receipt
                    val reason=result.optString("reason",e.optString("reason"));sellReason=reason
                    val dz=dzMarkets[ticker]
                    if(dz!=null){
                        dz.attempt=sellArmedAttempt
                        dz.pendingSell=KalshiDeadZoneStrategy.Signal.SELL
                        if(result.optInt("peakUnits",0)>0)dz.state.seedPeak(java.math.BigDecimal(result.optInt("peakUnits")).movePointLeft(2))
                        dz.state.seedGuard(result.optBoolean("guardPassed",false));seedChopFrame(dz.state,result);dz.state.noteSellReason(reason)
                    }
                    val timing=result.optJSONObject("timing")
                    if(receipt.filled.signum()>0)noteFill()
                    ledger.log("DEADZONE_FAST_SELL","market=$ticker side=${e.optString("side")} reason=$reason attempt=$sellArmedAttempt order=${receipt.orderId} filled=${receipt.filled} peakUnits=${result.optInt("peakUnits")} askUnits=${result.optInt("askUnits")} bidUnits=${result.optInt("bidUnits")} floorUnits=${result.optInt("floorUnits")} limitUnits=${result.optInt("limitUnits")} triggerToOrderMs=${timing?.optLong("triggerToOrderMs")} orderRoundTripMs=${timing?.optLong("orderRoundTripMs")}")
                    // Full fill only: partial/zero trail sell never
                    // auto-arms buyback and must rotate to re-arm sell.
                    if((reason=="CHOP_TRAIL_SELL"||reason=="DEADZONE_STOP_SELL")&&receipt.filled.signum()>0&&
                        (position==null||receipt.filled>=position!!.remaining)&&
                        dz?.let{!KalshiDeadZoneStrategy.buyCapReached(it.cycle)}==true)
                        autoBuybackDeadlineMs=KalshiServerClock.nowMs()+2500L
                    if(dz!=null&&KalshiDeadZoneStrategy.buyCapReached(dz.cycle)&&!dz.maxBuysLogged){
                        dz.maxBuysLogged=true
                        ledger.log("DEADZONE_MAX_BUYS","market=$ticker buys=${dz.cycle} max=${KalshiDeadZoneStrategy.MAX_BUYS_PER_MARKET}; no buyback, sell/settlement unchanged")}
                    ledger.patternExitPending(ticker,reason)
                    ledger.patternReceiptRecorded(ticker,receipt,exit=true)
                    queueExit(receipt,ticker);ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING");lastFillRead=0L
                    recoverAccounting(KalshiServerClock.nowMs())
                }catch(ex:Exception){
                    val r=definiteReceipt
                    if(r!=null&&r.filled.signum()>0){
                        // Sell definitely filled; ledger accounting lag is
                        // retryable, never a force-stop / stuck exposure.
                        queueExit(r,ticker);lastFillRead=0L
                        ledger.log("DEADZONE_FAST_SELL_ACCOUNTING_RETRY","market=$ticker order=${r.orderId} filled=${r.filled} reason=${errorCode(ex)}; reconciling, trading not locked")
                        runCatching{ledger.patternExitPending(ticker,sellReason)}
                        runCatching{ledger.patternReceiptRecorded(ticker,r,exit=true)}
                        recoverAccounting(KalshiServerClock.nowMs())
                    }else{uncertainExit=true;force("DEADZONE_FAST_SELL_REVIEW: "+errorCode(ex))}
                }
            }
            "sell_rejected"->{
                // Definite: no sell order placed. Consume the attempt,
                // keep peak state, re-arm on a fresh stream (faults
                // suppress to phone-side dzSell for this market).
                val reason=e.optString("reason")
                sellStreamArmed=false;sellArmedTicker=null;exitOwnerTicker=null
                val dz=dzMarkets[ticker]
                if(dz!=null){dz.attempt=sellArmedAttempt;if(e.optInt("peakUnits",0)>0)dz.state.seedPeak(java.math.BigDecimal(e.optInt("peakUnits")).movePointLeft(2));dz.state.seedGuard(e.optBoolean("guardPassed",false));seedChopFrame(dz.state,e)}
                ledger.log("DEADZONE_FAST_SELL_REJECTED","market=$ticker reason=$reason attempt=$sellArmedAttempt");missed("sell",ticker,reason);if(reason.startsWith("FAST_DISARMED"))armFailure()
                if(reason.startsWith("FAST_DISARMED"))sellArmSuppressedTicker=ticker
                else if(position!=null&&!stopped())rotateStreamForRearm()
            }
            "sell_unknown"->{sellStreamArmed=false;sellArmedTicker=null;exitOwnerTicker=null;uncertainExit=true;force("DEADZONE_FAST_SELL_UNKNOWN")}
            "sell_idle"->{
                // Definite proof no sell order was sent.
                val reason=e.optString("reason")
                sellStreamArmed=false;sellArmedTicker=null;exitOwnerTicker=null
                val dz=dzMarkets[ticker]
                if(dz!=null){if(e.optInt("peakUnits",0)>0)dz.state.seedPeak(java.math.BigDecimal(e.optInt("peakUnits")).movePointLeft(2));dz.state.seedGuard(e.optBoolean("guardPassed",false));seedChopFrame(dz.state,e)}
                if(fastIdleRearms(reason)){
                    ledger.log("DEADZONE_SELL_DISARM","market=$ticker reason=$reason no order sent; re-arm on next stream")
                }else{
                    ledger.log("DEADZONE_SELL_IDLE","market=$ticker reason=$reason no order sent; phone-side fallback")
                    sellArmSuppressedTicker=ticker
                }
            }
            else->ledger.log("FAST_EVENT_IGNORED","type=${e.optString("type")}")
        }
    }
    /** After a server-armed cycle ends flat, reopen the stream so the
     * next buy is armed server-side again with fresh size/state. */
    private fun rotateStreamForRearm(){
        if(stopped())return
        // Never rotate over a live/expected in-stream auto buyback arm.
        if(autoBuybackBlocksRotation(autoBuybackArmedTicker,autoBuybackDeadlineMs,
            KalshiServerClock.nowMs(),autoBuybackArmedTicker?:""))return
        if(position==null&&!active())return
        val current=liveStream?:return
        // While holding, drained quotes must not phone-sell ahead of the
        // server arm being installed on the replacement stream.
        sellRotationSuppress=position!=null||pendingEntry!=null
        try{drainQueuedQuotes(current)}finally{sellRotationSuppress=false}
        fastMarket=null // arm already resolved; not a lost-stream review
        closeLiveStream()
        streamRetryAt=0L;streamBackoff=1000L
    }
    private var lastEntryDiagnostic=0L
    /** Phone-watch poll: public Kalshi quote, zero server function time.
     * Feeds the same state machine; unsigned samples can lock the side and
     * trigger stream-on at 35, never place orders themselves. */
    private fun phoneWatchPoll(now:Long){
        if(now-lastPhonePollMs<400L)return
        lastPhonePollMs=now
        val m=markets.values.filter{now<it.close.toEpochMilli()}
            .minByOrNull{it.close}?:return
        val result=api.publicQuote(m.ticker)
        val q=result.bidAsk
        if(q==null){
            phonePollFailures++;takeoverProbeOk=0;lastPhonePollError=result.error
            if(now-lastPhonePollFailLogMs>=30_000L){
                lastPhonePollFailLogMs=now
                ledger.log("PHONE_WATCH_POLL_FAIL",
                    "market=${m.ticker} failures=$phonePollFailures reason=${result.error}")
            }
            return
        }
        if(phonePollFailures>0)ledger.log("PHONE_WATCH_POLL_OK",
            "market=${m.ticker} recoveredAfterFailures=$phonePollFailures")
        phonePollFailures=0;lastPhonePollError=null
        lastPhonePollOkMs=KalshiServerClock.nowMs()
        if(serverTakeover){takeoverProbeOk++;return} // probe only: server owns state/trades
        lastQuoteMs=lastPhonePollOkMs
        val quote=KalshiPatternCatalog.Quote(m.ticker,java.time.Instant.ofEpochMilli(now),
            q.first,q.second,"phone-watch",++phonePollSeq)
        val sample=KalshiPhoneApi.PatternSample(quote,"PHONE_WATCH",m.close)
        // Recorder must see phone-watch quotes too: it only received
        // server-stream frames, so CSV showed 4041 NO_QUOTE rows while
        // the phone was (supposed to be) watching (live 2026-12-18).
        trace?.quote(KalshiPatternStream.Frame(m.ticker,sample,now,
            "phone-watch",phonePollSeq,null,now,true),m.close.toEpochMilli())
        handleDzSample(m,sample)
    }
    private fun captureDeadZone(stream:KalshiPatternStream?=liveStream,
                                 waitMs:Long=KalshiDeadZoneStrategy.MONITOR_MS):Boolean{
        val s=stream?:return false
        val frame=s.next(waitMs)?:return false
        val sample=frame.sample?:return true
        // At market rollover the old market is already out of `markets`;
        // the stream's own market record still identifies drained frames.
        val m=markets.values.singleOrNull{it.ticker==frame.ticker}
            ?:s.markets.singleOrNull{it.ticker==frame.ticker}?:return true
        handleDzSample(m,sample)
        return true
    }
    /** Bounded drain of a stream being replaced (rotation/market-close).
     * Queue capacity is 4096; never block waiting for new frames, and
     * never process one after STOP (explicit stop discards the queue). */
    private fun drainQueuedQuotes(stream:KalshiPatternStream){
        if(stopped())return
        // Freshest frames only: processing a 4096-frame stale backlog
        // delays the replacement arm and age-gates every signal in it.
        val trimmed=stream.trimToLatest(512)
        if(trimmed>0)ledger.log("PATTERN_STREAM_TRIM","frames=$trimmed stale queued quotes dropped, freshest kept")
        var drained=0
        while(drained<4096&&!stopped()&&captureDeadZone(stream,0L))drained++
        if(drained>0)ledger.log("PATTERN_STREAM_DRAIN",
            "frames=$drained reason=${stream.failure?:"MARKET_ROLL"} queued quotes processed before stream replacement")
    }
    private fun handleDzSample(m:KalshiPhoneApi.PatternMarket,sample:KalshiPhoneApi.PatternSample){
        lastQuoteMs=KalshiServerClock.nowMs()
        if(!sample.quote.observedAt.isBefore(m.close))return
        val dz=dzMarkets.getOrPut(m.ticker){Dz(m)}
        val prior=dz.prev
        val wasSide=dz.state.side
        val signal=dz.state.observe(sample.quote)
        if(dz.state.side!=null){val ask=sample.quote.ask(dz.state.side!!)
            val ageMs=KalshiServerClock.nowMs()-sample.quote.observedAt.toEpochMilli()
            if(ageMs in -2_000L..2_500L)dz.watchAsk=ask
            if(sample.proof=="PHONE_WATCH")lastPhoneAsk=ask
            val wasOn=phoneWatchServerOn
            phoneWatchServerOn=phoneWatchLatch(phoneWatchServerOn,ask,sample.proof=="PHONE_WATCH",ageMs)
            if(wasOn&&!phoneWatchServerOn)offPhoneAsk=lastPhoneAsk}
        if(wasSide==null&&dz.state.side!=null&&prior!=null){
            dz.hitPrior=prior;dz.hit=sample;dz.hitAtMs=sample.quote.observedAt.toEpochMilli()
            ledger.log("DEADZONE_HIT20","market=${m.ticker} side=${dz.state.side} ask=${sample.quote.ask(dz.state.side!!)}")
        }
        dz.prev=sample
        when(signal){
            KalshiDeadZoneStrategy.Signal.BUY->dzBuy(m,dz,prior,sample)
            KalshiDeadZoneStrategy.Signal.SELL->dzSell(m,dz,sample,signal)
            else->{}
        }
    }
    private fun dzBuy(m:KalshiPhoneApi.PatternMarket,dz:Dz,prior:KalshiPhoneApi.PatternSample?,entry:KalshiPhoneApi.PatternSample){
        if(KalshiDeadZoneStrategy.buyCapReached(dz.cycle)){
            if(!dz.maxBuysLogged){dz.maxBuysLogged=true
                ledger.log("DEADZONE_MAX_BUYS","market=${m.ticker} buys=${dz.cycle} max=${KalshiDeadZoneStrategy.MAX_BUYS_PER_MARKET}; no more buys this market, sell/settlement unchanged")}
            return}
        if(dz.unknownOrder){ // stood-down market: never buy over a possible hidden fill
            ledger.log("DEADZONE_SKIP","market=${m.ticker} reason=UNKNOWN_ORDER_STANDDOWN");return}
        if(!phoneBuyAllowed(serverTakeover)){
            // No missed alert: server arm owns entry; re-arm for fresh cross.
            if(rearmPendingTicker!=m.ticker)ledger.log("DEADZONE_SKIP","market=${m.ticker} reason=SERVER_TAKEOVER_NO_PHONE_BUY server arm owns entry")
            rearmPendingTicker=m.ticker;return}
        if(liveStreamArmed&&armedTicker==m.ticker){
            ledger.log("DEADZONE_SKIP","market=${m.ticker} reason=SERVER_ARMED");return}
        if(entry.proof=="PHONE_WATCH"){ // cross beat server startup; alert, never phone-buy unsigned
            ledger.log("DEADZONE_SKIP","market=${m.ticker} reason=PHONE_WATCH_CROSS_BEFORE_SERVER server arm starting; level-triggered fill may follow, no missed alert");return}
        val rule=dz.state.rule()?:return
        val hitPrior=dz.hitPrior?:return;val hit=dz.hit?:return
        val evidencePrior=prior
        if(hit.proof=="PHONE_WATCH"||hitPrior.proof=="PHONE_WATCH"){
            // Hit was observed on unsigned phone quotes; server cannot
            // verify that proof (live PROOF rejections burned the market
            // to standdown). Server phoneSeed arm owns the next cross.
            ledger.log("DEADZONE_SKIP","market=${m.ticker} reason=PHONE_WATCH_HIT_UNSIGNED server phoneSeed arm owns cross, no missed alert")
            rearmPendingTicker=m.ticker;return}
        // A BUY signal consumes the cross (a fresh cross is required to
        // retry), so every skip must log its reason; never fail silently.
        fun skip(reason:String){ledger.log("DEADZONE_SKIP","market=${m.ticker} side=${rule.side} trigger=${dz.state.lastTrigger} reason=$reason")
            if(reason!="EXPOSURE_OPEN"&&!reason.startsWith("MARKET_CLOSED"))missed("buy",m.ticker,reason)}
        if(evidencePrior==null){skip("NO_PRIOR_QUOTE");return}
        if(position!=null||pendingEntry!=null||pendingExit!=null){skip("EXPOSURE_OPEN");return}
        if(!entryAllowed()){skip("ENTRY_NOT_ALLOWED active=${active()} review=${reviewMarket!=null} dailyProfit=${ledger.dailyProfitReached()} canOpen=${api.canOpenNewPosition()}");return}
        if(KalshiPhoneApi.inRateLimitCooldown()){
            // Do not burn a cycle/claim on a locally-sealed 429 (live
            // 11:09: momentum rejection, instant phone retry into 429,
            // then a 59s-stale queued cross). Hand next cross to server.
            skip("RATE_LIMIT_COOLDOWN");rearmPendingTicker=m.ticker;return}
        if(ledger.fundingPending()!=null){skip("FUNDING_PENDING");return}
        // Drained rotation/market-close frames can arrive after close;
        // they update state but must never claim/buy a closed market.
        if(KalshiServerClock.nowMs()>=m.close.toEpochMilli()){skip("MARKET_CLOSED");return}
        ledger.dailyCutoffReason()?.let{skip(it);return}
        val entryAgeMs=KalshiServerClock.nowMs()-entry.quote.observedAt.toEpochMilli()
        if(entryAgeMs !in 0L..6000L){skip("STALE_OR_FUTURE_QUOTE ageMs=$entryAgeMs");rearmPendingTicker=m.ticker;return}
        if(m.exchangeIndex in unavailableShards){skip("FUNDING_UNAVAILABLE shard=${m.exchangeIndex}");return}
        // Cap server-rejected attempts per market: one attempt per fresh
        // cross, and after 3 PATTERN_NOT_MATCHED rejections stand down this
        // market instead of retrying every chop cross.
        if(dz.rejectedAttempts>=3){
            if(!dz.stoodDown){dz.stoodDown=true
                ledger.log("DEADZONE_STANDDOWN","market=${m.ticker} reason=MAX_REJECTED_ATTEMPTS attempts=${dz.rejectedAttempts}")}
            return
        }
        val budget=desiredBudget(m.ticker);val anchor=ledger.status().anchor
        if(budget<=0L||anchor<=0L){ledger.log("DEADZONE_SKIP","market=${m.ticker} reason=BUDGET_NOT_READY");missed("buy",m.ticker,"BUDGET_NOT_READY");return}
        if(!dz.claimed){
            if(!ledger.claimPattern(m.ticker,rule)){skip("CLAIM_BLOCKED unresolved=${ledger.hasUnresolvedPattern()}");return}
            dz.claimed=true
        }
        dz.cycle++
        try{
            if(!entryAllowed()){skip("ENTRY_NOT_ALLOWED_RECHECK");if(dz.totalBought.signum()==0){ledger.deadZoneNoFill(m.ticker);dz.claimed=false};return}
            ledger.log("DEADZONE_BUY_ATTEMPT","market=${m.ticker} side=${rule.side} trigger=${dz.state.lastTrigger} cycle=${dz.cycle} "+
                "hitPriorAsk=${hitPrior.quote.ask(rule.side)}@${hitPrior.quote.observedAt.toEpochMilli()} "+
                "hitAsk=${hit.quote.ask(rule.side)}@${hit.quote.observedAt.toEpochMilli()} "+
                "priorAsk=${evidencePrior.quote.ask(rule.side)}@${evidencePrior.quote.observedAt.toEpochMilli()} "+
                "entryAsk=${entry.quote.ask(rule.side)}@${entry.quote.observedAt.toEpochMilli()}")
            val receipt=api.patternBuy(rule,hitPrior,hit,evidencePrior,entry,
                dz.state.lastTrigger.movePointRight(2).toInt(),dz.cycle,ledger.selectedPercent(),anchor,budget,
                if(dz.state.lastBuyWasBuyback)"buyback" else "initial")
            ledger.log("DEADZONE_BUY","market=${m.ticker} side=${rule.side} trigger=${dz.state.lastTrigger} cycle=${dz.cycle} order=${receipt.orderId} filled=${receipt.filled} limitUnits=${receipt.limitUnits}")
            if(receipt.filled.signum()==0){
                val verified=verifyZeroFill(receipt)
                if(verified==null){dz.unknownOrder=true;armSuppressedTicker=m.ticker
                    ledger.log("DEADZONE_ZERO_FILL_UNVERIFIED","market=${m.ticker} order=${receipt.orderId}; standing down this market")
                    return}
                if(verified.quantity.signum()>0){
                    ledger.log("DEADZONE_ZERO_FILL_CORRECTED","market=${m.ticker} actualFilled=${verified.quantity}; adopting")
                    val adopted=receipt.copy(filled=verified.quantity)
                    ledger.patternReceiptRecorded(m.ticker,adopted)
                    dz.receipt=adopted;dz.totalBought+=verified.quantity;dz.attempt=0;dz.rejectedAttempts=0;noteFill();exitOwnerTicker=null
                    queueEntry(PendingEntry(m,rule,adopted))
                    ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING");lastFillRead=0L
                    dz.state.onBuyFilled(entry.quote.ask(rule.side),entry.quote.observedAt.toEpochMilli());recoverAccounting(KalshiServerClock.nowMs())
                    if(pendingEntry!=null)rotateStreamForRearm()
                    return
                }
                dz.state.onBuyNoFill(entry.quote.ask(rule.side));missed("buy",m.ticker,"FILLED_0")
                if(dz.totalBought.signum()==0){ledger.deadZoneNoFill(m.ticker);dz.claimed=false}
                return
            }
            ledger.patternReceiptRecorded(m.ticker,receipt)
            dz.receipt=receipt;dz.totalBought+=receipt.filled;dz.attempt=0;dz.rejectedAttempts=0;noteFill();exitOwnerTicker=null
            queueEntry(PendingEntry(m,rule,receipt))
            ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING");lastFillRead=0L
            dz.state.onBuyFilled(entry.quote.ask(rule.side),entry.quote.observedAt.toEpochMilli())
            recoverAccounting(KalshiServerClock.nowMs())
            if(pendingEntry!=null)rotateStreamForRearm()
        }catch(ex:Exception){
            val code=errorCode(ex)
            val definite=code.startsWith("HTTP_409_")||code.startsWith("HTTP_429_")||code.startsWith("HTTP_400_")||code.startsWith("HTTP_403_")
            if(definite){
                // Every rejection logs a specific reason plus the full evidence
                // sent, so the log file alone diagnoses the next failure.
                val reason=code.substringAfter("PATTERN_NOT_MATCHED_","")
                    .takeIf{it.isNotEmpty()&&it!=code}
                    ?:code.substringAfter("reason=","").substringBefore(" ")
                        .takeIf{it.isNotEmpty()}
                    ?:if("PATTERN_NOT_MATCHED" in code)"NONE_RETURNED_BY_SERVER" else code
                ledger.log("DEADZONE_BUY_REJECTED","market=${m.ticker} code=$code reason=$reason "+
                    "side=${rule.side} trigger=${dz.state.lastTrigger} cycle=${dz.cycle} "+
                    "percent=${ledger.selectedPercent()} stakeCents=$budget "+
                    "hitPriorAsk=${hitPrior.quote.ask(rule.side)}@${hitPrior.quote.observedAt.toEpochMilli()} "+
                    "hitAsk=${hit.quote.ask(rule.side)}@${hit.quote.observedAt.toEpochMilli()} "+
                    "priorAsk=${evidencePrior.quote.ask(rule.side)}@${evidencePrior.quote.observedAt.toEpochMilli()} "+
                    "entryAsk=${entry.quote.ask(rule.side)}@${entry.quote.observedAt.toEpochMilli()}")
                if(dz.totalBought.signum()==0){ledger.deadZoneNoFill(m.ticker);dz.claimed=false}
                if("PATTERN_NOT_MATCHED" in code)dz.rejectedAttempts++;noTradeRejected++
                if(code=="HTTP_409_PATTERN_FUNDING_REQUIRED"){fundedShards.remove(m.exchangeIndex);unavailableShards.remove(m.exchangeIndex)}
                if(buyRejectionRearms(code))rearmPendingTicker=m.ticker;missed("buy",m.ticker,code)
            }else{ // unknown outcome: may have filled; settlement must review, never release as no-trade
                dz.unknownOrder=true;armSuppressedTicker=m.ticker
                force("DEADZONE_ENTRY_REVIEW: "+code)}
        }
    }
    private fun dzSell(m:KalshiPhoneApi.PatternMarket,dz:Dz,sample:KalshiPhoneApi.PatternSample,signal:KalshiDeadZoneStrategy.Signal){
        if(stopped())return
        if(sample.proof=="PHONE_WATCH")return // unsigned watch quote; server sell arm owns exit
        if(sellRotationSuppress)return // rotating to (re-)arm server sell; first armed sample is level-triggered
        if(serverOwnsExit(exitOwnerTicker,m.ticker))return // server owns this cycle's exit incl. accounting; no phone sell, no stale-skip/missed alert
        if((sellStreamArmed&&sellArmedTicker==m.ticker)||KalshiServerClock.nowMs()<autoSellDeadlineMs)return // server trigger owns the sell; no double-sell // STOP: no sell orders, position settles on Kalshi
        if(!phoneSellAllowed(serverTakeover,sellArmSuppressedTicker==m.ticker))return // server sell arm owns exit in Server Only
        // Sell signals are level-triggered; pace actual attempts so a
        // persistently rejected sell cannot spin orders/logs or burn the
        // server's attempt bound. Silent while pacing: the next due quote
        // retries.
        val nowMs=KalshiServerClock.nowMs()
        if(!KalshiDeadZoneStrategy.sellRetryDue(dz.nextSellAt,nowMs))return
        fun skip(reason:String){
            dz.nextSellAt=nowMs+KalshiDeadZoneStrategy.SELL_RETRY_MS
            ledger.log("DEADZONE_SELL_SKIP","market=${m.ticker} signal=$signal reason=$reason")
            missed("sell",m.ticker,reason)
        }
        if(KalshiPhoneApi.inRateLimitCooldown())return // level-triggered; retry after cooldown, no attempt burned
        val p=position
        if(p==null){skip("NO_POSITION_STATE_DESYNC holding=${dz.state.holding}");return}
        if(p.market.ticker!=m.ticker){skip("POSITION_TICKER_MISMATCH position=${p.market.ticker}");return}
        if(pendingExit!=null||pendingEntry!=null)return // definite order accounting; not a missed sell
        if(uncertainExit)return // already force-alerted once; no spam
        val quoteAgeMs=nowMs-sample.quote.observedAt.toEpochMilli()
        if(quoteAgeMs !in 0L..6000L){skip("STALE_OR_FUTURE_QUOTE ageMs=$quoteAgeMs");return}
        if(nowMs>=m.close.toEpochMilli()){skip("MARKET_CLOSED");return}
        if(dz.attempt>=KalshiDeadZoneStrategy.MAX_SELL_ATTEMPTS){
            skip("MAX_SELL_ATTEMPTS attempts=${dz.attempt}")
            alert("Sell attempt limit reached for ${m.ticker}; position remains open. Check Kalshi.")
            return
        }
        dz.nextSellAt=nowMs+KalshiDeadZoneStrategy.SELL_RETRY_MS
        dz.pendingSell=signal;dz.attempt++
        val reason=dz.state.sellReason(sample.quote.ask(p.rule.side))?:dz.state.lastSellReason?:"DEADZONE_STOP_SELL"
        dz.state.noteSellReason(reason)
        ledger.log("DEADZONE_SELL","market=${m.ticker} side=${p.rule.side} peak=${dz.state.peakAsk} ask=${sample.quote.ask(p.rule.side)} bid=${sample.quote.bid(p.rule.side)} floor=${dz.state.sellFloor()} reason=$reason attempt=${dz.attempt}")
        ledger.patternExitPending(m.ticker,reason)
        try{
            val receipt=api.patternSell(p.receipt,sample,dz.attempt,dz.state.sellFloor().movePointRight(2).toInt())
            if(receipt.filled.signum()>0)noteFill() else missed("sell",m.ticker,"FILLED_0")
            ledger.patternReceiptRecorded(m.ticker,receipt,exit=true)
            queueExit(receipt,m.ticker);ledger.pendingAccounting("PATTERN_ACCOUNTING_PENDING");lastFillRead=0L
            recoverAccounting(KalshiServerClock.nowMs())
        }catch(ex:Exception){
            val code=errorCode(ex)
            // POSITION_NOT_FOUND is raised before any order is built.
            // Exchange-confirmed flat = already sold (server exit raced
            // us): reconcile to flat and keep trading, never force-stop
            // (live 2026-12-22 08:26). Bounded: one positions read.
            val exchangeFlat=if(code=="HTTP_409_PATTERN_POSITION_NOT_FOUND")
                runCatching{api.patternOpenPositions().none{it.first==m.ticker}}.getOrDefault(false) else false
            if(flatExitDegrades(code,exchangeFlat)){
                runCatching{ledger.patternExitRejected(m.ticker,code)}
                dz.pendingSell=null;dz.attempt=0;dz.state.onSold(sample.quote.ask(p.rule.side))
                position=null;exitOwnerTicker=null;uncertainExit=false
                balanceRefreshNeeded=true;lastBalanceAttempt=0L
                ledger.log("DEADZONE_EXIT_RECONCILED_FLAT","market=${m.ticker} code=$code exchange flat confirmed; already sold, phone position cleared, trading continues")
                plainNotify("exit-reconciled-flat:${m.ticker}","Sell already done",
                    "The server sell had already filled — position is flat and trading continues.")
                promoteQueuedAccounting()
                if(autoBuybackArmedTicker!=m.ticker)rotateStreamForRearm()
            }else if(KalshiPositionSafety.exitDefinitelyNotSubmitted(code)){
                ledger.patternExitRejected(m.ticker,code);dz.pendingSell=null;missed("sell",m.ticker,code)
            }else{uncertainExit=true;force("DEADZONE_EXIT_REVIEW: "+code)}
        }
    }
    private fun errorCode(ex:Exception)=ex.message.orEmpty().take(120)
    // For logs only: exception class + message + first own frame, so a bare
    // Kotlin check() ("Check failed.") is diagnosable from the log file.
    private fun errorDetail(ex:Exception):String{
        val frame=ex.stackTrace.firstOrNull{it.className.startsWith("com.decisionoverlay")}
        val where=if(frame!=null)" at ${frame.fileName}:${frame.lineNumber}" else ""
        return (ex.javaClass.simpleName+": "+ex.message.orEmpty()+where).take(240)
    }
    private var workerErrorStreak=0
    private var workerErrorSince=0L
    private var lastWorkerErrorLogMs=0L
    // Entry lock is not permission to abandon known exposure.
    private fun force(reason:String){
        // Close the armed stream NOW (no drain: force can fire inside
        // handleFastEvent; queued real-fill results still record via
        // drainFastEvents, but buyback/sell arms are ignored while
        // locked and the server arm dies with the stream).
        runCatching{liveStream?.close()};liveStream=null
        liveStreamArmed=false;armedTicker=null;sellStreamArmed=false;sellArmedTicker=null;exitOwnerTicker=null
        autoBuybackArmedTicker=null;autoBuybackDeadlineMs=0L;rearmPendingTicker=null
        val s=ledger.status()
        if(!s.locked || s.reason!=reason.take(100))ledger.forceStop(reason)
        wager=null
        plainNotify("force:$reason","Trading stopped / locked",
            "Trading stopped: ${KalshiDeadZoneStrategy.plainReason(reason)}. Check the app.")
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
        // Drop per-market dead-zone state once its market has closed and
        // nothing is claimed/open for it; otherwise one entry (with signed
        // quote proofs) accumulates every 15 minutes for the worker's life.
        releaseExpiredNoBuyClaims(now)
        dzMarkets.entries.removeAll{(ticker,dz)->
            !instant.isBefore(dz.market.close)&&!dz.claimed&&
                position?.market?.ticker!=ticker&&pendingEntry?.market?.ticker!=ticker&&pendingExit==null
        }
    }
    private fun releaseExpiredNoBuyClaims(now:Long){
        if(position!=null||pendingEntry!=null||pendingExit!=null)return
        for(dz in dzMarkets.values.toList()){
            if(settlementOwnsClaim(reviewMarket?.ticker,dz.market.ticker)&&
                noBuyClaimReleasable(dz.claimed,dz.totalBought.signum()==0,dz.receipt==null,
                dz.armNoOrder&&!dz.unknownOrder,false,now,dz.market.close.toEpochMilli())){
                ledger.log("SETTLEMENT_NO_TRADE","market=${dz.market.ticker} claimed with no buy; claim released at close, no settlement needed")
                runCatching{ledger.deadZoneNoFill(dz.market.ticker)}
                dzMarkets.remove(dz.market.ticker)
                settled(dz.market.ticker,0L,dz.market.close.toEpochMilli())
            }
        }
    }
    private fun refreshOneMarket(now:Long){
        rollMarkets(now)
        val coin=KalshiDeadZoneStrategy.coins.firstOrNull{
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
        val nextCoin=KalshiDeadZoneStrategy.coins.firstOrNull{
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
        // Even a zero receipt is verified against actual fills: live
        // zero-fill buy really filled and held to settlement.
        return api.patternFills(receipt)
    }
    /** Account one pending buy fill. False = verified zero fill. */
    private fun accountEntry(e:PendingEntry,now:Long):Boolean{
        val f=fill(e.receipt)
        if(f.quantity.signum()==0){pendingEntry=null;pendingBuyPeak=null
            ledger.log("DEADZONE_ENTRY_ZERO_VERIFIED","market=${e.market.ticker} no fill; flat")
            ledger.pendingAccounting("TRADING_ACTIVE");return false}
        val cents=BigDecimal(f.notionalMicros).movePointLeft(4).divide(f.quantity,8,RoundingMode.HALF_UP)
        require(cents>BigDecimal.ZERO && cents<BigDecimal(100))
        ledger.patternOpen(e.market.ticker,e.receipt,f)
        position=Position(e.market,e.rule,e.receipt,catalogPosition(e.rule,e.market.ticker,cents),f.quantity)
        // The state machine must learn of the fill here, not only
        // in dzBuy: accounting can be throttled or fail transiently
        // and complete on a later loop, and a state left "flat"
        // would never emit a trail sell for this position.
        val dzState=dzMarkets[e.market.ticker]?.state
        dzState?.onBuyFilled()
        // Stop/trail-arm from ACTUAL average fill, not trigger ask.
        // Buyback landed while prior sell accounting pends: state is
        // still the old cycle, so defer correction to onSold->onBuyFilled.
        if(dzState!=null&&dzState.holding&&pendingExit==null&&queuedExit==null){
            if(dzState.correctFillPrice(cents))
                ledger.log("DEADZONE_FILL_CORRECTED","market=${e.market.ticker} fill=$cents stop=${dzState.stopLevel} trailArm=${dzState.trailArmLevel} peak=${dzState.peakAsk}")
        }else if(pendingExit!=null||queuedExit!=null)pendingFillCorrection=cents
        pendingEntry=null
        // Arm the server sell trigger now: rotate the unarmed
        // stream so its replacement carries the sell arm. Never
        // rotate over a pending exit or a live server sell arm:
        // that exit already owns this position (2026-12-22 race).
        if(!stopped()&&position!=null&&pendingExit==null&&queuedExit==null&&
            !serverOwnsExit(exitOwnerTicker,e.market.ticker)&&
            !(sellStreamArmed&&sellArmedTicker==e.market.ticker)&&KalshiServerClock.nowMs()>=autoSellDeadlineMs)rotateStreamForRearm()
        nextExitPoll=0L
        wager=null
        return true
    }
    /** Account one pending exit fill against the open position, or
     * against ledger remaining when position was already cleared. */
    private fun accountExit(x:KalshiPhoneApi.PatternReceipt,now:Long){
        if(position==null){
            // Sell filled after buyback accounting cleared position
            // (live 2026-12-21). Reconcile from ledger remaining +
            // real fill. A failed apply must NOT clear the pending
            // exit (live 2026-12-22: SELL_EXCEEDS_HELD was logged and
            // discarded, then entry accounting created a phantom
            // position): throw and retry, bounded by the provider
            // flat check in recoverAccounting.
            val ticker=pendingExitTicker?:pendingEntry?.market?.ticker
                ?:throw IllegalStateException("EXIT_TICKER_UNKNOWN")
            val f=fill(x)
            val rem=(ledger.ledgerRemaining(ticker)?:java.math.BigDecimal.ZERO).subtract(f.quantity)
            require(rem.signum()>=0){"SELL_EXCEEDS_HELD remaining=${ledger.ledgerRemaining(ticker)} sold=${f.quantity}"}
            ledger.patternExitApplied(ticker,x,f,rem)
            ledger.log("PATTERN_EXIT_RECONCILED_NO_POSITION","market=$ticker filled=${f.quantity} remaining=$rem; pending exit cleared")
            pendingExit=null;pendingExitTicker=null
            if(rem.signum()==0&&exitOwnerTicker==ticker)exitOwnerTicker=null
            return
        }
        val p=checkNotNull(position)
        val f=fill(x)
        val remaining=p.remaining.subtract(f.quantity)
        require(remaining.signum()>=0){"SELL_EXCEEDS_HELD remaining=${p.remaining} sold=${f.quantity}"}
        ledger.patternExitApplied(p.market.ticker,x,f,remaining)
        p.remaining=remaining
        pendingExit=null;pendingExitTicker=null
        if(remaining.signum()==0){
            val dz=dzMarkets[p.market.ticker]
            dz?.state?.onSold(dz.prev?.quote?.ask(p.rule.side));dz?.pendingSell=null;dz?.attempt=0
            position=null;balanceRefreshNeeded=true;lastBalanceAttempt=now;lastFundingCheck=now
            if(exitOwnerTicker==p.market.ticker)exitOwnerTicker=null
            ledger.log("DEADZONE_FLAT","market=${p.market.ticker} buybackLevel=${dz?.state?.buybackLevel} rebuyLevel=${dz?.state?.rebuyLevel} bounces=${dz?.state?.bounces} chop=${dz?.state?.chopActive}")
            if(pendingEntry!=null||queuedEntry!=null){
                // Buyback already filled in-stream; state was
                // still "holding" the sold cycle at fast_result.
                dz?.state?.onBuyFilled(pendingBuyPeak,KalshiServerClock.nowMs())
                pendingBuyPeak=null
                val fc=pendingFillCorrection
                if(fc!=null&&dz!=null&&dz.state.correctFillPrice(fc))
                    ledger.log("DEADZONE_FILL_CORRECTED","market=${p.market.ticker} fill=$fc stop=${dz.state.stopLevel} trailArm=${dz.state.trailArmLevel} peak=${dz.state.peakAsk}")
                pendingFillCorrection=null
            }else rotateStreamForRearm() // guarded vs auto buyback arm
        } else {
            if(pendingEntry!=null||queuedEntry!=null)force("DEADZONE_PARTIAL_SELL_WITH_BUYBACK market=${p.market.ticker} remaining=$remaining")
            ledger.log("PATTERN_EXIT_REMAINING","market=${p.market.ticker} remaining=$remaining; retrying on fresh bid")
            nextExitPoll=if(f.quantity.signum()>0)0L else KalshiServerClock.nowMs()+exitPollMs
            if(exitRearmsServerSell(remaining.signum(),stopped()))rotateStreamForRearm() // re-arm sell for remainder, zero-fill included
        }
    }
    private fun recoverAccounting(now:Long){
        if(stopped())return
        if(now-lastFillRead<(if(ledger.status().locked)10_000L else 3000L))return
        lastFillRead=now
        promoteQueuedAccounting()
        val e=pendingEntry
        val x=pendingExit
        try{
            // Order matters when both pend. Buyback filled while the
            // trail sell's accounting pends: exit first, or entry
            // overwrites the old position. But when the pending entry
            // is the buy that very exit sold (entry fill-history was
            // 409-pending, ledger remaining cannot cover the exit),
            // entry first or the exit accounting is lost and a
            // phantom position appears (live 2026-12-22 08:26).
            val entryFirst=x!=null&&e!=null&&exitNeedsEntryFirst(position!=null,
                e.market.ticker==(pendingExitTicker?:e.market.ticker),
                ledger.ledgerRemaining(e.market.ticker)?:java.math.BigDecimal.ZERO,
                x.filled,e.receipt.filled)
            if(entryFirst){
                ledger.log("PATTERN_ACCOUNTING_ORDER","market=${e!!.market.ticker} entry before exit: exit sold the pending buy, ledger remaining cannot cover it yet")
                if(!accountEntry(e,now)){promoteQueuedAccounting();return}
                if(pendingExit!=null)accountExit(x!!,now)
            }else{
                if(x!=null&&pendingExit!=null)accountExit(x,now)
                if(e!=null&&pendingEntry!=null&&!accountEntry(e,now)){promoteQueuedAccounting();return}
            }
            promoteQueuedAccounting()
            fillReadFailures=0
            ledger.pendingAccounting("TRADING_ACTIVE")
        }catch(ex:Exception){
            fillReadFailures++
            if(fillReadFailures>=30){
                // Never wedge forever: ask the provider. Flat there =
                // clear pending; settlement verifies aggregate fills.
                val open=runCatching{api.patternOpenPositions()}.getOrNull()
                if(open!=null&&open.isEmpty()){
                    ledger.log("EXPOSURE_RECONCILED_FLAT","fill-read failed $fillReadFailures times (${errorCode(ex)}); provider shows no open position, pending cleared for settlement")
                    pendingEntry=null;pendingExit=null;pendingExitTicker=null;queuedEntry=null;queuedExit=null
                    position=null;exitOwnerTicker=null;uncertainExit=false;fillReadFailures=0
                    return
                }
                fillReadFailures=0 // re-check provider in another 30
            }
            ledger.log("PATTERN_FILL_READ",errorCode(ex))
            // Quantity-mismatch accounting is retryable, never a
            // force-stop: the missing entry/exit fill can still land,
            // and the bounded provider check above clears true flat.
            val retryable=temporaryRead(ex)||"SELL_EXCEEDS_HELD" in errorCode(ex)||
                "EXIT_REMAINING_MISMATCH" in errorCode(ex)
            if(retryable){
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
        settled(p.market.ticker,pnl,p.market.close.toEpochMilli())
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
        if(stopped())return
        val flat=dzMarkets.values.firstOrNull{it.claimed&&settlementOwnsClaim(reviewMarket?.ticker,it.market.ticker)&&position==null&&pendingEntry==null&&pendingExit==null&&queuedEntry==null&&queuedExit==null&&(now>=it.market.close.toEpochMilli()+60_000L||noBuyClaimReleasable(it.claimed,it.totalBought.signum()==0,it.receipt==null,it.armNoOrder,false,now,it.market.close.toEpochMilli()))}
        if(position==null&&flat!=null){
            if(now<nextSettlementAt)return;lastSettlement=now
            val dz=flat;val side=dz.state.side?:return
            val receipt=dz.receipt
            if(receipt==null){
                if(dz.unknownOrder){
                    val review=try{api.reviewFastClaim(dz.market.ticker)}
                        catch(ex:Exception){settlementFailed(dz.market.ticker,errorCode(ex));return}
                    if(review.optString("state")=="NO_FILL"){
                        ledger.log("SETTLEMENT_UNKNOWN_NO_FILL","market=${dz.market.ticker} exchange confirmed no order filled; claim released")
                        runCatching{ledger.deadZoneNoFill(dz.market.ticker)}
                        dzMarkets.remove(dz.market.ticker)
                        settled(dz.market.ticker,0L,dz.market.close.toEpochMilli());return
                    }
                    val oid=review.optString("orderId");val rside=review.optString("side",side)
                    if(oid.isBlank()){settlementFailed(dz.market.ticker,"UNKNOWN_ORDER_NO_ID");return}
                    val verified=try{api.recoverSettledEntry(dz.market.ticker,oid,rside)}
                        catch(ex:Exception){settlementFailed(dz.market.ticker,errorCode(ex));return}
                    settlementCleared()
                    ledger.log("SETTLEMENT_UNKNOWN_RECOVERED","market=${dz.market.ticker} verifiedQty=${verified.fill.quantity} saleMicros=${verified.saleMicros} settlementMicros=${verified.settlementMicros}")
                    val pnl=ledger.patternFinishManaged(dz.market.ticker,verified)
                    dzMarkets.remove(dz.market.ticker)
                    wager=null;balanceRefreshNeeded=true;lastBalanceAttempt=0L
                    settled(dz.market.ticker,pnl,dz.market.close.toEpochMilli());return
                }
                if(dz.totalBought.signum()==0){
                    // Claimed/armed but never bought: no trade, no P&L,
                    // nothing to review. Release and move on.
                    ledger.log("SETTLEMENT_NO_TRADE","market=${dz.market.ticker} claimed with no buy; claim released, no settlement needed")
                    runCatching{ledger.deadZoneNoFill(dz.market.ticker)}
                    dzMarkets.remove(dz.market.ticker)
                    settled(dz.market.ticker,0L,dz.market.close.toEpochMilli())
                    return
                }
                ledger.log("SETTLEMENT_NO_RECEIPT","market=${dz.market.ticker} bought with no receipt; manual review required, no settlement attempted")
                return
            }
            val verified=try{api.recoverSettledEntry(dz.market.ticker,receipt.orderId,side)}
                catch(ex:Exception){settlementFailed(dz.market.ticker,errorCode(ex));return}
            settlementCleared()
            if(verified.fill.quantity.compareTo(dz.totalBought)!=0)
                // Flat: bookkeeping mismatch only, never force-stop. Ledger
                // reconciles to verified in patternFinishManaged.
                ledger.log("SETTLEMENT_QTY_MISMATCH_FLAT","market=${dz.market.ticker} totalBought=${dz.totalBought} verifiedQty=${verified.fill.quantity} exposure=false; reconciling, keep trading")
            val pnl=ledger.patternFinishManaged(dz.market.ticker,verified)
            dzMarkets.remove(dz.market.ticker)
            wager=null;balanceRefreshNeeded=true;lastBalanceAttempt=0L
            fundedShards.clear();fastArms.clear();unavailableShards.clear();fundingPlan=null;lastFundingCheck=0L
            settled(dz.market.ticker,pnl,dz.market.close.toEpochMilli());return
        }
        // Stamp even when nothing is settleable (e.g. review owns the
        // claimed market) so the run-loop due-gate cannot spin here
        // and starve phone-watch/review branches.
        if(position==null&&flat==null){lastSettlement=now;return}
        val p=position?:return
        val wait=60_000L
        if(now<nextSettlementAt)return
        // Stamp the attempt even when this position is not yet due (a flat
        // claimed market may have triggered the branch), so the run loop's
        // due-gate cannot spin on this branch.
        lastSettlement=now
        if(now<p.market.close.toEpochMilli()+wait)return
        val market=try{api.patternStatus(p.market.ticker)}
            catch(ex:Exception){settlementFailed(p.market.ticker,errorDetail(ex));return}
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
        if(p.rule.id==KalshiDeadZoneStrategy.RULE_ID){
            // Verify every actual order and fee, including any server stop and flip.
            val verified=try{api.recoverSettledEntry(p.market.ticker,p.receipt.orderId,p.rule.side)}
                catch(ex:Exception){settlementFailed(p.market.ticker,errorCode(ex));return}
            settlementCleared()
            if(verified.fill.quantity.compareTo(dzMarkets[p.market.ticker]?.totalBought?:p.receipt.filled)!=0){
                force("FAST_ENTRY_REVIEW: SETTLEMENT_CONFIRMATION_MISMATCH");return
            }
            val pnl=ledger.patternFinishManaged(p.market.ticker,verified)
            ledger.log("SETTLEMENT_VERIFIED","market=${p.market.ticker} result=$result saleMicros=${verified.saleMicros} payoutMicros=${verified.settlementMicros} feesMicros=${verified.fill.feeMicros} exited=${verified.exitQuantity} reentered=${verified.reentryQuantity} settledAt=${verified.settledAt}")
            dzMarkets.remove(p.market.ticker);afterFinish(p,pnl)
        }else{
            val paid=if(result==p.rule.side.lowercase())p.remaining.movePointRight(6).longValueExact() else 0L
            ledger.log("SETTLEMENT_RESULT","market=${p.market.ticker} result=$result side=${p.rule.side} quantity=${p.remaining} payoutMicros=$paid")
            finish(p,paid)
        }
    }
    // A rejected/no-fill/partial sell in a quiet market produces no new
    // stream frames to retry on. If the last seen bid is already at/below
    // the sell line and no sell is in flight, poll a fresh exit quote.
    private fun sellRetryPollDue(now:Long):Boolean{
        val p=position?:return false
        if(pendingEntry!=null||pendingExit!=null||uncertainExit||stopped())return false
        val dz=dzMarkets[p.market.ticker]?:return false
        if(!dz.state.holding||!KalshiDeadZoneStrategy.sellRetryDue(dz.nextSellAt,now))return false
        val last=dz.prev?:return false
        val bid=last.quote.bid(p.rule.side)
        return dz.state.sellDue(bid)
    }
    private fun managePosition(q:KalshiPhoneApi.PatternSample){
        val p=position?:return
        if(q.quote.market!=p.market.ticker)return
        handleDzSample(p.market,q)
    }
    private fun pollPosition(now:Long){
        if(stopped())return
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
    private fun desiredBudget(ticker:String?=null):Long {
        val s=ledger.status()
        val equity=s.equity?:return 0L
        val cash=s.cash?:return 0L
        if(s.anchor<=0L||equity<=s.anchor/2L||!entryAllowed(ticker))return 0L
        // Andrew: compounding per MARKET. Stake $ pinned at first arm/buy
        // of a market (contracts vary by price); % recalculated only for
        // the next market from the updated balance (balance itself only
        // updates at market settlement in the ledger).
        if(ticker!=null)marketStakes[ticker]?.let{if(it>0L)return it}
        val stake=minOf(ledger.dailyStake(),cash,ledger.liveBalance()).takeIf{it>=KalshiDeadZoneStrategy.MIN_BUDGET_CENTS}?:0L
        if(ticker!=null&&stake>0L)marketStakes[ticker]=stake
        return stake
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
        if(!entryAllowed()||position!=null||pendingEntry!=null||pendingExit!=null||ledger.pending().isNotEmpty())return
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
        val result=try{api.patternFundingPlan(m,s.anchor,desiredBudget(),fast=true)}catch(e:Exception){
            // 429/transient at startup (live 2026-12-18): armed server
            // trigger is unaffected; defer funding, don't stick status
            // at FUNDING_PENDING or log a worker error.
            ledger.log("FUNDING_DEFERRED","reason=${errorCode(e)} retry in 60s")
            lastFundingCheck=now+55_000L // branch gate is 5s; total ~60s, no 5s 429 loop
            ledger.pendingAccounting("TRADING_ACTIVE");return
        }
        require(result.getInt("destination")==m.exchangeIndex)
        val budget=result.getLong("budgetCents")
        val local=result.getLong("localCents")
        when(result.getString("state")){
            "ready"->{
                require(budget>0 && local>=budget)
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
    private fun catalogPosition(rule:KalshiPatternCatalog.Rule,ticker:String,cents:BigDecimal)=
        KalshiPatternCatalog.PaperPosition(rule,ticker,cents)
    private var lastAuditMinute=Long.MIN_VALUE
    private var lastAuditQuote=0L
    private fun auditHours(now:Long)=Instant.ofEpochMilli(now).atZone(java.time.ZoneId.of("America/New_York")).hour in 8..19
    private fun auditHeartbeat(now:Long){
        if(now/60000L==lastAuditMinute)return
        lastAuditMinute=now/60000L
        val m=markets.values.firstOrNull()
        if(active()&&liveStream==null&&!serverTakeover&&now-lastQuoteMs>120_000L)
            plainNotify("no-quotes:${now/3_600_000L}","No price quotes",
                "No price quotes for over 2 minutes — check Wi-Fi / internet connection"+
                (lastPhonePollError?.let{" — phone quote check failing: $it"}?:""))
        if(KalshiPhoneApi.inRateLimitCooldown()){
            if(cooldownSinceMs==0L)cooldownSinceMs=now
            else if(now-cooldownSinceMs>300_000L)
                plainNotify("cooldown:${cooldownSinceMs/3_600_000L}","Rate limit cooldown",
                    "Kalshi rate limit cooldown has lasted over 5 minutes")
        }else cooldownSinceMs=0L
        if(balanceTooLowAlert(active(),exposure(),entryAllowed(),ledger.dailyStake()))
            plainNotify("balance-low:${KalshiDeadZoneStrategy.day()}","Balance too low",
                "Balance too low to trade; stake is under one contract")
        ledger.dailyCutoffReason()?.let{
            plainNotify("cutoff:${KalshiDeadZoneStrategy.day()}:$it","Daily cutoff hit",
                KalshiDeadZoneStrategy.plainReason(it).replaceFirstChar{c->c.uppercase()}+"; no new trades today")}
        if(noTradeTimer.due(now,active())){
            val reason=KalshiDeadZoneStrategy.noTradeReason(
                balanceTooLowAlert(active(),exposure(),entryAllowed(),ledger.dailyStake()),
                noTradeRejected,noTradeErrors,
                connectivityBlocked=phonePollFailures>=2||reviewMarket!=null||serverTakeover)
            ledger.log("NO_TRADES_ALERT","reason=$reason")
            runCatching{noTradeAlert(reason)}
        }
        ledger.log("PATTERN_HEARTBEAT","active=${active()} exposure=${exposure()} market=${m?.ticker?:"NONE"} stakeCents=${ledger.dailyStake()} availableStakeCents=${desiredBudget(m?.ticker)} balanceCents=${ledger.liveBalance()} cooldown=${KalshiPhoneApi.inRateLimitCooldown()} entryWindowStart=${m?.close?.minusSeconds(240)} feed=${feedLabel(liveStream?.closed==false,if(lastPhonePollOkMs==0L)Long.MAX_VALUE else now-lastPhonePollOkMs,serverTakeover)} mode=ADAPTIVE takeover=$serverTakeover pollFailures=$phonePollFailures")
    }
    private fun auditQuote(now:Long){
        if(!auditHours(now)||exposure()||now-lastAuditQuote<15000L)return
        val m=markets.values.firstOrNull()?:return
        val target=m.close.toEpochMilli()-240_000L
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
    fun run(){
        if(ledger.hasUnresolvedPattern()||ledger.pending().isNotEmpty()){
            force("UNRESOLVED_POSITION_REVIEW");return
        }
        ledger.log("PATTERN_LIVE","BUY40 STOP30 TRAIL56 BTC only; first side to 20c locks; buy cross up 40c NO LIMIT fills wherever ask is; stop actual-fill-10; trail arms actual-fill+16 trail12 sell peak-12; buyback after EVERY sell incl stop, cross UP peak+2 capped 90, no reset to 40; trail/stop on ask; sell floor line-3; buys allowed last 2min; no buy cap; percent=${ledger.selectedPercent()}% per buy; mode=ADAPTIVE phone watch, server stream in position/takeover; 160 contracts max; -10%/+25% daily cutoffs")
        lastFundingCheck=KalshiServerClock.nowMs()+5000L // stagger startup API calls; equity/discovery/arm first
        trace=KalshiLivePriceTrace(ledger.traceDirectory){name,message->ledger.log(name,message)}
        ledger.liveTrace=trace
        // BRTI recorder DISABLED 2026-12-18: it held a second long-lived
        // Vercel function open for the whole session (recorder only, never
        // traded), doubling provisioned-memory burn and exhausting the
        // free quota. Re-enable only on non-metered hosting.
        val brti=KalshiBrtiRecorder(api,checkNotNull(trace),ledger)
        ledger.log("SERVER_CLOCK_SYNC",KalshiServerClock.diagnostic())
        ledger.log("RECORDER_START","contract quotes full 15m, BRTI recorder disabled for hosting usage; 250ms snapshots and one-second samples (no raw quote rows); missed entries checked against official settlement; missing values are blank")
        try {
        while(!stopped()&&(active()||exposure()||dzMarkets.values.any{it.claimed})){ // STOP ends worker no matter what; open position left to settle on Kalshi
            try{
                if(!exposure()&&dzMarkets.values.none{it.claimed}&&!api.canOpenNewPosition()){
                    // Not while a claimed market still awaits settlement:
                    // breaking here would strand its accounting until the
                    // next START's unresolved-position review.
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
                    // Keep draining quotes during cooldown: sleeping here
                    // let frames age ~60s in the queue, so the cross was
                    // stale-skipped after cooldown (live 11:10). Buys/sells
                    // are gated on cooldown in dzBuy/dzSell; a live server
                    // arm is unaffected by the phone's local seal.
                    // Fast buy/sell results must not sit queued for the
                    // whole cooldown: live 2026-12-18 19:30 server buy
                    // filled at 40, sell arm installed ~54s later at
                    // bid 30. Drain events, roll markets, release
                    // expired no-buy claims and maintain the stream
                    // (sell-arm rotation) during cooldown; only REST
                    // calls stay sealed.
                    drainFastEvents()
                    rollMarkets(cooldownNow)
                    maintainLiveStream(cooldownNow)
                    drainFastEvents()
                    if(liveStream!=null&&markets.isNotEmpty())captureDeadZone(waitMs=250L)
                    else sleep(250)
                    continue
                }
                val now=KalshiServerClock.nowMs()
                rollMarkets(now)
                flushMinute(now)
                trace?.market(markets.values.firstOrNull()?.ticker,markets.values.firstOrNull()?.close?.toEpochMilli())
                trace?.policy(ledger.dailyStake(),when{!active()->"STOPPED"; exposure()->"EXPOSURE_PENDING";ledger.dailyCutoffReason()!=null->ledger.dailyCutoffReason()!!;ledger.dailyStake()<KalshiDeadZoneStrategy.MIN_BUDGET_CENTS->"INSUFFICIENT_STAKE";balanceRefreshNeeded->"BALANCE_PENDING";else->"MONITORING"})
                if(!exposure()&&ledger.refreshDailyStake()){
                    // Midnight resets the daily cutoff, not the last verified account balance.
                    if(!balanceRefreshNeeded)wager=ledger.status().wager.takeIf{it>=KalshiDeadZoneStrategy.MIN_BUDGET_CENTS}
                    if(active())ledger.pendingAccounting("TRADING_ACTIVE")
                    ledger.log("DAILY_RESET","Eastern day=${KalshiDeadZoneStrategy.day()} openingBalanceCents=${ledger.liveBalance()}; daily counters/cutoff reset at ET midnight")
                }
                if(!exposure()&&ledger.dailyProfitReached()&&active())ledger.pendingAccounting(ledger.dailyCutoffReason()?:"DAILY_CUTOFF")
                maintainLiveStream(now)
                when{
                    // Review only when actually due (settlement+60s):
                    // taking this branch unconditionally busy-looped and
                    // starved phone-watch polling for the next market
                    // during a disconnect review (live 2026-12-18).
                    reviewMarket!=null && now>=reviewMarket!!.close.toEpochMilli()+60_000L &&
                        now>=nextReviewAt -> reviewLostStream(now)
                    pendingEntry!=null || pendingExit!=null -> recoverAccounting(now)
                    // Only take this branch when a settlement attempt is
                    // actually due; otherwise it monopolizes the loop for
                    // the whole 20s throttle (busy-spin when flat) and
                    // starves quote capture/side-lock observation for the
                    // next market while settlement confirmation lags.
                    (position?.let{now>=it.market.close.toEpochMilli()+60_000L}==true||dzMarkets.values.any{it.claimed&&(now>=it.market.close.toEpochMilli()+60_000L||noBuyClaimReleasable(it.claimed,it.totalBought.signum()==0,it.receipt==null,it.armNoOrder,false,now,it.market.close.toEpochMilli()))}) && pendingEntry==null && pendingExit==null && now-lastSettlement>=20_000L -> checkSettlement(now)
                    // An open position must not wait at the minute boundary for an exit.
                    // Preserve minute entry history when possible, but do not pre-wait six seconds.
                    position!=null && (liveStream==null||sellRetryPollDue(now)) && now>=nextExitPoll && !uncertainExit -> pollPosition(now)
                    // Phone-watch poll first when due: discovery/funding
                    // network calls (up to 18s timeouts) starved it for
                    // minutes live 2026-12-18. Other branches run on
                    // iterations where the poll is not due.
                    active() && markets.isNotEmpty() &&
                        ((liveStream==null&&!serverTakeover&&now-lastPhonePollMs>=400L)||
                         (serverTakeover&&now-lastTakeoverProbeMs>=2_000L)) -> {
                        if(serverTakeover)lastTakeoverProbeMs=now;phoneWatchPoll(now)}
                    !exposure() && balanceRefreshNeeded && now-lastBalanceAttempt>=15000L -> {
                        lastBalanceAttempt=now
                        wager=ledger.checkRisk(api.balance())
                        balanceRefreshNeeded=false
                    }
                    active() && now-lastDiscoveryCheck>=15000L && (markets.size<KalshiDeadZoneStrategy.coins.size||upcoming.isEmpty()) -> {
                        lastDiscoveryCheck=now
                        refreshOneMarket(now)
                    }
                    entryAllowed() && position==null && pendingEntry==null && pendingExit==null && now-lastFundingCheck>=5000L && (liveStream==null||now-streamStartedAtMs>=12000L) &&
                        (ledger.fundingPending()!=null || fundingPlan!=null ||
                         markets.values.any{needsFunding(it)}) -> prepareFunding(now)
                    // Capture while a position is open even if entries are
                    // locked/paused, or the trail exit is never seen.
                    !serverTakeover && active() && liveStream==null && markets.isNotEmpty() -> phoneWatchPoll(now)
                    (active()||position!=null) && liveStream!=null && markets.isNotEmpty() -> captureDeadZone()
                    !exposure() && now-lastDiscoveryCheck>=15000L -> {
                        lastDiscoveryCheck=now
                        refreshOneMarket(now)
                    }
                    else -> {reviewMissedEntries(now);sleep(KalshiDeadZoneStrategy.MONITOR_MS)}
                }
            }catch(ex:Exception){
                if(stopped())break // STOP during backoff/API wait: no retries
                val nowMs=KalshiServerClock.nowMs()
                if(workerErrorStreak==0)workerErrorSince=nowMs
                workerErrorStreak++
                val rateLimited=KalshiPositionSafety.isRateLimited(errorCode(ex))
                if(!rateLimited||workerErrorStreak==1||nowMs-lastWorkerErrorLogMs>=30_000L){
                    lastWorkerErrorLogMs=nowMs
                    ledger.log("PATTERN_WORKER_ERROR","attempt=$workerErrorStreak exposure=${exposure()} "+errorDetail(ex))}
                if(exposure()){
                    wager=null
                    // Phantom review: claim row already accounted and
                    // nothing held/pending. Clear it instead of retrying
                    // a check() that can never pass (live 2026-12-20).
                    val reviewTicker=reviewMarket?.ticker
                    if(ex is IllegalStateException&&phantomReviewClearable(reviewTicker,
                            reviewTicker?.let{runCatching{ledger.hasPatternMarket(it)}.getOrDefault(true)}?:true,
                            position!=null||pendingEntry!=null||pendingExit!=null)){
                        reviewMarket=null;workerErrorStreak=0
                        ledger.pendingAccounting("TRADING_ACTIVE")
                        ledger.log("FAST_STREAM_RESUMED","market=$reviewTicker review claim already accounted; phantom exposure cleared, monitoring resumed")
                        continue
                    }
                    if(temporaryRead(ex)){
                        // Retry with backoff (3s -> 30s cap); never force-stop
                        // the trader for a transient settlement/accounting
                        // check while a position/settlement is pending.
                        alert("Temporary failure with open position; retrying. Check Kalshi if exits are urgent.")
                        sleep(minOf(30_000L,3000L*workerErrorStreak));continue
                    }else{
                        force("PATTERN_WORKER_REVIEW: "+errorDetail(ex))
                    }
                    sleep(3000);continue
                }
                if(KalshiPositionSafety.isRateLimited(errorCode(ex))){
                    // 429 while flat (live 2026-12-18 08:52): cooldown and
                    // retry. The claimed market's accounting settles later;
                    // never force-stop for rate limiting alone.
                    ledger.log("PATTERN_LIVE_SCAN","reason=API_RATE_LIMIT_COOLDOWN")
                    sleep(5000);continue
                }
                // Transient upstream (502/503/504, settlement read): retry
                // with backoff, never lock trading while flat just because
                // a prior settlement is still confirming (live 2026-12-20
                // 02:30 force-stop on HTTP_502 with exposure=false).
                val code=errorCode(ex)
                if(temporaryRead(ex)||code.contains("HTTP_502")||code.contains("HTTP_503")||
                    code.contains("HTTP_504")||code.contains("SETTLEMENT")){
                    ledger.log("WORKER_TRANSIENT_RETRY","code=$code streak=$workerErrorStreak")
                    sleep(minOf(30_000L,2000L*workerErrorStreak));continue
                }
                if(ledger.hasUnresolvedPattern()||code.contains("TRADING_SESSION_")||
                    code.contains("TRADING_PASSWORD_REQUIRED")){force("PATTERN_WORKER_REVIEW");break}
                sleep(1000)
            }
            workerErrorStreak=0
            // While receiving events, the blocking FIFO wakes immediately on a quote.
            if(exposure()||liveStream==null) sleep(50)
        }
        } finally { brti.close();closeLiveStream();flushMinute(KalshiServerClock.nowMs(),true);ledger.liveTrace=null;trace?.close();trace=null }
    }
}
