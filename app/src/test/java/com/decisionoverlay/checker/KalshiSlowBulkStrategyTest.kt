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
    // Passing BTC: within $34 of target, rising, tiny 5-min range.
    // Stop at +810s: pushing through close would let the tracker's
    // 420s retention prune the 5-min window the buy at +751s needs
    // (live samples arrive in real time, never from the future).
    private fun passingBtc(dir: Double = 1.0): KalshiSlowBulkStrategy.BtcTracker {
        val b = KalshiSlowBulkStrategy.BtcTracker()
        var t = open - 600_000L
        while (t <= open + 810_000L) { b.push(t, 100000.0 + dir * (t - (open - 600_000L)) / 1000.0 * 0.01); t += 1000L }
        return b
    }
    private fun fallingBtc(): KalshiSlowBulkStrategy.BtcTracker {
        val b = KalshiSlowBulkStrategy.BtcTracker()
        var t = open - 600_000L
        while (t <= open + 810_000L) { b.push(t, 100050.0 - (t - (open - 600_000L)) / 1000.0 * 0.1); t += 1000L }
        return b
    }
    private fun state(dir: Double = 1.0) = KalshiSlowBulkStrategy.State(close).also {
        it.btc = passingBtc(dir); it.targetUsd = 100000.0 }
    private val NONE = KalshiSlowBulkStrategy.Signal.NONE
    private val BUY = KalshiSlowBulkStrategy.Signal.BUY
    /** YES locks at sec10 (ask 50 -> 10); phone keeps watching it. */
    private fun locked(): KalshiSlowBulkStrategy.State {
        val s = state()
        assertEquals(NONE, s.observe(q(0, 50)))
        assertEquals(NONE, s.observe(q(10, 10))) // hit-10 locks YES
        assertEquals("YES", s.side)
        assertEquals(open + 10_000L, s.hit20AtMs) // hit20AtMs carries hit-10 time
        return s
    }


    @Test fun targetRefreshedAfterPrefetchAllowsBuy() {
        // Prefetched market: strike missing at arm (target 0), then
        // TARGET_REFRESH sets it before the leave window.
        val s = locked(); s.targetUsd = 0.0
        s.observe(q(749, 9))
        s.targetUsd = 100000.0
        assertEquals(BUY, s.observe(q(751, 14)))
    }
    @Test fun noLockWithoutCrossFromAbove10() {
        val s = state()
        assertEquals(NONE, s.observe(q(0, 10)))
        assertEquals(NONE, s.observe(q(700, 5)))
        assertNull(s.side)
        val s2 = state()
        s2.observe(q(0, 11)); s2.observe(q(10, 10))
        assertEquals("YES", s2.side)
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
        assertEquals(NONE, s.observe(q(20, 10)))
        assertEquals("NO", s.side)
    }
    @Test fun leaveBefore150sNoBuyLaterLeaveBuysOnce() {
        val s = locked()
        assertEquals(NONE, s.observe(q(300, 9)))
        assertEquals(NONE, s.observe(q(749, 20))) // leave, 151s left: no buy
        assertFalse(s.classified)
        assertEquals(NONE, s.observe(q(750, 9))) // back under, exactly 150s left
        // Leave crossing at 149s left, ask 14: BUY once at the ask.
        assertEquals(BUY, s.observe(q(751, 14)))
        assertEquals(BigDecimal(14), s.lastTrigger)
        assertTrue(s.classified); assertTrue(s.eligible)
        assertFalse(s.ordered)
        assertEquals(NONE, s.observe(q(752, 9)))
        assertEquals(NONE, s.observe(q(753, 20))) // once per market
    }
    @Test fun neverLeavesBackUpNoBuy() {
        val s = locked()
        assertEquals(NONE, s.observe(q(800, 8)))
        assertEquals(NONE, s.observe(q(899, 5)))
        assertFalse(s.ordered)
    }
    @Test fun noMaxBuyPriceJumpStillBuys() {
        val s = locked()
        assertEquals(NONE, s.observe(q(749, 9)))
        assertEquals(BUY, s.observe(q(751, 60)))
        assertEquals(BigDecimal(60), s.lastTrigger)
    }
    @Test fun lockInsideWindowNeedsLeaveAfter() {
        val s = state()
        s.observe(q(0, 50)); s.observe(q(800, 40))
        assertEquals(NONE, s.observe(q(801, 10))) // hit-10 locks, no buy yet
        assertEquals("YES", s.side)
        assertEquals(BUY, s.observe(q(802, 14))) // leave, 98s left
    }
    @Test fun noBuyAtOrAfterClose() {
        val s = locked()
        s.observe(q(899, 9))
        assertEquals(NONE, s.observe(q(900, 20)))
        assertEquals(NONE, s.observe(q(901, 20)))
    }
    @Test fun sellAt7OnlyIfEmaFalling() {
        // EMA rising (passingBtc): hold even at bid 1c.
        val s = locked()
        s.observe(q(749, 9)); assertEquals(BUY, s.observe(q(751, 14)))
        s.onBuyFilled(BigDecimal(14))
        assertTrue(s.holding); assertTrue(s.everBought); assertFalse(s.resting)
        assertEquals(NONE, s.observe(q(800, 1)))
        assertFalse(s.sellDue(BigDecimal(1), close - 60_000L))
        assertNull(s.sellReason(BigDecimal(1), close - 60_000L))
        // EMA falling + bid <=7c: SELL. Bid 8c: hold.
        val s2 = state(); s2.btc = fallingBtc()
        s2.observe(q(0, 50)); s2.observe(q(10, 10))
        s2.onBuyFilled(BigDecimal(14))
        assertEquals(NONE, s2.observe(q(800, 9))) // bid 8
        assertEquals(KalshiSlowBulkStrategy.Signal.SELL, s2.observe(q(801, 8))) // bid 7
        assertEquals("SELL7_EMA10_FALLING", s2.lastSellReason)
    }
    @Test fun all24HoursNoTimeGate() {
        // Andrew 2026-12-30: buys all 24 hours. 23:30 ET passes.
        val at = Instant.parse("2026-12-06T04:30:00Z").toEpochMilli() // 23:30 EST
        val b = KalshiSlowBulkStrategy.BtcTracker()
        var t = at - 600_000L
        while (t <= at) { b.push(t, 100000.0); t += 1000L }
        assertNull(b.filterReason("YES", 100000.0, at))
    }
    @Test fun filtersBlockBuy() {
        // BTC too far from target
        val s = state(); val far = KalshiSlowBulkStrategy.BtcTracker()
        var t = open - 600_000L
        while (t <= close) { far.push(t, 100100.0); t += 1000L }
        s.btc = far
        s.observe(q(0, 50)); s.observe(q(10, 10)); s.observe(q(749, 9))
        assertEquals(NONE, s.observe(q(751, 14)))
        assertTrue(s.classified); assertFalse(s.eligible)
        assertEquals("FILTERED_BTC_TOO_FAR_FROM_TARGET", s.ineligibleReason)
        assertEquals(NONE, s.observe(q(760, 9)))
        assertEquals(NONE, s.observe(q(761, 20))) // no later retry
        // BTC falling prior 60s (YES)
        val s2 = state(-1.0)
        s2.observe(q(0, 50)); s2.observe(q(10, 10)); s2.observe(q(749, 9))
        assertEquals(NONE, s2.observe(q(751, 14)))
        assertEquals("FILTERED_BTC_FALLING_60S", s2.ineligibleReason)
        // No BTC data fails closed
        val s3 = state(); s3.btc = KalshiSlowBulkStrategy.BtcTracker()
        s3.observe(q(0, 50)); s3.observe(q(10, 10)); s3.observe(q(749, 9))
        assertEquals(NONE, s3.observe(q(751, 14)))
        assertEquals("FILTERED_BTC_DATA_MISSING", s3.ineligibleReason)
    }
    @Test fun zeroFillStandsDownNoRepeat() {
        val s = locked()
        s.observe(q(749, 9)); assertEquals(BUY, s.observe(q(751, 14)))
        s.onBuyNoFill(BigDecimal(14))
        assertTrue(s.ordered); assertFalse(s.resting)
        assertEquals(NONE, s.observe(q(760, 9)))
        assertEquals(NONE, s.observe(q(761, 20)))
    }
    @Test fun skippedSignalCanRetryOnNextLeave() {
        val s = locked()
        s.observe(q(749, 9)); assertEquals(BUY, s.observe(q(751, 14)))
        s.onBuySkipped()
        assertFalse(s.ordered)
        assertEquals(NONE, s.observe(q(760, 9)))
        assertEquals(BUY, s.observe(q(761, 13)))
    }
    @Test fun onSoldDoesNotRearm() {
        val s = locked()
        s.observe(q(749, 9)); assertEquals(BUY, s.observe(q(751, 14)))
        s.onBuyFilled(BigDecimal(14)); s.onSold()
        assertFalse(s.holding); assertTrue(s.ordered)
        assertEquals(NONE, s.observe(q(800, 9)))
        assertEquals(NONE, s.observe(q(801, 20)))
    }
    @Test fun serverSeededSideWatchesForLeave() {
        val s = state(); s.seedSide("YES")
        assertEquals(NONE, s.observe(q(749, 9)))
        assertEquals(BUY, s.observe(q(751, 14)))
    }
    @Test fun noSideMirrorBuys() {
        val s = state(-1.0) // BTC falling = oriented not-falling for NO
        s.observe(qNo(0, 50)); s.observe(qNo(10, 10))
        assertEquals("NO", s.side)
        assertEquals(NONE, s.observe(qNo(749, 9)))
        assertEquals(BUY, s.observe(qNo(751, 14)))
        val rule = s.rule()!!
        assertEquals(95, rule.id); assertTrue(rule.mirrored); assertEquals("NO", rule.side)
    }
    @Test fun sizingStakeCapAndContracts() {
        // Stake: percent floored, capped at $304.
        assertEquals(300L, KalshiSlowBulkStrategy.stake(6000, 5))
        assertEquals(30400L, KalshiSlowBulkStrategy.stake(10_000_000, 10))
        assertEquals(30400L, KalshiSlowBulkStrategy.stake(608_000, 5))
        assertEquals(30399L, KalshiSlowBulkStrategy.stake(607_999, 5))
        assertEquals(20L, KalshiSlowBulkStrategy.stake(1000, 2))
        assertEquals(0L, KalshiSlowBulkStrategy.stake(0, 5))
        assertEquals(5, KalshiSlowBulkStrategy.DEFAULT_PERCENT)
        assertEquals(listOf(1, 2, 5, 10, 15, 20, 30, 40, 50), KalshiSlowBulkStrategy.PERCENTS)
        assertEquals(11L, KalshiSlowBulkStrategy.MIN_BUDGET_CENTS)
        // Contracts: floor(stake/ask), never round up.
        assertEquals(20, KalshiSlowBulkStrategy.contractsFor(300L, BigDecimal("14.3")))
        assertEquals(2125, KalshiSlowBulkStrategy.contractsFor(30400L, BigDecimal("14.3")))
        assertEquals(0, KalshiSlowBulkStrategy.contractsFor(10L, BigDecimal("14.3"))) // too small
        assertEquals(1, KalshiSlowBulkStrategy.contractsFor(99L, BigDecimal(99)))
        assertEquals(15L, KalshiSlowBulkStrategy.minStakeForLine(BigDecimal("14.3")))
    }
    @Test fun versionAndRuleId() {
        assertEquals("btc-leave10-filtered-sell7ema-24h-v28", KalshiSlowBulkStrategy.VERSION)
        assertEquals(95, KalshiSlowBulkStrategy.RULE_ID)
        assertEquals(10000, KalshiSlowBulkStrategy.MAX_CONTRACTS)
    }
    @Test fun sizingFullAutomaticVsCustom() {
        // Full: 50% under $3,000, ~$200/buy at/above, cap $304.
        assertEquals(3000L, KalshiSlowBulkStrategy.stakeFor(6000, false, 50))
        assertEquals(300L, KalshiSlowBulkStrategy.stakeFor(6000, false, 5))
        assertEquals(30400L, KalshiSlowBulkStrategy.stakeFor(300_000, false, 20))
        assertEquals(10000L, KalshiSlowBulkStrategy.stakeFor(1_000_000, false, 1))
        // Custom (test): chosen percent, max 50%.
        assertEquals(300L, KalshiSlowBulkStrategy.stakeFor(6000, true, 5))
        assertEquals(3000L, KalshiSlowBulkStrategy.stakeFor(6000, true, 50))
        assertEquals(5.0, KalshiSlowBulkStrategy.effectivePercent(6000, false, 5), 0.001)
        assertEquals(50.0, KalshiSlowBulkStrategy.effectivePercent(6000, false, 50), 0.001)
    }
    @Test fun dailyCutoff2000FirstDayExempt() {
        assertNull(KalshiSlowBulkStrategy.cutoff(6000, 199_999, false))
        assertEquals("DAILY_PROFIT_CUTOFF", KalshiSlowBulkStrategy.cutoff(6000, 200_000, false))
        assertNull(KalshiSlowBulkStrategy.cutoff(6000, 99_999_999, true))
        assertNull(KalshiSlowBulkStrategy.cutoff(6000, -50_000, false)) // no -10% cutoff
        assertTrue(KalshiSlowBulkStrategy.dailyCutoffHit(200_000, false))
        assertFalse(KalshiSlowBulkStrategy.dailyCutoffHit(200_000, true))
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
