package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/**
 * Andrew's 35/40/45 dead zone (restored 2026-12-18 evening, replaces
 * pure-40). BTC 15m only. First side to cross down to 20c is the only
 * side traded. Buy cross up through 40c only (never 45). Sell: if bid
 * passes guard 45, sell crossing down through 40; if guard never
 * passes, sell at lower 35. Rebuy at 40 on every fresh cross up.
 * Winners held to settlement. Wire VERSION stays v4.
 */
internal object KalshiDeadZoneStrategy {
    const val VERSION = "btc-deadzone-20-40-guard45-lower35-v4"
    const val RULE_ID = 95
    const val MONITOR_MS = 250L
    const val MIN_BUDGET_CENTS = 42L // 40c buy mark + 2c limit cushion, 1 contract
    const val MAX_CONTRACTS = 100
    val PERCENTS = listOf(1, 2, 5, 10)
    const val DEFAULT_PERCENT = 2
    val coins = setOf("BTC")
    private val HIT = BigDecimal(20)
    private val BUY = BigDecimal(40)
    private val GUARD = BigDecimal(45)
    private val LOWER = BigDecimal(35)
    private val zone = ZoneId.of("America/New_York")
    fun day(now: Instant = Instant.now()) = now.atZone(zone).toLocalDate().toString()
    fun percentStake(balance: Long, percent: Int = DEFAULT_PERCENT): Long {
        require(percent in PERCENTS)
        // A non-positive balance stakes 0 (cannot trade); never throw inside
        // settlement/heartbeat accounting and strand a settled position.
        if (balance <= 0L) return 0L
        val cents = balance.coerceAtMost(9_007_199_254_740_991L)
        return (cents / 100L * percent + (cents % 100L) * percent / 100L)
            .coerceAtMost((MIN_BUDGET_CENTS + 2L) * MAX_CONTRACTS) // +2c fee reserve/contract
    }
    /** Exactly percent of balance, no rounding up. If that is below
     * MIN_BUDGET_CENTS (1 contract) the stake cannot trade: Andrew's rule
     * is it should not trade at all, not bump up to 42c. START logs
     * STAKE_TOO_SMALL so this is never silent. */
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
    fun noTradeReason(balanceTooLow: Boolean, rejected: Int, errors: Int): String = when {
        balanceTooLow -> "Balance too low to trade"
        rejected > 0 -> "Setups seen but orders were rejected"
        errors > 0 -> "Errors are blocking trades"
        else -> "No 20 to 40 recovery seen"
    }

    // Sell retries are level-triggered (see State.observe) so pace actual
    // order attempts: at most one per second, and never past the server's
    // attempt bound (attempt>1000 is rejected as an invalid exit, which the
    // worker would otherwise treat as an uncertain exit and force-stop).
    const val SELL_RETRY_MS = 250L // was 1000: live 11:41 crash fell 40->29 across two paced retries
    const val MAX_SELL_ATTEMPTS = 1000
    fun sellRetryDue(nextAttemptAt: Long, now: Long): Boolean = now >= nextAttemptAt

    /** Pure per-market state machine. Prices are executable ask (buy/hit)
     * and bid (guard/sell) for the traded side, in cents. */
    class State {
        var side: String? = null; private set
        val buyMark: Int = 40 // always 40; never 45
        var holding: Boolean = false; private set
        var guardPassed: Boolean = false; private set
        private var prevAskYes: BigDecimal? = null
        private var prevAskNo: BigDecimal? = null
        private var prevBid: BigDecimal? = null
        private var awaitingFill = false
        private var guardBeforeFill = false
        /** Seed locked side from a server fill event when the hit cross
         * was trimmed/dropped before the phone state saw it. */
        fun seedSide(s: String) { if (side == null && (s == "YES" || s == "NO")) side = s }

        /** Feed one quote. Returns a signal; caller executes and then calls
         * [onBuyFilled]/[onBuyNoFill]/[onSold] with the actual result. */
        fun observe(q: KalshiPatternCatalog.Quote): Signal {
            val askYes = q.ask("YES"); val askNo = q.ask("NO")
            val s = side
            if (s == null) {
                val py = prevAskYes; val pn = prevAskNo
                prevAskYes = askYes; prevAskNo = askNo
                if (py != null && py > HIT && askYes <= HIT) { side = "YES"; prevBid = q.bid("YES") }
                else if (pn != null && pn > HIT && askNo <= HIT) { side = "NO"; prevBid = q.bid("NO") }
                return Signal.NONE
            }
            val ask = q.ask(s); val bid = q.bid(s)
            val pAsk = if (s == "YES") prevAskYes else prevAskNo
            prevAskYes = askYes; prevAskNo = askNo; prevBid = bid
            if (holding) {
                if (bid >= GUARD) guardPassed = true
                // Guard passed: sell down through 40. Guard never
                // passed: sell at lower 35. Level-triggered so
                // rejected/no-fill sells retry while bid stays low.
                if (guardPassed && bid <= BUY) return Signal.SELL
                if (!guardPassed && bid <= LOWER) return Signal.SELL
                return Signal.NONE
            }
            // Guard can pass between buy cross and fill accounting;
            // remember it so the exit is sell-40, not sell-35.
            if (awaitingFill && bid >= GUARD) guardBeforeFill = true
            val mark = BUY
            if (pAsk != null && pAsk < mark && ask >= mark && ask <= mark + BigDecimal(2)) {
                awaitingFill = true; guardBeforeFill = bid >= GUARD
                return Signal.BUY
            }
            return Signal.NONE
        }
        fun onBuyFilled() {
            // Idempotent: the worker calls this from fill accounting, which
            // may complete after the buy call returns. A repeat call must
            // not clear a guard that already passed.
            if (holding) return
            holding = true; guardPassed = guardBeforeFill
            awaitingFill = false; guardBeforeFill = false
        }
        fun onBuyNoFill() { awaitingFill = false; guardBeforeFill = false }
        fun markGuardPassed() { if (holding) guardPassed = true }
        fun onSold(reason: Signal) {
            holding = false; guardPassed = false
            awaitingFill = false; guardBeforeFill = false
            // buyMark stays 40 always: no 45c re-entry.
        }
        fun rule(): KalshiPatternCatalog.Rule? = side?.let {
            KalshiPatternCatalog.Rule(RULE_ID, it == "NO", 20, buyMark, 0, 15, it, 0, 24, 0, 0, 0, coins)
        }
    }
}
