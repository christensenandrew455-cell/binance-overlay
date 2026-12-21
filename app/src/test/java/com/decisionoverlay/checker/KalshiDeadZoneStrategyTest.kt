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
        assertEquals(BigDecimal(61),s.peakAsk)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(56))
        assertEquals(BigDecimal(59),s.buybackLevel) // peak ask61-2
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(50,51)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(57,58)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(58,59)))
        assertTrue(s.lastBuyWasBuyback)
        assertEquals(BigDecimal(59),s.lastTrigger)
        s.onBuyFilled(BigDecimal(59))
        // Fill-relative: stop 48, trail arms 66; peak 58 sells at stop.
        assertEquals(BigDecimal(49),s.stopLevel);assertEquals(BigDecimal(67),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(48,49))) // ask49=stop
    }
    @Test fun trailEverywhereAfter48(){
        val s=holding()
        s.observe(q(60,61));assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(56,57)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        assertEquals("CHOP_TRAIL_SELL",s.lastSellReason)
        s.onSold(BigDecimal(56));assertEquals(BigDecimal(59),s.buybackLevel)
    }
    @Test fun stopSell30(){
        val s=holding() // bought 40, peak ask 40
        s.observe(q(40,41)) // peak 41 (live 2026-12-21 14:15 shape)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(30,31)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        assertEquals("DEADZONE_STOP_SELL",s.lastSellReason)
        s.onSold(BigDecimal(30))
        // Buyback after stop sell too: peak 41-2=39, cross UP only.
        assertEquals(BigDecimal(39),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(24,25))) // falls: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(37,38))) // below: no buy
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(38,39))) // cross up 39
        assertTrue(s.lastBuyWasBuyback);assertEquals(BigDecimal(39),s.lastTrigger)
    }
    @Test fun secondStopSellRearmsBuybackFromNewPeak(){
        val s=holding();s.observe(q(40,41))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        s.onSold(BigDecimal(30));assertEquals(BigDecimal(39),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(37,38)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(38,39)))
        s.onBuyFilled(BigDecimal(39)) // stop 29, peak 39
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(28,29)))
        assertEquals("DEADZONE_STOP_SELL",s.lastSellReason)
        s.onSold(BigDecimal(29));assertEquals(BigDecimal(37),s.buybackLevel) // new peak 39-2
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(35,36)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(36,37)))
    }
    @Test fun stopBuybackFallingThroughLevelNoBuy(){
        val s=holding();s.observe(q(40,41))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(29,30)))
        s.onSold(BigDecimal(30));assertEquals(BigDecimal(39),s.buybackLevel)
        // Price above level then falling down through it: no buy.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(44,45)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(37,38)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40))) // fresh cross up, within +2
    }
    @Test fun fill42MovesLines(){
        val s=KalshiDeadZoneStrategy.State();s.seedSide("YES");s.onBuyFilled(BigDecimal(42))
        assertEquals(BigDecimal(32),s.stopLevel);assertEquals(BigDecimal(50),s.trailArmLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(32,33)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(31,32)))
    }
    @Test fun buybackNoResetBelow40OnlyPeakMinus2(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        s.onSold(BigDecimal(56));assertEquals(BigDecimal(59),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(34,35))) // falls 35
        assertEquals(BigDecimal(59),s.buybackLevel) // NOT cancelled
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40))) // cross40 NO buy
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(57,58)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(58,59))) // cross peak-2
        assertTrue(s.lastBuyWasBuyback)
    }
    @Test fun bidDipAskSteadyNoSell(){
        val s=holding();s.observe(q(58,59)) // peak ask59
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,59))) // bid54 ask59
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(50,54))) // ask54=59-5
        assertEquals(BigDecimal(51),s.sellFloor()) // line54-3
    }
    @Test fun buybackLevelAtOrAbove90NotArmed(){
        val s=chopHolding();s.observe(q(92,93))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(87,88)))
        s.onSold(BigDecimal(88))
        assertNull(s.buybackLevel) // peak ask93-2=91 >=90 done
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
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(44,45))) // NO ask56=61-5
        s.onSold(BigDecimal(56));assertEquals(BigDecimal(59),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(42,43))) // NO ask 58
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(41,42))) // NO ask 59
    }
    @Test fun percentStake(){
        assertEquals(170L,KalshiDeadZoneStrategy.stake(8500,2))
        assertEquals(14720L,KalshiDeadZoneStrategy.stake(10_000_000,10))
        assertEquals(20L,KalshiDeadZoneStrategy.stake(1000,2))
        assertEquals(42L,KalshiDeadZoneStrategy.MIN_BUDGET_CENTS)
        assertEquals(0L,KalshiDeadZoneStrategy.stake(47,1))
        assertEquals("btc-buy40-stop30-asktrail48-peak2-noreset-v11",KalshiDeadZoneStrategy.VERSION)
    }
    @Test fun sellRetriesLevelTriggered(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(54,55)))
        s.onSold(BigDecimal(42))
        assertEquals(BigDecimal(59),s.buybackLevel)
    }
    @Test fun peakBeforeFillAndIdempotentFill(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.observe(q(58,59))
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(59),s.peakAsk)
        assertTrue(s.guardPassed)
        s.onBuyFilled(BigDecimal(40));assertEquals(BigDecimal(59),s.peakAsk)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(53,54)))
    }
    @Test fun noFillBuybackNeedsFreshCross(){
        val s=chopHolding();s.observe(q(60,61))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(55,56)))
        s.onSold(BigDecimal(56))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(57,58)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(58,59)))
        s.onBuyNoFill(BigDecimal(59))
        assertEquals(BigDecimal(59),s.buybackLevel)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(59,60))) // no fresh cross
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(57,58)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(58,59)))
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
    @Test fun noBuyCap(){
        assertFalse(KalshiDeadZoneStrategy.buyCapReached(99))
    }
}
