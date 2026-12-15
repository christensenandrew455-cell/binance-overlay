package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/** Executable-quote translation of the simulated BTC 85c settlement strategy.
 * Only an actual fresh 85c ask qualifies. No synthetic fills or momentum filter. */
internal object KalshiAdaptiveBtcStrategy {
    const val VERSION = "btc-85-settlement-7pct-et-cutoffs-v2"
    const val RULE_ID = 94
    const val LOOKBACK_MS = 240_000L
    const val HISTORY_WINDOW_MS = 360_000L
    const val PRIOR_MAX_AGE_MS = 10_000L
    const val MONITOR_MS = 250L
    const val MIN_BUDGET_CENTS = 87L
    const val MAX_CONTRACTS = 100
    const val ALLOCATION_PERCENT = 7L
    const val LOSS_PERCENT = 10
    const val PROFIT_PERCENT = 25
    val coins = setOf("BTC")
    private val zone = ZoneId.of("America/New_York")
    fun day(now:Instant = Instant.now()) = now.atZone(zone).toLocalDate().toString()
    fun stake(balance:Long):Long {
        val cents=balance.coerceAtLeast(0L)
        return (cents/100L*ALLOCATION_PERCENT+(cents%100L)*ALLOCATION_PERCENT/100L).coerceAtMost(MIN_BUDGET_CENTS*MAX_CONTRACTS)
    }
    fun cutoff(opening:Long,net:Long):String? {
        if(opening<=0)return null
        val loss=opening/10L + if(opening%10L==0L)0L else 1L
        val profit=opening/4L + if(opening%4L==0L)0L else 1L
        return when {
            net<=-loss -> "DAILY_LOSS_CUTOFF"
            net>=profit -> "DAILY_PROFIT_CUTOFF"
            else -> null
        }
    }
    fun targetReached(opening:Long,balance:Long):Boolean = cutoff(opening,balance-opening)=="DAILY_PROFIT_CUTOFF"
    fun match(market:String,close:Instant,prior:KalshiPatternCatalog.Quote,q:KalshiPatternCatalog.Quote):KalshiPatternCatalog.Rule? {
        val left=close.toEpochMilli()-q.observedAt.toEpochMilli()
        if(KalshiPatternCatalog.coinFor(market)!="BTC"||q.market!=market||prior.market!=market||
            left !in 1L..LOOKBACK_MS)return null
        val side=listOf("YES","NO").singleOrNull{q.ask(it).compareTo(BigDecimal(85))==0}?:return null
        return KalshiPatternCatalog.Rule(RULE_ID,side=="NO",85,85,0,4,side,0,24,0,0,0,coins)
    }
    @Suppress("UNUSED_PARAMETER")
    fun exit(bid:BigDecimal):String? = null
}
