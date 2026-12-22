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
    @Test fun chopTrailSellPeakMinus12ThenBuybackPeakPlus2(){
        val s=chopHolding()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(60,61)))
        assertEquals(BigDecimal(61),s.peakAsk)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(49,50)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49))) // ask49=61-12
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(49))
        assertEquals(BigDecimal(63),s.buybackLevel) // buyback peak+2
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(50,51)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(62,63))) // cross up 63
        assertTrue(s.lastBuyWasBuyback)
        assertEquals(BigDecimal(63),s.lastTrigger)
        s.onBuyFilled(BigDecimal(63))
        // Fill-relative: stop 53, trail arms 79.
        assertEquals(BigDecimal(53),s.stopLevel);assertEquals(BigDecimal(79),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(52,53))) // ask53=stop
    }
    @Test fun trailArmsAt56(){
        val s=holding()
        s.observe(q(60,61));assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(49,50)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49)))
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(49));assertEquals(BigDecimal(63),s.buybackLevel)
    }
    @Test fun stopSell30(){
        val s=holding() // bought 40, peak ask 40
        s.observe(q(40,41)) // peak 41 (live 2026-12-21 14:15 shape)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(30,31)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        assertEquals("DEADZONE_STOP_SELL",s.lastSellReason)
        s.onSold(BigDecimal(30))
        // Buyback after stop sell too: peak+2=43, cross UP only.
        assertEquals(BigDecimal(43),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(24,25))) // falls: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(41,42))) // below: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(42,43))) // cross up 43
        assertTrue(s.lastBuyWasBuyback);assertEquals(BigDecimal(43),s.lastTrigger)
    }
    @Test fun secondStopSellRearmsBuybackFromNewPeak(){
        val s=holding();s.observe(q(40,41))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        s.onSold(BigDecimal(30));assertEquals(BigDecimal(43),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(41,42)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(42,43)))
        s.onBuyFilled(BigDecimal(43)) // stop 33, peak 43
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(32,33)))
        assertEquals("DEADZONE_STOP_SELL",s.lastSellReason)
        s.onSold(BigDecimal(33));assertEquals(BigDecimal(45),s.buybackLevel) // own peak+2
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(43,44)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(44,45)))
    }
    @Test fun stopBuybackFallingThroughLevelNoBuy(){
        val s=holding();s.observe(q(40,41))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        s.onSold(BigDecimal(30));assertEquals(BigDecimal(43),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(41,42))) // below level
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(42,43))) // cross UP 43
        s.onBuyNoFill(BigDecimal(43)) // cross consumed, level stays armed
        // Price above level then falling down through it: no buy.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(44,45)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(42,43))) // falling to 43
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(41,42)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(42,43))) // fresh cross up 43
    }
    @Test fun fill42MovesLines(){
        val s=KalshiDeadZoneStrategy.State();s.seedSide("YES");s.onBuyFilled(BigDecimal(42))
        assertEquals(BigDecimal(32),s.stopLevel);assertEquals(BigDecimal(58),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(32,33)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(31,32)))
    }
    @Test fun buybackNoResetBelow40OnlyPeak(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49)))
        s.onSold(BigDecimal(49));assertEquals(BigDecimal(63),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(34,35))) // falls 35
        assertEquals(BigDecimal(63),s.buybackLevel) // NOT cancelled
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40))) // cross40 NO buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(62,63))) // cross peak+2
        assertTrue(s.lastBuyWasBuyback)
    }
    @Test fun bidDipAskSteadyNoSell(){
        val s=holding();s.observe(q(58,59)) // peak ask59
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,59))) // bid54 ask59
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(46,47))) // ask47=59-12
        assertEquals(BigDecimal(44),s.sellFloor()) // line47-3
    }
    @Test fun buybackLevelCapsAt90NotCancelled(){
        val s=chopHolding();s.observe(q(95,96)) // peak96
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(83,84))) // 96-12=84
        s.onSold(BigDecimal(84))
        assertEquals(BigDecimal(90),s.buybackLevel) // cap, not cancel
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(88,89))) // below cap
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(89,90))) // cross UP 90
        s.onBuyNoFill(BigDecimal(90)) // cross consumed, cap stays armed
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(90,91))) // above: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(89,90))) // falling to 90: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(88,89)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(89,90))) // fresh cross UP 90
    }
    @Test fun peak85Sell73Buyback87(){
        val s=holding();s.observe(q(84,85))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(73,74)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(72,73)))
        s.onSold(BigDecimal(73));assertEquals(BigDecimal(87),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(85,86)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(94,95))) // trigger87 ask95 no limit
    }
    @Test fun exactTrailArm56AndActualFillCorrection(){
        val s=holding() // buy40 stop30 arm56
        assertEquals(BigDecimal(30),s.stopLevel);assertEquals(BigDecimal(56),s.trailArmLevel)
        s.observe(q(54,55));assertFalse(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(42,43))) // peak55 ask43 no trail
        assertTrue(s.correctFillPrice(BigDecimal(68))) // actual fill, not trigger
        assertEquals(BigDecimal(58),s.stopLevel);assertEquals(BigDecimal(84),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(57,58)))
    }
    @Test fun fill92Stop82NoTrailArm(){
        val s=KalshiDeadZoneStrategy.State();s.seedSide("YES");s.onBuyFilled(BigDecimal(92))
        assertEquals(BigDecimal(82),s.stopLevel);assertEquals(BigDecimal(108),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(98,99)));assertFalse(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(86,87)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(81,82)))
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
        s.onSold(BigDecimal(49));assertEquals(BigDecimal(63),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39))) // NO ask 62
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(37,38))) // NO ask 63=peak+2
    }
    @Test fun percentStake(){
        assertEquals(170L,KalshiDeadZoneStrategy.stake(8500,2))
        assertEquals(14720L,KalshiDeadZoneStrategy.stake(10_000_000,10))
        assertEquals(20L,KalshiDeadZoneStrategy.stake(1000,2))
        assertEquals(42L,KalshiDeadZoneStrategy.MIN_BUDGET_CENTS)
        assertEquals(0L,KalshiDeadZoneStrategy.stake(47,1))
        assertEquals("btc-buy40-stop30-asktrail12-peakplus2cap90-nolimit-v13",KalshiDeadZoneStrategy.VERSION)
    }
    @Test fun sellRetriesLevelTriggered(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(47,48)))
        s.onSold(BigDecimal(42))
        assertEquals(BigDecimal(63),s.buybackLevel)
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
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(62,63)))
        s.onBuyNoFill(BigDecimal(63))
        assertEquals(BigDecimal(63),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(63,64))) // no fresh cross
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(62,63)))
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
        assertEquals(BigDecimal(66),s.trailArmLevel);assertEquals(BigDecimal(40),s.stopLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55)))
        assertFalse(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(49,50))) // not armed
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(65,66)))
        assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(53,54))) // 66-12
        s.onSold(BigDecimal(54));assertEquals(BigDecimal(68),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(66,67)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(67,68))) // cross peak+2
    }
    @Test fun buy40Peak60Ask48TrailSellsBuyback62(){
        val s=holding();s.observe(q(59,60))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(48,49)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(47,48)))
        s.onSold(BigDecimal(48));assertEquals(BigDecimal(62),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(60,61)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(61,62)))
    }
    @Test fun noBuyCap(){
        assertFalse(KalshiDeadZoneStrategy.buyCapReached(99))
    }
}
