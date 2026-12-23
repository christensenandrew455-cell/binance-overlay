package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.math.BigDecimal
import java.time.Instant

class KalshiSlowBulkStrategyTest {
    private val open = 1_700_000_000_000L
    private val close = open + 900_000L
    private fun qMs(atMs: Long, yesAsk: BigDecimal) = KalshiPatternCatalog.Quote(
        "KXBTC15M-TEST", Instant.ofEpochMilli(open + atMs), yesAsk - BigDecimal.ONE, yesAsk)
    private fun q(sec: Int, yesAsk: Int) = qMs(sec * 1000L, BigDecimal(yesAsk))
    private fun q(sec: Int, yesAsk: BigDecimal) = qMs(sec * 1000L, yesAsk)
    private fun qNo(sec: Int, noAsk: Int): KalshiPatternCatalog.Quote {
        val yesBid = BigDecimal(100 - noAsk)
        return KalshiPatternCatalog.Quote("KXBTC15M-TEST",
            Instant.ofEpochMilli(open + sec * 1000L), yesBid, yesBid + BigDecimal.ONE)
    }
    private fun state() = KalshiSlowBulkStrategy.State(close)
    /** Locked YES at sec10, last <=30 at sec324, slow cross-40 at sec330
     * (dt30=6s, 9.5 min left, start hour 17 ET): eligible, ask40 below blue. */
    private fun eligible(): KalshiSlowBulkStrategy.State {
        val s = state()
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(0, 50)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(10, 20))) // hit-20 locks YES
        assertEquals("YES", s.side)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(324, 30)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(329, 39)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(330, 40))) // classify
        assertTrue(s.classified); assertTrue(s.eligible)
        assertEquals(6_000L, s.dt30Ms)
        return s
    }
    private fun holding(): KalshiSlowBulkStrategy.State {
        val s = eligible()
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(359, 49)))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(360, 51))) // blue 50.3
        assertEquals(BigDecimal("50.30"), s.lastTrigger)
        s.onBuyFilled(BigDecimal(51))
        assertTrue(s.holding)
        return s
    }

    @Test fun noBuyBeforeHit20() {
        val s = state()
        // Crosses the blue line (57.7 at sec10) with no side locked: no buy.
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(0, 50)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(10, 60)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(20, 70)))
        assertNull(s.side); assertFalse(s.classified)
    }
    @Test fun fastExactlyFiveSecondsNeverBuys() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(130, 30)); s.observe(q(134, 39))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(135, 40))) // dt30 = 5.0s exactly
        assertTrue(s.classified); assertFalse(s.eligible)
        assertEquals("FAST_DT30", s.ineligibleReason); assertEquals(5_000L, s.dt30Ms)
        // Above the blue line later: still never buys this market.
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(359, 49)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(360, 60)))
    }
    @Test fun slowJustOverFiveSecondsEligible() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(324, 30)); s.observe(q(329, 39))
        s.observe(qMs(329_001L, BigDecimal(40))) // dt30 = 5001ms, 9.52min left
        assertTrue(s.eligible); assertEquals(5_001L, s.dt30Ms)
    }
    @Test fun dt30ResetsOnDipBackTo30() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(130, 30))
        s.observe(q(140, 39)) // recovery attempt, no cross-40
        s.observe(q(141, 30)) // dip back to 30 resets the dt30 clock
        s.observe(q(145, 39))
        s.observe(q(146, 40)) // dt30 = 5s from the dip, not 16s
        assertFalse(s.eligible); assertEquals("FAST_DT30", s.ineligibleReason)
    }
    @Test fun jumpThrough40AndBlueIsFastNoBuy() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(590, 25))
        // One-second jump 25 -> 65 crosses 40 and the blue line (39.3):
        // dt30 = 1s, fast, never bought despite being above blue.
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(591, 65)))
        assertFalse(s.eligible); assertEquals("FAST_DT30", s.ineligibleReason)
    }
    @Test fun minuteGateBoundaries() {
        // Hit-40 at 10.0 min left (sec300): floor 10, gated, never bought.
        var s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(294, 30)); s.observe(q(299, 39))
        s.observe(q(300, 40)); assertFalse(s.eligible)
        assertEquals("MINUTE_GATE", s.ineligibleReason)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(360, 60)))
        // Hit-40 at 7.0 min left (sec480): floor 7, gated.
        s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(474, 30)); s.observe(q(479, 39))
        s.observe(q(480, 40)); assertFalse(s.eligible)
        assertEquals("MINUTE_GATE", s.ineligibleReason)
        // Hit-40 at 0.98 min left (sec841): floor 0, gated.
        s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(831, 30)); s.observe(q(840, 39))
        s.observe(q(841, 40)); assertFalse(s.eligible)
        assertEquals("MINUTE_GATE", s.ineligibleReason)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(842, 95)))
    }
    @Test fun eligibleMinutesAndCutoff() {
        // 9.999 min left (sec301), slow: eligible.
        var s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(295, 30)); s.observe(q(300, 39))
        s.observe(q(301, 40)); assertTrue(s.eligible)
        // 6.999 min left (sec481), slow: eligible.
        s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(475, 30)); s.observe(q(480, 39))
        s.observe(q(481, 40)); assertTrue(s.eligible)
        // Exactly 1.0 min left (sec840): minute eligible but past the
        // 796 cutoff, so flat never buys (no purple).
        s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(830, 30)); s.observe(q(839, 39))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(840, 40)))
        assertTrue(s.eligible)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(850, 95)))
    }
    @Test fun classificationPureBoundaries() {
        // close start hour 17 ET (eligible); ml in ms.
        assertEquals("FAST_DT30", KalshiSlowBulkStrategy.ineligibleReason(5_000L, 570_000L, close))
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(5_001L, 570_000L, close))
        assertEquals("MINUTE_GATE", KalshiSlowBulkStrategy.ineligibleReason(10_000L, 600_000L, close)) // ml=10.0
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(10_000L, 599_999L, close)) // ml=9.999
        assertEquals("MINUTE_GATE", KalshiSlowBulkStrategy.ineligibleReason(10_000L, 420_000L, close)) // ml=7.0
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(10_000L, 419_999L, close)) // ml=6.999
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(10_000L, 60_000L, close)) // ml=1.0
        assertEquals("MINUTE_GATE", KalshiSlowBulkStrategy.ineligibleReason(10_000L, 59_999L, close)) // ml=0.999
        // Hour gate: start 11:00 ET gated, start 12:00 ET eligible.
        val badClose = Instant.parse("2026-12-05T16:15:00Z").toEpochMilli()
        val okClose = Instant.parse("2026-12-05T17:15:00Z").toEpochMilli()
        assertEquals(11, KalshiSlowBulkStrategy.marketStartHourET(badClose))
        assertEquals(12, KalshiSlowBulkStrategy.marketStartHourET(okClose))
        assertEquals("HOUR_GATE", KalshiSlowBulkStrategy.ineligibleReason(10_000L, 570_000L, badClose))
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(10_000L, 570_000L, okClose))
    }
    @Test fun alreadyAboveBlueAtClassificationBuysImmediately() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(680, 30))
        // Ask 38 at sec689 is already above the blue line (~34.6) but
        // below 40; cross-40 to 41 at sec690 (dt30=10s, 3.5min left,
        // eligible) buys immediately with no fresh blue cross.
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(689, 38)))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(690, 41)))
        assertTrue(s.eligible)
        assertEquals(KalshiSlowBulkLines.buyLine(690), s.lastTrigger)
    }
    @Test fun blueCrossNoLimitHighFill() {
        val s = eligible()
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(359, 49)))
        // Ask jumps 49 -> 95 through blue 50.3: BUY, no limit, trigger
        // is the line (sizing ref line+2), fill wherever ask is.
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(360, 95)))
        assertEquals(BigDecimal("50.30"), s.lastTrigger)
    }
    @Test fun redLineSellAndFloor() {
        val s = holding()
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(420, 30))) // red 18.88
        assertEquals(KalshiSlowBulkStrategy.Signal.SELL, s.observe(q(421, 10)))
        assertEquals("SLOWBULK_LINE_SELL", s.lastSellReason)
        assertEquals(KalshiSlowBulkLines.sellLine(421) - BigDecimal(3), s.sellFloor())
    }
    @Test fun cutoff796HoldingHoldsToSettlement() {
        val s = holding()
        // Trigger just before cutoff: red 22.23 at sec795, floor 19.23.
        assertEquals(KalshiSlowBulkStrategy.Signal.SELL, s.observe(q(795, 22)))
        assertEquals(BigDecimal("19.23"), s.sellFloor())
        // At/after 796 no sell retry fires (no purple): hold.
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(796, 10)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(850, 10)))
        assertFalse(s.sellDue(BigDecimal(10), close - 50_000L))
    }
    @Test fun cutoff796FlatNeverBuys() {
        val s = eligible()
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(795, 10)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(796, 95)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(850, 95)))
    }
    @Test fun unlimitedRepeats() {
        val s = eligible()
        var buys = 0
        for (sec in 700..724) {
            val line = KalshiSlowBulkLines.buyLine(sec)
            // Dip below blue, cross up through it, sell below red.
            assertEquals(KalshiSlowBulkStrategy.Signal.NONE,
                s.observe(q(sec, line - BigDecimal.ONE)))
            assertEquals(KalshiSlowBulkStrategy.Signal.BUY,
                s.observe(q(sec, line + BigDecimal.ONE)))
            buys++; s.onBuyFilled(line + BigDecimal.ONE)
            assertEquals(KalshiSlowBulkStrategy.Signal.SELL,
                s.observe(q(sec, KalshiSlowBulkLines.sellLine(sec) - BigDecimal.ONE)))
            s.onSold()
            assertFalse(s.holding)
        }
        assertEquals(25, buys) // no cap: every repeat re-arms
    }
    @Test fun noFillRequiresFreshCross() {
        val s = eligible()
        s.observe(q(359, 49))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(360, 51)))
        s.onBuyNoFill(BigDecimal(51))
        // Sitting above the line does not re-buy; fresh cross required.
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(361, 60)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(362, 49)))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(363, 60)))
    }
    @Test fun noSideMirror() {
        val s = state()
        s.observe(qNo(0, 50)); s.observe(qNo(10, 20))
        assertEquals("NO", s.side)
        s.observe(qNo(324, 30)); s.observe(qNo(329, 39)); s.observe(qNo(330, 40))
        assertTrue(s.eligible)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(qNo(359, 49)))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(qNo(360, 51)))
        s.onBuyFilled(BigDecimal(51))
        assertEquals(KalshiSlowBulkStrategy.Signal.SELL, s.observe(qNo(421, 10)))
    }
    @Test fun serverSeededClassification() {
        // Takeover verdict ineligible: never buys even on a blue cross.
        var s = state(); s.seedSide("YES"); s.seedClassification(false, "FAST_DT30")
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(359, 49)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(360, 60)))
        // Takeover verdict eligible: blue cross buys without phone hit-40.
        s = state(); s.seedSide("YES"); s.seedClassification(true)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(359, 49)))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(360, 51)))
    }
    @Test fun linesParityAndChecksum() {
        assertEquals(900, KalshiSlowBulkLines.BUY_UNITS.size)
        assertEquals(900, KalshiSlowBulkLines.SELL_UNITS.size)
        assertEquals(796, KalshiSlowBulkLines.CROSS_SECOND)
        // Parity: embedded table hashes to the pinned checksum the JS
        // server must also produce from the same JSON values.
        assertEquals(KalshiSlowBulkLines.CHECKSUM_SHA256, KalshiSlowBulkLines.checksum())
        assertEquals("d9667a707c1f8b49331de4c368f92745d622434f3d5a8fea021bc6a2ab68a533",
            KalshiSlowBulkLines.CHECKSUM_SHA256)
        assertEquals(BigDecimal("57.05"), KalshiSlowBulkLines.buyLine(0))
        assertEquals(BigDecimal("41.30"), KalshiSlowBulkLines.sellLine(0))
        assertEquals(BigDecimal("71.55"), KalshiSlowBulkLines.buyLine(796))
        assertEquals(BigDecimal("71.55"), KalshiSlowBulkLines.sellLine(796))
        for (sec in 0..899) {
            assertTrue(KalshiSlowBulkLines.BUY_UNITS[sec] >= KalshiSlowBulkLines.SELL_UNITS[sec])
            assertTrue(KalshiSlowBulkLines.BUY_UNITS[sec] <= 9000) // line table cap 90c (unused at/after cutoff)
            if (sec >= 796) assertEquals(KalshiSlowBulkLines.BUY_UNITS[sec],
                KalshiSlowBulkLines.SELL_UNITS[sec])
        }
    }
    @Test fun sizingFromBuyLinePlus2NeverRoundsUp() {
        assertEquals(1, KalshiSlowBulkStrategy.contractsFor(100L, BigDecimal("50.30")))
        assertEquals(0, KalshiSlowBulkStrategy.contractsFor(52L, BigDecimal("50.30"))) // too small: no trade
        assertEquals(53L, KalshiSlowBulkStrategy.minStakeForLine(BigDecimal("50.30")))
        assertEquals(1, KalshiSlowBulkStrategy.contractsFor(25L, BigDecimal("22.35")))
        assertEquals(160, KalshiSlowBulkStrategy.contractsFor(100_000L, BigDecimal("22.35"))) // app cap
        assertEquals(0, KalshiSlowBulkStrategy.contractsFor(0L, BigDecimal("40")))
    }
    @Test fun stakeVersionAndRetryPacing() {
        assertEquals(170L, KalshiSlowBulkStrategy.stake(8500, 2))
        assertEquals(14720L, KalshiSlowBulkStrategy.stake(10_000_000, 10)) // 92c x 160 cap
        assertEquals(20L, KalshiSlowBulkStrategy.stake(1000, 2))
        assertEquals(25L, KalshiSlowBulkStrategy.MIN_BUDGET_CENTS)
        assertEquals(0L, KalshiSlowBulkStrategy.stake(0, 2))
        assertEquals("btc-slowbulk-minutes-hours-nopurple-v15", KalshiSlowBulkStrategy.VERSION)
        assertFalse(KalshiSlowBulkStrategy.sellRetryDue(10_000L, 9_999L))
        assertTrue(KalshiSlowBulkStrategy.sellRetryDue(10_000L, 10_000L))
    }
    @Test fun alertHelpers() {
        val t = KalshiSlowBulkStrategy.NoTradeAlertTimer(0L)
        assertFalse(t.due(3_599_999L, true)); assertTrue(t.due(3_600_000L, true))
        assertFalse(t.due(3_600_001L, true))
        t.onFill(4_000_000L); assertFalse(t.due(4_000_001L, true))
        val d = KalshiSlowBulkStrategy.AlertDeduper()
        assertTrue(d.shouldAlert("k")); assertFalse(d.shouldAlert("k"))
        assertTrue(d.shouldAlert("k")); assertFalse(d.shouldAlert("k"))
        assertEquals("Kalshi rate limit cooldown", KalshiSlowBulkStrategy.plainReason("RATE_LIMIT_COOLDOWN"))
    }
}
