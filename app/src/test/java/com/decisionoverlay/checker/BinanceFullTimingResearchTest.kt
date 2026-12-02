package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class BinanceFullTimingResearchTest {
    private val end=Instant.parse("2026-12-01T17:15:00Z").epochSecond
    private fun market(vararg scores:Double):Kalshi40Research.Market =
        Kalshi40Research.Market(9599,true,scores.mapIndexed{i,s->
            Kalshi40Research.Quote(14-i,s,s,s,s,s,s,s,s)
        })
    @Test fun thresholdsAreStrictAndFrequencyUsesAllDays(){
        assertFalse(BinanceFullTimingResearch.qualifies(29,29))
        assertFalse(BinanceFullTimingResearch.qualifies(30,18))
        assertTrue(BinanceFullTimingResearch.qualifies(30,19))
    }
    @Test fun exactDurationAndEntryMinuteAreIndependent(){
        val events=BinanceFullTimingResearch.events(market(30.0,35.0,42.0),end)
        val exact=events.single{it.key.yes && it.key.pattern==30 && it.key.mode==1}
        assertEquals(3,exact.key.elapsed)
        assertEquals(2,exact.key.delay)
        assertEquals(12,exact.key.hour)
        assertTrue(exact.won)
        val limits=events.filter{it.key.yes && it.key.pattern==30 && it.key.mode==2}
        assertEquals((2..13).toList(),limits.map{it.key.delay})
    }
    @Test fun fallingPathAndComplementarySide(){
        val e=BinanceFullTimingResearch.events(market(50.0,45.0,39.0),end)
        assertTrue(e.any{it.key.yes && it.key.pattern==50 && it.key.mode==1 && it.key.delay==2})
        val no=BinanceFullTimingResearch.events(market(70.0,65.0,59.0),end)
        assertTrue(no.any{!it.key.yes && it.key.pattern==30 && it.key.mode==1 && !it.won})
    }
    @Test fun sameCandleCannotEstablishBothAnchorAndEntry(){
        val e=BinanceFullTimingResearch.events(market(25.0,45.0),end)
        assertFalse(e.any{it.key.yes && it.key.pattern==30})
        assertTrue(e.any{it.key.yes && it.key.pattern==0 && it.key.elapsed==2})
    }

    @Test fun frozenScheduleAndFees(){
        val s=BinanceFullTimingResearch.hourlySchedule
        assertEquals(131,s.values.sumOf{it.size})
        assertEquals(setOf(9,10,11,21),s.getValue("BNB"))
        assertFalse(10 in s.getValue("SOL"))
        assertTrue(s.getValue("NEAR").isEmpty())
        assertEquals(39L,BinanceFullTimingResearch.feeCents(23,40))
    }
    @Test fun stopUsesLaterObservedScoreNotThresholdAndCanCutWinner(){
        val m=market(30.0,35.0,42.0,23.7,80.0)
        val entries=BinanceFullTimingResearch.events(m,end).filter{it.key.yes && it.key.pattern==30 && it.key.mode==2 && it.key.delay==13}
        assertEquals(listOf(3,5),entries.map{it.key.elapsed})
        val e=entries.first()
        assertEquals(BinanceFullTimingResearch.Exit(100,false),BinanceFullTimingResearch.stopExit(m,entries.last(),30))
        assertEquals(BinanceFullTimingResearch.Exit(100,false),BinanceFullTimingResearch.stopExit(m,e,0))
        assertEquals(BinanceFullTimingResearch.Exit(23,true),BinanceFullTimingResearch.stopExit(m,e,30))
        assertEquals(BinanceFullTimingResearch.Exit(100,false),BinanceFullTimingResearch.stopExit(m,e,20))
    }
}
