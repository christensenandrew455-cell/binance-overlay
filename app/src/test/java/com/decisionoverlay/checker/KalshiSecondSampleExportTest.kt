package com.decisionoverlay.checker

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class KalshiSecondSampleExportTest {
    @Test fun dailyExportIsSortedBySecondEvenWhenMarketsDownloadedNewestFirst() {
        val header="status,series,ticker,market_close_epoch,result,target,settlement,second_epoch,seconds_left,yes_open,yes_high,yes_low,yes_close,no_open,no_high,no_low,no_close,volume,trade_count,open_close_tie,detail\n"
        fun market(close:Long)=buildString {
            for(i in 0 until 900) {
                val fields=listOf("TRADE_SAMPLE","KXBTC15M","KXBTC15M-TEST",close,"yes","","",
                    close-900L+i,900-i,"0.6","0.6","0.6","0.6","0.4","0.4","0.4","0.4","1","1",false,"")
                append(fields.joinToString(",") { "\"" + it.toString() + "\"" }).append('\n')
            }
        }
        val source=File.createTempFile("kalshi-second-sort-", ".csv")
        try {
            source.writeText(header+market(1800L)+market(900L),Charsets.UTF_8)
            val bytes=ByteArrayOutputStream()
            KalshiTickHistory.copySecondSnapshot(source,bytes)
            val rows=bytes.toString("UTF-8").lines().filter{it.isNotEmpty()}
            fun second(index:Int)=rows[index].split(',')[7].trim('"').toLong()
            assertEquals(1801,rows.size)
            assertEquals(header.trimEnd(),rows[0])
            assertEquals(0L,second(1))
            assertEquals(899L,second(900))
            assertEquals(900L,second(901))
            assertEquals(1799L,second(1800))
        } finally { source.delete() }
    }
}
