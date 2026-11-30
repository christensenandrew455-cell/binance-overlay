package com.decisionoverlay.checker

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class BtcMarketRangeResearchTest {
    private fun hit(slot:Int,left:Int,won:Boolean)=BtcDailyConsistency.Hit(BtcDailyConsistency.Key(slot,left),won,0L)
    private fun day(i:Int,hits:List<BtcDailyConsistency.Hit>,complete:Boolean=true)=
        BtcDailyConsistency.Day(LocalDate.of(2026,1,1).plusDays(i.toLong()),complete,hits)

    @Test fun scansEveryInclusiveRangeSeparately(){
        val rows=BtcMarketRangeResearch.scan(listOf(
            day(0,listOf(hit(45,12,true),hit(46,12,false))),
            day(1,listOf(hit(45,10,false))),
            day(2,listOf(hit(45,9,true))),
            day(3,emptyList())),IntArray(96){4})
        assertEquals(10080,rows.size)
        assertEquals(8736,rows.count{it.range.width>=2})
        val a=rows.first{it.range==BtcMarketRangeResearch.Range(45,12,10)}
        assertEquals(BtcMarketRangeResearch.Count(4,2,1),a.all)
        val b=rows.first{it.range==BtcMarketRangeResearch.Range(46,12,10)}
        assertEquals(BtcMarketRangeResearch.Count(4,1,0),b.all)
    }

    @Test fun selectsOneRangePerMarketAndRejectsTinySamples(){
        val days=(0 until 20).map{i->day(i,listOf(hit(45,if(i%2==0)12 else 10,i<17),hit(46,5,i==0)).filter{it.key.slot!=46||i==0})}
        val rows=BtcMarketRangeResearch.scan(days,IntArray(96){20})
        val chosen=BtcMarketRangeResearch.choose(rows,85,10,false)
        assertEquals(1,chosen.size)
        assertEquals(20,chosen.single().all.hits)
        assertEquals(17,chosen.single().all.wins)
        assertTrue(chosen.single().range.width>=2)
        assertTrue(BtcMarketRangeResearch.choose(rows,86,20,false).isEmpty())
    }

    @Test fun freezesBeforeEvaluationAndExcludesIncompleteDaysFromSplit(){
        val days=(0 until 100).map{i->
            day(i,listOf(hit(45,12,i<50),hit(46,5,i>=50)),i!=0&&i!=50)
        }
        val rows=BtcMarketRangeResearch.scan(days,IntArray(96){100})
        val selected=BtcMarketRangeResearch.choose(rows,85,10,true)
        assertEquals(1,selected.size)
        assertEquals(45,selected.single().range.slot)
        assertEquals(BtcMarketRangeResearch.Count(49,49,49),selected.single().discovery)
        assertEquals(BtcMarketRangeResearch.Count(49,49,0),selected.single().evaluation)
        assertEquals(BtcMarketRangeResearch.Count(100,100,50),selected.single().all)
    }

    @Test fun repeatedEasternHourCountsBothMarkets(){
        val d=BtcDailyConsistency.Day(LocalDate.of(2026,11,1),true,listOf(hit(4,12,true),hit(4,10,false)))
        val coverage=IntArray(96){if(it in 4..7)2 else 1}
        val row=BtcMarketRangeResearch.scan(listOf(d),coverage).first{it.range==BtcMarketRangeResearch.Range(4,12,10)}
        assertEquals(BtcMarketRangeResearch.Count(2,2,1),row.discovery)
    }
}
