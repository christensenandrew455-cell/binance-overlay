package com.decisionoverlay.checker

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId

/**
 * Andrew's slow-bulk repeat system (approved 2026-12-22; minutes/
 * hours/no-purple version approved 2026-12-23): BTC 15m only.
 * First side to hit 20c locks; no buy before hit-20. At the first cross
 * up through 40c the market is classified once: dt30 = cross40 time
 * minus the last time the locked side's ask was <=30c before that cross.
 * Fast (dt30 <= 5s, exactly 5s is fast), hit-40 minute outside
 * floor(minutes left) in {9,6,3,2,1}, or market-start hour ET outside
 * ELIGIBLE_HOURS_ET markets are never bought. Eligible markets buy
 * crossing UP through the blue buy line (KalshiSlowBulkLines, per
 * second into the market), NO buy limit (order price 99c, fills
 * wherever ask is), already above the blue line at classification
 * buys immediately. Sell the whole position when ask falls below the
 * red sell line; sell floor = trigger line-3, held on retries, no
 * step-down. NO purple: no buys or sells at/after second 796; holding
 * then holds to settlement, flat then is done. After every sell the
 * buy re-arms: repeats are unlimited. Ask triggers both sides; buy
 * executes at ask.
 */
internal object KalshiSlowBulkStrategy {
    const val VERSION = "btc-slowbulk-minutes-hours-nopurple-v15"
    // Ledger rule id kept at 95 so unresolved rows/exposure from the
    // previous build still reconcile under the same rule; VERSION is
    // the strategy gate the server checks.
    const val RULE_ID = 95
    const val MONITOR_MS = 250L
    // Smallest stake that can ever buy 1 contract: lowest buy line
    // 22.35c + 2c sizing reference, rounded up. Per buy, a stake below
    // that buy's line+2 buys zero contracts and must not trade (never
    // rounded up); see contractsFor/minStakeForLine.
    const val MIN_BUDGET_CENTS = 25L
    const val MAX_CONTRACTS = 160 // app-imposed cap, not Kalshi's
    val PERCENTS = listOf(1, 2, 5, 10)
    const val DEFAULT_PERCENT = 2
    val coins = setOf("BTC")
    private val HIT = BigDecimal(20)
    private val CROSS = BigDecimal(40)
    private val LE30 = BigDecimal(30)
    const val FAST_DT30_MS = 5_000L // dt30 <= 5s is fast, never bought
    const val TRADE_CUTOFF_SECOND = 796 // no buys/sells at/after
    val ELIGIBLE_MINUTE_FLOORS = setOf(9, 6, 3, 2, 1)
    val ELIGIBLE_HOURS_ET = setOf(0, 1, 3, 4, 7, 12, 13, 14, 15, 17, 18, 19, 21, 22, 23)
    private val zone = ZoneId.of("America/New_York")
    fun day(now: Instant = Instant.now()) = now.atZone(zone).toLocalDate().toString()
    fun percentStake(balance: Long, percent: Int = DEFAULT_PERCENT): Long {
        require(percent in PERCENTS)
        // A non-positive balance stakes 0 (cannot trade); never throw inside
        // settlement/heartbeat accounting and strand a settled position.
        if (balance <= 0L) return 0L
        val cents = balance.coerceAtMost(9_007_199_254_740_991L)
        return (cents / 100L * percent + (cents % 100L) * percent / 100L)
            .coerceAtMost(92L * MAX_CONTRACTS) // 90c max line +2c sizing ref/contract
    }
    /** Exactly percent of balance, no rounding up. If that is below
     * MIN_BUDGET_CENTS (1 contract at the lowest line) the stake cannot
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

    /** Contracts for one buy: fixed stake dollars figured from the
     * buy-line+2c reference, never rounded up, capped at 160. A stake
     * too small for one contract at this line returns 0 = do not trade.
     * (A high fill above the line therefore spends above the nominal
     * stake; that is the accepted no-limit sizing catch.) */
    fun contractsFor(stakeCents: Long, buyLine: BigDecimal): Int {
        if (stakeCents <= 0L) return 0
        val ref = buyLine + BigDecimal(2)
        if (ref <= BigDecimal.ZERO) return 0
        return BigDecimal(stakeCents).divide(ref, 0, RoundingMode.FLOOR)
            .toInt().coerceIn(0, MAX_CONTRACTS)
    }
    /** Smallest stake (whole cents) that buys >= 1 contract at [buyLine]. */
    fun minStakeForLine(buyLine: BigDecimal): Long =
        (buyLine + BigDecimal(2)).setScale(0, RoundingMode.CEILING).toLong()

    /** Market-start hour in ET (DST-aware), matching the server. */
    fun marketStartHourET(closeEpochMs: Long): Int =
        Instant.ofEpochMilli(closeEpochMs - 900_000L).atZone(zone).hour
    fun hourEligible(closeEpochMs: Long): Boolean =
        marketStartHourET(closeEpochMs) in ELIGIBLE_HOURS_ET

    /** Classification at first cross-40. Null = eligible slow-bulk;
     * otherwise the ineligible reason. Exactly 5s is fast; hit-40
     * floor(minutes left) must be 9/6/3/2/1 (ml=10.0 is floor 10,
     * not eligible; ml=1.0 is eligible, ml<1.0 is not); market-start
     * hour ET must be in ELIGIBLE_HOURS_ET. */
    fun ineligibleReason(dt30Ms: Long, minutesLeftMs: Long, closeEpochMs: Long): String? = when {
        dt30Ms <= FAST_DT30_MS -> "FAST_DT30"
        (minutesLeftMs / 60_000L).toInt() !in ELIGIBLE_MINUTE_FLOORS -> "MINUTE_GATE"
        !hourEligible(closeEpochMs) -> "HOUR_GATE"
        else -> null
    }

    /** Second into the 15-min market for a quote time, 0..899. */
    fun secondIndex(closeEpochMs: Long, atEpochMs: Long): Int =
        ((atEpochMs - (closeEpochMs - 900_000L)) / 1000L).toInt().coerceIn(0, 899)
    fun buyLineAt(closeEpochMs: Long, atEpochMs: Long): BigDecimal =
        KalshiSlowBulkLines.buyLine(secondIndex(closeEpochMs, atEpochMs))
    fun sellLineAt(closeEpochMs: Long, atEpochMs: Long): BigDecimal =
        KalshiSlowBulkLines.sellLine(secondIndex(closeEpochMs, atEpochMs))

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
        else -> "No slow-bulk setup seen (no slow 20 to 40 recovery in an eligible minute)"
    }

    // Sell retries are level-triggered (see State.observe) so pace actual
    // order attempts: at most one per second, and never past the server's
    // attempt bound (attempt>1000 is rejected as an invalid exit, which the
    // worker would otherwise treat as an uncertain exit and force-stop).
    const val SELL_RETRY_MS = 250L
    const val MAX_SELL_ATTEMPTS = 1000
    fun sellRetryDue(nextAttemptAt: Long, now: Long): Boolean = now >= nextAttemptAt

    /** Pure per-market state machine. Prices are the locked side's ask
     * in cents; [closeEpochMs] anchors the per-second lines and the
     * hit-40 minutes-left classification. */
    class State(private val closeEpochMs: Long) {
        var side: String? = null; private set
        var holding: Boolean = false; private set
        var everBought: Boolean = false; private set
        var classified: Boolean = false; private set
        var eligible: Boolean = false; private set
        var ineligibleReason: String? = null; private set
        var dt30Ms: Long? = null; private set
        var hit20AtMs: Long = 0L; private set
        var hit40AtMs: Long = 0L; private set
        // Buy line (cents) of the last BUY signal: sizing ref is this +2.
        var lastTrigger: BigDecimal = KalshiSlowBulkLines.buyLine(0); private set
        // Sell line at the first trigger of the current sell episode:
        // floor = this -3, held on retries while ask stays below line.
        var lastSellLine: BigDecimal? = null; private set
        var lastSellReason: String? = null; private set
        var fillPrice: BigDecimal? = null; private set
        private var prevAskYes: BigDecimal? = null
        private var prevAskNo: BigDecimal? = null
        // Last time each side's ask was <=30c, tracked from market open
        // (before the side locks too): dt30 is measured from the locked
        // side's last <=30 before cross-40, exactly as modelled.
        private var lastLe30YesMs: Long? = null
        private var lastLe30NoMs: Long? = null
        private var awaitingFill = false
        private var lastSecond = 0

        fun seedSide(s: String) { if (side == null && (s == "YES" || s == "NO")) side = s }
        /** Server classified this market (takeover/autonomous arm, or a
         * fill proves eligibility): adopt its verdict, never reclassify. */
        fun seedClassification(eligibleVerdict: Boolean, reason: String? = null,
                               dt30: Long? = null, hit40At: Long = 0L) {
            if (classified) return
            classified = true; eligible = eligibleVerdict
            ineligibleReason = if (eligibleVerdict) null else (reason ?: "INELIGIBLE")
            if (dt30 != null) dt30Ms = dt30
            if (hit40At > 0L) hit40AtMs = hit40At
        }
        fun noteSellReason(reason: String?) { if (!reason.isNullOrBlank()) lastSellReason = reason }
        fun sellDue(ask: BigDecimal, atEpochMs: Long): Boolean =
            holding && secondIndex(closeEpochMs, atEpochMs) < TRADE_CUTOFF_SECOND &&
            ask < sellLineAt(closeEpochMs, atEpochMs)
        fun sellReason(ask: BigDecimal, atEpochMs: Long): String? =
            if (sellDue(ask, atEpochMs)) "SLOWBULK_LINE_SELL" else null
        /** Sell floor (cents): trigger line-3, held on retries, never
         * chases the bid below it and never steps down. */
        fun sellFloor(): BigDecimal {
            val line = lastSellLine ?: KalshiSlowBulkLines.sellLine(lastSecond)
            return (line - BigDecimal(3)).coerceAtLeast(BigDecimal.ONE)
        }

        fun observe(q: KalshiPatternCatalog.Quote): Signal {
            val at = q.observedAt.toEpochMilli()
            lastSecond = secondIndex(closeEpochMs, at)
            val askYes = q.ask("YES"); val askNo = q.ask("NO")
            val s = side
            if (s == null) {
                val py = prevAskYes; val pn = prevAskNo
                prevAskYes = askYes; prevAskNo = askNo
                if (askYes <= LE30) lastLe30YesMs = at
                if (askNo <= LE30) lastLe30NoMs = at
                // First side to hit 20c locks. No buy before hit-20:
                // classification and every buy need the locked side.
                if (py != null && py > HIT && py < BigDecimal(100) && askYes <= HIT) {
                    side = "YES"; hit20AtMs = at
                } else if (pn != null && pn > HIT && pn < BigDecimal(100) && askNo <= HIT) {
                    side = "NO"; hit20AtMs = at
                }
                return Signal.NONE
            }
            val ask = q.ask(s)
            val pAsk = if (s == "YES") prevAskYes else prevAskNo
            var justClassified = false
            if (!classified && pAsk != null && pAsk < CROSS && ask >= CROSS) {
                // First cross up through 40c: classify once, for the
                // whole market. dt30 from the last <=30c ask BEFORE
                // this cross quote (this quote is >=40, never <=30).
                val lastLe30 = (if (s == "YES") lastLe30YesMs else lastLe30NoMs)
                    ?: hit20AtMs.takeIf { it > 0L } ?: at
                val dt30 = at - lastLe30
                dt30Ms = dt30; hit40AtMs = at; classified = true
                ineligibleReason = KalshiSlowBulkStrategy.ineligibleReason(dt30, closeEpochMs - at, closeEpochMs)
                eligible = ineligibleReason == null
                justClassified = true
            }
            prevAskYes = askYes; prevAskNo = askNo
            if (askYes <= LE30) lastLe30YesMs = at
            if (askNo <= LE30) lastLe30NoMs = at
            // No purple: at/after second 796 no buys, no sells.
            // Holding holds to settlement; flat is done.
            if (lastSecond >= TRADE_CUTOFF_SECOND) return Signal.NONE
            if (holding) {
                val line = KalshiSlowBulkLines.sellLine(lastSecond)
                if (ask < line) {
                    if (lastSellLine == null) lastSellLine = line
                    lastSellReason = "SLOWBULK_LINE_SELL"
                    return Signal.SELL
                }
                lastSellLine = null // episode over; next dip re-triggers fresh
                return Signal.NONE
            }
            if (awaitingFill) return Signal.NONE
            if (!eligible) return Signal.NONE // unclassified/fast/minute/hour gate: never buy
            val buyLine = KalshiSlowBulkLines.buyLine(lastSecond)
            val crossedUp = pAsk != null && pAsk < buyLine && ask >= buyLine
            // Already above the blue line at classification: buy now,
            // no fresh cross needed. Otherwise a cross up is required
            // (sitting above the line after a consumed/skipped signal
            // does not re-buy until a fresh cross, as modelled).
            if ((crossedUp || (justClassified && ask >= buyLine)) &&
                ask > BigDecimal.ZERO && ask < BigDecimal(100)) {
                awaitingFill = true; lastTrigger = buyLine
                return Signal.BUY
            }
            return Signal.NONE
        }
        fun onBuyFilled(entryAsk: BigDecimal? = null, atMs: Long = 0L) {
            if (holding) return
            holding = true; everBought = true
            // A fill only happens in an eligible market; if the server
            // classified/bought while the phone was not watching, adopt
            // eligibility so repeats after the sell stay armed.
            if (!classified) seedClassification(true)
            if (entryAsk != null && entryAsk > BigDecimal.ZERO) fillPrice = entryAsk
            lastSellLine = null; lastSellReason = null
            awaitingFill = false
        }
        fun onBuyNoFill(currentAsk: BigDecimal? = null) {
            awaitingFill = false
            // Cross consumed with no fill: a fresh cross up through the
            // buy line is required. Never chase above the line.
        }
        fun onSold(currentAsk: BigDecimal? = null) {
            holding = false
            awaitingFill = false
            lastSellLine = null; lastSellReason = null
            // Buy re-arms immediately: next cross up through the buy
            // line buys again, unlimited repeats, no cap, no reset.
        }
        fun rule(): KalshiPatternCatalog.Rule? = side?.let {
            KalshiPatternCatalog.Rule(RULE_ID, it == "NO", 20, 40, 0, 15, it, 0, 24, 0, 0, 0, coins)
        }
    }
}
