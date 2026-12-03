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
    private val settled:(String,Long)->Unit
) {
    private val catalog=KalshiPatternCatalog
    private val markets=linkedMapOf<String,KalshiPhoneApi.PatternMarket>()
    private val history=HashMap<String,MutableMap<Int,KalshiPhoneApi.PatternSample>>()
    private val discovered=HashMap<String,Long>()
    private var lastMinute=Long.MIN_VALUE
    private var lastRisk=0L
    private var wager:Long?=null
    private var lastSettlement=0L
    private data class Position(
        val market:KalshiPhoneApi.PatternMarket,val rule:KalshiPatternCatalog.Rule,
        val receipt:KalshiPhoneApi.PatternReceipt,val exit:KalshiPatternCatalog.PaperPosition,
        var remaining:BigDecimal,var attempt:Int=0,var exitReason:String?=null
    )
    private var position:Position?=null
    private fun active()=!stopped() && ledger.status().active && !ledger.status().locked
    private fun errorCode(ex:Exception)=ex.message.orEmpty().take(120)
    private fun force(reason:String){ledger.forceStop(reason);wager=null}
    private fun sleep(ms:Long){try{Thread.sleep(ms)}catch(_:InterruptedException){throw IllegalStateException("WORKER_INTERRUPTED")}}
    private fun refreshOneMarket(now:Long){
        val instant=Instant.ofEpochMilli(now)
        markets.entries.removeAll{!instant.isBefore(it.value.close)}
        history.keys.retainAll(markets.values.map{it.ticker}.toSet())
        val coin=catalog.monitoredCoins.sorted().firstOrNull{
            it !in markets && now-(discovered[it]?:0L)>=15_000L
        } ?: return
        discovered[coin]=now
        val m=api.patternCurrentMarket(coin)
        if(m!=null && Instant.now().isBefore(m.close)){
            markets[coin]=m
            ledger.log("PATTERN_WATCH","coin=$coin market=${m.ticker} close=${m.close}")
        }
    }
    private fun fill(receipt:KalshiPhoneApi.PatternReceipt):KalshiPhoneApi.PatternFill {
        if(receipt.filled.signum()==0)return KalshiPhoneApi.PatternFill(BigDecimal.ZERO,0,0)
        // The order has already been submitted. Only retry the read, never the order.
        var last:Exception?=null
        repeat(4){
            try{return api.patternFills(receipt)}
            catch(e:Exception){
                last=e
                if(KalshiPhoneApi.inRateLimitCooldown())throw e
                sleep(1000)
            }
        }
        throw IllegalStateException("PATTERN_FILL_RECONCILIATION_FAILED",last)
    }
    private fun finish(p:Position,settlementMicros:Long){
        val pnl=ledger.patternFinish(p.market.ticker,settlementMicros)
        position=null
        wager=null;lastRisk=0L
        settled(p.market.ticker,pnl)
    }
    private fun checkSettlement(now:Long){
        val p=position?:return
        if(now<p.market.close.toEpochMilli()||now-lastSettlement<20_000L)return
        lastSettlement=now
        val market=api.patternStatus(p.market.ticker)
        val status=market.optString("status").lowercase()
        val result=market.optString("result").lowercase()
        if(status !in setOf("settled","finalized"))return
        if(result !in setOf("yes","no")){force("PATTERN_SETTLEMENT_REVIEW");return}
        val paid=if(result==p.rule.side.lowercase())p.remaining.movePointRight(6).longValueExact() else 0L
        finish(p,paid)
    }
    private fun managePosition(q:KalshiPhoneApi.PatternSample){
        val p=position?:return
        if(q.quote.market!=p.market.ticker || !q.quote.observedAt.isBefore(p.market.close)||!active())return
        val reason=p.exitReason ?: p.exit.observe(q.quote) ?: return
        p.exitReason=reason
        if(!active())return
        p.attempt++
        ledger.patternExitPending(p.market.ticker,reason)
        try {
            val receipt=api.patternSell(p.receipt,q,p.attempt)
            ledger.log("PATTERN_EXIT_RECEIPT","market=${p.market.ticker} order=${receipt.orderId} filled=${receipt.filled}")
            val f=fill(receipt)
            val remaining=p.remaining.subtract(f.quantity)
            require(remaining.signum()>=0)
            ledger.patternExitApplied(p.market.ticker,receipt,f,remaining)
            p.remaining=remaining
            if(remaining.signum()==0)finish(p,0)
        } catch(ex:Exception){
            // Never resend an uncertain exit. Even a partial fill must be reconciled first.
            force("PATTERN_EXIT_REVIEW: "+errorCode(ex))
        }
    }
    private fun enter(m:KalshiPhoneApi.PatternMarket,rule:KalshiPatternCatalog.Rule,
                      prior:KalshiPhoneApi.PatternSample,entry:KalshiPhoneApi.PatternSample){
        if(!active()||position!=null||wager==null||System.currentTimeMillis()-lastRisk>45_000L)return
        if(System.currentTimeMillis()-entry.quote.observedAt.toEpochMilli() !in 0L..6000L)return
        val state=ledger.status()
        if(!ledger.claimPattern(m.ticker,rule))return
        try {
            if(!active()){ledger.patternNoFill(m.ticker,"STOPPED_BEFORE_SEND");return}
            val receipt=api.patternBuy(rule,prior,entry,state.anchor,state.wager)
            ledger.log("PATTERN_ENTRY_RECEIPT","market=${m.ticker} order=${receipt.orderId} filled=${receipt.filled}")
            if(receipt.filled.signum()==0){ledger.patternNoFill(m.ticker,"IOC_NO_FILL");return}
            val f=fill(receipt)
            val cents=BigDecimal(f.notionalMicros).movePointLeft(4).divide(f.quantity,8,RoundingMode.HALF_UP)
            require(cents>BigDecimal.ZERO && cents<BigDecimal(100))
            ledger.patternOpen(m.ticker,receipt,f)
            position=Position(m,rule,receipt,catalogPosition(rule,m.ticker,cents),f.quantity)
            wager=null;lastRisk=0L
        } catch(ex:Exception){
            val code=errorCode(ex)
            val definite=code in setOf("HTTP_409_PATTERN_QUOTE_STALE","HTTP_409_PATTERN_NOT_MATCHED",
                "HTTP_409_PATTERN_BUDGET_UNAVAILABLE","HTTP_409_PATTERN_EXECUTION_DISABLED",
                "HTTP_409_OPEN_POSITION_EXISTS","HTTP_409_PATTERN_DRAWDOWN_LOCK")
            if(definite){
                ledger.patternNoFill(m.ticker,code)
                if(code in setOf("HTTP_409_OPEN_POSITION_EXISTS","HTTP_409_PATTERN_DRAWDOWN_LOCK","HTTP_409_PATTERN_EXECUTION_DISABLED"))
                    force(code)
            } else force("PATTERN_ENTRY_REVIEW: "+code)
        }
    }
    private fun catalogPosition(rule:KalshiPatternCatalog.Rule,ticker:String,cents:BigDecimal)=
        KalshiPatternCatalog.PaperPosition(rule,ticker,cents)
    private fun capture(){
        val list=markets.values.filter{Instant.now().isBefore(it.close)}
        if(list.isEmpty())return
        val samples=api.patternSamples(list)
        val candidates=mutableListOf<Triple<KalshiPhoneApi.PatternMarket,KalshiPatternCatalog.Rule,KalshiPhoneApi.PatternSample>>()
        for(s in samples){
            val m=list.singleOrNull{it.ticker==s.quote.market}?:continue
            val elapsed=m.close.toEpochMilli()-s.quote.observedAt.toEpochMilli()
            val left=((elapsed+59_999L)/60_000L).toInt()
            if(left !in 1..15)continue
            val target=m.close.minusSeconds(left*60L)
            if(s.quote.observedAt.isBefore(target)||s.quote.observedAt.isAfter(target.plusSeconds(2)))continue
            val h=history.getOrPut(m.ticker){HashMap()}
            if(h.putIfAbsent(left,s)!=null)continue
            if(position?.market?.ticker==m.ticker){managePosition(s);continue}
            if(position!=null||ledger.hasPatternMarket(m.ticker)||ledger.hasMarket(m.ticker))continue
            val matches=catalog.matches(m.ticker,m.close,s.quote.observedAt,h.mapValues{it.value.quote})
            for(r in matches)candidates.add(Triple(m,r,s))
        }
        if(position!=null||!active())return
        // Deterministic tie break, no stacking simultaneous 30% trades.
        val choice=candidates.sortedWith(compareBy<Triple<KalshiPhoneApi.PatternMarket,KalshiPatternCatalog.Rule,KalshiPhoneApi.PatternSample>>
            {it.second.id}.thenBy{it.second.mirrored}.thenBy{it.first.ticker}).firstOrNull()?:return
        val (m,r,s)=choice
        val prior=history[m.ticker]?.get(r.left+r.duration)?:return
        ledger.log("PATTERN_SIGNAL","market=${m.ticker} rule=${r.id} mirrored=${r.mirrored} side=${r.side}")
        enter(m,r,prior,s)
    }
    fun run(){
        if(ledger.hasUnresolvedPattern()||ledger.pending().isNotEmpty()){
            force("UNRESOLVED_POSITION_REVIEW");return
        }
        ledger.log("PATTERN_LIVE","24-hour monitor; one open position; strategy-specific entry minutes")
        while(active()){
            try{
                if(KalshiPhoneApi.inRateLimitCooldown()){sleep(1000);continue}
                val now=System.currentTimeMillis()
                val minute=now/60_000L
                val phase=now%60_000L
                when{
                    phase<=1200L && lastMinute!=minute -> {lastMinute=minute;capture()}
                    phase in 8000L..47000L && (lastRisk==0L||now-lastRisk>=25_000L) -> {
                        wager=ledger.checkRisk(api.balance())
                        lastRisk=System.currentTimeMillis()
                    }
                    phase in 3000L..49000L && position?.let{now>=it.market.close.toEpochMilli()}==true -> checkSettlement(now)
                    phase in 3000L..49000L -> refreshOneMarket(now)
                }
            }catch(ex:Exception){
                ledger.log("PATTERN_WORKER_ERROR",errorCode(ex))
                if(ledger.hasUnresolvedPattern()||errorCode(ex).contains("TRADING_SESSION_")||
                    errorCode(ex).contains("TRADING_PASSWORD_REQUIRED")){force("PATTERN_WORKER_REVIEW");break}
                sleep(1000)
            }
            sleep(100)
        }
    }
}
