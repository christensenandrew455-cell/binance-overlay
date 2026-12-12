package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiAdaptiveBtcStrategyTest {
    @Test fun bothSidesAndLookback(){
        val s=KalshiAdaptiveBtcStrategy
        val close=Instant.parse("2026-12-05T00:15:00Z")
        val at=close.minusSeconds(120)
        val market="KXBTC15M-TEST"
        fun quote(b:Int,a:Int,t:Instant=at)=KalshiPatternCatalog.Quote(market,t,BigDecimal(b),BigDecimal(a))
        assertEquals("NO",s.match(market,close,quote(81,83,at.minusSeconds(180)),quote(69,71))?.side)
        assertEquals("YES",s.match(market,close,quote(17,19,at.minusSeconds(180)),quote(29,31))?.side)
        assertNull(s.match(market,close,quote(72,74,at.minusSeconds(180)),quote(69,71)))
        assertNull(s.match(market,close,quote(81,83,at.minusSeconds(179)),quote(69,71)))
        assertNull(s.match(market,close,quote(81,83,at.minusSeconds(191)),quote(69,71)))
    }
    @Test fun fixedDailyBudgetAndAbsoluteExits(){
        val s=KalshiAdaptiveBtcStrategy
        assertEquals(2400L,s.stake(8000L))
        assertFalse(s.targetReached(8000L,8399L))
        assertTrue(s.targetReached(8000L,8400L))
        assertTrue(s.targetReached(8001L,8402L))
        assertEquals("take_profit",s.exit(BigDecimal(60)))
        assertEquals("take_profit",s.exit(BigDecimal("60.1")))
        assertEquals("stop_loss",s.exit(BigDecimal(10)))
        assertNull(s.exit(BigDecimal("59.99")))
        assertNull(s.exit(BigDecimal.ZERO))
        assertEquals("2026-12-05",s.day(Instant.parse("2026-12-05T00:00:00Z")))
    }
}
