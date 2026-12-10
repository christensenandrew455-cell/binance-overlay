package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant

/** Experimental rule #93. Actual traded prices, one-cent execution cap, settlement only. */
internal object KalshiBtcMomentumStrategy {
    const val VERSION="btc-momentum-1m-15m-v1"
    const val RULE_ID=93
    const val MAX_CONTRACTS=10
    fun target(close:Instant,now:Long):Long? {
        val t=now/60000L*60000L
        return t.takeIf { now-t in 1000L..5000L && close.toEpochMilli()-t in setOf(420000L,480000L,540000L,600000L) }
    }
    fun match(ticker:String,close:Instant,previousTicker:String,previousClose:Instant,target:Long,
              quote:KalshiPatternCatalog.Quote,current:Int,prior:Int,previous:Int):KalshiPatternCatalog.Rule? {
        if(KalshiPatternCatalog.coinFor(ticker)!="BTC"||KalshiPatternCatalog.coinFor(previousTicker)!="BTC"||
            ticker==previousTicker||previousClose!=close.minusSeconds(900)||close.toEpochMilli()%900000L!=0L||
            target%60000L!=0L||close.toEpochMilli()-target !in setOf(420000L,480000L,540000L,600000L)||
            quote.market!=ticker||quote.observedAt.toEpochMilli()-target !in 1000L..6000L||
            quote.yesBid<=BigDecimal.ZERO||quote.yesAsk>=BigDecimal(100)||quote.yesBid>=quote.yesAsk||
            listOf(current,prior,previous).any{it !in 1..9999})return null
        for(side in listOf("YES","NO")){
            val signal=if(side=="YES")current else 10000-current
            val a=if(side=="YES")prior else 10000-prior
            val b=if(side=="YES")previous else 10000-previous
            if(signal !in 2000..3999||a-signal<1000||b-signal<1000)continue
            val ask=quote.ask(side)
            if(ask<BigDecimal(20)||ask>BigDecimal(minOf(signal+100,4000)).movePointLeft(2))continue
            return KalshiPatternCatalog.Rule(RULE_ID,side=="NO",0,0,1,((close.toEpochMilli()-target)/60000L).toInt(),
                side,0,24,0,0,0,setOf("BTC"))
        }
        return null
    }
}
