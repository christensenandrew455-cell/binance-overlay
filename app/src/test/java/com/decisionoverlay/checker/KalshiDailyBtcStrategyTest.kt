package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiDailyBtcStrategyTest {
    @Test fun bothSides(){
        val s=KalshiDailyBtcStrategy
        val close=Instant.parse("2026-12-07T14:15:00Z")
        val market="KXBTC15M-TEST"
        fun quote(b:Int,a:Int)=KalshiPatternCatalog.Quote(market,s.target(close),BigDecimal(b),BigDecimal(a))
        assertEquals("YES",s.match(market,close,quote(54,55))?.side)
        assertEquals("NO",s.match(market,close,quote(45,46))?.side)
        assertEquals(true,s.match(market,close,quote(26,27))?.mirrored)
        assertNull(s.match(market,close,quote(49,51)))
    }
    @Test fun stakeAndStops(){
        val s=KalshiDailyBtcStrategy
        assertEquals(2400L,s.stake(8000L))
        assertEquals(2700L,s.stake(9000L))
        assertEquals("stop_loss",s.exit(BigDecimal(5),BigDecimal(70),BigDecimal(70)))
        assertNull(s.exit(BigDecimal(15),BigDecimal(70),BigDecimal(89)))
        assertEquals("trailing_stop",s.exit(BigDecimal(25),BigDecimal(70),BigDecimal(90)))
        assertNull(s.exit(BigDecimal(26),BigDecimal(70),BigDecimal(90)))
    }
}
