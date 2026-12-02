package com.decisionoverlay.checker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class KalshiRawHistoryExportTest {
    @Test fun preservesMinuteOrderingAndDropsConflicts() {
        fun candle(at:Long,bid:String)=JSONObject().put("end_period_ts",at)
            .put("yes_bid",JSONObject().put("close_dollars",bid))
            .put("yes_ask",JSONObject().put("close_dollars","0.60"))
        val candles=JSONArray().put(candle(60,"0.40")).put(candle(840,"0.50"))
            .put(candle(840,"0.51")).put(candle(900,"0.55"))
        val observed=KalshiRawHistoryExport("KXBTC15M").minuteQuotes(candles,900,false)
        assertEquals(mapOf(14 to (40.0 to 60.0)),observed)
    }
}
