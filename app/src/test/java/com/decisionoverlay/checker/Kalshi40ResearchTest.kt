package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class Kalshi40ResearchTest {
    @Test fun buysBothSidesAtFirstEligibleObservedAsk(){
        val q=listOf(Kalshi40Research.Quote(12,44.0,46.0,43.0,47.0),
            Kalshi40Research.Quote(11,38.0,40.0,36.0,41.0),
            Kalshi40Research.Quote(10,20.0,22.0,17.0,25.0))
        val t=Kalshi40Research.trade(Kalshi40Research.Market(1,true,q),Kalshi40Research.Window(12,10))!!
        assertEquals(11,t.left)
        assertTrue(t.won)
        val e=Kalshi40Research.outcome(t,40)
        assertTrue(e.stopped);assertEquals(20,e.proceeds)
        val n=Kalshi40Research.trade(Kalshi40Research.Market(2,false,listOf(
            Kalshi40Research.Quote(5,60.0,62.0,58.0,65.0),
            Kalshi40Research.Quote(4,80.0,81.0,79.0,85.0))),Kalshi40Research.Window(5,5))!!
        assertTrue(n.won)
        assertEquals(19,Kalshi40Research.outcome(n,50).proceeds)
    }
    @Test fun bankrollAndFeesUseWholeContracts(){
        val w=Kalshi40Research.Outcome(1,true,false,100,false)
        val r=Kalshi40Research.simulate(listOf(w),10)
        // 23 contracts at 42c total, 58c net gain per contract.
        assertEquals(11334L,r.balance)
        val l=Kalshi40Research.Outcome(2,false,true,20,false)
        assertEquals(9448L,Kalshi40Research.simulate(listOf(l),10).balance)
        assertEquals(105,Kalshi40Research.windows.size)
    }
    @Test fun unresolvedIntraminuteLowDoesNotInventFill(){
        val t=Kalshi40Research.Trade(1,8,true,listOf(35.0),listOf(15.0))
        val e=Kalshi40Research.outcome(t,50)
        assertFalse(e.stopped);assertTrue(e.unseenTouch);assertEquals(100,e.proceeds)
    }
}
