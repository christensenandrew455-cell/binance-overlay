package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class Kalshi60LiveStrategyTest {
    private val close=Instant.parse("2026-12-05T00:15:00Z")
    private val market="KXBTC15M-TEST"
    private fun q(left:Long,bid:String,ask:String)=KalshiPatternCatalog.Quote(market,close.minusSeconds(left),BigDecimal(bid),BigDecimal(ask))
    @Test fun bothSidesAndWindow(){
        assertEquals("YES",Kalshi60LiveStrategy.matches(market,close,q(180,"59","60"),5).single().side)
        assertEquals("NO",Kalshi60LiveStrategy.matches(market,close,q(1,"40","41"),5).single().side)
        assertTrue(Kalshi60LiveStrategy.matches(market,close,q(181,"59","60"),5).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,q(0,"59","60"),5).isEmpty())
        assertEquals("YES",Kalshi60LiveStrategy.matches(market,close,q(10,"59","61"),5).single().side)
        assertEquals("YES",Kalshi60LiveStrategy.matches(market,close,q(10,"58","59"),5).single().side)
        assertEquals("NO",Kalshi60LiveStrategy.matches(market,close,q(10,"39","40"),5).single().side)
        assertEquals("NO",Kalshi60LiveStrategy.matches(market,close,q(10,"41","42"),5).single().side)
        assertTrue(Kalshi60LiveStrategy.matches(market,close,q(10,"57","58"),5).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,q(10,"61","62"),5).isEmpty())
    }
    @Test fun fixedAndTrailing(){
        val r=Kalshi60LiveStrategy.matches(market,close,q(180,"59","60"),5).single()
        fun p()=KalshiPatternCatalog.PaperPosition(r,market,BigDecimal(60))
        assertEquals("stop_loss",p().observe(q(100,"40","41")))
        val p=p()
        assertNull(p.observe(q(150,"69","70")))
        assertNull(p.observe(q(140,"64","65")))
        assertNull(p.observe(q(130,"70","71")))
        assertNull(p.observe(q(120,"75","76")))
        assertNull(p.observe(q(110,"72","73")))
        assertEquals("trailing_stop",p.observe(q(100,"70","71")))
        val custom=KalshiCatalogPosition(r.copy(trail=8))
        assertNull(custom.observe(q(140,"70","71")))
        assertNull(custom.observe(q(130,"63","64")))
        assertEquals("trailing_stop",custom.observe(q(120,"62","63")))
        assertEquals(3000L,Kalshi60LiveStrategy.stake(10000))
        assertEquals(30L,Kalshi60LiveStrategy.stake(100))
        assertEquals(0L,Kalshi60LiveStrategy.stake(1))
    }
    @Test fun compoundOnlyNetRealizedPnl(){
        val start=100L
        val won=Kalshi60LiveStrategy.balanceAfterTrade(start,100L)
        assertEquals(200L,won)
        assertEquals(60L,Kalshi60LiveStrategy.stake(won))
        val lost=Kalshi60LiveStrategy.balanceAfterTrade(won,-50L)
        assertEquals(150L,lost)
        assertEquals(45L,Kalshi60LiveStrategy.stake(lost))
        assertEquals(150L,Kalshi60LiveStrategy.balanceAfterTrade(lost,0L))
        assertEquals(0L,Kalshi60LiveStrategy.balanceAfterTrade(lost,-200L))
    }
    private fun KalshiCatalogPosition(r:KalshiPatternCatalog.Rule)=KalshiPatternCatalog.PaperPosition(r,market,BigDecimal(60))
}
