package com.decisionoverlay.checker

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class BtcDailyConsistencyTest {
    private val key=BtcDailyConsistency.Key(45,5)
    private val other=BtcDailyConsistency.Key(46,5)
    private fun hit(won:Boolean=true,at:Long=1L,k:BtcDailyConsistency.Key=key)=BtcDailyConsistency.Hit(k,won,at)
    private fun day(i:Int,hits:List<BtcDailyConsistency.Hit>,complete:Boolean=true)=
        BtcDailyConsistency.Day(LocalDate.of(2026,1,1).plusDays(i.toLong()),complete,hits)

    @Test fun clusteredSignalsCannotPassDailyCoverage(){
        val s=BtcDailyConsistency.summarize((0..9).map{day(it,if(it==0)List(10){hit()} else emptyList())},setOf(key))
        assertEquals(10,s.signals)
        assertEquals(1,s.active)
        assertEquals(0.0,s.median,0.0)
        assertEquals(9,s.longestGap)
        assertFalse(s.passes)
    }

    @Test fun strictAbove80AndFirstChronological(){
        val d=(0..4).map{day(it,listOf(hit(true,2),hit(it!=0,1)))}
        val s=BtcDailyConsistency.summarize(d,setOf(key))
        assertEquals(4,s.firstWins)
        assertEquals(0.8,s.firstRate,0.0)
        assertFalse(s.passes)
        assertTrue(BtcDailyConsistency.summarize((0..4).map{day(it,listOf(hit()))},setOf(key)).passes)
    }

    @Test fun missingDayCannotPass(){
        val s=BtcDailyConsistency.summarize(listOf(day(0,listOf(hit())),day(1,listOf(hit()),false)),setOf(key))
        assertEquals(1,s.active)
        assertEquals(1,s.complete.size)
        assertFalse(s.passes)
    }

    @Test fun selectionNeverUsesEvaluationData(){
        val train=(0..4).map{day(it,listOf(hit()))}
        val chosen=BtcDailyConsistency.candidates(train).first()
        assertEquals(setOf(key),chosen.keys)
        val test=(5..9).map{day(it,listOf(hit(false),hit(k=other)))}
        val s=BtcDailyConsistency.summarize(test,chosen.keys)
        assertEquals(5,s.active)
        assertEquals(0,s.wins)
        assertFalse(s.passes)
    }
}
