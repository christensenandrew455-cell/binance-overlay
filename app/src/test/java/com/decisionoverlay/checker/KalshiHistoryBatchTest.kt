package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiHistoryBatchTest {
    @Test fun respectsApiPeriodLimit(){
        assertTrue(KalshiStopLossBacktest.batchFits(25,0L,24*900L))
        assertFalse(KalshiStopLossBacktest.batchFits(26,0L,25*900L))
        assertFalse(KalshiStopLossBacktest.batchFits(25,0L,48*900L))
        assertFalse(KalshiStopLossBacktest.batchFits(101,0L,0L))
        assertTrue(KalshiStopLossBacktest.batchFits(1,0L,0L))
    }
}
