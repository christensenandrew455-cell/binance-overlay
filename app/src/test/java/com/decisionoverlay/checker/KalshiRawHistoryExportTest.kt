package com.decisionoverlay.checker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class KalshiRawHistoryExportTest {
    @Test fun exportsNineSeriesAnd960Slots(){
        assertEquals(9,KalshiRawHistoryExport.series.distinct().size)
        assertEquals(8640,KalshiRawHistoryExport.series.size*KalshiRawHistoryExport.SLOTS)
    }
    @Test fun complementsOppositeQuoteAndReversesHighLow(){
        val c=JSONObject().put("end_period_ts",840L).put("volume_fp","12.50")
        val row=KalshiRawHistoryExport.row("KXBTC15M","KXBTC15M-TEST",900L,null,904L,"90000","yes",c,"OBSERVED","PRIMARY"){_,field,key->
            when(field){
                "yes_bid"->mapOf("open" to 20.0,"high" to 30.0,"low" to 10.0,"close" to 25.0)[key]
                "yes_ask"->mapOf("open" to 21.0,"high" to 31.0,"low" to 11.0,"close" to 26.0)[key]
                else->null
            }
        }.split(",")
        val h=KalshiRawHistoryExport.header.split(",")
        assertEquals(h.size,row.size)
        val v=h.zip(row).toMap()
        assertEquals("1",v["minutes_left"])
        assertEquals("79",v["no_bid_open_c"])
        assertEquals("89",v["no_bid_high_c"])
        assertEquals("69",v["no_bid_low_c"])
        assertEquals("75",v["no_ask_close_c"])
        assertEquals("12.50",v["volume_contracts"])
        assertEquals("",v["open_interest_contracts"])
        assertEquals("yes",v["official_result"])
    }
    @Test fun missingSlotDoesNotInventPrices(){
        val row=KalshiRawHistoryExport.row("KXBTC15M","",900L,null,null,null,null,null,"INDEX_MISSING","MISSING_SLOT"){_,_,_->null}.split(",")
        val h=KalshiRawHistoryExport.header.split(",")
        assertEquals(h.size,row.size)
        assertTrue(row.drop(11).all{it.isEmpty()})
        assertEquals("MISSING_SLOT",row[10])
    }

    @Test fun validationExportRetainsMinuteOrderingAndMissingSlots(){
        val m=Kalshi40Research.Market(0,true,listOf(
            Kalshi40Research.Quote(1,80.0,81.0,null,null),
            Kalshi40Research.Quote(14,20.0,21.0,null,null)),904L)
        val header=KalshiRawHistoryExport.validationHeader.split(",")
        val row=KalshiRawHistoryExport.validationRow("KXBTC15M",900L,m).split(",")
        assertEquals(header.size,row.size)
        val v=header.zip(row).toMap()
        assertEquals("20.0",v["yes_bid_14_c"])
        assertEquals("81.0",v["yes_ask_1_c"])
        assertEquals("yes",v["official_result"])
        assertEquals("",v["yes_bid_13_c"])
        val missing=KalshiRawHistoryExport.validationRow("KXBTC15M",900L,null).split(",")
        assertEquals(header.size,missing.size)
        assertEquals("MISSING_OR_INCOMPLETE",missing[4])
        assertTrue(missing.drop(5).all{it.isEmpty()})
        assertEquals(38400,KalshiRawHistoryExport.validationSeries.size*KalshiRawHistoryExport.VALIDATION_SLOTS)
    }
}
