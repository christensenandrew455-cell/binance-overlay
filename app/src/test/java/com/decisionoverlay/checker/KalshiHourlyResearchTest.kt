package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiHourlyResearchTest {
    private fun ts(s:String)=Instant.parse(s).epochSecond
    @Test fun distinguishesAfternoonFromOvernight(){
        val last=KalshiHourlyResearch.SLOTS-1
        assertEquals(14,KalshiHourlyResearch.hour(ts("2026-12-01T19:15:00Z"),last,13))
        assertEquals(2,KalshiHourlyResearch.hour(ts("2026-12-01T07:15:00Z"),last,13))
        assertEquals(13,KalshiHourlyResearch.hour(ts("2026-12-01T19:00:00Z"),last,1))
    }
    @Test fun repeatedEasternHourAtFallBack(){
        val last=KalshiHourlyResearch.SLOTS-1
        assertEquals(1,KalshiHourlyResearch.hour(ts("2026-11-01T05:15:00Z"),last,13))
        assertEquals(1,KalshiHourlyResearch.hour(ts("2026-11-01T06:15:00Z"),last,13))
    }
    @Test fun fixedChronologicalSplit(){
        assertEquals(9600,KalshiHourlyResearch.SLOTS)
        assertEquals(6720,KalshiHourlyResearch.TRAIN)
    }
}
