package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiSixCoinResearchTest {
    @Test fun excludesSmallSamplesAndExactlySixtyPercent(){
        assertFalse(KalshiSixCoinResearch.qualifies(3,3,50))
        assertFalse(KalshiSixCoinResearch.qualifies(30,50,50))
        assertTrue(KalshiSixCoinResearch.qualifies(31,50,50))
        assertFalse(KalshiSixCoinResearch.qualifies(15,19,20))
        assertTrue(KalshiSixCoinResearch.qualifies(13,20,20))
    }
    @Test fun uncertaintyFallsWithLargerSamples(){
        assertTrue(KalshiSixCoinResearch.lower(70,100)>KalshiSixCoinResearch.lower(7,10))
        assertEquals(0.0,KalshiSixCoinResearch.lower(0,0),0.0)
    }
    @Test fun emptyCoinDoesNotInventTiming(){
        val report=KalshiSixCoinResearch.reportCoin("SOL",emptyList(),
            Instant.parse("2026-12-01T17:30:00Z").epochSecond,{false},{})
        assertTrue(report.contains("complete=0/9600"))
        assertTrue(report.contains("NO QUALIFYING TIMING RULE"))
        assertTrue(report.contains("training_qualified=0 holdout_meets_minimums=0"))
        assertFalse(report.lineSequence().any{it.startsWith("MEETS_MINIMUMS,")})
    }
    @Test fun correctSixCoinsAndChronologicalSplit(){
        assertEquals(setOf("SOL","HYPE","DOGE","BNB","ZEC","NEAR"),KalshiSixCoinResearch.coins.toSet())
        assertEquals(9600,KalshiSixCoinResearch.SLOTS)
        assertEquals(6720,KalshiSixCoinResearch.TRAIN)
    }
}
