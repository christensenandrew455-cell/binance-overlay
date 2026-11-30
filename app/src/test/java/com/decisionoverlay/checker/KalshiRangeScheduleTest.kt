package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiRangeScheduleTest {
    @Test fun exactQuarterAndInclusiveRemainingBuckets(){
        val close=Instant.parse("2026-11-30T04:30:00Z") // 11:15 PM ET, 10–1
        assertTrue(KalshiRangeSchedule.selectedMarket(close.minusSeconds(900)))
        assertFalse(KalshiRangeSchedule.allowed(close.minusSeconds(900),close))
        assertFalse(KalshiRangeSchedule.allowed(close.minusSeconds(660),close))
        assertTrue(KalshiRangeSchedule.allowed(close.minusSeconds(659),close))
        assertTrue(KalshiRangeSchedule.allowed(close.minusSeconds(60),close))
        assertFalse(KalshiRangeSchedule.allowed(close.minusSeconds(59),close))
        assertFalse(KalshiRangeSchedule.allowed(close,close))
    }
    @Test fun excludedSlotCannotTrade(){
        val close=Instant.parse("2026-11-30T06:15:00Z") // 1:00 AM ET omitted
        assertFalse(KalshiRangeSchedule.selectedMarket(close.minusSeconds(900)))
        assertFalse(KalshiRangeSchedule.allowed(close.minusSeconds(300),close))
    }
    @Test fun all74SlotsAndDaylightSaving(){
        val winter=Instant.parse("2026-11-30T05:00:00Z")
        val summer=Instant.parse("2026-08-22T04:00:00Z")
        for(day in listOf(winter,summer)){
            assertEquals(74,(0 until 96).count{KalshiRangeSchedule.selectedMarket(day.plusSeconds(it*900L))})
        }
        val repeated1=Instant.parse("2026-11-01T05:30:00Z")
        val repeated2=Instant.parse("2026-11-01T06:30:00Z")
        assertTrue(KalshiRangeSchedule.allowed(repeated1.plusSeconds(60),repeated1.plusSeconds(900)))
        assertTrue(KalshiRangeSchedule.allowed(repeated2.plusSeconds(60),repeated2.plusSeconds(900)))
    }
}
