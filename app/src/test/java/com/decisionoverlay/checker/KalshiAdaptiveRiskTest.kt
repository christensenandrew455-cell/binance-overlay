package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiAdaptiveRiskTest {
    @Test fun fullCostRiskCapAndDailyLoss(){
        val s=KalshiAdaptiveBtcStrategy
        assertEquals(50L,s.riskBudget(500L,500L,500L))
        assertEquals(10L,s.riskBudget(500L,460L,500L))
        assertTrue(s.lossReached(500L,450L))
        assertEquals(0L,s.riskBudget(500L,450L,500L))
        assertEquals(27L,s.riskBudget(278L,278L,500L))
        assertEquals(0L,s.riskBudget(278L,250L,500L))
        assertEquals(800L,s.riskBudget(8000L,8000L,8000L))
        assertEquals(2400L,s.stake(8000L))
    }
    @Test fun midpointMustBeExactly70(){
        val s=KalshiAdaptiveBtcStrategy
        val close=Instant.parse("2026-12-05T00:15:00Z")
        val at=close.minusSeconds(120)
        val ticker="KXBTC15M-TEST"
        fun quote(b:Int,a:Int,t:Instant=at)=KalshiPatternCatalog.Quote(ticker,t,BigDecimal(b),BigDecimal(a))
        val prior=quote(81,83,at.minusSeconds(180))
        assertEquals("NO",s.match(ticker,close,prior,quote(69,71))?.side)
        assertNull(s.match(ticker,close,prior,quote(68,70)))
        assertNull(s.match(ticker,close,prior,quote(69,70)))
        assertNull(s.match(ticker,close,prior,quote(70,71)))
    }
}
