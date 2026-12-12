package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset

/** BTC opposite-side continuation. Prices are cents; trade-print backtest
 * translated to executable two-sided book observations, not presumed fills. */
internal object KalshiAdaptiveBtcStrategy {
    const val VERSION = "btc-opposite70-daily30-target5-tp60-v3"
    const val RULE_ID = 93
    const val LOOKBACK_MS = 180_000L
    const val HISTORY_WINDOW_MS = 360_000L
    const val PRIOR_MAX_AGE_MS = 10_000L
    const val MONITOR_MS = 250L
    const val MIN_BUDGET_CENTS = 29L
    val coins = setOf("BTC")
    fun day(now:Instant = Instant.now()) = now.atZone(ZoneOffset.UTC).toLocalDate().toString()
    fun stake(opening:Long):Long = KalshiDailyBtcStrategy.stake(opening)
    fun targetReached(opening:Long,balance:Long):Boolean =
        opening>0 && balance>=opening+(opening+19L)/20L
    // Round the maximum daily loss down, not up. Budgeting the entire
    // purchase cost protects against a completely worthless settlement.
    fun lossFloor(opening:Long):Long = opening-opening/10L
    fun lossReached(opening:Long,balance:Long):Boolean =
        opening>0 && balance<=lossFloor(opening)
    fun riskBudget(opening:Long,balance:Long,anchor:Long):Long {
        if(opening<=0||balance<=0||anchor<=0)return 0L
        val floor=maxOf(lossFloor(opening),(anchor+1L)/2L)
        return minOf(stake(opening),(balance-floor).coerceAtLeast(0L))
    }
    private fun twoSided(q:KalshiPatternCatalog.Quote) =
        q.yesBid>BigDecimal.ZERO && q.yesAsk<BigDecimal(100) && q.yesBid<q.yesAsk
    private fun mid(q:KalshiPatternCatalog.Quote,side:String):BigDecimal {
        val yes=q.yesBid.add(q.yesAsk).divide(BigDecimal(2))
        return if(side=="YES")yes else BigDecimal(100)-yes
    }
    fun match(market:String,close:Instant,prior:KalshiPatternCatalog.Quote,q:KalshiPatternCatalog.Quote):KalshiPatternCatalog.Rule? {
        val age=q.observedAt.toEpochMilli()-prior.observedAt.toEpochMilli()
        val left=close.toEpochMilli()-q.observedAt.toEpochMilli()
        if(KalshiPatternCatalog.coinFor(market)!="BTC"||prior.market!=market||q.market!=market||
            left !in 1L..LOOKBACK_MS||age !in LOOKBACK_MS..(LOOKBACK_MS+PRIOR_MAX_AGE_MS)||
            !twoSided(prior)||!twoSided(q))return null
        val original=listOf("YES","NO").singleOrNull{side->
            val price=mid(q,side)
            price.compareTo(BigDecimal(70))==0&&mid(prior,side)-price>=BigDecimal(10)
        }?:return null
        val side=if(original=="YES")"NO" else "YES"
        return KalshiPatternCatalog.Rule(RULE_ID,side=="NO",80,70,3,3,side,0,24,0,0,0,coins)
    }
    fun exit(bid:BigDecimal):String? = when {
        bid>=BigDecimal(60)->"take_profit"
        bid>BigDecimal.ZERO && bid<=BigDecimal(10)->"stop_loss"
        else->null
    }
}
