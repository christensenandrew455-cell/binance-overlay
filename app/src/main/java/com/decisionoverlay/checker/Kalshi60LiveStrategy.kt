package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant

/** Live-only BTC rule; research catalog and historical tests remain separate. */
internal object Kalshi60LiveStrategy {
    const val VERSION = "btc-last-three-59-61-v2"
    const val RULE_ID = 60
    const val DEFAULT_TRAIL = 5
    fun stake(balanceCents:Long):Long {
        require(balanceCents in 0L..9_007_199_254_740_991L)
        return balanceCents*30L/100L
    }
    fun balanceAfterTrade(balanceCents:Long,netPnlCents:Long):Long {
        require(balanceCents>=0)
        return Math.addExact(balanceCents,netPnlCents).coerceAtLeast(0L)
    }
    fun matches(market:String, close:Instant, q:KalshiPatternCatalog.Quote, trail:Int):List<KalshiPatternCatalog.Rule> {
        require(trail in 1..30)
        if(KalshiPatternCatalog.coinFor(market)!="BTC" || q.market!=market ||
            q.observedAt.isBefore(close.minusSeconds(180)) || !q.observedAt.isBefore(close)) return emptyList()
        return listOf("YES","NO").filter{q.ask(it)>=BigDecimal(59) && q.ask(it)<=BigDecimal(61)}.map{side->
            KalshiPatternCatalog.Rule(RULE_ID,side=="NO",60,60,0,3,side,0,24,0,40,trail,setOf("BTC"))
        }
    }
    fun exit(bid:BigDecimal, peak:BigDecimal, trail:Int):String? = when {
        bid.signum()<=0 -> null // No executable bid.
        bid<=BigDecimal(40) -> "stop_loss"
        peak>=BigDecimal(70) && bid<=peak-BigDecimal(trail) -> "trailing_stop"
        else -> null
    }
}
