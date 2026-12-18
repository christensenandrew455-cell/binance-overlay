package com.decisionoverlay.checker

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure money math for Andrew's notification spec (2026-12-17):
 *  - ONE notification per market at market end, net for that market only,
 *    all buy/sell cycles and all fees included, e.g. +$1.50 / -$0.30.
 *  - Net zero (or rounding to $0.00) = NO notification at all.
 *  - Daily summary at 7 PM ET: made / lost / total for the ET calendar
 *    day, markets attributed by market close date (ET). No trades or
 *    no P&L that day = no notification.
 * No Android dependencies so this is unit-testable on the JVM.
 */
object KalshiMarketNetNotification {
    val ET: ZoneId = ZoneId.of("America/New_York")
    // 19:05, not 19:00 sharp: the market closing AT 19:00 only finalizes
    // ~1-2 min later (settlement check starts at close+60s), so a 19:00
    // summary would silently exclude the 7 PM market from the day total.
    const val SUMMARY_HOUR_ET = 19
    const val SUMMARY_MINUTE_ET = 5

    /** Exact net in micros: sale proceeds + settlement payout - paid - fees. */
    fun netMicros(paidMicros: Long, feesMicros: Long, saleMicros: Long, settlementMicros: Long): Long =
        saleMicros + settlementMicros - paidMicros - feesMicros

    /** Micros -> cents, HALF_UP, matching the ledger's pnl_cents rounding. */
    fun netCents(netMicros: Long): Long =
        BigDecimal(netMicros).movePointLeft(4).setScale(0, RoundingMode.HALF_UP).longValueExact()

    private fun dollars(cents: Long): String =
        BigDecimal(kotlin.math.abs(cents)).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY).toPlainString()

    /**
     * Display amount for one market, e.g. "+$1.50" / "-$0.30", or null when
     * the notification must be suppressed: exact zero, or a sub-cent net
     * that rounds to $0.00 (Andrew: didn't make or lose money = silence).
     */
    fun displayAmount(netMicros: Long): String? {
        val cents = netCents(netMicros)
        if (cents == 0L) return null
        return (if (cents > 0) "+$" else "-$") + dollars(cents)
    }

    /** Stable per-market notification id: a retry replaces, never stacks. */
    fun notificationId(ticker: String): Int = 4500 + (ticker.hashCode() and 0x0fffffff)

    data class MarketNet(val ticker: String, val closeMs: Long, val netMicros: Long)

    data class DailySummary(
        val day: LocalDate,
        val marketCount: Int,
        val madeCents: Long,   // sum of positive market nets, >= 0
        val lostCents: Long,   // sum of negative market nets as a positive amount, >= 0
        val totalCents: Long   // madeCents - lostCents (displayed arithmetic always adds up)
    ) {
        /** "Today: made +$X, lost -$Y, total +$Z", or null = send nothing. */
        fun display(today: LocalDate): String? {
            if (marketCount == 0 || (madeCents == 0L && lostCents == 0L)) return null
            val label = if (day == today) "Today" else day.toString()
            val total = (if (totalCents >= 0) "+$" else "-$") + dollars(totalCents)
            return "$label: made +\$${dollars(madeCents)}, lost -\$${dollars(lostCents)}, total $total"
        }
    }

    /** Aggregate one ET calendar day; markets attributed by close date ET. */
    fun summarize(markets: List<MarketNet>, day: LocalDate): DailySummary {
        val thatDay = markets.filter {
            Instant.ofEpochMilli(it.closeMs).atZone(ET).toLocalDate() == day
        }
        var madeMicros = 0L
        var lostMicros = 0L
        for (m in thatDay) {
            if (m.netMicros > 0) madeMicros += m.netMicros
            else if (m.netMicros < 0) lostMicros += -m.netMicros
        }
        val made = netCents(madeMicros)
        val lost = netCents(lostMicros)
        return DailySummary(day, thatDay.size, made, lost, made - lost)
    }

    /**
     * Which day's summary is due at [nowMs]: today once past 19:05 ET,
     * otherwise yesterday (next-start catch-up). Older unsent days are
     * deliberately not replayed, to avoid a burst of stale summaries.
     */
    fun summaryDayDue(nowMs: Long): LocalDate {
        val now = Instant.ofEpochMilli(nowMs).atZone(ET)
        val todayAt = now.toLocalDate().atTime(SUMMARY_HOUR_ET, SUMMARY_MINUTE_ET).atZone(ET)
        return if (!now.isBefore(todayAt)) now.toLocalDate() else now.toLocalDate().minusDays(1)
    }

    /** Next 19:05 ET alarm time strictly after [nowMs]. */
    fun nextSummaryAlarmMs(nowMs: Long): Long {
        val now = Instant.ofEpochMilli(nowMs).atZone(ET)
        var at = now.toLocalDate().atTime(SUMMARY_HOUR_ET, SUMMARY_MINUTE_ET).atZone(ET)
        if (!at.isAfter(now)) at = at.plusDays(1)
        return at.toInstant().toEpochMilli()
    }
}
