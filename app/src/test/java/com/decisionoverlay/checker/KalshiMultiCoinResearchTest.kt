package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiMultiCoinResearchTest {
    private fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,bid,ask,bid,bid,ask,ask)
    @Test fun onlyFrozenMinutesAndEarlierAnchor(){
        val markets=listOf(
            Kalshi40Research.Market(0,true,listOf(q(14,48.0,50.0),q(13,38.0,40.0))),
            Kalshi40Research.Market(1,false,listOf(q(14,48.0,50.0),q(12,38.0,40.0))),
            Kalshi40Research.Market(2,true,listOf(q(5,48.0,50.0),q(3,38.0,40.0))),
            Kalshi40Research.Market(3,true,listOf(q(13,38.0,40.0))),
            Kalshi40Research.Market(4,true,listOf(q(14,48.0,50.0),q(13,38.0,40.0),q(12,38.0,40.0)))
        )
        val s=KalshiMultiCoinResearch.signals("ETH",markets)
        assertEquals(listOf(13,12,13),s.map{it.trade.left})
        assertEquals(2,s.count{it.trade.won})
        assertEquals(9,KalshiMultiCoinResearch.coins.size)
    }
    @Test fun pooledSignalsAreNotIndependentIntervals(){
        val m=Kalshi40Research.Market(0,true,listOf(q(14,48.0,50.0),q(13,38.0,40.0)))
        val d=listOf("BTC","ETH").map{KalshiMultiCoinResearch.CoinData(it,1,KalshiMultiCoinResearch.signals(it,listOf(m)))}
        val report=KalshiMultiCoinResearch.report(d)
        assertTrue(report.contains("Both minutes | ALL signals=2 wins=2"))
        assertTrue(report.contains("Distinct 15-minute intervals with signals=1"))
        assertTrue(report.contains("simultaneous coin entries in same minute=1"))
        assertTrue(report.contains("No pooled bankroll simulated"))
    }
}
