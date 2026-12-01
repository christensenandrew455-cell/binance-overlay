package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiMultiCoinResearchTest {
    private fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,bid,ask,bid,bid,ask,ask)
    private val down=KalshiMultiCoinResearch.Variant(KalshiPathResearch.Pattern.DOWN,2,true)
    private val up=KalshiMultiCoinResearch.Variant(KalshiPathResearch.Pattern.UP,2,true)
    @Test fun allVariantsAndMinutes(){
        val market=Kalshi40Research.Market(0,true,listOf(q(14,48.0,50.0),q(13,28.0,30.0),q(12,38.0,40.0)))
        val d=KalshiMultiCoinResearch.analyze("ETH",listOf(market))
        assertEquals(10,d.byVariant.size)
        assertEquals(12,d.byVariant.getValue(down).single().trade.left)
        assertEquals(12,d.byVariant.getValue(up).single().trade.left)
        assertEquals(140,KalshiMultiCoinResearch.buckets(listOf(d)).size)
        val late=Kalshi40Research.Market(1,true,listOf(q(5,48.0,50.0),q(3,38.0,40.0)))
        assertEquals(3,KalshiMultiCoinResearch.signals("BTC",listOf(late),down).single().trade.left)
    }
    @Test fun deduplicatesOverlappingPathsButRetainsDistinctCoins(){
        val m=Kalshi40Research.Market(0,true,listOf(q(14,48.0,50.0),q(13,28.0,30.0),q(12,38.0,40.0)))
        val data=listOf("BTC","ETH").map{KalshiMultiCoinResearch.analyze(it,listOf(m))}
        val b=KalshiMultiCoinResearch.buckets(data).filter{it.variant==down||it.variant==up}
        val result=KalshiMultiCoinResearch.combine(b)
        assertEquals(2,result.signals.size)
        assertEquals(0,result.conflicts)
        assertFalse(b.any{KalshiMultiCoinResearch.qualified(it,false)})
    }
    @Test fun rejectsConflictingSameMinuteEntries(){
        val m=Kalshi40Research.Market(0,true,listOf(q(14,48.0,50.0),q(13,38.0,40.0)))
        val s=KalshiMultiCoinResearch.signals("BTC",listOf(m),down).single()
        val b=KalshiMultiCoinResearch.Bucket("BTC",down,13,listOf(s,s.copy(trade=s.trade.copy(won=false))))
        val r=KalshiMultiCoinResearch.combine(listOf(b))
        assertEquals(1,r.conflicts)
        assertTrue(r.signals.isEmpty())
    }
}
