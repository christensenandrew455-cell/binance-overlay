package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiDeadZoneStrategyTest {
    private val close=Instant.parse("2026-12-05T00:15:00Z")
    private var tick=0L
    private fun q(yesBid:Int,yesAsk:Int)=KalshiPatternCatalog.Quote("KXBTC15M-TEST",
        close.minusSeconds(600).plusSeconds(tick++),BigDecimal(yesBid),BigDecimal(yesAsk))
    private fun holding():KalshiDeadZoneStrategy.State{
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));assertEquals("YES",s.side)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.onBuyFilled(BigDecimal(40),close.minusSeconds(600).plusSeconds(tick-1).toEpochMilli())
        return s
    }
    private fun chopHolding():KalshiDeadZoneStrategy.State{
        val s=holding() // bought at 40, above40=false (ask exactly 40)
        s.observe(q(40,41)) // above: crossing 1
        s.observe(q(38,39)) // below: crossing 2
        assertFalse(s.chopActive)
        s.observe(q(40,41)) // above: crossing 3 -> chop
        assertTrue(s.chopActive)
        return s
    }
    @Test fun chopTrailSellPeakMinus5ThenBuybackPeakMinus2(){
        val s=chopHolding()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(60,61)))
        assertEquals(BigDecimal(60),s.peakBid)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(56))
        assertEquals(BigDecimal(58),s.buybackLevel) // old peak 60 - 2
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(50,51)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(57,58)))
        assertTrue(s.lastBuyWasBuyback)
        assertEquals(BigDecimal(58),s.lastTrigger)
        s.onBuyFilled(BigDecimal(58))
        // Trail again in chop: peak 58, sell at 53.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(53,54)))
    }
    @Test fun nonChopDeadZoneExitsNoTrail(){
        val s=holding()
        s.observe(q(60,61)) // guard passed, peak 60, not chop
        assertFalse(s.chopActive);assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(55,56))) // no trail
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41)))
        assertEquals("DEADZONE_GUARD_SELL_40",s.lastSellReason)
        s.onSold(BigDecimal(41))
        assertNull(s.buybackLevel) // buyback only after trail sell
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40))) // cross-40 rebuy
        assertFalse(s.lastBuyWasBuyback)
    }
    @Test fun noGuardLowerSell35(){
        val s=holding()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(36,37)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(35,36)))
        assertEquals("DEADZONE_LOWER_SELL_35",s.lastSellReason)
    }
    @Test fun buybackCancelledBelow40ThenCross40(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        s.onSold(BigDecimal(56));assertEquals(BigDecimal(58),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39))) // cancel
        assertNull(s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        assertFalse(s.lastBuyWasBuyback)
    }
    @Test fun buybackLevelAtOrAbove90NotArmed(){
        val s=chopHolding();s.observe(q(92,93))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(87,88)))
        s.onSold(BigDecimal(88))
        assertNull(s.buybackLevel) // peak 92 - 2 = 90, not <90
    }
    @Test fun noSideInversionChop(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(75,76));s.observe(q(80,81));assertEquals("NO",s.side)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61))) // NO ask 40
        s.onBuyFilled(BigDecimal(40),close.minusSeconds(600).plusSeconds(tick-1).toEpochMilli())
        s.observe(q(59,60));s.observe(q(61,62));s.observe(q(59,60)) // NO ask 41,39,41
        assertTrue(s.chopActive)
        s.observe(q(39,40));assertEquals(BigDecimal(60),s.peakBid) // NO bid 60
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(44,45))) // NO bid 55
        s.onSold(BigDecimal(56));assertEquals(BigDecimal(58),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(43,44))) // NO ask 57
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(42,43))) // NO ask 58
    }
    @Test fun climbingRebuyAfterBounceSell35NextLine42(){
        val s=holding() // buy 40
        assertEquals(BigDecimal(40),s.rebuyLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(35,36)))
        s.onSold(BigDecimal(36))
        assertEquals(1,s.bounces);assertEquals(BigDecimal(42),s.rebuyLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40))) // old 40 line no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(40,41)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(41,42)))
        assertEquals(BigDecimal(42),s.lastTrigger);assertFalse(s.lastBuyWasBuyback)
    }
    @Test fun climbingRebuyCap48AndResetPeak48(){
        val s=holding()
        // Bounce cycles: sell 35, rebuy at climbing line, peak stays <48.
        for(level in listOf(42,44,46,48)){
            assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(35,36)))
            s.onSold(BigDecimal(36))
            assertEquals(BigDecimal(level),s.rebuyLevel)
            assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(level-2,level-1)))
            assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(level-1,level)))
            s.onBuyFilled(BigDecimal(level))
        }
        // Peak >=48 resets to 40 (guard sell at 40).
        s.observe(q(48,49))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41)))
        s.onSold(BigDecimal(41))
        assertEquals(0,s.bounces);assertEquals(BigDecimal(40),s.rebuyLevel)
    }
    @Test fun trailBuybackMaxPeakMinus2Escalated(){
        val s=chopHolding()
        s.observe(q(46,47)) // peak 46 (<48 bounce), chop trail sell at 41
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(41,42)))
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(42))
        assertEquals(1,s.bounces)
        assertEquals(BigDecimal(44),s.buybackLevel) // max(46-2,42)
    }
    @Test fun percentStake(){
        assertEquals(170L,KalshiDeadZoneStrategy.stake(8500,2))
        assertEquals(14720L,KalshiDeadZoneStrategy.stake(10_000_000,10))
        assertEquals(20L,KalshiDeadZoneStrategy.stake(1000,2))
        assertEquals(42L,KalshiDeadZoneStrategy.MIN_BUDGET_CENTS)
        assertEquals(0L,KalshiDeadZoneStrategy.stake(47,1))
        assertEquals("btc-chop-trail5-peak2-climb2-max5-v8",KalshiDeadZoneStrategy.VERSION)
    }
    @Test fun sellRetriesLevelTriggered(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(54,55)))
        s.onSold(BigDecimal(42))
        assertEquals(BigDecimal(58),s.buybackLevel)
    }
    @Test fun peakBeforeFillAndIdempotentFill(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.observe(q(58,59))
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(58),s.peakBid)
        assertTrue(s.guardPassed)
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(58),s.peakBid)
        // Not chop: guard sell at 40, not trail at 53.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(53,54)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41)))
    }
    @Test fun noFillBuybackNeedsFreshCross(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        s.onSold(BigDecimal(56))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(57,58)))
        s.onBuyNoFill(BigDecimal(58))
        assertEquals(BigDecimal(58),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(58,59))) // no fresh cross
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(57,58)))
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
        // NO bid 35, no guard: lower sell.
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(64,65)))
    }
    @Test fun maxFiveBuysPerMarket(){
        assertEquals(5,KalshiDeadZoneStrategy.MAX_BUYS_PER_MARKET)
        assertFalse(KalshiDeadZoneStrategy.buyCapReached(4))
        assertTrue(KalshiDeadZoneStrategy.buyCapReached(5))
        assertTrue(KalshiDeadZoneStrategy.buyCapReached(6))
    }
}
