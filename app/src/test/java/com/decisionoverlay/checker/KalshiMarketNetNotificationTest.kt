package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class KalshiMarketNetNotificationTest {
    private fun ms(day: String, time: String): Long =
        LocalDateTime.parse("${day}T$time").atZone(KalshiMarketNetNotification.ET)
            .toInstant().toEpochMilli()

    private fun market(day: String, time: String, netMicros: Long, ticker: String = "KXBTC15M-$day$time") =
        KalshiMarketNetNotification.MarketNet(ticker, ms(day, time), netMicros)

    // ---- per-market net ----

    @Test fun netIncludesAllCyclesAndFees() {
        // Bought $0.80 total across cycles, sold for $2.30, fees $0.03,
        // nothing held to settlement: +$1.47.
        assertEquals(1_470_000L, KalshiMarketNetNotification.netMicros(800_000, 30_000, 2_300_000, 0))
        // Held to settlement: paid $0.40, fees $0.01, payout $1.00: +$0.59.
        assertEquals(590_000L, KalshiMarketNetNotification.netMicros(400_000, 10_000, 0, 1_000_000))
        // Losing market: paid $0.40, fees $0.01, sold back $0.09: -$0.32.
        assertEquals(-320_000L, KalshiMarketNetNotification.netMicros(400_000, 10_000, 90_000, 0))
    }

    @Test fun displayFormatsSignedDollars() {
        assertEquals("+\$1.50", KalshiMarketNetNotification.displayAmount(1_500_000))
        assertEquals("-\$0.30", KalshiMarketNetNotification.displayAmount(-300_000))
        assertEquals("+\$0.89", KalshiMarketNetNotification.displayAmount(890_000))
        assertEquals("+\$12.00", KalshiMarketNetNotification.displayAmount(12_000_000))
    }

    @Test fun zeroAndSubCentNetsAreSuppressed() {
        assertNull(KalshiMarketNetNotification.displayAmount(0))
        assertNull(KalshiMarketNetNotification.displayAmount(4_000))   // +$0.004 -> $0.00
        assertNull(KalshiMarketNetNotification.displayAmount(-4_999))  // -$0.004999 -> $0.00
        assertEquals("+\$0.01", KalshiMarketNetNotification.displayAmount(5_000)) // half-up
        assertEquals("-\$0.01", KalshiMarketNetNotification.displayAmount(-5_000))
    }

    @Test fun notificationIdIsStablePerTicker() {
        assertEquals(
            KalshiMarketNetNotification.notificationId("KXBTC15M-A"),
            KalshiMarketNetNotification.notificationId("KXBTC15M-A"))
        assertNotEquals(
            KalshiMarketNetNotification.notificationId("KXBTC15M-A"),
            KalshiMarketNetNotification.notificationId("KXBTC15M-B"))
    }

    // ---- daily summary aggregation ----

    private val day: LocalDate = LocalDate.parse("2026-12-17")

    @Test fun mixedWinsAndLosses() {
        val s = KalshiMarketNetNotification.summarize(listOf(
            market("2026-12-17", "11:00", 1_500_000),
            market("2026-12-17", "11:15", -300_000),
            market("2026-12-17", "11:30", 250_000),
            market("2026-12-17", "11:45", 0) // zero market: counted, adds nothing
        ), day)
        assertEquals(4, s.marketCount)
        assertEquals(175L, s.madeCents)
        assertEquals(30L, s.lostCents)
        assertEquals(145L, s.totalCents)
        assertEquals("Today: made +\$1.75, lost -\$0.30, total +\$1.45", s.display(day))
    }

    @Test fun allWinsAndAllLosses() {
        val wins = KalshiMarketNetNotification.summarize(listOf(
            market("2026-12-17", "11:00", 100_000),
            market("2026-12-17", "11:15", 200_000)), day)
        assertEquals("Today: made +\$0.30, lost -\$0.00, total +\$0.30", wins.display(day))

        val losses = KalshiMarketNetNotification.summarize(listOf(
            market("2026-12-17", "11:00", -100_000),
            market("2026-12-17", "11:15", -250_000)), day)
        assertEquals("Today: made +\$0.00, lost -\$0.35, total -\$0.35", losses.display(day))
    }

    @Test fun zeroDayAndNoTradeDayAreSuppressed() {
        val none = KalshiMarketNetNotification.summarize(emptyList(), day)
        assertNull(none.display(day))
        val zeros = KalshiMarketNetNotification.summarize(listOf(
            market("2026-12-17", "11:00", 0),
            market("2026-12-17", "11:15", 3_000)), day) // sub-cent only
        assertNull(zeros.display(day))
        // Made and lost exactly offsetting is real P&L activity: still shown.
        val wash = KalshiMarketNetNotification.summarize(listOf(
            market("2026-12-17", "11:00", 100_000),
            market("2026-12-17", "11:15", -100_000)), day)
        assertEquals("Today: made +\$0.10, lost -\$0.10, total +\$0.00", wash.display(day))
    }

    @Test fun marketsAttributedByCloseDateEt() {
        val markets = listOf(
            market("2026-12-16", "23:45", 900_000),  // yesterday ET
            market("2026-12-17", "00:15", 100_000),  // today ET
            market("2026-12-17", "19:00", 200_000),  // 7 PM market counts today
            market("2026-12-18", "00:15", 700_000))  // tomorrow ET
        val s = KalshiMarketNetNotification.summarize(markets, day)
        assertEquals(2, s.marketCount)
        assertEquals(30L, s.madeCents)
        // Late catch-up for a past day is date-labeled, never "Today".
        val yesterday = KalshiMarketNetNotification.summarize(markets, day.minusDays(1))
        assertEquals("2026-12-16: made +\$0.90, lost -\$0.00, total +\$0.90", yesterday.display(day))
    }

    @Test fun summaryDueDayAndAlarm() {
        // Before 19:05 ET: yesterday is the catch-up day; alarm is today 19:05.
        assertEquals(day.minusDays(1),
            KalshiMarketNetNotification.summaryDayDue(ms("2026-12-17", "10:00")))
        assertEquals(ms("2026-12-17", "19:05"),
            KalshiMarketNetNotification.nextSummaryAlarmMs(ms("2026-12-17", "10:00")))
        // After 19:05 ET: today is due; next alarm tomorrow 19:05.
        assertEquals(day,
            KalshiMarketNetNotification.summaryDayDue(ms("2026-12-17", "19:06")))
        assertEquals(ms("2026-12-18", "19:05"),
            KalshiMarketNetNotification.nextSummaryAlarmMs(ms("2026-12-17", "19:06")))
        // Exactly at the alarm minute counts as due.
        assertEquals(day,
            KalshiMarketNetNotification.summaryDayDue(ms("2026-12-17", "19:05")))
    }
}
