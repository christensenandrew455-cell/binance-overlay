package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
class KalshiRearmPolicyTest {
    @Test fun plannedStreamEndsRearmFaultEndsSuppress(){
        // Live 2026-12-18: arm died at first STREAM_ROTATE (~285s) and
        // stayed phone-side all market. Planned ends must re-arm.
        assertTrue(fastIdleRearms("STREAM_ROTATE"))
        assertTrue(fastIdleRearms("MARKET_CLOSED"))
        assertTrue(fastIdleRearms("MARKET_ROLL_OR_EXPOSURE"))
        assertFalse(fastIdleRearms("INVALID_BOOK_EVENT_TypeError"))
        assertFalse(fastIdleRearms("UPSTREAM_CLOSED"))
        assertFalse(fastIdleRearms(""))
    }
    @Test fun zeroFillSellRearmsServerTrigger(){
        assertTrue(exitRearmsServerSell(1,false)) // remainder incl. zero-fill
        assertFalse(exitRearmsServerSell(0,false)) // flat: buy arm path instead
        assertFalse(exitRearmsServerSell(1,true)) // STOP: no new orders
    }
    @Test fun definiteBuyRejectionsHandNextCrossToServer(){
        assertTrue(buyRejectionRearms("HTTP_409_PATTERN_ENTRY_MOMENTUM_LOST"))
        assertTrue(buyRejectionRearms("HTTP_409_PATTERN_ENTRY_PRICE_MOVED"))
        assertTrue(buyRejectionRearms("HTTP_429_KALSHI_RATE_LIMITED"))
        assertFalse(buyRejectionRearms("HTTP_409_PATTERN_NOT_MATCHED_EVIDENCE"))
        assertFalse(buyRejectionRearms("HTTP_409_OPEN_POSITION_EXISTS"))
    }
}
