package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class KalshiBtcEntryTimingResearchTest {
    @Test fun waitingDoesNotBuyOutsideWindow(){
        fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,null,null)
        val end=Instant.parse("2026-12-02T15:15:00Z").epochSecond
        val m=Kalshi40Research.Market(95,false,listOf(q(14,29.0,30.0),q(13,31.0,32.0),q(12,25.0,26.0)),end+4)
        val first=KalshiBtcTrailingResearch.entries(listOf(m),end,30).trades.single()
        val wait=KalshiBtcTrailingResearch.entries(listOf(m),end,30){_,left->left==12}.trades.single()
        assertEquals(end-14*60,first.entryAt)
        assertEquals(end-12*60,wait.entryAt)
        assertEquals(2600,wait.entry)
        assertTrue(wait.later.isEmpty())
    }
    @Test fun easternHourAndMidnightWrap(){
        val w=KalshiBtcEntryTimingResearch.Window("HOUR_RANGE",23,2)
        assertTrue(w.allows(Instant.parse("2026-12-02T04:30:00Z").epochSecond,8))
        assertTrue(w.allows(Instant.parse("2026-12-02T05:30:00Z").epochSecond,8))
        assertFalse(w.allows(Instant.parse("2026-12-02T06:00:00Z").epochSecond,8))
        assertEquals(993,KalshiBtcEntryTimingResearch.windows().size)
    }
    @Test fun countsActualZeroPayout(){
        val t=KalshiBtcTrailingResearch.Trade(0,true,60,900,904,true,3000,false,emptyList())
        val r=KalshiBtcTrailingResearch.simulate(listOf(t),KalshiBtcTrailingResearch.Config(30,11,0))
        assertEquals(1,r.zeroPayout)
        assertEquals(1,r.losses)
    }
}
