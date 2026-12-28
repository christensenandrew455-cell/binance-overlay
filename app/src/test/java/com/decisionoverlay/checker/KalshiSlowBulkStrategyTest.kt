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
    private fun qNo(sec: Int, noAsk: Int): KalshiPatternCatalog.Quote {
        val yesBid = BigDecimal(100 - noAsk)
        return KalshiPatternCatalog.Quote("KXBTC15M-TEST",
            Instant.ofEpochMilli(open + sec * 1000L), yesBid, yesBid + BigDecimal.ONE)
    }
    private fun state() = KalshiSlowBulkStrategy.State(close)
    private val NONE = KalshiSlowBulkStrategy.Signal.NONE
    private val BUY = KalshiSlowBulkStrategy.Signal.BUY
    /** YES locks at sec10 (ask 50 -> 10), stays under 30c. */
    private fun locked(): KalshiSlowBulkStrategy.State {
        val s = state()
        assertEquals(NONE, s.observe(q(0, 50)))
        assertEquals(NONE, s.observe(q(10, 10))) // hit-10 locks YES
        assertEquals("YES", s.side)
        assertEquals(open + 10_000L, s.hit20AtMs) // hit20AtMs carries hit-10 time
        return s
    }

    @Test fun noLockWithoutCrossFromAbove10() {
        val s = state()
        // Starts already at/below 10c: no cross from >10, never locks.
        assertEquals(NONE, s.observe(q(0, 10)))
        assertEquals(NONE, s.observe(q(700, 5)))
        assertNull(s.side)
        // 11 -> 10 is a cross and locks.
        val s2 = state()
        s2.observe(q(0, 11)); s2.observe(q(10, 10))
        assertEquals("YES", s2.side)
        // Previous ask 100 (no real quote) is not a cross from >10.
        val s3 = state()
        s3.observe(KalshiPatternCatalog.Quote("KXBTC15M-TEST",
            Instant.ofEpochMilli(open), BigDecimal.ZERO, BigDecimal(100)))
        s3.observe(KalshiPatternCatalog.Quote("KXBTC15M-TEST",
            Instant.ofEpochMilli(open + 10_000L), BigDecimal(9), BigDecimal(10)))
        assertNull(s3.side)
    }
    @Test fun firstSideToHit10Locks() {
        val s = state()
        s.observe(qNo(0, 50)); s.observe(qNo(10, 9))
        assertEquals("NO", s.side)
        // YES later hitting 10 does not switch the lock: NO ask is
        // 91c then, which crossed 30 before the window -> ineligible.
        assertEquals(NONE, s.observe(q(20, 10)))
        assertEquals("NO", s.side); assertFalse(s.eligible)
        assertEquals("CROSSED_30_BEFORE_5MIN", s.ineligibleReason)
    }
    @Test fun crossed30Before5MinIneligibleNeverBuys() {
        val s = locked()
        assertEquals(NONE, s.observe(q(300, 29))) // 10 min left, under 30
        assertFalse(s.classified)
        assertEquals(NONE, s.observe(q(599, 30))) // 5:01 left, reaches 30
        assertTrue(s.classified); assertFalse(s.eligible)
        assertEquals("CROSSED_30_BEFORE_5MIN", s.ineligibleReason)
        assertEquals(open + 599_000L, s.hit40AtMs)
        // Drops back under 30 in the window: still never buys.
        assertEquals(NONE, s.observe(q(650, 20)))
        assertEquals(NONE, s.observe(q(800, 5)))
        assertFalse(s.ordered)
    }
    @Test fun buyOnceInWindowAskUnder30() {
        val s = locked()
        assertEquals(NONE, s.observe(q(599, 29))) // before window: no buy
        // Exactly 5:00 left (sec600), ask 29 <30: BUY once at 30c.
        assertEquals(BUY, s.observe(q(600, 29)))
        assertEquals(BigDecimal(30), s.lastTrigger)
        assertTrue(s.classified); assertTrue(s.eligible)
        assertFalse(s.ordered) // signal alone is not an order
        // Latched: no repeat signal while awaiting the order outcome.
        assertEquals(NONE, s.observe(q(601, 20)))
        assertEquals(NONE, s.observe(q(700, 5)))
    }
    @Test fun askAtOrAbove30InWindowNoBuyThatQuote() {
        val s = locked()
        s.observe(q(599, 29))
        // Exactly 30c at 5:00 left is in the window, not before it:
        // no buy on this quote, and not ineligible.
        assertEquals(NONE, s.observe(q(600, 30)))
        assertFalse(s.classified)
        assertEquals(NONE, s.observe(q(601, 45)))
        // Back under 30 in the window: the resting buy still places.
        assertEquals(BUY, s.observe(q(602, 29)))
    }
    @Test fun lockInsideWindowBuysImmediately() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(650, 40))
        // First hit-10 at sec660 (4 min left), ask 10 <30: BUY now.
        assertEquals(BUY, s.observe(q(660, 10)))
        assertEquals("YES", s.side)
    }
    @Test fun noBuyAtOrAfterClose() {
        val s = locked()
        s.observe(q(599, 29))
        assertEquals(NONE, s.observe(q(900, 20))) // 0 min left
        assertEquals(NONE, s.observe(q(901, 20)))
    }
    @Test fun restingThenFillHoldsNeverSells() {
        val s = locked()
        assertEquals(BUY, s.observe(q(600, 25)))
        s.onOrderResting(partiallyFilled = false)
        assertTrue(s.ordered); assertTrue(s.resting); assertFalse(s.holding)
        assertEquals(NONE, s.observe(q(700, 90))) // resting: no signal
        s.onBuyFilled(BigDecimal(30))
        assertTrue(s.holding); assertTrue(s.everBought); assertFalse(s.resting)
        // Crash to 1c: never sells, holds to settlement.
        assertEquals(NONE, s.observe(q(800, 1)))
        assertFalse(s.sellDue(BigDecimal(1), close - 60_000L))
        assertNull(s.sellReason(BigDecimal(1), close - 60_000L))
    }
    @Test fun partialRestingIsHoldingPending() {
        val s = locked()
        assertEquals(BUY, s.observe(q(600, 25)))
        s.onOrderResting(partiallyFilled = true)
        assertTrue(s.ordered); assertTrue(s.resting); assertTrue(s.holding)
        assertEquals(NONE, s.observe(q(700, 5)))
    }
    @Test fun zeroFillStandsDownNoRepeat() {
        val s = locked()
        assertEquals(BUY, s.observe(q(600, 25)))
        s.onBuyNoFill(BigDecimal(25))
        assertTrue(s.ordered); assertFalse(s.resting)
        assertEquals(NONE, s.observe(q(610, 20)))
        assertEquals(NONE, s.observe(q(800, 5)))
    }
    @Test fun skippedSignalCanRetryInWindow() {
        val s = locked()
        assertEquals(BUY, s.observe(q(600, 25)))
        s.onBuySkipped() // definite no-order skip (budget/gate)
        assertFalse(s.ordered)
        assertEquals(BUY, s.observe(q(601, 24)))
    }
    @Test fun onSoldDoesNotRearm() {
        val s = locked()
        assertEquals(BUY, s.observe(q(600, 25)))
        s.onBuyFilled(BigDecimal(30)); s.onSold()
        assertFalse(s.holding); assertTrue(s.ordered)
        assertEquals(NONE, s.observe(q(700, 10)))
    }
    @Test fun serverSeededVerdicts() {
        // Server ineligible verdict: never buys.
        var s = state(); s.seedSide("YES")
        s.seedClassification(false, "CROSSED_30_BEFORE_5MIN")
        assertEquals(NONE, s.observe(q(650, 20)))
        // Server eligible seed does not block the window BUY, and a
        // later ineligible verdict (crossed 30 before window) wins.
        s = state(); s.seedSide("YES"); s.seedClassification(true)
        assertEquals(NONE, s.observe(q(300, 35))) // crossed before window
        assertFalse(s.eligible)
        assertEquals(NONE, s.observe(q(650, 20)))
        s = state(); s.seedSide("YES"); s.seedClassification(true)
        assertEquals(BUY, s.observe(q(650, 20)))
    }
    @Test fun noSideMirrorBuys() {
        val s = state()
        s.observe(qNo(0, 50)); s.observe(qNo(10, 10))
        assertEquals("NO", s.side)
        assertEquals(NONE, s.observe(qNo(599, 29)))
        assertEquals(BUY, s.observe(qNo(600, 29)))
        val rule = s.rule()!!
        assertEquals(95, rule.id); assertTrue(rule.mirrored); assertEquals("NO", rule.side)
    }
    @Test fun sizingStakeCapAndContracts() {
        // Stake: percent floored, capped at $250.
        assertEquals(300L, KalshiSlowBulkStrategy.stake(6000, 5)) // $60 at 5%
        assertEquals(25000L, KalshiSlowBulkStrategy.stake(10_000_000, 10)) // $250 cap
        assertEquals(25000L, KalshiSlowBulkStrategy.stake(500_000, 5)) // exactly $250
        assertEquals(24999L, KalshiSlowBulkStrategy.stake(499_999, 5)) // floored
        assertEquals(20L, KalshiSlowBulkStrategy.stake(1000, 2))
        assertEquals(0L, KalshiSlowBulkStrategy.stake(0, 5))
        assertEquals(5, KalshiSlowBulkStrategy.DEFAULT_PERCENT)
        assertEquals(listOf(1, 2, 5, 10), KalshiSlowBulkStrategy.PERCENTS)
        assertEquals(30L, KalshiSlowBulkStrategy.MIN_BUDGET_CENTS)
        // Contracts: floor(stake/30c), cap 833, line ignored.
        assertEquals(10, KalshiSlowBulkStrategy.contractsFor(300L, BigDecimal(30)))
        assertEquals(1, KalshiSlowBulkStrategy.contractsFor(30L, BigDecimal("99")))
        assertEquals(0, KalshiSlowBulkStrategy.contractsFor(29L, BigDecimal(30))) // too small: no trade
        assertEquals(833, KalshiSlowBulkStrategy.contractsFor(25000L, BigDecimal(30)))
        assertEquals(833, KalshiSlowBulkStrategy.contractsFor(1_000_000L, BigDecimal(30)))
        assertEquals(30L, KalshiSlowBulkStrategy.minStakeForLine(BigDecimal("50.30")))
    }
    @Test fun versionAndRuleId() {
        assertEquals("btc-maker30-hit10-5min-v16", KalshiSlowBulkStrategy.VERSION)
        assertEquals(95, KalshiSlowBulkStrategy.RULE_ID)
        assertEquals(833, KalshiSlowBulkStrategy.MAX_CONTRACTS)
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
