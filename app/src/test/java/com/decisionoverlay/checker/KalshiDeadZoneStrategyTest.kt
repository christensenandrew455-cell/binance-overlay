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
    @Test fun chopTrailSellPeakMinus12ThenBuybackAtPeak(){
        val s=chopHolding()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(60,61)))
        assertEquals(BigDecimal(61),s.peakAsk)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(49,50)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49))) // ask49=61-12
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(49))
        assertEquals(BigDecimal(61),s.buybackLevel) // buyback at peak
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(50,51)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(59,60)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61))) // cross up peak
        assertTrue(s.lastBuyWasBuyback)
        assertEquals(BigDecimal(61),s.lastTrigger)
        s.onBuyFilled(BigDecimal(61))
        // Fill-relative: stop 51, trail arms 69.
        assertEquals(BigDecimal(51),s.stopLevel);assertEquals(BigDecimal(69),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(50,51))) // ask51=stop
    }
    @Test fun trailEverywhereAfter48(){
        val s=holding()
        s.observe(q(60,61));assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(49,50)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49)))
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(49));assertEquals(BigDecimal(61),s.buybackLevel)
    }
    @Test fun stopSell30(){
        val s=holding() // bought 40, peak ask 40
        s.observe(q(40,41)) // peak 41 (live 2026-12-21 14:15 shape)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(30,31)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        assertEquals("DEADZONE_STOP_SELL",s.lastSellReason)
        s.onSold(BigDecimal(30))
        // Buyback after stop sell too: at peak 41, cross UP only.
        assertEquals(BigDecimal(41),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(24,25))) // falls: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40))) // below: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(40,41))) // cross up 41
        assertTrue(s.lastBuyWasBuyback);assertEquals(BigDecimal(41),s.lastTrigger)
    }
    @Test fun secondStopSellRearmsBuybackFromNewPeak(){
        val s=holding();s.observe(q(40,41))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        s.onSold(BigDecimal(30));assertEquals(BigDecimal(41),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(40,41)))
        s.onBuyFilled(BigDecimal(41)) // stop 31, peak 41
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(30,31)))
        assertEquals("DEADZONE_STOP_SELL",s.lastSellReason)
        s.onSold(BigDecimal(31));assertEquals(BigDecimal(41),s.buybackLevel) // own peak
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(40,41)))
    }
    @Test fun stopBuybackFallingThroughLevelNoBuy(){
        val s=holding();s.observe(q(40,41))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        s.onSold(BigDecimal(30));assertEquals(BigDecimal(41),s.buybackLevel)
        // Price above level then falling down through it: no buy.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(44,45)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(40,41))) // fresh cross up peak
    }
    @Test fun fill42MovesLines(){
        val s=KalshiDeadZoneStrategy.State();s.seedSide("YES");s.onBuyFilled(BigDecimal(42))
        assertEquals(BigDecimal(32),s.stopLevel);assertEquals(BigDecimal(50),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(32,33)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(31,32)))
    }
    @Test fun buybackNoResetBelow40OnlyPeak(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49)))
        s.onSold(BigDecimal(49));assertEquals(BigDecimal(61),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(34,35))) // falls 35
        assertEquals(BigDecimal(61),s.buybackLevel) // NOT cancelled
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40))) // cross40 NO buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(59,60)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61))) // cross peak
        assertTrue(s.lastBuyWasBuyback)
    }
    @Test fun bidDipAskSteadyNoSell(){
        val s=holding();s.observe(q(58,59)) // peak ask59
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,59))) // bid54 ask59
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(46,47))) // ask47=59-12
        assertEquals(BigDecimal(44),s.sellFloor()) // line47-3
    }
    @Test fun buybackLevelAtOrAbove90NotArmed(){
        val s=chopHolding();s.observe(q(92,93))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(80,81))) // 93-12
        s.onSold(BigDecimal(81))
        assertNull(s.buybackLevel) // peak 93 >=90 done
    }
    @Test fun noSideInversionChop(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(75,76));s.observe(q(80,81));assertEquals("NO",s.side)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61))) // NO ask 40
        s.onBuyFilled(BigDecimal(40),close.minusSeconds(600).plusSeconds(tick-1).toEpochMilli())
        s.observe(q(59,60));s.observe(q(61,62));s.observe(q(59,60)) // NO ask 41,39,41
        assertTrue(s.chopActive)
        s.observe(q(39,40));assertEquals(BigDecimal(61),s.peakAsk) // NO ask61
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(51,52))) // NO ask49=61-12
        s.onSold(BigDecimal(49));assertEquals(BigDecimal(61),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(40,41))) // NO ask 60
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40))) // NO ask 61=peak
    }
    @Test fun percentStake(){
        assertEquals(170L,KalshiDeadZoneStrategy.stake(8500,2))
        assertEquals(14720L,KalshiDeadZoneStrategy.stake(10_000_000,10))
        assertEquals(20L,KalshiDeadZoneStrategy.stake(1000,2))
        assertEquals(42L,KalshiDeadZoneStrategy.MIN_BUDGET_CENTS)
        assertEquals(0L,KalshiDeadZoneStrategy.stake(47,1))
        assertEquals("btc-buy40-stop30-asktrail12-peak-noreset-v12",KalshiDeadZoneStrategy.VERSION)
    }
    @Test fun sellRetriesLevelTriggered(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(47,48)))
        s.onSold(BigDecimal(42))
        assertEquals(BigDecimal(61),s.buybackLevel)
    }
    @Test fun peakBeforeFillAndIdempotentFill(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.observe(q(58,59))
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(59),s.peakAsk)
        assertTrue(s.guardPassed)
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(59),s.peakAsk)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(47,48)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(46,47))) // 59-12
    }
    @Test fun noFillBuybackNeedsFreshCross(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49)))
        s.onSold(BigDecimal(49))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(59,60)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61)))
        s.onBuyNoFill(BigDecimal(61))
        assertEquals(BigDecimal(61),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62))) // no fresh cross
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(59,60)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61)))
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
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(70,71))) // NO ask30 stop
    }
    @Test fun buybackFill50Peak55Ask50NoTrailSell(){
        val s=KalshiDeadZoneStrategy.State();s.seedSide("YES");s.onBuyFilled(BigDecimal(50))
        assertEquals(BigDecimal(58),s.trailArmLevel);assertEquals(BigDecimal(40),s.stopLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55)))
        assertFalse(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(49,50))) // not armed
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(57,58)))
        assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(45,46))) // 58-12
        s.onSold(BigDecimal(46));assertEquals(BigDecimal(58),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(57,58))) // cross peak
    }
    @Test fun buy40Peak60Ask48TrailSellsBuyback60(){
        val s=holding();s.observe(q(59,60))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(48,49)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(47,48)))
        s.onSold(BigDecimal(48));assertEquals(BigDecimal(60),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(58,59)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(59,60)))
    }
    @Test fun noBuyCap(){
        assertFalse(KalshiDeadZoneStrategy.buyCapReached(99))
    }
}
