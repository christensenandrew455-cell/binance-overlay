package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/**
 * Andrew's leave-10 method (approved 2026-12-28): BTC 15m only.
 * First side whose ask hits <=10c locks (cross from >10c). Buy ONCE
 * when that side leaves back up through 10c (prev ask <=10c, now
 * >10c) with <=150 seconds left, at the current ask (taker IOC
 * limit 99c server-side, no max buy price), hold to settlement.
 * No stop, no trailing stop, no sell, once per market. Stake =
 * percent of balance floored, capped at $304/buy; contracts =
 * floor(stake/ask), never rounded up.
 */
internal object KalshiSlowBulkStrategy {
    const val VERSION = "btc-leave10-hit10-150s-hold-v17"
    // Ledger rule id kept at 95 so unresolved rows/exposure from the
    // previous build still reconcile under the same rule; VERSION is
    // the strategy gate the server checks.
    const val RULE_ID = 95
    const val MONITOR_MS = 250L
    // Smallest stake that can buy 1 contract just above 10c.
    // A stake below that must not trade (never rounded up).
    const val MIN_BUDGET_CENTS = 11L
    const val MAX_CONTRACTS = 10_000
    const val MAX_STAKE_CENTS = 30_400L // $304 per buy cap (Andrew)
    val PERCENTS = listOf(1, 2, 5, 10)
    const val DEFAULT_PERCENT = 5
    val coins = setOf("BTC")
    private val HIT = BigDecimal(10)
    val LIMIT_PRICE = BigDecimal(99)
    const val WINDOW_MS = 150_000L // buy window: 150-0s left
    private val zone = ZoneId.of("America/New_York")
    fun day(now: Instant = Instant.now()) = now.atZone(zone).toLocalDate().toString()
    fun percentStake(balance: Long, percent: Int = DEFAULT_PERCENT): Long {
        require(percent in PERCENTS)
        // A non-positive balance stakes 0 (cannot trade); never throw inside
        // settlement/heartbeat accounting and strand a settled position.
        if (balance <= 0L) return 0L
        val cents = balance.coerceAtMost(9_007_199_254_740_991L)
        return (cents / 100L * percent + (cents % 100L) * percent / 100L)
            .coerceAtMost(MAX_STAKE_CENTS)
    }
    /** Exactly percent of balance floored, capped at $304. If that is
     * below MIN_BUDGET_CENTS (1 contract just above 10c) the stake cannot
     * trade: Andrew's rule is it should not trade at all, not bump up.
     * START logs STAKE_TOO_SMALL so this is never silent. */
    fun stake(balance: Long, percent: Int = DEFAULT_PERCENT): Long =
        percentStake(balance, percent)
    // Daily realized cutoffs retained from the previous live strategy.
    fun cutoff(opening: Long, net: Long): String? {
        if (opening <= 0) return null
        val loss = opening / 10L + if (opening % 10L == 0L) 0L else 1L
        val profit = opening / 4L + if (opening % 4L == 0L) 0L else 1L
        return when {
            net <= -loss -> "DAILY_LOSS_CUTOFF"
            net >= profit -> "DAILY_PROFIT_CUTOFF"
            else -> null
        }
    }

    /** Contracts for the one buy: floor(stake/ask), never rounded
     * up. Stake too small for 1 contract at the ask returns 0. */
    fun contractsFor(stakeCents: Long, buyLine: BigDecimal): Int {
        if (stakeCents < MIN_BUDGET_CENTS || buyLine <= BigDecimal.ZERO) return 0
        return (BigDecimal(stakeCents).divide(buyLine, 0, java.math.RoundingMode.FLOOR))
            .toInt().coerceIn(0, MAX_CONTRACTS)
    }
    /** Smallest stake (whole cents) that buys >= 1 contract at ask. */
    fun minStakeForLine(buyLine: BigDecimal): Long =
        buyLine.setScale(0, java.math.RoundingMode.CEILING).toLong().coerceAtLeast(MIN_BUDGET_CENTS)

    /** Second into the 15-min market for a quote time, 0..899.
     * Kept for logging/trace helpers; no time-of-market gate uses it. */
    fun secondIndex(closeEpochMs: Long, atEpochMs: Long): Int =
        ((atEpochMs - (closeEpochMs - 900_000L)) / 1000L).toInt().coerceIn(0, 899)

    enum class Signal { NONE, BUY, SELL }

    /** Andrew 2026-12-18: alert if no trade for 1 hour while active.
     * One alert, repeat at most hourly, any fill resets the clock. */
    class NoTradeAlertTimer(startMs: Long) {
        private var lastFillMs = startMs
        private var lastAlertMs = 0L
        fun onFill(nowMs: Long) { lastFillMs = nowMs; lastAlertMs = 0L }
        fun due(nowMs: Long, active: Boolean): Boolean {
            if (!active) return false
            val base = maxOf(lastFillMs, lastAlertMs)
            if (nowMs - base < 3_600_000L) return false
            lastAlertMs = nowMs; return true
        }
    }
    /** Dedupe alerts: first per key, one summary at 3rd repeat, then silent. */
    class AlertDeduper {
        private val counts = HashMap<String, Int>()
        fun shouldAlert(key: String): Boolean {
            val n = (counts[key] ?: 0) + 1; counts[key] = n
            return n == 1 || n == 3
        }
        fun count(key: String) = counts[key] ?: 0
    }
    fun plainReason(code: String): String = when {
        "RATE_LIMIT" in code || "429" in code -> "Kalshi rate limit cooldown"
        "STALE" in code -> "price quote was stale"
        "BUDGET" in code || "BALANCE" in code || "INSUFFICIENT" in code -> "balance too low"
        "DAILY" in code && "LOSS" in code -> "daily loss cutoff hit"
        "DAILY" in code -> "daily profit cutoff hit"
        "FUNDING" in code -> "money was not ready in the right account"
        "NOT_MATCHED" in code || "REJECT" in code -> "server rejected the order"
        "NO_FILL" in code || "FILLED_0" in code -> "order filled zero contracts"
        "DISARM" in code || "ARM" in code -> "server trigger failed, using phone fallback"
        "ENTRY_NOT_ALLOWED" in code -> "trading was paused or locked"
        "CLAIM" in code -> "an earlier trade still needs review"
        "SETTLEMENT" in code -> "settlement check failed"
        "STREAM" in code -> "price stream died"
        "REVIEW" in code -> "trade needs manual review, trading locked"
        else -> "an error blocked it"
    }
    fun noTradeReason(balanceTooLow: Boolean, rejected: Int, errors: Int,
                      connectivityBlocked: Boolean = false): String = when {
        balanceTooLow -> "Balance too low to trade"
        // Live 2026-12-21 20:42: wifi out, review/exposure zeroed the
        // budget and the alert blamed balance ($51.07 vs $1.02 stake).
        connectivityBlocked -> "Connection lost / trade under review — server trading autonomously if armed"
        rejected > 0 -> "Setups seen but orders were rejected"
        errors > 0 -> "Errors are blocking trades"
        else -> "No leave-10 setup seen (no side hit 10c then left back up through 10c in the last 150 seconds)"
    }

    // Legacy sell pacing helpers: leave-10 never sells, but the worker's
    // (now unreachable) sell-fallback code still references them.
    const val SELL_RETRY_MS = 250L
    const val MAX_SELL_ATTEMPTS = 1000
    fun sellRetryDue(nextAttemptAt: Long, now: Long): Boolean = now >= nextAttemptAt

    /** Pure per-market state machine. Prices are each side's ask in
     * cents; [closeEpochMs] anchors the 5-0 min-left buy window.
     * Field names hit20AtMs/hit40AtMs/dt30Ms are kept for the
     * classification JSON shape: hit20AtMs carries the hit-10 time,
     * hit40AtMs carries the crossed-30-before-window time (0 if
     * none), dt30Ms is unused (null). */
    class State(private val closeEpochMs: Long) {
        var side: String? = null; private set
        var holding: Boolean = false; private set
        var everBought: Boolean = false; private set
        /** The one buy order for this market has been placed
         * (filled or definitively zero-filled). Once per
         * market: never orders again. A BUY *signal* alone does not
         * set this; see awaitingFill/onBuySkipped. */
        var ordered: Boolean = false; private set
        /** Legacy resting flag (leave-10 IOC never rests). */
        var resting: Boolean = false; private set
        var classified: Boolean = false; private set
        var eligible: Boolean = false; private set
        var ineligibleReason: String? = null; private set
        var dt30Ms: Long? = null; private set
        var hit20AtMs: Long = 0L; private set // hit-10 time (legacy field name)
        var hit40AtMs: Long = 0L; private set // leave/order time (legacy field name)
        // Entry ask of the BUY signal (the leave landing price).
        var lastTrigger: BigDecimal = BigDecimal(10); private set
        var lastSellLine: BigDecimal? = null; private set
        var lastSellReason: String? = null; private set
        var fillPrice: BigDecimal? = null; private set
        private var prevAskYes: BigDecimal? = null
        private var prevAskNo: BigDecimal? = null
        private var awaitingFill = false

        fun seedSide(s: String) { if (side == null && (s == "YES" || s == "NO")) side = s }
        /** Server classification verdict (takeover/autonomous arm, or
         * a fill proves eligibility). */
        fun seedClassification(eligibleVerdict: Boolean, reason: String? = null,
                               dt30: Long? = null, hit40At: Long = 0L) {
            if (ordered || holding) return
            if (eligibleVerdict) {
                if (classified) return
                classified = true; eligible = true; ineligibleReason = null
            } else {
                classified = true; eligible = false
                ineligibleReason = reason ?: "INELIGIBLE"
            }
            if (dt30 != null) dt30Ms = dt30
            if (hit40At > 0L) hit40AtMs = hit40At
        }
        fun noteSellReason(reason: String?) { if (!reason.isNullOrBlank()) lastSellReason = reason }
        /** Leave-10 never sells: fills hold to settlement. */
        fun sellDue(ask: BigDecimal, atEpochMs: Long): Boolean = false
        fun sellReason(ask: BigDecimal, atEpochMs: Long): String? = null
        fun sellFloor(): BigDecimal = BigDecimal.ONE

        fun observe(q: KalshiPatternCatalog.Quote): Signal {
            val at = q.observedAt.toEpochMilli()
            val askYes = q.ask("YES"); val askNo = q.ask("NO")
            val py = prevAskYes; val pn = prevAskNo
            prevAskYes = askYes; prevAskNo = askNo
            var s = side
            if (s == null) {
                // First side to hit 10c locks (cross from >10c, ask<100).
                if (py != null && py > HIT && py < BigDecimal(100) && askYes <= HIT) {
                    side = "YES"; hit20AtMs = at
                } else if (pn != null && pn > HIT && pn < BigDecimal(100) && askNo <= HIT) {
                    side = "NO"; hit20AtMs = at
                } else return Signal.NONE
                s = side
                return Signal.NONE // locked at <=10c; leave needs a later quote
            }
            if (ordered || holding || awaitingFill) return Signal.NONE
            if (classified && !eligible) return Signal.NONE
            val ask = q.ask(s!!)
            val prevAsk = if (s == "YES") py else pn
            val msLeft = closeEpochMs - at
            if (msLeft > WINDOW_MS || msLeft <= 0L) return Signal.NONE
            // Leave crossing in the last 150s: prev <=10c, now >10c.
            if (prevAsk != null && prevAsk > BigDecimal.ZERO && prevAsk <= HIT && ask > HIT && ask < BigDecimal(100)) {
                awaitingFill = true; lastTrigger = ask
                classified = true; eligible = true; hit40AtMs = at
                return Signal.BUY
            }
            return Signal.NONE
        }
        /** Legacy resting receipt handler (IOC never rests). */
        fun onOrderResting(partiallyFilled: Boolean = false) {
            ordered = true; resting = true; awaitingFill = false
            classified = true; eligible = true; ineligibleReason = null
            if (partiallyFilled) { holding = true; everBought = true }
        }
        fun onBuyFilled(entryAsk: BigDecimal? = null, atMs: Long = 0L) {
            holding = true; everBought = true; ordered = true; resting = false
            awaitingFill = false
            classified = true; eligible = true; ineligibleReason = null
            if (entryAsk != null && entryAsk > BigDecimal.ZERO) fillPrice = entryAsk
            lastSellLine = null; lastSellReason = null
        }
        /** Definitive zero fill (order placed, filled 0, nothing
         * resting): stand this market down, no repeat, no re-arm. */
        fun onBuyNoFill(currentAsk: BigDecimal? = null) {
            ordered = true; resting = false; awaitingFill = false
        }
        /** BUY signal definitively did not become an order: clear
         * the latch so a later leave crossing can signal again. */
        fun onBuySkipped() { if (!ordered && !holding) awaitingFill = false }
        fun onSold(currentAsk: BigDecimal? = null) {
            // Never sells by design; if a legacy/external exit ever
            // lands, the market does NOT re-arm: once per market.
            holding = false; resting = false; awaitingFill = false
            lastSellLine = null; lastSellReason = null
        }
        fun rule(): KalshiPatternCatalog.Rule? = side?.let {
            KalshiPatternCatalog.Rule(RULE_ID, it == "NO", 20, 40, 0, 15, it, 0, 24, 0, 0, 0, coins)
        }
    }
}
