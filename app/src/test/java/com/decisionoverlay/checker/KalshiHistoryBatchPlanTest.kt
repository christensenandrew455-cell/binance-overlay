package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiHistoryBatchPlanTest {
    private val coins=listOf("BTC","ETH","SOL","XRP","DOGE","BNB","HYPE","NEAR","ZEC")
    @Test fun combinesNineCoinsAcrossAdjacentMarketsWithoutExceedingLimit(){
        val items=(1L..96L).flatMap{slot->coins.map{coin->
            KalshiHistoryBatchPlan.Item("KX${coin}15M-$slot",slot*900)
        }}
        val batches=KalshiHistoryBatchPlan.batches(items.reversed())
        assertEquals(items.toSet(),batches.flatten().toSet())
        assertEquals(items.size,batches.sumOf{it.size})
        assertTrue(batches.first().size>=72)
        assertTrue(batches.size<20)
        for(batch in batches){
            val span=(batch.maxOf{it.close}-batch.minOf{it.close}+900)/60
            assertTrue(batch.size<=100)
            assertTrue(span*batch.size<=10000)
            assertTrue(KalshiHistoryBatchPlan.path(batch).length<=5800)
        }
    }
    @Test fun wideGapsDoNotCreateOversizeWindows(){
        val a=KalshiHistoryBatchPlan.Item("KXBTC15M-A",900)
        val b=KalshiHistoryBatchPlan.Item("KXBTC15M-B",900+1000000)
        assertEquals(listOf(listOf(a),listOf(b)),KalshiHistoryBatchPlan.batches(listOf(b,a)))
    }
    @Test fun noMarketsMeansNoRequests(){
        assertTrue(KalshiHistoryBatchPlan.batches(emptyList()).isEmpty())
    }
}
