package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiDailyBtcStrategyTest {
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
