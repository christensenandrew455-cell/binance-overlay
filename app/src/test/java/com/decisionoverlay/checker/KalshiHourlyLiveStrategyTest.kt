package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiHourlyLiveStrategyTest {
    @Test fun budgetRecomputedForEveryOrder(){
        val s=KalshiHourlyLiveStrategy
        assertEquals(1000L,s.budget(10000,10000))
        assertEquals(800L,s.budget(8000,8000))
        assertEquals(2000L,s.budget(20000,20000))
        assertEquals(5000L,s.budget(50000,50000))
        assertEquals(5000L,s.budget(99999,99999))
        assertEquals(123L,s.budget(10000,123))
        assertEquals(23,s.count(1000))
        assertEquals(119,s.count(5000))
        assertTrue(s.count(5000)*s.COST_CEILING_CENTS<=5000L)
    }
    @Test fun scorePathRequiresEarlierAnchorAndCurrentUpwardCross(){
        val s=KalshiHourlyLiveStrategy
        assertTrue(s.entries("BTC",listOf(25.0,45.0),0L).isEmpty())
        assertEquals("YES",s.entries("BTC",listOf(30.0,35.0,42.0),0L).single().outcome)
        assertEquals("NO",s.entries("BTC",listOf(70.0,65.0,59.0),0L).single().outcome)
        assertTrue(s.entries("BTC",listOf(30.0,35.0,42.0,44.0),0L).isEmpty())
        assertEquals("YES",s.entries("BTC",listOf(30.0,42.0,23.0,80.0),0L).single().outcome)
    }
    @Test fun scheduleAndFreshness(){
        val s=KalshiHourlyLiveStrategy
        val end=Instant.parse("2026-11-28T23:07:00Z").toEpochMilli()
        val close=Instant.parse("2026-11-28T23:15:00Z").toEpochMilli()
        assertTrue("BTC" in s.coinsAt(end))
        assertFalse("BNB" in s.coinsAt(end))
        assertFalse("NEAR" in s.coinsAt(end))
        assertTrue(s.validSignal(end,end+30000,close))
        assertFalse(s.validSignal(end,end+30001,close))
        assertFalse(s.validSignal(close-14*60000,close-14*60000,close))
        assertFalse(s.validSignal(close,close,close))
    }
    @Test fun livePrefixMatchesHistoricalPath(){
        val scores=listOf(30.0,35.0,42.0,23.0,80.0,65.0,59.0,50.0)
        val close=Instant.parse("2026-11-28T23:15:00Z").epochSecond
        val market=Kalshi40Research.Market(9599,true,scores.mapIndexed{i,v->
            Kalshi40Research.Quote(14-i,v,v,v,v,v,v,v,v)
        })
        val historical=BinanceFullTimingResearch.events(market,close).filter{it.key.pattern==30&&it.key.mode==2&&it.key.delay==13}
        for(elapsed in 1..scores.size){
            val actual=KalshiHourlyLiveStrategy.entries("BTC",scores.take(elapsed),(close-(15-elapsed)*60)*1000)
            val expected=historical.filter{it.key.elapsed==elapsed}.map{if(it.key.yes)"YES" else "NO"}
            assertEquals(expected,actual.map{it.outcome})
        }
    }
}
