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
    /** Locked YES at sec10, last <=30 at sec130, slow cross-40 at sec140
     * (dt30=10s, 12.67 min left): eligible, ask40 below blue 56.6. */
    private fun eligible(): KalshiSlowBulkStrategy.State {
        val s = state()
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(0, 50)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(10, 20))) // hit-20 locks YES
        assertEquals("YES", s.side)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(130, 30)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(139, 39)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(140, 40))) // classify
        assertTrue(s.classified); assertTrue(s.eligible)
        assertEquals(10_000L, s.dt30Ms)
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
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(130, 30)); s.observe(q(134, 39))
        s.observe(qMs(135_001L, BigDecimal(40))) // dt30 = 5001ms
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
    @Test fun rareMinuteBoundaries() {
        // Hit-40 at exactly 13.0 min left (sec120): rare, never bought.
        var s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(110, 30)); s.observe(q(119, 39))
        s.observe(q(120, 40)); assertFalse(s.eligible)
        assertEquals("RARE_EARLY_MINUTE", s.ineligibleReason)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(360, 60)))
        // Hit-40 at 14.5 min left: rare even though slow.
        s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(20, 30)); s.observe(q(29, 39))
        s.observe(q(30, 40)); assertFalse(s.eligible)
        assertEquals("RARE_EARLY_MINUTE", s.ineligibleReason)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(139, 39)))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(140, 60)))
        // Hit-40 at 0.98 min left (sec841): rare late, never bought.
        s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(831, 30)); s.observe(q(840, 39))
        s.observe(q(841, 40)); assertFalse(s.eligible)
        assertEquals("RARE_LATE_MINUTE", s.ineligibleReason)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(842, 95)))
    }
    @Test fun eligibleAt129And10MinutesLeft() {
        // 12.9 min left (sec126), slow: eligible.
        var s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(116, 30)); s.observe(q(125, 39))
        s.observe(q(126, 40)); assertTrue(s.eligible)
        // Exactly 1.0 min left (sec840), slow: eligible; purple line is
        // capped at 90, cross up through 90 buys.
        s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(830, 30)); s.observe(q(839, 39))
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(840, 40)))
        assertTrue(s.eligible)
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(850, 89)))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(851, 91)))
        assertEquals(BigDecimal("90.00"), s.lastTrigger)
    }
    @Test fun classificationPureBoundaries() {
        assertEquals("FAST_DT30", KalshiSlowBulkStrategy.ineligibleReason(5_000L, 600_000L))
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(5_001L, 600_000L))
        assertEquals("RARE_EARLY_MINUTE", KalshiSlowBulkStrategy.ineligibleReason(10_000L, 780_000L))
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(10_000L, 779_999L))
        assertNull(KalshiSlowBulkStrategy.ineligibleReason(10_000L, 60_000L))
        assertEquals("RARE_LATE_MINUTE", KalshiSlowBulkStrategy.ineligibleReason(10_000L, 59_999L))
    }
    @Test fun alreadyAboveBlueAtClassificationBuysImmediately() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(10, 20)); s.observe(q(650, 30))
        // Ask 38 at sec659 is already above the blue line (~36.6) but
        // below 40; cross-40 to 41 at sec660 (dt30=10s, eligible) buys
        // immediately with no fresh blue cross.
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(659, 38)))
        assertEquals(KalshiSlowBulkStrategy.Signal.BUY, s.observe(q(660, 41)))
        assertTrue(s.eligible)
        assertEquals(KalshiSlowBulkLines.buyLine(660), s.lastTrigger)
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
    @Test fun sellFloorHeldOnRetriesAcrossPurpleJump() {
        val s = holding()
        // Trigger just before the merge: red 22.23 at sec795, floor 19.23.
        assertEquals(KalshiSlowBulkStrategy.Signal.SELL, s.observe(q(795, 22)))
        assertEquals(BigDecimal("19.23"), s.sellFloor())
        // Purple jumps to 71.55 at sec796; ask 50 still sells, but the
        // floor is held at trigger line-3, never stepped up/down.
        assertEquals(KalshiSlowBulkStrategy.Signal.SELL, s.observe(q(796, 50)))
        assertEquals(BigDecimal("19.23"), s.sellFloor())
    }
    @Test fun purpleSellAndCap90() {
        val s = holding()
        assertEquals(KalshiSlowBulkStrategy.Signal.NONE, s.observe(q(795, 50))) // red 22.23
        assertEquals(KalshiSlowBulkStrategy.Signal.SELL, s.observe(q(796, 50))) // purple 71.55
        assertEquals(BigDecimal("68.55"), s.sellFloor())
        assertEquals(BigDecimal("90.00"), KalshiSlowBulkLines.buyLine(899))
        assertEquals(BigDecimal("90.00"), KalshiSlowBulkLines.sellLine(899))
    }
    @Test fun unlimitedRepeats() {
        val s = eligible()
        var buys = 0
        for (sec in 800..824) {
            val line = KalshiSlowBulkLines.buyLine(sec)
            // Dip below the line, cross up through it, sell below it.
            assertEquals(KalshiSlowBulkStrategy.Signal.NONE,
                s.observe(q(sec, line - BigDecimal.ONE)))
            assertEquals(KalshiSlowBulkStrategy.Signal.BUY,
                s.observe(q(sec, line + BigDecimal.ONE)))
            buys++; s.onBuyFilled(line + BigDecimal.ONE)
            assertEquals(KalshiSlowBulkStrategy.Signal.SELL,
                s.observe(q(sec, line - BigDecimal.ONE)))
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
        s.observe(qNo(130, 30)); s.observe(qNo(139, 39)); s.observe(qNo(140, 40))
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
            assertTrue(KalshiSlowBulkLines.BUY_UNITS[sec] <= 9000) // purple cap 90c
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
        assertEquals("btc-slowbulk-lines-repeat-nolimit-v14", KalshiSlowBulkStrategy.VERSION)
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
