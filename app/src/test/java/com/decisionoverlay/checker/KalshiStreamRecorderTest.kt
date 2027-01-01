package com.decisionoverlay.checker

import java.io.File
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test

class KalshiStreamRecorderTest {
    @Test fun quoteStreamTimestampsUseServerClockNotSkewedPhoneClock() {
        val at = 1_000_000L
        // Phone ~55s behind server: fresh against server clock.
        assertTrue(KalshiQuoteStream.timestampsFresh(at, at - 100, at - 55_000, at + 100))
        // Genuinely stale exchange timestamp still rejected.
        assertFalse(KalshiQuoteStream.timestampsFresh(at, at - 6_000, at - 55_000, at + 100))
        // Before any sync, phone clock is the fallback.
        assertTrue(KalshiQuoteStream.timestampsFresh(at, at - 100, at + 100, null))
        assertFalse(KalshiQuoteStream.timestampsFresh(at, at - 100, at + 55_000, null))
    }

    @Test fun canSubmitRequiresFreshQuoteNotJustFreshSignal() {
        val price = BigDecimal("0.65")
        assertTrue(KalshiQuoteStream.submitAllowed(false, price, 10_000, 10_000, 11_000))
        // Signal fresh but latest quote is 10s old (silent stream).
        assertFalse(KalshiQuoteStream.submitAllowed(false, price, 19_000, 10_000, 20_000))
        assertFalse(KalshiQuoteStream.submitAllowed(true, price, 10_000, 10_000, 11_000))
        assertFalse(KalshiQuoteStream.submitAllowed(false, BigDecimal("0.70"), 10_000, 10_000, 11_000))
    }

    @Test fun quoteAskRejectsUnknownOutcomeInsteadOfDefaultingToNo() {
        val q = KalshiQuoteStream.Quote(BigDecimal("0.40"), BigDecimal("0.65"), 1, 0, 0)
        assertEquals(BigDecimal("0.40"), q.ask("YES"))
        assertEquals(BigDecimal("0.65"), q.ask("NO"))
        assertThrows(IllegalArgumentException::class.java) { q.ask("yes") }
    }

    @Test fun brtiRateLimitBackoffCoversBoth429FormsAndStaysAt60s() {
        assertTrue(KalshiBrtiRecorder.isRateLimited("HTTP_429_KALSHI_RATE_LIMITED"))
        assertTrue(KalshiBrtiRecorder.isRateLimited("BRTI_HTTP_429"))
        assertFalse(KalshiBrtiRecorder.isRateLimited("BRTI_HTTP_500"))
        assertEquals(60_000L, KalshiBrtiRecorder.delayAfterFailure(60_000, false))
        assertEquals(2_000L, KalshiBrtiRecorder.delayAfterFailure(1_000, false))
        assertEquals(30_000L, KalshiBrtiRecorder.delayAfterFailure(20_000, false))
        assertEquals(1_000L, KalshiBrtiRecorder.delayAfterFailure(1_000, true))
    }

    @Test fun streamReconnectWaits60sWhenRateLimited() {
        // Worker reconnect: 429 failures wait the full cooldown, ordinary
        // failures keep the 8s-capped backoff.
        assertEquals(60_000L, streamRetryDelayMs("STREAM_HTTP_429_KALSHI_RATE_LIMITED", 1_000))
        assertEquals(60_000L, streamRetryDelayMs("HTTP_429_KALSHI_RATE_LIMITED", 8_000))
        assertEquals(60_000L, streamRetryDelayMs("BRTI_HTTP_429", 1_000))
        assertEquals(1_000L, streamRetryDelayMs("STREAM_DISCONNECTED", 1_000))
        assertEquals(60_000L, streamRetryDelayMs("STREAM_DISCONNECTED", 60_000)) // wifi outage backoff, build 1048
        assertEquals(16_000L, streamRetryDelayMs(null, 16_000))
        assertTrue(KalshiApiErrors.isRateLimitedMessage("STREAM_HTTP_502_KALSHI_UPSTREAM_HTTP_429"))
        assertFalse(KalshiApiErrors.isRateLimitedMessage("STREAM_ROTATE"))
        assertFalse(KalshiApiErrors.isRateLimitedMessage("MARKET_CLOSED"))
        assertFalse(KalshiApiErrors.isRateLimitedMessage(null))
    }

    @Test fun snapshotAsksNormaliseDollarsToCents() {
        val (yes, no) = KalshiLivePriceTrace.asksCents(BigDecimal("0.40"), BigDecimal("0.65"))
        assertEquals(0, BigDecimal("40").compareTo(yes))
        assertEquals(0, BigDecimal("65").compareTo(no))
        val (yesC, noC) = KalshiLivePriceTrace.asksCents(BigDecimal("40"), BigDecimal("65"))
        assertEquals(0, BigDecimal("40").compareTo(yesC))
        assertEquals(0, BigDecimal("65").compareTo(noC))
        val (missing, only) = KalshiLivePriceTrace.asksCents(null, BigDecimal("0.65"))
        assertNull(missing)
        assertEquals(0, BigDecimal("65").compareTo(only))
    }

    @Test fun everyDeadzoneEventIsWhitelisted() {
        assertTrue(KalshiLivePriceTrace.eventWhitelisted("SLOWBULK_FLAT"))
        assertTrue(KalshiLivePriceTrace.eventWhitelisted("SLOWBULK_ANYTHING_NEW"))
        assertTrue(KalshiLivePriceTrace.eventWhitelisted("PATTERN_MINUTE_RANGE"))
        assertFalse(KalshiLivePriceTrace.eventWhitelisted("SOME_NETWORK_NOISE"))
        // Audit rows belong in the downloadable CSV (Andrew 2026-12-31:
        // they flooded the written log and were absent from the file).
        assertTrue(KalshiLivePriceTrace.eventWhitelisted("MARKET_AUDIT"))
        assertTrue(KalshiLivePriceTrace.eventWhitelisted("MARKET_AUDIT_ROW"))
    }

    @Test fun traceRowsHave22ColumnsDeadzoneEventsAndFreshBtcOnEventRows() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val trace = KalshiLivePriceTrace(dir) { _, _ -> }
            val now = System.currentTimeMillis()
            trace.brti(BigDecimal("100000.50"), now, now)
            trace.event(now, "SLOWBULK_FLAT", "market=KXBTC15M-TEST nextBuyMark=40")
            trace.event(now, "SOME_NETWORK_NOISE", "market=KXBTC15M-TEST")
            trace.event(now, "MARKET_AUDIT_ROW", "market=KXBTC15M-TEST secLeft=150 yesAskC=89.1 noAskC=11.2 btcUsd=100000.5")
            trace.event(now, "MARKET_AUDIT", "market=KXBTC15M-TEST side=YES eligible=false filter={ok=false}")
            trace.snapshot("KXBTC15M-TEST", now + 900_000, BigDecimal("0.40"), BigDecimal("0.65"), "OBSERVE")
            trace.close()
            val file = KalshiLivePriceTrace.latest(dir)!!
            val lines = file.readLines().filter { it.isNotEmpty() }
            assertEquals(KalshiLivePriceTrace.HEADER, lines[0])
            assertEquals(22, lines[0].split(',').size)
            for (line in lines.drop(1)) assertEquals(line, 22, line.split(',').size)
            assertTrue(lines.any { it.contains("MARKET_AUDIT_ROW") && it.contains("yesAskC=89.1") })
            assertTrue(lines.any { it.contains("MARKET_AUDIT,") || it.contains("eligible=false") })
            val event = lines.single { it.startsWith("EVENT,") && it.contains("SLOWBULK_FLAT") }
            assertTrue(event, event.contains("SLOWBULK_FLAT"))
            assertTrue(event, event.contains("KXBTC15M-TEST"))
            // BTC captured as of the event, not MISSING.
            assertTrue(event, event.endsWith(",FRESH"))
            assertTrue(event, event.contains("100000.50"))
            assertFalse(lines.any { it.contains("SOME_NETWORK_NOISE") })
            val snapshot = lines.single { it.startsWith("SNAPSHOT,") }.split(',')
            assertEquals("40", snapshot[8])  // yes_ask_c, not 0.4
            assertEquals("65", snapshot[9])  // no_ask_c
            assertEquals("35", snapshot[10]) // yes_bid_c = 100 - no ask
            assertEquals("60", snapshot[11]) // no_bid_c = 100 - yes ask
        } finally { dir.deleteRecursively() }
    }
}
