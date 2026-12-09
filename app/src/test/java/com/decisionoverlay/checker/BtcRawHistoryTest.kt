package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class BtcRawHistoryTest {
    @Test fun fullUtcDaysAlwaysHave9600ScheduledMarkets(){
        val range=BtcRawHistory.closes(Instant.parse("2026-12-04T07:00:00Z"))
        assertEquals(9600L,(range.last-range.first)/900+1)
        assertEquals(Instant.parse("2026-08-26T00:15:00Z").epochSecond,range.first)
        assertEquals(Instant.parse("2026-12-04T00:00:00Z").epochSecond,range.last)
        assertEquals("KXBTC15M",BtcRawHistory.SERIES)
    }
    @Test fun btcSecondExportCovers100CompleteDays24HoursEach(){
        val now=Instant.parse("2026-12-04T07:00:00Z")
        val range=BtcHundredDaySeconds.closes(now)
        assertEquals(BtcRawHistory.closes(now),range)
        assertEquals(9600L,(range.last-range.first)/900+1L)
        assertEquals(8_640_000L,((range.last-range.first)/900+1L)*900L)
        assertEquals(true,KalshiTickHistory.isSelector(KalshiTickHistory.BTC_100_DAY_SECOND_SELECTOR))
    }
    @Test fun multiCoinExportHasSameDatesAnd28800ScheduledMarkets(){
        val now=Instant.parse("2026-12-04T07:00:00Z")
        val range=MultiCoinRawHistory.closes(now)
        assertEquals(BtcRawHistory.closes(now),range)
        assertEquals(listOf("KXETH15M","KXSOL15M","KXXRP15M"),MultiCoinRawHistory.SERIES)
        assertEquals(28800L,((range.last-range.first)/900+1)*MultiCoinRawHistory.SERIES.size)
    }
}
