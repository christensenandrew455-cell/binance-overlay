package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class Kalshi40ResearchTest {
    private fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,bid,ask,bid,bid,ask,ask)
    @Test fun ignoresBelow40AndUsesFirstTouchAcrossEntireMarket(){
        val m=Kalshi40Research.Market(1,true,listOf(q(14,30.0,32.0),q(13,38.0,40.0),q(12,45.0,46.0),q(11,38.0,40.0),q(10,20.0,22.0)))
        val t=Kalshi40Research.first(m).trade!!
        assertEquals(13,t.left);assertTrue(t.exact);assertTrue(t.won)
        assertNull(Kalshi40Research.trade(m,Kalshi40Research.Window(12,10)))
        assertEquals(20,Kalshi40Research.outcome(t,40).proceeds)
    }
    @Test fun noSideAndRangeProxyAreDistinguished(){
        val no=Kalshi40Research.Market(2,false,listOf(q(8,60.0,62.0),q(7,80.0,81.0)))
        val t=Kalshi40Research.first(no).trade!!
        assertTrue(t.won);assertTrue(t.exact);assertEquals(19,Kalshi40Research.outcome(t,50).proceeds)
        val range=Kalshi40Research.Quote(10,43.0,45.0,34.0,46.0,35.0,44.0,36.0,36.0)
        val rt=Kalshi40Research.first(Kalshi40Research.Market(3,true,listOf(range))).trade!!
        assertFalse(rt.exact);assertEquals(10,rt.left)
    }
    @Test fun bothSidesTouchInSameCandleIsNotOrdered(){
        val c=Kalshi40Research.Quote(12,49.0,51.0,35.0,66.0,38.0,64.0,40.0,40.0)
        val e=Kalshi40Research.first(Kalshi40Research.Market(4,true,listOf(c,q(11,38.0,40.0))))
        assertTrue(e.ambiguous);assertNull(e.trade)
    }
    @Test fun bankrollCompoundsFixedTenPercent(){
        val w=Kalshi40Research.Outcome(1,true,false,100,false)
        val r=Kalshi40Research.simulate(listOf(w))
        assertEquals(11334L,r.balance)
        // First 23 contracts, then 26 contracts; no fixed $10 after a win.
        assertEquals(12842L,Kalshi40Research.simulate(listOf(w,w)).balance)
        val l=Kalshi40Research.Outcome(2,false,true,20,false)
        assertEquals(9448L,Kalshi40Research.simulate(listOf(l)).balance)
        assertEquals(105,Kalshi40Research.windows.size)
        assertEquals(100,Kalshi40Research.stops.count())
    }
    @Test fun unresolvedIntraminuteStopDoesNotInventFill(){
        val t=Kalshi40Research.Trade(1,8,true,listOf(35.0),listOf(15.0),true,15.0)
        val e=Kalshi40Research.outcome(t,50)
        assertFalse(e.stopped);assertTrue(e.unseenTouch);assertEquals(100,e.proceeds)
    }
}
