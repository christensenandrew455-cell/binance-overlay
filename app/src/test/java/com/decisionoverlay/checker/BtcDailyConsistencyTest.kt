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

    @Test fun dailyTargetCountsNotJustAverage(){
        val concentrated=(0..3).map{day(it,if(it==0)List(64){j->hit(at=j.toLong())} else emptyList())}
        val clustered=BtcDailyConsistency.summarize(concentrated,setOf(key))
        assertEquals(16.0,clustered.mean,0.0)
        assertEquals(0.0,clustered.median,0.0)
        assertEquals(1,clustered.daysAtLeast(16))
        assertEquals(1,clustered.daysAtLeast(32))
        assertFalse(clustered.reaches(16))
        val steady=BtcDailyConsistency.summarize((0..3).map{day(it,List(16){j->hit(at=j.toLong())})},setOf(key))
        assertEquals(16.0,steady.median,0.0)
        assertEquals(4,steady.daysAtLeast(16))
        assertEquals(4,steady.daysBetween(16,32))
        assertTrue(steady.reaches(16))
        assertFalse(steady.reaches(32))
    }

    @Test fun frequencyThresholdAndMissingDays(){
        val s=BtcDailyConsistency.summarize(listOf(
            day(0,List(20){j->hit(j<16,j.toLong())}),
            day(1,List(32){j->hit(at=j.toLong())},false)),setOf(key))
        assertEquals(1,s.complete.size)
        assertEquals(1,s.daysAtLeast(16))
        assertEquals(0,s.daysAtLeast(32))
        assertEquals(0,s.daysAbove80AtLeast(16))
        assertFalse(s.reaches(16))
    }

    @Test fun pooledFrequencyKeysFrozenBeforeEvaluation(){
        val train=(0..19).map{day(it,listOf(hit(k=key)))}
        val pool=BtcDailyConsistency.frequencyCandidates(train)
        val chosen=pool.first{it.name=="all-day/minute min=10 rate=80"}
        assertTrue(other in chosen.keys)
        assertEquals(96,chosen.keys.size)
        val test=(20..29).map{day(it,listOf(hit(false,k=other)))}
        val result=BtcDailyConsistency.summarize(test,chosen.keys)
        assertEquals(10,result.signals)
        assertEquals(0,result.wins)
        assertFalse(result.reaches(16))
        assertNotNull(BtcDailyConsistency.chooseFrequency(pool,16))
    }
}
