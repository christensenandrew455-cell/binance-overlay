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
    @Test fun extendedIndexesAndFirstTouchArePreserved(){
        fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,null,null)
        val end=Instant.parse("2026-12-01T15:15:00Z").epochSecond
        val slots=KalshiBtcEntryTimingResearch.VALIDATION_SLOTS
        val firstClose=end-(slots-1)*900L
        val a=Kalshi40Research.Market(0,true,listOf(q(14,49.0,50.0),q(13,29.0,30.0),q(12,70.0,71.0)),firstClose+4)
        val b=Kalshi40Research.Market(slots-1,true,listOf(q(14,29.0,30.0),q(13,29.0,30.0)),end+4)
        val entries=KalshiBtcTrailingResearch.entries(listOf(a,b),end,30,slots=slots).trades
        assertEquals(firstClose,entries.first().close)
        assertEquals(firstClose-13*60L,entries.first().entryAt)
        assertEquals(end,entries.last().close)
        assertEquals(end-14*60L,entries.last().entryAt)
        val report=KalshiBtcEntryTimingResearch.validationReport(listOf(a,b),end,{false},{})
        assertTrue(report.contains("Coverage=2/9600"))
        assertTrue(report.contains("PARTIAL COVERAGE"))
        assertTrue(report.contains("opportunities=1 trades=1"))
        assertTrue(report.contains("original selection day excluded"))
    }
    @Test fun realizedProfitCallbackReconcilesContinuousReplay(){
        val t=KalshiBtcTrailingResearch.Trade(0,true,60,900,904,true,3000,false,emptyList())
        val closed=mutableListOf<Pair<Long,Long>>()
        val r=KalshiBtcTrailingResearch.simulate(listOf(t),KalshiBtcTrailingResearch.Config(30,11,0)){at,net->closed.add(at to net)}
        assertEquals(1,closed.size)
        assertEquals(904L,closed.single().first)
        assertEquals(r.end-10000L,closed.single().second)
    }

    @Test fun profitDriversResetEachDayAndSeparateHoldout(){
        fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,null,null)
        val end=Instant.parse("2026-12-01T15:15:00Z").epochSecond
        val slots=KalshiBtcEntryTimingResearch.VALIDATION_SLOTS
        val quotes=listOf(q(14,49.0,50.0),q(13,29.0,30.0),q(12,15.0,16.0))
        val markets=listOf(0,96,70*96).map{idx->
            val close=end-(slots-1-idx)*900L
            Kalshi40Research.Market(idx,true,quotes,close+4)
        }
        val trades=KalshiBtcTrailingResearch.entries(markets,end,30,slots=slots).trades
        val base=KalshiBtcTrailingResearch.simulate(listOf(trades.first()),KalshiBtcTrailingResearch.Config(30,11,0))
        val report=KalshiBtcEntryTimingResearch.profitDrivers(markets,end,{false},{})
        val lines=report.lines()
        val train=lines.first{it.startsWith("BASELINE 13..7 left all hours,11,TRAIN,")}
        val holdout=lines.first{it.startsWith("BASELINE 13..7 left all hours,11,HOLDOUT,")}
        val fmt=java.util.Locale.US
        assertEquals(String.format(fmt,"%.2f",2*(base.end-10000L)/100.0),train.split(",")[10])
        assertEquals(String.format(fmt,"%.2f",(base.end-10000L)/100.0),holdout.split(",")[10])
        assertTrue(lines.any{it.startsWith("BASELINE hold to settlement,0,TRAIN,70,2,2,")})
        assertTrue(report.contains("TOP 20 TRAINING-ONLY RANKING"))
    }

    @Test fun takeProfitGridUsesSameFirstTouchAndActualLaterBid(){
        fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,null,null)
        val end=Instant.parse("2026-12-01T15:15:00Z").epochSecond
        val slots=KalshiBtcEntryTimingResearch.VALIDATION_SLOTS
        val markets=listOf(0,70*96).map{idx->
            val close=end-(slots-1-idx)*900L
            Kalshi40Research.Market(idx,false,listOf(q(6,49.0,50.0),q(5,29.0,30.0),q(4,65.0,66.0),q(3,10.0,11.0)),close+4)
        }
        val source=KalshiBtcTrailingResearch
        val t=source.entries(markets,end,30,slots=slots).trades.first()
        val cfg=KalshiBtcTrailingResearch.Config(30,40,60)
        assertEquals(6500,source.exit(t,cfg).price)
        assertEquals("TAKE",source.exit(t,cfg).reason)
        val report=KalshiBtcEntryTimingResearch.takeProfitReport(markets,end,{false},{})
        val lines=report.lines()
        val train=lines.first{it.startsWith("FIRST_TOUCH_EXACTLY_5,40,60,TRAIN,")}
        val holdout=lines.first{it.startsWith("FIRST_TOUCH_EXACTLY_5,40,60,HOLDOUT,")}
        assertEquals("1",train.split(",")[10])
        assertEquals("1",holdout.split(",")[10])
        assertEquals(String.format(java.util.Locale.US,"%.2f",(source.simulate(listOf(t),cfg).end-10000L)/100.0),train.split(",")[13])
        assertTrue(lines.any{it.startsWith("FIRST_TOUCH_EXACTLY_5,40,0,ALL,100,2,0,")})
        assertTrue(lines.any{it.startsWith("ORIGINAL_FIRST_TOUCH_13_TO_7,40,60,ALL,100,0,0,")})
        assertTrue(lines.any{it.startsWith("FIRST_TOUCH_EXACTLY_5,0,31,TRAIN,")})
        assertTrue(lines.any{it.startsWith("FIRST_TOUCH_EXACTLY_5,40,99,HOLDOUT,")})
    }
}
