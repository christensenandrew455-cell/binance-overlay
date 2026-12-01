package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiPathResearchTest {
    private fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,bid,ask,bid,bid,ask,ask)
    @Test fun separateEarlierAnchorsAndFirstEntry(){
        val market=Kalshi40Research.Market(1,true,listOf(q(14,48.0,50.0),q(13,28.0,30.0),q(12,38.0,40.0),q(11,38.0,40.0)))
        val up=KalshiPathResearch.first(market,KalshiPathResearch.Pattern.UP,true,2).trade!!
        val down=KalshiPathResearch.first(market,KalshiPathResearch.Pattern.DOWN,true,2).trade!!
        assertEquals(12,up.left);assertEquals(1,up.delay!!)
        assertEquals(12,down.left);assertEquals(2,down.delay!!)
        assertTrue(up.won);assertTrue(down.won)
        assertNull(KalshiPathResearch.first(market,KalshiPathResearch.Pattern.DOWN,true,1).trade)
    }
    @Test fun noSameCandlePathOrWrongSideAnchor(){
        val mixed=Kalshi40Research.Quote(14,38.0,40.0,28.0,40.0,28.0,38.0,30.0,30.0)
        assertNull(KalshiPathResearch.first(Kalshi40Research.Market(2,true,listOf(mixed)),KalshiPathResearch.Pattern.UP).trade)
        val wrong=Kalshi40Research.Market(3,true,listOf(q(14,70.0,72.0),q(13,38.0,40.0)))
        assertNull(KalshiPathResearch.first(wrong,KalshiPathResearch.Pattern.UP,true).trade)
    }
    @Test fun standardFeeAndBudget(){
        assertEquals(168L,KalshiPathResearch.fee(100,40))
        assertEquals(23L,KalshiPathResearch.contracts(1000))
        assertEquals(39L,KalshiPathResearch.fee(23,40))
        val t=KalshiPathResearch.Trade(0,12,true,1,true,listOf(20.0),listOf(20.0),40.0)
        assertEquals(20,KalshiPathResearch.exit(t,40).price)
        val r=KalshiPathResearch.simulate(listOf(KalshiPathResearch.Sample(t,KalshiPathResearch.exit(t,0))))
        assertEquals(11341L,r.end)
    }
}
