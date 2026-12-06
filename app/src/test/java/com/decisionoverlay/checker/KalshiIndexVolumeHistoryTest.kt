package com.decisionoverlay.checker
import org.junit.Assert.*
import org.junit.Test
class KalshiIndexVolumeHistoryTest {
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
