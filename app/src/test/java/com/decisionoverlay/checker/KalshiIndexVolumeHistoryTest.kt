package com.decisionoverlay.checker
import org.junit.Assert.*
import org.junit.Test
class KalshiIndexVolumeHistoryTest {
    @Test fun latestHundredCompletedUtcDays(){
        val s=KalshiIndexVolumeHistory
        val range=s.btcSecondRange(java.time.Instant.parse("2026-12-11T22:30:00Z"))
        assertEquals(java.time.Instant.parse("2026-12-11T00:00:00Z").epochSecond,range.last)
        assertEquals(8640000L,range.last-range.first)
        assertEquals(8640000,s.EXPECTED_SECONDS)
        assertEquals(2400,s.EXPECTED_HOURS)
        assertEquals(range,s.btcSecondRange(java.time.Instant.parse("2026-12-11T00:00:00Z")))
        assertEquals(range.last+86400L,s.btcSecondRange(java.time.Instant.parse("2026-12-12T00:00:00Z")).last)
        assertEquals("Kalshi-BRTI-1s-2026-12-10.csv",s.btcFileName(range.last-86400L))
    }
    @Test fun timestampUnits(){
        assertEquals(1790000000L,KalshiIndexVolumeHistory.archiveSecond(1790000000000000L))
        assertEquals(1790000000L,KalshiIndexVolumeHistory.archiveSecond(1790000000000L))
    }
    @Test fun directionalVolume(){
        assertEquals(0.8,KalshiIndexVolumeHistory.aggressiveShare(2.0,8.0,true),0.000001)
        assertEquals(0.2,KalshiIndexVolumeHistory.aggressiveShare(2.0,8.0,false),0.000001)
        assertTrue(KalshiIndexVolumeHistory.aggressiveShare(0.0,0.0,true).isNaN())
    }
}
