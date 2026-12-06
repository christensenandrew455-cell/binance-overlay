package com.decisionoverlay.checker
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class KalshiRecentBacktestTest {
    private val m=KalshiRecentBacktest
    private fun c(o:Double,l:Double,h:Double,e:Double)=KalshiRecentBacktest.Ohlc(o,l,h,e)
    @Test fun windowHasTwelveCompletedIntervals(){
        val close=m.closes(Instant.parse("2026-12-06T00:05:00Z"))
        assertEquals(12,(close.last-close.first).toInt()/900+1)
        assertEquals(Instant.parse("2026-12-06T00:00:00Z").epochSecond,close.last)
    }
    @Test fun classifyWithoutInventingIntraminuteOrder(){
        assertEquals(KalshiRecentBacktest.Match.ORDERED_CANDIDATE,m.classify(c(9.0,8.0,12.0,11.0),c(11.0,11.0,25.0,15.0)))
        assertEquals(KalshiRecentBacktest.Match.AMBIGUOUS_CANDIDATE,m.classify(c(14.0,12.0,17.0,16.0),c(16.0,8.0,25.0,15.0)))
        assertEquals(KalshiRecentBacktest.Match.NO_MATCH,m.classify(c(9.0,8.0,12.0,11.0),c(11.0,10.0,19.0,15.0)))
        assertEquals(KalshiRecentBacktest.Match.INCOMPLETE,m.classify(null,c(10.0,9.0,25.0,15.0)))
        assertEquals(KalshiRecentBacktest.Match.INCOMPLETE,m.classify(c(9.0,8.0,12.0,11.0),c(10.0,9.0,100.0,15.0)))
    }
    @Test fun missingMarketsAreNotZeroSignals(){
        val text=m.report(900L,10800L,emptyList())
        assertTrue(text.contains("Markets: 48"))
        assertTrue(text.contains("Markets with incomplete side data: 48"))
    }
}
