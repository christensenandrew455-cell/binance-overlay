package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiRangeScheduleTest {
    @Test fun originalHoursAndMinuteBuckets(){
        for(day in listOf("2026-11-30T05:00:00Z","2026-08-22T04:00:00Z")){
            val start=Instant.parse(day)
            var count=0
            for(i in 0 until 96){
                val open=start.plusSeconds(i*900L)
                val close=open.plusSeconds(900)
                val selected=i in 40..51 || i in 68..75
                assertEquals(selected,KalshiRangeSchedule.selectedMarket(open))
                if(selected)count++
                for(left in 0..15){
                    assertEquals(selected && left in setOf(12,10,9,8,7,5),
                        KalshiRangeSchedule.allowed(close.minusSeconds(left*60L),close))
                }
            }
            assertEquals(20,count)
        }
    }
    @Test fun exactMinuteBoundaries(){
        val close=Instant.parse("2026-11-30T15:15:00Z")
        for((seconds,expected) in listOf(900L to false,780L to false,779L to true,
            720L to true,719L to false,660L to false,659L to true,300L to true,299L to false,0L to false)){
            assertEquals(expected,KalshiRangeSchedule.allowed(close.minusSeconds(seconds),close))
        }
    }
}
