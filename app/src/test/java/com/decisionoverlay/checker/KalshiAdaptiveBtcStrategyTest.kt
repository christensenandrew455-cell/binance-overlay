package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiAdaptiveBtcStrategyTest {
    @Test fun bothSidesAndEntryWindow(){
        val s=KalshiAdaptiveBtcStrategy
        val close=Instant.parse("2026-12-05T00:15:00Z")
        val at=close.minusSeconds(240)
        val market="KXBTC15M-TEST"
        fun quote(b:Int,a:Int,t:Instant=at)=KalshiPatternCatalog.Quote(market,t,BigDecimal(b),BigDecimal(a))
        val yes=quote(84,85);val no=quote(15,16)
        assertEquals("YES",s.match(market,close,yes,yes)?.side)
        assertEquals("NO",s.match(market,close,no,no)?.side)
        val tooEarly=quote(84,85,at.minusMillis(1))
        assertNull(s.match(market,close,tooEarly,tooEarly))
        val wrong=quote(85,86)
        assertNull(s.match(market,close,wrong,wrong))
        val ambiguous=quote(15,85)
        assertNull(s.match(market,close,ambiguous,ambiguous))
    }
    @Test fun perTradeBudgetCutoffsAndEasternReset(){
        val s=KalshiAdaptiveBtcStrategy
        assertEquals(560L,s.stake(8000L))
        assertEquals(140L,s.stake(2000L))
        assertEquals(152L,s.stake(2185L))
        assertEquals(0L,s.stake(0L))
        assertEquals(574L,s.stake(8200L))
        assertEquals(8700L,s.stake(1000000L))
        assertNull(s.cutoff(8000L,-799L))
        assertEquals("DAILY_LOSS_CUTOFF",s.cutoff(8000L,-800L))
        assertNull(s.cutoff(8000L,1999L))
        assertEquals("DAILY_PROFIT_CUTOFF",s.cutoff(8000L,2000L))
        assertNull(s.exit(BigDecimal(99)))
        assertNull(s.exit(BigDecimal(1)))
        assertEquals("2026-12-04",s.day(Instant.parse("2026-12-05T04:59:59Z")))
        assertEquals("2026-12-05",s.day(Instant.parse("2026-12-05T05:00:00Z")))
    }
}
