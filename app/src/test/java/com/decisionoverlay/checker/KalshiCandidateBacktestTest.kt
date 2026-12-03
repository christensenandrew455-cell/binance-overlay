package com.decisionoverlay.checker

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class KalshiCandidateBacktestTest{
    private val close=Instant.parse("2026-12-02T20:15:00Z").epochSecond
    private fun near(at:Long,win:Boolean):KalshiCandidateBacktest.Signal{
        val q=KalshiCandidateBacktest.Quote(79.0,81.0)
        val m=KalshiCandidateBacktest.Market("NEAR",at,at+10,!win,mapOf(12 to q,11 to q))
        return checkNotNull(KalshiCandidateBacktest.signal(m))
    }
    @Test fun previous100FullEasternDaysIncludingDst(){
        val range=KalshiCandidateBacktest.closes(Instant.parse("2026-12-03T22:00:00Z"))
        val zone=ZoneId.of("America/New_York")
        assertEquals(LocalDate.parse("2026-08-25"),Instant.ofEpochSecond(range.first-900).atZone(zone).toLocalDate())
        assertEquals(LocalDate.parse("2026-12-03"),Instant.ofEpochSecond(range.last).atZone(zone).toLocalDate())
        assertEquals(9604,(range step 900L).count())
    }
    @Test fun sizesWithWorstAllowedEntryAndFees(){
        val t=checkNotNull(KalshiCandidateBacktest.trade(near(close,true),3442))
        assertEquals(24.0,t.entry,0.0)
        assertEquals(101,t.count)
        assertEquals(129L,t.feeCents)
        assertEquals(7547L,t.pnlCents)
        assertEquals("settlement",t.reason)
        assertTrue(t.count*(t.entry+10)<=3442)
    }
    @Test fun continuousHasMinimumButResearchDailyCanDiagnoseSmallerBalances(){
        val s=near(close,true)
        val dates=listOf(s.day,s.day.plusDays(1))
        assertTrue(KalshiCandidateBacktest.simulate(listOf(s),dates,9000,false,true).trades.isEmpty())
        val second=near(close+86400,true)
        val d=KalshiCandidateBacktest.simulate(listOf(s,second),dates,9000,true,false)
        assertEquals(2,d.trades.size)
        assertEquals(9000L,d.days[0].start);assertEquals(9000L,d.days[1].start)
        assertEquals(d.days[0].end,d.days[1].end)
    }
    @Test fun overlappingSignalsAndDrawdownStayBlocked(){
        val first=near(close,false)
        val sim=KalshiCandidateBacktest.simulate(listOf(first,near(close+60,true),near(close+900,false),near(close+1800,false),near(close+2700,false)),listOf(first.day),11476,false,true)
        assertEquals(1,sim.trades.size)
        assertEquals(1,sim.days.single().blocked)
        assertEquals(3,sim.days.single().risk)
    }
}
