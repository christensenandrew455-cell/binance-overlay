package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class BtcQuarterMinuteReportTest {
    @Test fun exactMinuteDenominatorIncludesAllMarkets(){
        val first=BtcOvernightBandMath.Market(BtcOvernightBandMath.Signal(1,14,true),false,100.0)
        val second=BtcOvernightBandMath.Market(BtcOvernightBandMath.Signal(-1,7,false),false,100.0)
        val noHit=BtcOvernightBandMath.Market(null,false,100.0)
        val all=listOf(first,second,noHit)
        val total=KalshiOvernightBacktest.Stats()
        all.forEach{total.add(it)}
        val rows=(1..14).associateWith{KalshiOvernightBacktest.Stats()}
        for((left,stats) in rows){stats.expected=3;all.forEach{stats.add(it,left)}}
        assertEquals(3,rows.getValue(14).eligible)
        assertEquals(1,rows.getValue(14).hits)
        assertEquals(1,rows.getValue(14).wins)
        assertEquals(1,rows.getValue(7).hits)
        assertEquals(0,rows.getValue(7).wins)
        assertEquals(0,rows.getValue(1).hits)
        assertTrue(rows.getValue(14).line().contains("33.33%"))
        assertEquals(total.hits,rows.values.sumOf{it.hits})
        assertEquals(total.wins,rows.values.sumOf{it.wins})
    }

    @Test fun slotsAreEasternQuarterHoursIncludingRepeatedHour(){
        fun slot(s:String)=KalshiOvernightBacktest.slot(Instant.parse(s).toEpochMilli())
        assertEquals(45,slot("2026-11-29T16:15:00Z"))
        assertEquals(46,slot("2026-11-29T16:30:00Z"))
        assertEquals(95,slot("2026-11-30T04:45:00Z"))
        assertEquals(0,slot("2026-11-30T05:00:00Z"))
        assertEquals(5,slot("2026-11-01T05:15:00Z"))
        assertEquals(5,slot("2026-11-01T06:15:00Z"))
    }
}
