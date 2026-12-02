package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiBtcTrailingResearchTest {
    private val r=KalshiBtcTrailingResearch
    private fun trade(vararg prices:Int)=KalshiBtcTrailingResearch.Trade(0,true,60,900,904,true,1000,false,
        prices.mapIndexed{i,p->KalshiBtcTrailingResearch.Bid(120L+i*60,p*100)})
    @Test fun trailRatchetsUpAndFillsAtObservedBid(){
        val x=r.exit(trade(20,40,36,29),KalshiBtcTrailingResearch.Config(10,5,0))
        assertEquals("STOP",x.reason);assertEquals(2900,x.price);assertEquals(300L,x.at)
    }
    @Test fun takeProfitUsesBidAndNoSameMinuteExit(){
        val x=r.exit(trade(12,23,15),KalshiBtcTrailingResearch.Config(10,5,20))
        assertEquals("TAKE",x.reason);assertEquals(2300,x.price);assertEquals(180L,x.at)
    }
    @Test fun zeroBidCannotSellAndHoldSettles(){
        val t=trade(0,0)
        assertEquals("SETTLE",r.exit(t,KalshiBtcTrailingResearch.Config(10,1,0)).reason)
        assertEquals(10000,r.exit(t.copy(won=true),KalshiBtcTrailingResearch.Config(10,0,0)).price)
    }
    @Test fun earliestAskAtOrBelowLimitAndNoSideBid(){
        fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,null,null)
        val m=Kalshi40Research.Market(95,false,listOf(q(14,85.0,86.0),q(13,92.0,93.0),q(12,70.0,75.0)),904)
        val t=r.entries(listOf(m),900,10).trades.single()
        assertFalse(t.yes);assertEquals(800,t.entry);assertEquals(2500,t.later.single().price)
        assertEquals(120L,t.entryAt)
    }
    @Test fun feeAndExposureBoundedAndProfitCompounds(){
        val t=trade(20)
        val result=r.simulate(listOf(t),KalshiBtcTrailingResearch.Config(10,0,20))
        assertEquals(1,result.trades);assertEquals(1,result.takes);assertEquals(1,result.profits)
        assertTrue(result.end>10000);assertTrue(result.peakExposure<=10.0)
        assertTrue(result.fees>0)
        assertEquals(1L,r.fee(1,1000))
    }
}
