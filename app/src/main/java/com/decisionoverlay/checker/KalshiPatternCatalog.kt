package com.decisionoverlay.checker

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId

/** Research-only catalog. Positive historical P/L at 100 contracts is NOT proof of an edge.
 * Do not call an order endpoint from this component. Each quote is for the same market.
 */
internal object KalshiPatternCatalog {
    private val ET = ZoneId.of("America/New_York")
    private val ALL = "BTC ETH SOL XRP DOGE BNB HYPE NEAR ZEC"
    data class Rule(val id:Int, val mirrored:Boolean, val from:Int, val to:Int,
        val duration:Int, val left:Int, val side:String, val hour:Int, val width:Int,
        val tp:Int, val sl:Int, val trail:Int, val coins:Set<String>)
    private fun coins(s:String)=s.split(" ").toSet()
    private fun rule(id:Int, from:Int, to:Int, duration:Int, left:Int, side:String,
        tp:Int=0, sl:Int=0, trail:Int=0, hour:Int=0, width:Int=24,
        original:String, mirror:String):List<Rule> {
        val base=Rule(id,false,from,to,duration,left,side,hour,width,tp,sl,trail,coins(original))
        return listOf(base,base.copy(mirrored=true,from=100-from,to=100-to,
            side=if(side=="YES") "NO" else "YES",coins=coins(mirror)))
    }
    val rules=listOf(
        rule(1,70,50,3,9,"NO",tp=40,original=ALL,mirror="BTC ETH SOL HYPE"),
        rule(2,50,60,10,3,"NO",trail=30,original="BTC ETH XRP DOGE BNB HYPE ZEC",mirror="SOL XRP HYPE"),
        rule(3,40,30,9,4,"YES",trail=20,original="BTC SOL XRP DOGE HYPE NEAR ZEC",mirror="BTC HYPE NEAR ZEC"),
        rule(4,50,70,4,9,"NO",sl=15,trail=30,original="BTC ETH SOL XRP BNB HYPE NEAR ZEC",mirror="ETH DOGE"),
        rule(5,50,60,1,13,"NO",hour=15,width=1,original="BTC SOL XRP DOGE BNB HYPE NEAR ZEC",mirror="BTC SOL DOGE HYPE ZEC"),
        rule(6,40,50,2,12,"YES",hour=7,width=1,original="BTC ETH SOL DOGE BNB NEAR ZEC",mirror="SOL XRP HYPE NEAR ZEC"),
        rule(7,30,10,6,8,"NO",trail=15,original=ALL,mirror="ETH SOL DOGE HYPE ZEC"),
        rule(8,50,60,1,13,"NO",tp=30,hour=4,width=4,original="BTC ETH XRP DOGE BNB HYPE NEAR",mirror="BTC HYPE ZEC"),
        rule(9,60,70,2,11,"NO",tp=60,trail=15,hour=12,width=4,original="BTC ETH SOL XRP DOGE HYPE NEAR ZEC",mirror="DOGE"),
        rule(10,80,90,4,3,"YES",sl=20,original="BTC ETH SOL XRP DOGE BNB HYPE ZEC",mirror="SOL XRP HYPE ZEC")
    ).flatten()
    // Versioned live schedule contract. The old BTC-only schedule is not a fallback.
    const val SCHEDULE_VERSION = "coin-pattern-hours-v2"
    const val SCHEDULE_LABEL = "24h monitoring · entries by strategy (Eastern Time)"
    val monitoredCoins: Set<String> = rules.flatMap { it.coins }.toSet()
    fun coinFor(market:String):String? {
        val series=market.substringBefore("-")
        if(!market.contains("-") || market.substringAfter("-").isEmpty()) return null
        return monitoredCoins.firstOrNull { series=="KX${it}15M" }
    }
    fun eligibleRules(market:String, close:Instant, now:Instant):List<Rule> {
        val coin=coinFor(market) ?: return emptyList()
        if(now.isBefore(close.minusSeconds(900)) || !now.isBefore(close)) return emptyList()
        return rules.filter { r ->
            val target=close.minusSeconds(r.left*60L)
            val hour=target.atZone(ET).hour
            coin in r.coins && hour in r.hour until (r.hour+r.width) &&
                !now.isBefore(target) && !now.isAfter(target.plusSeconds(2))
        }
    }

    private val HUNDRED=BigDecimal(100)
    data class Quote(val market:String,val observedAt:Instant,val yesBid:BigDecimal,val yesAsk:BigDecimal,
                     val streamId:String?=null,val streamSeq:Long?=null) {
        init { require(yesBid>=BigDecimal.ZERO && yesBid<=yesAsk && yesAsk<=BigDecimal(100)) }
        fun band():Int= yesBid.add(yesAsk).divide(BigDecimal(2)).add(BigDecimal(5))
            .divide(BigDecimal(10),0,RoundingMode.FLOOR).toInt()*10
        // NO bid = 100 - YES ask; NO ask = 100 - YES bid. An unknown side
        // must fail loudly, never silently invert to NO.
        fun bid(side:String):BigDecimal{require(side=="YES"||side=="NO"){"INVALID_SIDE $side"}
            return if(side=="YES") yesBid else HUNDRED.subtract(yesAsk)}
        fun ask(side:String):BigDecimal{require(side=="YES"||side=="NO"){"INVALID_SIDE $side"}
            return if(side=="YES") yesAsk else HUNDRED.subtract(yesBid)}
    }
    /** Only samples observed at the minute boundary (up to 2s later), no backfill,
     * no mixing market tickers, no future observations. Missing samples skip the rule.
     * Live collection latency is an approximation to the historical candle boundary.
     */
    fun matches(market:String, close:Instant, now:Instant, snapshots:Map<Int,Quote>):List<Rule> {
         fun get(left:Int):Quote? {
            val target=close.minusSeconds(left*60L)
            val q=snapshots[left] ?: return null
            return q.takeIf { it.market==market && !it.observedAt.isBefore(target) &&
                !it.observedAt.isAfter(target.plusSeconds(2)) && !it.observedAt.isAfter(now) }
        }
        return eligibleRules(market,close,now).filter { r ->
            val previous=get(r.left+r.duration) ?: return@filter false
            val current=get(r.left) ?: return@filter false
            val ask=current.ask(r.side)
            previous.band()==r.from && current.band()==r.to && ask>BigDecimal.ZERO && ask<HUNDRED
        }
    }
    /** Early exit signal, not a fill. Caller must use an actual entry fill, persist
     * peak and position state, prevent duplicate exits and reconcile actual fills. */
    class PaperPosition(val rule:Rule,val market:String,val entry:BigDecimal) {
        init { require(entry>BigDecimal.ZERO && entry<HUNDRED) }
        var peak:BigDecimal=entry
            private set
        fun observe(q:Quote):String? {
            require(q.market==market)
            val bid=q.bid(rule.side)
            peak=maxOf(peak,bid)
            if(rule.id==KalshiDeadZoneStrategy.RULE_ID) return null // worker state machine owns exits
            if(bid<=BigDecimal.ZERO) return null
            return when {
                rule.tp>0 && bid>=entry+BigDecimal(rule.tp) -> "take_profit"
                rule.sl>0 && bid<=entry-BigDecimal(rule.sl) -> "stop_loss"
                rule.trail>0 && bid<=peak-BigDecimal(rule.trail) -> "trailing_stop"
                else -> null
            }
        }
    }
}
