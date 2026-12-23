package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiPositionSafetyTest {
    @Test fun entryLockDoesNotAbandonKnownPosition(){
        assertTrue(KalshiPositionSafety.keepMonitoring(false,false,true))
        assertTrue(KalshiPositionSafety.keepMonitoring(false,true,false))
        assertFalse(KalshiPositionSafety.keepMonitoring(false,false,false))
        assertFalse(KalshiPositionSafety.keepMonitoring(true,true,true))
    }
    @Test fun onlyDefinitePreSubmitRejectionsPermitRetry(){
        assertTrue(KalshiPositionSafety.exitDefinitelyNotSubmitted("HTTP_409_PATTERN_QUOTE_STALE"))
        assertTrue(KalshiPositionSafety.exitDefinitelyNotSubmitted("HTTP_503_POSITIONS_INCOMPLETE"))
        assertTrue(KalshiPositionSafety.exitDefinitelyNotSubmitted("HTTP_429_KALSHI_RATE_LIMITED"))
        assertTrue(KalshiPositionSafety.exitDefinitelyNotSubmitted("HTTP_429_KALSHI_ORDER_REJECTED_429_TOO_MANY_REQUESTS"))
        // Gateway validates sell price before building the order payload.
        assertTrue(KalshiPositionSafety.exitDefinitelyNotSubmitted("HTTP_409_SLOWBULK_SELL_ABOVE_40"))
        // Gateway held-quantity check runs before the sell order is
        // built: POSITION_NOT_FOUND submitted nothing (2026-12-22).
        assertTrue(KalshiPositionSafety.exitDefinitelyNotSubmitted("HTTP_409_PATTERN_POSITION_NOT_FOUND"))
        for(code in listOf("HTTP_502_PATTERN_ORDER_UNCERTAIN","HTTP_504_TIMEOUT","HTTP_409_PATTERN_POSITION_MISMATCH"))
            assertFalse(KalshiPositionSafety.exitDefinitelyNotSubmitted(code))
    }
    @Test fun temporaryReadErrorsAreNotPermanentShutdowns(){
        assertTrue(KalshiPositionSafety.mayRetryRead("HTTP_429_KALSHI_RATE_LIMITED",false))
        assertTrue(KalshiPositionSafety.mayRetryRead("HTTP_503_UPSTREAM",false))
        assertTrue(KalshiPositionSafety.mayRetryRead("HTTP_409_PATTERN_FILL_HISTORY_PENDING",false))
        assertTrue(KalshiPositionSafety.mayRetryRead("",true))
        assertFalse(KalshiPositionSafety.mayRetryRead("HTTP_403_TRADING_SESSION_EXPIRED",false))
        assertFalse(KalshiPositionSafety.mayRetryRead("HTTP_409_PATTERN_FILL_SIDE_MISMATCH",false))
    }
    @Test fun rateLimitIsAlwaysTransientNeverForceStop(){
        assertTrue(KalshiPositionSafety.isRateLimited("HTTP_429_KALSHI_RATE_LIMITED"))
        assertTrue(KalshiPositionSafety.isRateLimited("HTTP_429_KALSHI_ORDER_REJECTED_429_TOO_MANY_REQUESTS"))
        assertFalse(KalshiPositionSafety.isRateLimited("HTTP_403_TRADING_SESSION_EXPIRED"))
        assertFalse(KalshiPositionSafety.isRateLimited(""))
    }
}
