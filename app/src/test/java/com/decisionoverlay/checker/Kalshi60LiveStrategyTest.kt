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
        val prior=q(100,"90","91")
        val entry=q(50,"80","81")
        assertEquals("NO",Kalshi60LiveStrategy.matches(market,close,prior,entry).single().side)
        assertEquals("YES",Kalshi60LiveStrategy.matches(market,close,q(100,"9","10"),q(50,"19","20")).single().side)
        assertTrue(Kalshi60LiveStrategy.matches(market,close,prior,q(61,"80","81")).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,prior,q(0,"80","81")).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,q(121,"90","91"),entry).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,prior,q(50,"81","82")).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,entry,entry).isEmpty())
    }
    @Test fun oneSidedAskIsTradableButMissingAskIsNot(){
        assertEquals("NO",Kalshi60LiveStrategy.matches(market,close,q(100,"90","100"),q(50,"80","100")).single().side)
        assertEquals("YES",Kalshi60LiveStrategy.matches(market,close,q(100,"0","10"),q(50,"0","20")).single().side)
        assertTrue(Kalshi60LiveStrategy.matches(market,close,q(100,"0","10"),q(50,"80","100")).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,q(100,"90","100"),q(50,"0","20")).isEmpty())
    }
    @Test fun fixedStopFromActualFillAndNoTakeProfit(){
        val r=Kalshi60LiveStrategy.matches(market,close,q(100,"90","91"),q(50,"80","81")).single()
        val p=KalshiPatternCatalog.PaperPosition(r,market,BigDecimal(22))
        assertNull(p.observe(q(40,"69","70")))
        assertNull(p.observe(q(30,"10","11")))
        assertNull(p.observe(q(20,"81","82")))
        assertEquals("stop_loss",p.observe(q(10,"82","83")))
        assertNull(Kalshi60LiveStrategy.exit(BigDecimal.ZERO,BigDecimal(22)))
    }
    @Test fun sameMillisecondStreamingSequence(){
        val p=q(50,"90","100").copy(streamId="a",streamSeq=1L)
        val e=q(50,"80","100").copy(streamId="a",streamSeq=2L)
        assertEquals("NO",Kalshi60LiveStrategy.matches(market,close,p,e).single().side)
        assertTrue(Kalshi60LiveStrategy.matches(market,close,p,e.copy(streamSeq=1L)).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,p,e.copy(streamId="b")).isEmpty())
        assertTrue(Kalshi60LiveStrategy.matches(market,close,p,q(49,"80","100")).isEmpty())
    }
    @Test fun wholeContractBudgetIncludesFeeReserve(){
        assertEquals(22L,Kalshi60LiveStrategy.entryCostCents(BigDecimal("20")))
        assertEquals(24L,Kalshi60LiveStrategy.entryCostCents(BigDecimal("22")))
        assertEquals(24L,Kalshi60LiveStrategy.entryCostCents(BigDecimal("21.01")))
        assertEquals(25L,Kalshi60LiveStrategy.entryCostCents(BigDecimal("22.01")))
        assertEquals(26L,Kalshi60LiveStrategy.entryCostCents(BigDecimal("24")))
    }
    @Test fun compoundOnlyNetRealizedPnl(){
        assertEquals(25L,Kalshi60LiveStrategy.stake(500L))
        assertEquals(400L,Kalshi60LiveStrategy.stake(8000L))
        val won=Kalshi60LiveStrategy.balanceAfterTrade(500L,100L)
        assertEquals(600L,won)
        assertEquals(30L,Kalshi60LiveStrategy.stake(won))
        assertEquals(0L,Kalshi60LiveStrategy.balanceAfterTrade(100L,-200L))
    }
}
