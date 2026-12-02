package com.decisionoverlay.checker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class KalshiRawHistoryExportTest {
    @Test fun tenFullDaysUseExactly960ClosesAcrossMonthBoundary() {
        val closes=TenDayCoins.closes(java.time.Instant.parse("2026-12-02T18:07:00Z"))
        assertEquals("2026-11-22T00:15:00Z",java.time.Instant.ofEpochSecond(closes.first).toString())
        assertEquals("2026-12-02T00:00:00Z",java.time.Instant.ofEpochSecond(closes.last).toString())
        assertEquals(960,(closes step 900L).count())
    }

    @Test fun discoversNewCoinsOnceAndSkipsContestsAndOtherDurations() {
        val catalog=JSONArray()
        for(t in listOf("KXNEW15M","KXBTC15M","KXBTC15M","KXBTC","KXCRYPTOLEAD15M","KXCRYPTOCOMP15M"))
            catalog.put(JSONObject().put("ticker",t))
        assertEquals(listOf("KXBTC15M","KXNEW15M"),TenDayCoins.series(catalog))
    }

    @Test fun preservesMinuteOrderingAndDropsConflicts() {
        fun candle(at:Long,bid:String)=JSONObject().put("end_period_ts",at)
            .put("yes_bid",JSONObject().put("close_dollars",bid))
            .put("yes_ask",JSONObject().put("close_dollars","0.60"))
        val candles=JSONArray().put(candle(60,"0.40")).put(candle(840,"0.50"))
            .put(candle(840,"0.51")).put(candle(900,"0.55"))
        val observed=KalshiRawHistoryExport().minuteQuotes(candles,900,false)
        assertEquals(mapOf(14 to (40.0 to 60.0)),observed)
    }
}
