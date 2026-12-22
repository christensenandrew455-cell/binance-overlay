package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/**
 * Andrew's chop trail5 peak-2 system (approved 2026-12-19, replaces
 * reverse buyback). BTC 15m only. First side to cross down to 20c
 * locks. First buy cross up 40c. Normal exits: 35/40/45 dead zone
 * (guard 45 passed -> sell bid<=40; no guard -> sell bid<=35). Chop =
 * >=3 crossings of 40c (strict >40 state) in first 3m after first
 * buy, latched. In chop, holding also sells bid <= peak-5c (peak>=45);
 * after EVERY sell (trail or stop), buy back crossing up peak-2c (level
 * <90c, cancelled below 40c, normal rebuy then applies). Climbing
 * rebuy (Andrew 2026-12-20): bounce = sold cycle peaking <48c;
 * normal rebuy level = 40+2*bounces capped 48c, reset on a cycle
 * peaking >=48c; trail buyback = max(peak-2, escalated level).
 * Repeat; hold to settlement if no sell.
 */
internal object KalshiDeadZoneStrategy {
    const val VERSION = "btc-buy40-stop30-asktrail12-peak-noreset-v12"
    const val RULE_ID = 95
    const val MONITOR_MS = 250L
    const val MIN_BUDGET_CENTS = 42L // 40c buy mark + 2c limit cushion, 1 contract
    const val MAX_CONTRACTS = 160
    const val MAX_BUYS_PER_MARKET = 1000 // cap removed Andrew 2026-12-21
    fun buyCapReached(cycle:Int)=false
    val PERCENTS = listOf(1, 2, 5, 10)
    const val DEFAULT_PERCENT = 2
    val coins = setOf("BTC")
    private val HIT = BigDecimal(20)
    private val BUY = BigDecimal(40)
    private val TRAIL = BigDecimal(12) // trail12 Andrew 2026-12-21
    private val GUARD = BigDecimal(48)
    private val LOWER = BigDecimal(30)
    private val CAP = BigDecimal(90) // buyback level must be <90c (model)
    private val BOUNCE_PEAK = BigDecimal(48)
    private val REBUY_CAP = BigDecimal(48)
    const val CHOP_WINDOW_MS = 180_000L
    const val CHOP_CROSSINGS = 3
    private val zone = ZoneId.of("America/New_York")
    fun day(now: Instant = Instant.now()) = now.atZone(zone).toLocalDate().toString()
    fun percentStake(balance: Long, percent: Int = DEFAULT_PERCENT): Long {
        require(percent in PERCENTS)
        // A non-positive balance stakes 0 (cannot trade); never throw inside
        // settlement/heartbeat accounting and strand a settled position.
        if (balance <= 0L) return 0L
        val cents = balance.coerceAtMost(9_007_199_254_740_991L)
        return (cents / 100L * percent + (cents % 100L) * percent / 100L)
            .coerceAtMost(92L * MAX_CONTRACTS) // 90c cap +2c fee reserve/contract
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
    fun noTradeReason(balanceTooLow: Boolean, rejected: Int, errors: Int,
                      connectivityBlocked: Boolean = false): String = when {
        balanceTooLow -> "Balance too low to trade"
        // Live 2026-12-21 20:42: wifi out, review/exposure zeroed the
        // budget and the alert blamed balance ($51.07 vs $1.02 stake).
        connectivityBlocked -> "Connection lost / trade under review — server trading autonomously if armed"
        rejected > 0 -> "Setups seen but orders were rejected"
        errors > 0 -> "Errors are blocking trades"
        else -> "No 20 to 40 recovery / buyback seen"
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
        val buyMark: Int = 40 // first buy / normal rebuy mark
        var holding: Boolean = false; private set
        var everBought: Boolean = false; private set
        var peakAsk: BigDecimal? = null; private set
        var guardPassed: Boolean = false; private set
        var chopActive: Boolean = false; private set
        var crossings: Int = 0; private set
        var firstBuyAtMs: Long = 0L; private set
        var above40: Boolean? = null; private set
        // Armed after every sell (trail or stop): old peak, <90c.
        var buybackLevel: BigDecimal? = null; private set
        var bounces: Int = 0; private set
        val rebuyLevel: BigDecimal get() = BUY
        var fillPrice: BigDecimal = BUY; private set
        val stopLevel: BigDecimal get() = fillPrice - BigDecimal(10)
        val trailArmLevel: BigDecimal get() = fillPrice + BigDecimal(8)
        var lastSellReason: String? = null; private set
        // Trigger (cents) of the last BUY signal: 40 cross, at-peak buyback.
        var lastTrigger: BigDecimal = BUY; private set
        var lastBuyWasBuyback: Boolean = false; private set
        private var prevAskYes: BigDecimal? = null
        private var prevAskNo: BigDecimal? = null
        private var awaitingFill = false
        private var peakBeforeFill: BigDecimal? = null
        private var guardBeforeFill = false
        fun seedSide(s: String) { if (side == null && (s == "YES" || s == "NO")) side = s }
        /** Server arm tracked a higher peak than phone quotes saw. */
        fun seedPeak(cents: BigDecimal) {
            val p = peakAsk
            if (holding && (p == null || cents > p)) peakAsk = cents
            val pf = peakBeforeFill
            if (awaitingFill && (pf == null || cents > pf)) peakBeforeFill = cents
            if (cents >= trailArmLevel && (holding || awaitingFill)) guardPassed = true
        }
        fun seedGuard(passed: Boolean) { if (passed && holding) guardPassed = true }
        /** Server counted crossings phone quotes missed (rotation). */
        fun seedChop(firstBuyAt: Long, cross: Int, above: Boolean?, active: Boolean) {
            if (firstBuyAtMs == 0L && firstBuyAt > 0L) firstBuyAtMs = firstBuyAt
            if (cross > crossings) crossings = cross
            if (above40 == null) above40 = above
            if (active || crossings >= CHOP_CROSSINGS) chopActive = true
        }
        fun noteSellReason(reason: String?) { if (!reason.isNullOrBlank()) lastSellReason = reason }
        // Andrew 2026-12-21: peak/dip on ASK; bid spread noise sold winners.
        fun sellReason(ask: BigDecimal): String? {
            if (!holding) return null
            val peak = peakAsk
            return when {
                peak != null && peak >= trailArmLevel && ask <= peak - TRAIL ->
                    "CHOP_TRAIL_SELL"
                ask <= stopLevel -> "DEADZONE_STOP_SELL"
                else -> null
            }
        }
        fun sellDue(ask: BigDecimal): Boolean = sellReason(ask) != null
        /** Sell floor (cents): trigger line-3, never chase bid below. */
        fun sellFloor(): BigDecimal {
            val peak = peakAsk
            val line = if (lastSellReason == "CHOP_TRAIL_SELL" && peak != null) peak - TRAIL else stopLevel
            return (line - BigDecimal(3)).coerceAtLeast(BigDecimal.ONE)
        }
        private fun observeChop(ask: BigDecimal, atMs: Long) {
            if (firstBuyAtMs == 0L || atMs - firstBuyAtMs > CHOP_WINDOW_MS) return
            if (ask <= BigDecimal.ZERO || ask >= BigDecimal(100)) return
            val above = ask > BUY
            val prev = above40
            if (prev != null && above != prev) crossings++
            above40 = above
            if (crossings >= CHOP_CROSSINGS) chopActive = true
        }

        fun observe(q: KalshiPatternCatalog.Quote): Signal {
            val askYes = q.ask("YES"); val askNo = q.ask("NO")
            val s = side
            if (s == null) {
                val py = prevAskYes; val pn = prevAskNo
                prevAskYes = askYes; prevAskNo = askNo
                if (py != null && py > HIT && py < BigDecimal(100) && askYes <= HIT) side = "YES"
                else if (pn != null && pn > HIT && pn < BigDecimal(100) && askNo <= HIT) side = "NO"
                return Signal.NONE
            }
            val ask = q.ask(s); val bid = q.bid(s)
            val pAsk = if (s == "YES") prevAskYes else prevAskNo
            prevAskYes = askYes; prevAskNo = askNo
            observeChop(ask, q.observedAt.toEpochMilli())
            if (holding) {
                val p = peakAsk
                if (ask > BigDecimal.ZERO && ask < BigDecimal(100) &&
                    (p == null || ask > p)) peakAsk = ask
                if (ask >= trailArmLevel) guardPassed = true
                val reason = sellReason(ask)
                if (reason != null) { lastSellReason = reason; return Signal.SELL }
                return Signal.NONE
            }
            if (awaitingFill) {
                val pf = peakBeforeFill
                if (ask > BigDecimal.ZERO && ask < BigDecimal(100) &&
                    (pf == null || ask > pf)) peakBeforeFill = ask
                if (ask >= lastTrigger + BigDecimal(8)) guardBeforeFill = true // fill+8 arm, not absolute 48
                return Signal.NONE
            }
            val level = buybackLevel
            if (level != null) {
                // Only cross UP peak. Falls to 35 then cross 40: NO buy;
                // must come back up through peak (Andrew 2026-12-21).
                if (pAsk != null && pAsk < level && ask >= level &&
                    ask <= level + BigDecimal(2)) {
                    awaitingFill = true; peakBeforeFill = ask
                    guardBeforeFill = ask >= (level + BigDecimal(8))
                    lastTrigger = level; lastBuyWasBuyback = true
                    return Signal.BUY
                } else return Signal.NONE
            }
            if (everBought) return Signal.NONE // initial cross-40 first entry only
            val rebuy = rebuyLevel
            if (pAsk != null && pAsk < rebuy && ask >= rebuy && ask <= rebuy + BigDecimal(2)) {
                awaitingFill = true; peakBeforeFill = maxOf(rebuy, ask)
                guardBeforeFill = ask >= (rebuy + BigDecimal(8))
                lastTrigger = rebuy; lastBuyWasBuyback = false
                return Signal.BUY
            }
            return Signal.NONE
        }
        fun onBuyFilled(entryAsk: BigDecimal? = null, atMs: Long = 0L) {
            if (holding) return
            holding = true
            if (entryAsk != null && entryAsk > BigDecimal.ZERO) fillPrice = entryAsk
            if (!everBought) {
                everBought = true
                if (firstBuyAtMs == 0L && atMs > 0L) firstBuyAtMs = atMs
                if (above40 == null && entryAsk != null) above40 = entryAsk > BUY
            }
            peakAsk = listOfNotNull(peakBeforeFill, entryAsk, peakAsk).maxOrNull() ?: BUY
            guardPassed = guardBeforeFill || (peakAsk ?: BigDecimal.ZERO) >= trailArmLevel
            buybackLevel = null; lastSellReason = null
            awaitingFill = false; peakBeforeFill = null; guardBeforeFill = false
        }
        fun onBuyNoFill(currentAsk: BigDecimal? = null) {
            awaitingFill = false; peakBeforeFill = null; guardBeforeFill = false
            // Buyback cross consumed with no fill: level stays armed,
            // fresh cross up peak required. Never cancels to 40.
        }
        fun onSold(currentAsk: BigDecimal? = null) {
            val peak = peakAsk
            holding = false; peakAsk = null; guardPassed = false
            awaitingFill = false; peakBeforeFill = null; guardBeforeFill = false
            // Climbing rebuy: bounce (peak <48) raises next line +2c;
            // a cycle peaking >=48 resets it to 40.
            bounces = 0
            // Andrew 2026-12-21: buyback after EVERY sell, stop included
            // (peak 41, stop sell at 30, buyback crossing up 41). Same
            // at-peak rule as trail sells; peak>=90 done, no reset to 40.
            buybackLevel = if (peak != null) {
                val level = peak // buyback at peak, Andrew 2026-12-21
                if (level > BigDecimal.ZERO && level < CAP) level else null
            } else null
            lastSellReason = null
        }
        fun rule(): KalshiPatternCatalog.Rule? = side?.let {
            KalshiPatternCatalog.Rule(RULE_ID, it == "NO", 20, buyMark, 0, 15, it, 0, 24, 0, 0, 0, coins)
        }
    }
}
