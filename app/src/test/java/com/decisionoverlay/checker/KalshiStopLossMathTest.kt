package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiStopLossMathTest {
    private fun p(s:String)=BigDecimal(s)
    @Test fun stopUsesObservedBidNotThresholdAndCountsRecoveries(){
        val t=KalshiStopLossMath.Trade(p("0.60"),true,listOf(p("0.55"),p("0.43"),p("0.90")),0)
        assertEquals(p("0.43"),KalshiStopLossMath.exit(t,20).price)
        assertEquals(p("1"),KalshiStopLossMath.exit(t,0).price)
        val stats=KalshiStopLossMath.Stats(20);stats.add(t)
        assertEquals(1,stats.winnersStopped)
        assertEquals(-21.0,stats.net,0.001)
    }
    @Test fun zeroBidIsNotAFill(){
        val t=KalshiStopLossMath.Trade(p("0.60"),false,listOf(p("0.00")),0)
        assertFalse(KalshiStopLossMath.exit(t,20).stopped)
        assertEquals(p("0"),KalshiStopLossMath.exit(t,20).price)
    }
    @Test fun sameLiveTriggerAndAllowedMinute(){
        val close=Instant.parse("2026-11-30T15:15:00Z").epochSecond
        val quotes=listOf(
            KalshiStopLossMath.Quote(close-840,p("0.48"),p("0.50")),
            KalshiStopLossMath.Quote(close-780,p("0.53"),p("0.55")),
            KalshiStopLossMath.Quote(close-720,p("0.58"),p("0.60")),
            KalshiStopLossMath.Quote(close-660,p("0.45"),p("0.48")))
        val t=KalshiStopLossMath.trade(close,quotes,true)!!
        assertEquals(p("0.60"),t.entry)
        assertEquals(listOf(p("0.45")),t.laterBids)
        assertTrue(t.won)
        assertNull(KalshiStopLossMath.trade(close,quotes.drop(1),true))
    }
}
