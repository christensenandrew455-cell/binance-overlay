package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiServerClockTest{
    @Test fun monotonicClock(){
        val a=KalshiClockAnchor.sample(1_797_317_700_000L,1000L,1200L)!!
        assertEquals(1_797_317_700_100L,a.estimate(1200L))
        assertEquals(1_797_317_715_100L,a.estimate(16_200L))
        assertEquals(100L,a.uncertaintyMs)
    }
    @Test fun invalidRoundTripCannotAnchorClock(){
        assertNull(KalshiClockAnchor.sample(10000,1000,5001))
        assertNull(KalshiClockAnchor.sample(10000,1000,999))
        assertNull(KalshiClockAnchor.sample(0,1000,1200))
    }
    @Test fun relayAgeBoundaries(){
        val a=KalshiClockAnchor.sample(100_000,1000,1200)!!
        assertTrue(a.relayFresh(100_000,1200,5000))
        assertTrue(a.relayFresh(95_000,1200,5000))
        assertFalse(a.relayFresh(94_999,1200,5000))
        assertFalse(a.relayFresh(103_000,1200,5000))
    }
}
