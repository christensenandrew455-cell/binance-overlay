package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/**
 * Andrew's filtered leave-10 method (approved 2026-12-30): BTC 15m
 * only. First side ask <=10c locks. Buy ONCE at the FIRST leave
 * back up through 10c with <=150s left, only if every BTC filter
 * passes (all 24 hours, Andrew 2026-12-30): BTC within $34
 * of target, BTC not
 * falling prior 60s (oriented), prior 5-min BTC range < $190.
 * Sell whole position at bid <=7c only if BTC EMA10 (oriented)
 * falling over 15s; otherwise hold to settlement. No other
 * sells/stops/repeats. Sizing: custom = test, chosen % (max 50%);
 * full = real balance, chosen % like custom (Andrew 2027-01-01).
 * Stake cap $304; contracts=floor(stake/ask), never rounded up.
 * Daily profit cutoff $2,000 net, first trading day exempt.
 */
internal object KalshiSlowBulkStrategy {
    const val VERSION = "btc-leave10-filtered-sell7ema-24h-v29"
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
    // Chosen % in both full and custom. Max 50% ever.
    val PERCENTS = listOf(1, 2, 5, 10, 15, 20, 30, 40, 50)
    const val DEFAULT_PERCENT = 5
    const val MAX_PERCENT = 50
    const val AUTO_SWITCH_CENTS = 300_000L // $3,000
    const val AUTO_STAKE_CENTS = 20_000L // ~$200/buy at/above $3,000
    const val DAILY_PROFIT_CAP_CENTS = 200_000L // $2,000/day
    val SELL_PRICE = BigDecimal(7)
    val coins = setOf("BTC")
    private val HIT = BigDecimal(10)
    val LIMIT_PRICE = BigDecimal(99)
    const val WINDOW_MS = 150_000L // buy window: 150-0s left
    private val zone = ZoneId.of("America/New_York")
    fun day(now: Instant = Instant.now()) = now.atZone(zone).toLocalDate().toString()
    fun percentStake(balance: Long, percent: Int = DEFAULT_PERCENT): Long {
        require(percent in 1..MAX_PERCENT)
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
    /** Andrew sizing: chosen % in full (real) and custom (test). */
    fun stakeFor(balance: Long, custom: Boolean, percent: Int = DEFAULT_PERCENT): Long =
        percentStake(balance, percent)
    /** Effective % of balance the stake represents (wire value). */
    fun effectivePercent(balance: Long, custom: Boolean, percent: Int = DEFAULT_PERCENT): Double =
        if (balance <= 0L) 0.0
        else minOf(MAX_PERCENT.toDouble(), stakeFor(balance, custom, percent) * 100.0 / balance)
    // $2,000/day net profit cutoff; first trading day exempt.
    // Old +25%/-10% cutoffs are gone.
    fun cutoff(opening: Long, net: Long, firstDay: Boolean = false): String? =
        if (!firstDay && net >= DAILY_PROFIT_CAP_CENTS) "DAILY_PROFIT_CUTOFF" else null
    fun dailyCutoffHit(net: Long, firstDay: Boolean): Boolean =
        !firstDay && net >= DAILY_PROFIT_CAP_CENTS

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
        else -> "No filtered leave-10 setup seen (hit 10c, leave in last 150s, BTC filters pass)"
    }

    // Sell pacing helpers for the sell-7 EMA fallback.
    const val SELL_RETRY_MS = 250L
    const val MAX_SELL_ATTEMPTS = 1000
    fun sellRetryDue(nextAttemptAt: Long, now: Long): Boolean = now >= nextAttemptAt

    /** BTC 1s series (BRTI relay frames), mirror of server
     * lib/kalshi-btc.js: buy filters + EMA10 sell gate.
     * Missing/stale/short history fails closed. */
    class BtcTracker {
        private val samples = ArrayDeque<Pair<Long, Double>>() // ms, usd
        @Synchronized fun push(t: Long, p: Double) {
            if (t <= 0L || !p.isFinite() || p <= 0.0) return
            val last = samples.lastOrNull()
            if (last != null && t < last.first) return
            if (last != null && t / 1000L == last.first / 1000L) {
                samples.removeLast(); samples.addLast(t to p)
            } else samples.addLast(t to p)
            while (samples.isNotEmpty() && samples.first().first < t - 420_000L)
                samples.removeFirst()
        }
        @Synchronized fun exportJson(): org.json.JSONArray {
            val a = org.json.JSONArray()
            for ((t, p) in samples) a.put(org.json.JSONArray().put(t).put(p))
            return a
        }
        @Synchronized fun size() = samples.size
        @Synchronized fun spanMs(): Long =
            if (samples.size < 2) 0L else samples.last().first - samples.first().first
        /** Merge server-registry history (out-of-order safe): phone
         * relay gaps (Wi-Fi) must not leave 60s/5-min lookback holes
         * that filter a setup HISTORY_SHORT while server ran fine. */
        @Synchronized fun mergeJson(a: org.json.JSONArray?) {
            if (a == null) return
            val bySec = sortedMapOf<Long, Pair<Long, Double>>()
            for ((t, pr) in samples) bySec[t / 1000L] = t to pr
            for (i in 0 until a.length()) {
                val r = a.optJSONArray(i) ?: continue
                val t = r.optLong(0); val pr = r.optDouble(1)
                if (t <= 0L || !pr.isFinite() || pr <= 0.0) continue
                val prev = bySec[t / 1000L]
                if (prev == null || t >= prev.first) bySec[t / 1000L] = t to pr
            }
            samples.clear(); samples.addAll(bySec.values)
            val last = samples.lastOrNull()?.first ?: return
            while (samples.isNotEmpty() && samples.first().first < last - 420_000L)
                samples.removeFirst()
        }
        private fun latestAtOrBefore(atMs: Long): Pair<Long, Double>? =
            samples.lastOrNull { it.first <= atMs }
        /** null = pass; otherwise the filter reason. */
        @Synchronized fun filterReason(side: String, targetUsd: Double, atMs: Long): String? {
            if (!targetUsd.isFinite() || targetUsd <= 0.0) return "BTC_TARGET_MISSING"
            val now = latestAtOrBefore(atMs) ?: return "BTC_DATA_MISSING"
            if (atMs - now.first > 5_000L) return "BTC_DATA_MISSING"
            if (kotlin.math.abs(now.second - targetUsd) > 34.0)
                return "BTC_TOO_FAR_FROM_TARGET"
            val ago60 = latestAtOrBefore(atMs - 60_000L)
                ?: return "BTC_HISTORY_SHORT"
            if ((atMs - 60_000L) - ago60.first > 5_000L) return "BTC_HISTORY_SHORT"
            val sign = if (side == "YES") 1.0 else -1.0
            if (sign * (now.second - ago60.second) < 0.0) return "BTC_FALLING_60S"
            val start = atMs - 300_000L
            val first = samples.firstOrNull { it.first >= start - 5_000L }
                ?: return "BTC_HISTORY_SHORT"
            if (first.first > start + 5_000L) return "BTC_HISTORY_SHORT"
            var hi = Double.NEGATIVE_INFINITY; var lo = Double.POSITIVE_INFINITY
            for ((t, p) in samples) if (t in start..atMs) {
                if (p > hi) hi = p; if (p < lo) lo = p
            }
            if (!(hi - lo < 190.0)) return "BTC_RANGE_5M_TOO_WIDE"
            return null
        }
        @Synchronized fun emaFalling(side: String, targetUsd: Double, atMs: Long): Boolean {
            if (!targetUsd.isFinite() || targetUsd <= 0.0) return false
            val rows = samples.filter { it.first <= atMs }
            if (rows.size < 26) return false
            if (atMs - rows.last().first > 5_000L) return false
            val sign = if (side == "YES") 1.0 else -1.0
            val alpha = 2.0 / 11.0
            var ema = sign * (rows[0].second - targetUsd)
            var agoEma: Double? = null; var agoT = 0L
            for ((i, r) in rows.withIndex()) {
                if (i > 0) ema = alpha * (sign * (r.second - targetUsd)) + (1 - alpha) * ema
                if (r.first <= atMs - 15_000L) { agoEma = ema; agoT = r.first }
            }
            val ago = agoEma ?: return false
            if ((atMs - 15_000L) - agoT > 5_000L) return false
            return ema <= ago
        }
    }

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
        // Set by the worker: shared BTC tracker + this market target.
        var btc: BtcTracker? = null
        var targetUsd: Double = 0.0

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
        /** Sell at bid <=7c only if BTC EMA10 oriented falling 15s. */
        fun sellDue(bid: BigDecimal, atEpochMs: Long): Boolean {
            val s = side ?: return false
            return holding && bid > BigDecimal.ZERO && bid <= SELL_PRICE &&
                btc?.emaFalling(s, targetUsd, atEpochMs) == true
        }
        fun sellReason(bid: BigDecimal, atEpochMs: Long): String? =
            if (sellDue(bid, atEpochMs)) "SELL7_EMA10_FALLING" else null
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
            if (holding) {
                val bid = q.bid(s!!)
                if (sellDue(bid, at)) {
                    lastSellLine = SELL_PRICE
                    lastSellReason = "SELL7_EMA10_FALLING"
                    return Signal.SELL
                }
                return Signal.NONE
            }
            if (ordered || awaitingFill) return Signal.NONE
            if (classified && !eligible) return Signal.NONE
            val ask = q.ask(s!!)
            val prevAsk = if (s == "YES") py else pn
            val msLeft = closeEpochMs - at
            if (msLeft > WINDOW_MS || msLeft <= 0L) return Signal.NONE
            // FIRST leave crossing in the last 150s decides: every
            // BTC filter must pass or no buy this market.
            if (prevAsk != null && prevAsk > BigDecimal.ZERO && prevAsk <= HIT && ask > HIT && ask < BigDecimal(100)) {
                // filterReason returns null on PASS; do not elvis it
                // into DATA_MISSING (that blocked every phone buy).
                val tracker = btc
                val reason = if (tracker == null) "BTC_DATA_MISSING"
                    else tracker.filterReason(s!!, targetUsd, at)
                classified = true; hit40AtMs = at
                if (reason != null) {
                    eligible = false; ineligibleReason = "FILTERED_$reason"
                    return Signal.NONE
                }
                awaitingFill = true; lastTrigger = ask
                eligible = true; ineligibleReason = null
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
            // Sold: market does NOT re-arm a buy: once per market.
            holding = false; resting = false; awaitingFill = false
            lastSellLine = null; lastSellReason = null
        }
        fun rule(): KalshiPatternCatalog.Rule? = side?.let {
            KalshiPatternCatalog.Rule(RULE_ID, it == "NO", 20, 40, 0, 15, it, 0, 24, 0, 0, 0, coins)
        }
    }
}
