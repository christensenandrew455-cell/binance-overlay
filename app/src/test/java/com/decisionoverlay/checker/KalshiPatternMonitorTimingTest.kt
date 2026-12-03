package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiPatternMonitorTimingTest {
    private val boundary=Instant.parse("2026-12-03T20:30:00Z")
    private val current=KalshiPhoneApi.PatternMarket("KXBTC15M-CURRENT",boundary,"current-proof",2)
    private val next=KalshiPhoneApi.PatternMarket("KXBTC15M-NEXT",boundary.plusSeconds(900),"next-proof",2)
    @Test fun openingBoundaryUsesPrefetchedMarketInsteadOfExpiredMarket(){
        assertEquals(listOf(current),KalshiPatternMonitorTiming.marketsForTarget(listOf(current,next),boundary.minusSeconds(60)))
        assertEquals(listOf(next),KalshiPatternMonitorTiming.marketsForTarget(listOf(current,next),boundary))
        assertEquals(listOf(next),KalshiPatternMonitorTiming.marketsForTarget(listOf(current,next,next),boundary.plusSeconds(60)))
        assertTrue(KalshiPatternMonitorTiming.marketsForTarget(listOf(next),boundary.minusSeconds(1)).isEmpty())
    }
    @Test fun ambiguousMarketIsNotUsed(){
        assertTrue(KalshiPatternMonitorTiming.marketsForTarget(listOf(next,next.copy(ticker="KXBTC15M-OTHER")),boundary).isEmpty())
    }
    @Test fun detectsSkippedMinutesWithoutInventingHistory(){
        assertEquals(0L,KalshiPatternMonitorTiming.missedMinutes(Long.MIN_VALUE,100))
        assertEquals(0L,KalshiPatternMonitorTiming.missedMinutes(100,101))
        assertEquals(2L,KalshiPatternMonitorTiming.missedMinutes(100,103))
    }
}
