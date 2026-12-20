package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiDeadZoneStrategyTest {
    private val close=Instant.parse("2026-12-05T00:15:00Z")
    private fun q(yesBid:Int,yesAsk:Int)=KalshiPatternCatalog.Quote("KXBTC15M-TEST",close.minusSeconds(600),BigDecimal(yesBid),BigDecimal(yesAsk))
    private fun holding():KalshiDeadZoneStrategy.State{
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));assertEquals("YES",s.side)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.onBuyFilled(BigDecimal(40))
        return s
    }
    @Test fun trailSellPeakMinus5ThenReverseBuyLowPlus3(){
        val s=holding()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(40,41)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(60,61)))
        assertEquals(BigDecimal(60),s.peakBid)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        s.onSold(BigDecimal(56))
        assertEquals(BigDecimal(56),s.lowAsk)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(50,51)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(52,53)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(53,54)))
        assertTrue(s.lastBuyWasReverse)
        assertEquals(BigDecimal(54),s.lastTrigger)
        s.onBuyFilled(BigDecimal(54))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(50,51)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(49,50)))
    }
    @Test fun initialTrailFloorIsBuyMinus5(){
        val s=holding()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(36,37)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(35,36)))
    }
    @Test fun cap90NoBuybackAtOrAbove90(){
        val s=holding()
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(35,36)))
        s.onSold(BigDecimal(36))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(38,39)))
        s.onBuyFilled(BigDecimal(39))
        s.observe(q(92,93))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(87,88)))
        s.onSold(BigDecimal(88))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(90,91)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(89,90)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(85,86)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(88,89)))
    }
    @Test fun noSideInversionTrailAndReverse(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(75,76));s.observe(q(80,81));assertEquals("NO",s.side)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61)))
        s.onBuyFilled(BigDecimal(40))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40)))
        assertEquals(BigDecimal(60),s.peakBid)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(44,45)))
        s.onSold(BigDecimal(56))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(49,50)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(46,47)))
    }
    @Test fun percentStake(){
        assertEquals(170L,KalshiDeadZoneStrategy.stake(8500,2))
        assertEquals(14720L,KalshiDeadZoneStrategy.stake(10_000_000,10))
        assertEquals(20L,KalshiDeadZoneStrategy.stake(1000,2))
        assertEquals(42L,KalshiDeadZoneStrategy.MIN_BUDGET_CENTS)
        assertEquals(0L,KalshiDeadZoneStrategy.stake(47,1))
        assertEquals("btc-reverse-trail5-buy3-cap90-v5",KalshiDeadZoneStrategy.VERSION)
    }
    @Test fun sellRetriesAndLowSinceSellSignal(){
        val s=holding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(54,55)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41)))
        s.onSold(BigDecimal(42))
        assertEquals(BigDecimal(41),s.lowAsk) // ask41 seen while sell pending
    }
    @Test fun peakBeforeFillAndIdempotentFill(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.observe(q(58,59))
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(58),s.peakBid)
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(58),s.peakBid)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(53,54)))
    }
    @Test fun noFillReverseResetsLow(){
        val s=holding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        s.onSold(BigDecimal(56))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(50,51)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(53,54)))
        s.onBuyNoFill(BigDecimal(54))
        assertEquals(BigDecimal(54),s.lowAsk)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(55,56))) // needs 57
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(56,57)))
    }
    @Test fun stakeNonPositiveBalanceIsZeroNotThrow(){
        assertEquals(0L,KalshiDeadZoneStrategy.stake(0,2))
        assertEquals(14720L,KalshiDeadZoneStrategy.stake(Long.MAX_VALUE,10))
    }
    @Test fun noTradeAlertTimer(){
        val t=KalshiDeadZoneStrategy.NoTradeAlertTimer(0L)
        assertFalse(t.due(3_599_999L,true));assertTrue(t.due(3_600_000L,true))
        assertFalse(t.due(3_600_001L,true));assertTrue(t.due(7_200_000L,true))
        t.onFill(7_300_000L);assertTrue(t.due(10_900_000L,true))
    }
    @Test fun alertDedupeAndPlainReasons(){
        val d=KalshiDeadZoneStrategy.AlertDeduper()
        assertTrue(d.shouldAlert("missed-buy:A"));assertFalse(d.shouldAlert("missed-buy:A"))
        assertTrue(d.shouldAlert("missed-buy:A"))
        assertEquals("Kalshi rate limit cooldown",KalshiDeadZoneStrategy.plainReason("RATE_LIMIT_COOLDOWN"))
    }
    @Test fun sellRetryPacing(){
        assertFalse(KalshiDeadZoneStrategy.sellRetryDue(10_000L,9_999L))
        assertTrue(KalshiDeadZoneStrategy.sellRetryDue(10_000L,10_000L))
    }
    @Test fun seedSideFromServerFillWithoutHitCross(){
        val s=KalshiDeadZoneStrategy.State()
        s.seedSide("NO");assertEquals("NO",s.side)
        s.onBuyFilled(BigDecimal(40))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(64,65)))
    }
}
