package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant

/** Live 90→80 favorite reversal; research catalog remains unchanged. */
internal object Kalshi60LiveStrategy {
    const val VERSION = "four-coin-final-minute-90-80-opposite-v1"
    const val RULE_ID = 91
    const val STOP_CENTS = 5
    const val DEFAULT_TRAIL = STOP_CENTS // compatibility with stored legacy column
    const val FEE_RESERVE_CENTS = 2L
    const val MIN_BUDGET_CENTS = 20L + FEE_RESERVE_CENTS
    fun entryCostCents(ask:BigDecimal):Long {
        require(ask>=BigDecimal(20)&&ask<BigDecimal(100))
        return ask.add(BigDecimal(FEE_RESERVE_CENTS)).setScale(0,java.math.RoundingMode.CEILING).longValueExact()
    }
    val coins = setOf("BTC","ETH","SOL","XRP")
    fun stake(balanceCents:Long):Long {
        require(balanceCents in 0L..9_007_199_254_740_991L)
        return balanceCents*5L/100L
    }
    fun balanceAfterTrade(balanceCents:Long,netPnlCents:Long):Long {
        require(balanceCents>=0)
        return Math.addExact(balanceCents,netPnlCents).coerceAtLeast(0L)
    }
    private fun ordered(prior:KalshiPatternCatalog.Quote,q:KalshiPatternCatalog.Quote):Boolean {
        if(prior.streamId==null&&q.streamId==null)return prior.observedAt.isBefore(q.observedAt)
        return prior.streamId!=null&&prior.streamId==q.streamId&&prior.streamSeq!=null&&q.streamSeq!=null&&
            prior.streamSeq>0&&q.streamSeq>prior.streamSeq&&!prior.observedAt.isAfter(q.observedAt)
    }
    fun matches(market:String,close:Instant,prior:KalshiPatternCatalog.Quote,q:KalshiPatternCatalog.Quote):List<KalshiPatternCatalog.Rule> {
        if(KalshiPatternCatalog.coinFor(market) !in coins || prior.market!=market || q.market!=market ||
            prior.observedAt.isBefore(close.minusSeconds(120)) || !ordered(prior,q) ||
            q.observedAt.isBefore(close.minusSeconds(60)) || !q.observedAt.isBefore(close))return emptyList()
        return listOf("YES","NO").filter{side->
            prior.ask(side)>BigDecimal.ZERO && prior.ask(side)<=BigDecimal(10) &&
                q.ask(side)>=BigDecimal(20) && q.ask(side)<BigDecimal(100)
        }.map{side->KalshiPatternCatalog.Rule(RULE_ID,side=="NO",90,80,2,1,side,0,24,0,STOP_CENTS,0,coins)}
    }
    fun exit(bid:BigDecimal,entry:BigDecimal):String? =
        if(bid.signum()>0 && bid<=entry-BigDecimal(STOP_CENTS)) "stop_loss" else null
}
