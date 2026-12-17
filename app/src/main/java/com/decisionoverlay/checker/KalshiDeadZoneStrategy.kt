package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/**
 * Andrew's dead-zone method, fixed lines 35/40/45. BTC 15m only.
 * First side to cross down to 20c is the only side traded that market.
 * Buy back at 40c. The 45c upper line is a GUARD, not a buy/sell line:
 * price must pass it before selling at 40c on the way down; if it never
 * passes the guard it sells at the 35c lower line instead.
 * After a 40c guard sell the new buy mark is 45c; dipping past 35c while
 * flat resets the buy mark to 40c. After buying at 45c the sell point
 * resets to 40c and the guard does not move.
 */
internal object KalshiDeadZoneStrategy {
    const val VERSION = "btc-deadzone-20-40-guard45-lower35-v1"
    const val RULE_ID = 95
    const val MONITOR_MS = 250L
    const val MIN_BUDGET_CENTS = 47L // 45c buy mark + 2c fee reserve, 1 contract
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
        require(balance in 0L..9_007_199_254_740_991L && percent in PERCENTS)
        val cents = balance.coerceAtLeast(0L)
        return (cents / 100L * percent + (cents % 100L) * percent / 100L)
            .coerceAtMost(MIN_BUDGET_CENTS * MAX_CONTRACTS)
    }
    /** Percent of balance, floored at one contract (47c) when the balance
     * covers it, so a small test balance (e.g. $10 at 2% = 20c) still
     * trades 1 contract instead of silently monitoring forever. */
    fun stake(balance: Long, percent: Int = DEFAULT_PERCENT): Long {
        val raw = percentStake(balance, percent)
        return if (balance >= MIN_BUDGET_CENTS) maxOf(raw, MIN_BUDGET_CENTS) else raw
    }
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

    enum class Signal { NONE, BUY, SELL_GUARD, SELL_LOWER }

    /** Pure per-market state machine. Prices are executable ask (buy/hit)
     * and bid (guard/sell) for the traded side, in cents. */
    class State {
        var side: String? = null; private set
        var buyMark: Int = 40; private set
        var holding: Boolean = false; private set
        var guardPassed: Boolean = false; private set
        private var prevAskYes: BigDecimal? = null
        private var prevAskNo: BigDecimal? = null
        private var prevBid: BigDecimal? = null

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
            val pBid = prevBid
            prevAskYes = askYes; prevAskNo = askNo; prevBid = bid
            if (holding) {
                if (bid >= GUARD) guardPassed = true
                if (bid <= LOWER) return Signal.SELL_LOWER
                if (guardPassed && pBid != null && pBid > BUY && bid <= BUY) return Signal.SELL_GUARD
                return Signal.NONE
            }
            if (bid <= LOWER) buyMark = 40
            val mark = BigDecimal(buyMark)
            return if (pAsk != null && pAsk < mark && ask >= mark && ask <= mark + BigDecimal(2))
                Signal.BUY else Signal.NONE
        }
        fun onBuyFilled() { holding = true; guardPassed = buyMark == 45 }
        fun onBuyNoFill() { /* stay flat; prev prices already advanced, needs a fresh cross */ }
        fun onSold(reason: Signal) {
            holding = false; guardPassed = false
            buyMark = if (reason == Signal.SELL_GUARD) 45 else 40
        }
        fun rule(): KalshiPatternCatalog.Rule? = side?.let {
            KalshiPatternCatalog.Rule(RULE_ID, it == "NO", 20, buyMark, 0, 15, it, 0, 24, 0, 0, 0, coins)
        }
    }
}
