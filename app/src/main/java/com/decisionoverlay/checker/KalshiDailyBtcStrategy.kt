package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/** Exploratory BTC candidate; only signed checkpoint observations qualify. */
internal object KalshiDailyBtcStrategy {
    const val VERSION = "btc-both-six-minutes-daily30-v3"
    const val RULE_ID = 92
    const val STOP_CENTS = 54
    const val TRAIL_CENTS = 43
    const val TRAIL_ACTIVATION_CENTS = 4
    const val MIN_BUDGET_CENTS = 57L
    val coins = setOf("BTC")
    private val zone = ZoneId.of("America/New_York")
    fun day(now: Instant = Instant.now()) = now.atZone(zone).toLocalDate().toString()
    fun stake(balance:Long):Long {
        require(balance in 0L..9_007_199_254_740_991L)
        return balance*30L/100L
    }
    fun target(close:Instant)=close.minusSeconds(360)
    fun allowed(close:Instant)=target(close).toEpochMilli()%60000L==0L && target(close).atZone(zone).hour in 8..19
    fun match(market:String,close:Instant,q:KalshiPatternCatalog.Quote):KalshiPatternCatalog.Rule? {
        val t=target(close)
        if(KalshiPatternCatalog.coinFor(market)!="BTC"||q.market!=market||!allowed(close)||
            q.observedAt.isBefore(t)||q.observedAt.isAfter(t.plusSeconds(2))||
            q.yesBid>=q.yesAsk)return null
        val side=listOf("YES","NO").singleOrNull { q.ask(it)>=BigDecimal(55)&&q.ask(it)<=BigDecimal(74) } ?: return null
        return KalshiPatternCatalog.Rule(RULE_ID,side=="NO",55,74,0,6,side,8,12,0,STOP_CENTS,TRAIL_CENTS,coins)
    }
    fun exit(bid:BigDecimal,entry:BigDecimal,peak:BigDecimal):String? {
        if(bid.signum()<=0)return null
        if(bid<=entry-BigDecimal(STOP_CENTS))return "stop_loss"
        if(peak>=entry+BigDecimal(TRAIL_ACTIVATION_CENTS)&&bid<=peak-BigDecimal(TRAIL_CENTS))return "trailing_stop"
        return null
    }
}
