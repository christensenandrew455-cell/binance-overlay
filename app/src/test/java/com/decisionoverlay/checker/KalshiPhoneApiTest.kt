package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiPhoneApiTest {
    @Test fun everyPayloadCarriesClientAndStrategyVersion() {
        // Server version-gates on these fields: strategy version,
        // client version and build (CI run number) on every payload.
        val payload = stampClientVersion(
            org.json.JSONObject().put("action", "capabilities"), 1053L)
        assertEquals("btc-maker30-hit10-5min-v16",
            payload.getString("strategyVersion"))
        assertEquals(CLIENT_VERSION, payload.getString("clientVersion"))
        assertEquals("1.4.0", CLIENT_VERSION)
        assertEquals(1053L, payload.getLong("clientBuild"))
        assertEquals("capabilities", payload.getString("action"))
    }
    @Test fun rateLimitSealingCoversWrappedUpstream429() {
        assertTrue(KalshiApiErrors.isRateLimited(429, "KALSHI_RATE_LIMITED"))
        assertTrue(KalshiApiErrors.isRateLimited(429, null))
        // Bridge wraps exchange 429 in 502: must still seal the cooldown.
        assertTrue(KalshiApiErrors.isRateLimited(502, "KALSHI_UPSTREAM_HTTP_429"))
        assertTrue(KalshiApiErrors.isRateLimited(503, "KALSHI_RATE_LIMITED"))
        assertFalse(KalshiApiErrors.isRateLimited(502, "KALSHI_UPSTREAM_HTTP_401"))
        assertFalse(KalshiApiErrors.isRateLimited(200, null))
    }

    @Test fun retryAfterSecondsAndHttpDate() {
        assertEquals(90_000L, KalshiApiErrors.retryAfterMs("90", 1_000_000L))
        assertEquals(3_600_000L, KalshiApiErrors.retryAfterMs("99999", 0L))
        assertEquals(0L, KalshiApiErrors.retryAfterMs("-5", 0L))
        // Wed, 01 Jan 2025 00:01:00 GMT = 1735689660000
        assertEquals(60_000L, KalshiApiErrors.retryAfterMs(
            "Wed, 01 Jan 2025 00:01:00 GMT", 1735689600000L))
        assertEquals(0L, KalshiApiErrors.retryAfterMs(
            "Wed, 01 Jan 2025 00:01:00 GMT", 1735689700000L))
        assertNull(KalshiApiErrors.retryAfterMs("soon", 0L))
        assertNull(KalshiApiErrors.retryAfterMs(null, 0L))
        assertNull(KalshiApiErrors.retryAfterMs("  ", 0L))
    }

    @Test fun safeCodeKeepsSpecificReasonDropsJunk() {
        assertEquals("HTTP_409_PATTERN_NOT_MATCHED reason=side_mismatch",
            KalshiApiErrors.safeCode("HTTP_409_PATTERN_NOT_MATCHED reason=side_mismatch"))
        assertEquals("HTTP_403_TRADING_SESSION_EXPIRED",
            KalshiApiErrors.safeCode("HTTP_403_TRADING_SESSION_EXPIRED"))
        assertEquals("TRADING_SESSION_CLEARED",
            KalshiApiErrors.safeCode("TRADING_SESSION_CLEARED"))
        assertEquals("AUTH_OR_BALANCE_FAILED",
            KalshiApiErrors.safeCode("<html>error Bearer abc123</html>"))
        assertEquals("AUTH_OR_BALANCE_FAILED", KalshiApiErrors.safeCode(null))
        assertEquals("AUTH_OR_BALANCE_FAILED",
            KalshiApiErrors.safeCode("HTTP_500_X reason=<script>"))
    }

    @Test fun sessionExpiryWindowIsEightHours() {
        val now = 1_800_000_000_000L
        assertTrue(KalshiApiErrors.sessionExpiryValid(now + 8L * 3600_000L, now))
        assertTrue(KalshiApiErrors.sessionExpiryValid(now + 60_000L, now))
        assertFalse(KalshiApiErrors.sessionExpiryValid(now, now))
        assertFalse(KalshiApiErrors.sessionExpiryValid(now - 1L, now))
        assertFalse(KalshiApiErrors.sessionExpiryValid(now + 24L * 3600_000L, now))
    }

    @Test fun clearDuringAuthorizeInvalidatesToken() {
        val gate = KalshiSessionGate()
        val captured = gate.capture()
        assertTrue(gate.isCurrent(captured))
        gate.invalidate() // STOP/cancel while authorize call in flight
        assertFalse(gate.isCurrent(captured))
        val next = gate.capture()
        assertTrue(gate.isCurrent(next))
    }

    @Test fun balanceTooLowOnlyWhileActiveBelowOneContract() {
        // Andrew's cases: $10 at 2% = 20c stake, too low; $50 at 2% = $1, fine.
        assertTrue(isBalanceTooLow(true, KalshiSlowBulkStrategy.stake(1000L, 2)))
        assertFalse(isBalanceTooLow(true, KalshiSlowBulkStrategy.stake(5000L, 2)))
        assertTrue(isBalanceTooLow(true, 24L))
        assertFalse(isBalanceTooLow(true, 25L)) // lowest buy line 22.35c + 2c sizing ref
        assertFalse(isBalanceTooLow(false, 0L))
        assertFalse(isBalanceTooLow(false, 20L))
    }

    @Test fun publicQuoteParseDollarsCentsAndLockedBook() {
        // Live 2026-12-18: silent null poll, zero quotes all run.
        val d=parsePublicQuote(org.json.JSONObject(
            "{\"yes_bid_dollars\":\"0.39\",\"yes_ask_dollars\":\"0.40\"}"))!!
        assertEquals(0,java.math.BigDecimal(39).compareTo(d.first))
        assertEquals(0,java.math.BigDecimal(40).compareTo(d.second))
        val c=parsePublicQuote(org.json.JSONObject(
            "{\"yes_bid\":39,\"yes_ask\":40}"))!!
        assertEquals(0,java.math.BigDecimal(40).compareTo(c.second))
        // Locked book bid==ask is valid, was rejected as failure.
        assertNotNull(parsePublicQuote(org.json.JSONObject(
            "{\"yes_bid_dollars\":\"0.99\",\"yes_ask_dollars\":\"0.99\"}")))
        assertNull(parsePublicQuote(org.json.JSONObject("{}")))
        assertNull(parsePublicQuote(org.json.JSONObject(
            "{\"yes_bid_dollars\":\"0.41\",\"yes_ask_dollars\":\"0.40\"}")))
    }

    @Test fun restingReceiptRemainingParsed() {
        val tok="x".repeat(48)
        fun receipt(filled:String,extra:String)=parsePatternReceipt(org.json.JSONObject(
            "{\"receipt\":{\"orderId\":\"ord-1\",\"filled\":\"$filled\"$extra},\"token\":\"$tok\"}"))
        // Resting, nothing filled yet.
        var r=receipt("0",",\"remaining\":\"10\",\"requested\":\"10\"")
        assertEquals(0,r.filled.signum()); assertEquals(10,r.remaining.toInt())
        // Partial fill, remaining_count spelling.
        r=receipt("3",",\"remaining_count\":\"7\",\"requested\":\"10\"")
        assertEquals(3,r.filled.toInt()); assertEquals(7,r.remaining.toInt())
        // Done order: remaining absent or zero.
        assertEquals(0,receipt("10","").remaining.signum())
        assertEquals(0,receipt("0",",\"remaining\":\"0\"").remaining.signum())
    }

    @Test fun percentChoicesDefaultFiveEveryStart() {
        assertEquals(listOf(1, 2, 5, 10), KalshiSlowBulkStrategy.PERCENTS)
        assertEquals(2, KalshiSlowBulkStrategy.PERCENTS
            .indexOf(KalshiSlowBulkStrategy.DEFAULT_PERCENT))
        assertEquals(5, KalshiSlowBulkStrategy.DEFAULT_PERCENT)
    }
}
