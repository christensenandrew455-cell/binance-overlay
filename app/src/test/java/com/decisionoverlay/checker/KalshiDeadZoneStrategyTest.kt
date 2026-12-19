package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiDeadZoneStrategyTest {
    private val close=Instant.parse("2026-12-05T00:15:00Z")
    private fun q(yesBid:Int,yesAsk:Int)=KalshiPatternCatalog.Quote("KXBTC15M-TEST",close.minusSeconds(600),BigDecimal(yesBid),BigDecimal(yesAsk))
    @Test fun guardSellAt40ThenRebuy40Never45(){
        val s=KalshiDeadZoneStrategy.State()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(24,25)))
        s.observe(q(19,20));assertEquals("YES",s.side) // crossed down to 20
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.onBuyFilled()
        // Inside zone no guard yet: bid 40 holds (not pure-40).
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(40,41)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(45,46))) // guard passes
        assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(41,42)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41))) // guard sell 40
        s.onSold(KalshiDeadZoneStrategy.Signal.SELL)
        assertEquals(40,s.buyMark) // no 45c re-entry, ever
        // Touching/passing 45 while flat does NOT buy.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(44,45)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(45,46)))
        // Dip below 40, then cross back up through 40: buy at 40 again.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        assertEquals(40,s.buyMark)
    }
    @Test fun noGuardLowerSell35(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.onBuyFilled()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40))) // no guard: 40 holds
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(36,37)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(35,36))) // lower sell 35
        s.onSold(KalshiDeadZoneStrategy.Signal.SELL)
        assertEquals(40,s.buyMark) // rebuy 40, never 45
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
    }
    @Test fun noSideInversionGuardAndLower(){
        // NO ask=100-yesBid, NO bid=100-yesAsk. Lines on NO side invert:
        // hit20 NO = yesBid 80, buy40 NO = yesBid 60, guard45 NO bid =
        // yesAsk 55, guard-sell40 NO bid = yesAsk 60, lower35 = yesAsk 65.
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(75,76));s.observe(q(80,81));assertEquals("NO",s.side)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(61,62))) // NO ask 39, below mark
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(60,61))) // NO ask 40 cross up
        s.onBuyFilled()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(59,60))) // NO bid 40, no guard: hold
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(54,55))) // NO bid 45 guard
        assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(59,60))) // NO bid 40 guard sell
    }
    @Test fun percentStake(){
        assertEquals(170L,KalshiDeadZoneStrategy.stake(8500,2))
        assertEquals(85L,KalshiDeadZoneStrategy.stake(8500,1))
        assertEquals(850L,KalshiDeadZoneStrategy.stake(8500,10))
        assertEquals(4400L,KalshiDeadZoneStrategy.stake(10_000_000,10)) // 100-contract cap
        assertEquals(20L,KalshiDeadZoneStrategy.stake(1000,2)) // $10 at 2%: exact percent, no floor, cannot trade
        assertEquals(20L,KalshiDeadZoneStrategy.percentStake(1000,2))
        assertEquals(50L,KalshiDeadZoneStrategy.stake(1000,5)) // 5% of $10 fits 1 contract
        assertEquals(4L,KalshiDeadZoneStrategy.stake(46,10))
        assertEquals(42L,KalshiDeadZoneStrategy.MIN_BUDGET_CENTS)
        assertEquals(0L,KalshiDeadZoneStrategy.stake(47,1)) // no rounding up to 42c
    }
    private fun holding():KalshiDeadZoneStrategy.State{
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.onBuyFilled()
        return s
    }
    @Test fun sellRetriesWhileBidStaysAtOrBelow40(){
        // Rejected/no-fill/partial guard sell: bid stays 40 then 39, 38.
        // The sell must re-emit without a fresh cross down through 40.
        val s=holding();s.observe(q(45,46)) // guard passes
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(39,40)))
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(38,39)))
        s.onSold(KalshiDeadZoneStrategy.Signal.SELL)
        assertEquals(40,s.buyMark)
    }
    @Test fun gapThrough40Sells(){
        // Guard passed, then one quote gaps 46 -> 34: it crossed 40 on the
        // way down after passing the guard; buy mark stays 40.
        val s=holding()
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(34,35)))
        s.onSold(KalshiDeadZoneStrategy.Signal.SELL)
        assertEquals(40,s.buyMark)
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
    }
    @Test fun onBuyFilledIdempotent(){
        val s=holding();s.observe(q(45,46))
        s.onBuyFilled() // late/duplicate accounting callback keeps guard
        assertTrue(s.holding);assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(40,41)))
    }
    @Test fun stakeNonPositiveBalanceIsZeroNotThrow(){
        assertEquals(0L,KalshiDeadZoneStrategy.stake(0,2))
        assertEquals(0L,KalshiDeadZoneStrategy.stake(-500,2))
        assertEquals(4400L,KalshiDeadZoneStrategy.stake(Long.MAX_VALUE,10))
    }
    @Test fun noTradeAlertTimer(){
        val t=KalshiDeadZoneStrategy.NoTradeAlertTimer(0L)
        assertFalse(t.due(3_599_999L,true))
        assertTrue(t.due(3_600_000L,true)) // 1 hour, no fills
        assertFalse(t.due(3_600_001L,true)) // no spam
        assertTrue(t.due(7_200_000L,true)) // hourly repeat
        t.onFill(7_300_000L) // fill resets
        assertFalse(t.due(10_899_999L,true))
        assertTrue(t.due(10_900_000L,true))
        assertFalse(KalshiDeadZoneStrategy.NoTradeAlertTimer(0L).due(9_999_999L,false))
        assertEquals("Balance too low to trade",KalshiDeadZoneStrategy.noTradeReason(true,5,5))
        assertEquals("Setups seen but orders were rejected",KalshiDeadZoneStrategy.noTradeReason(false,1,0))
        assertEquals("No 20 to 40 recovery seen",KalshiDeadZoneStrategy.noTradeReason(false,0,0))
    }
    @Test fun alertDedupeAndPlainReasons(){
        val d=KalshiDeadZoneStrategy.AlertDeduper()
        assertTrue(d.shouldAlert("missed-buy:A")) // missed buy alerts once
        assertFalse(d.shouldAlert("missed-buy:A"))
        assertTrue(d.shouldAlert("missed-buy:A")) // summary at 3rd
        assertFalse(d.shouldAlert("missed-buy:A"))
        assertTrue(d.shouldAlert("missed-sell:A")) // sell separate
        assertEquals("Kalshi rate limit cooldown",KalshiDeadZoneStrategy.plainReason("RATE_LIMIT_COOLDOWN"))
        assertEquals("balance too low",KalshiDeadZoneStrategy.plainReason("BUDGET_NOT_READY"))
        assertEquals("server rejected the order",KalshiDeadZoneStrategy.plainReason("HTTP_409_PATTERN_NOT_MATCHED"))
    }
    @Test fun sellRetryPacing(){
        assertFalse(KalshiDeadZoneStrategy.sellRetryDue(10_000L,9_999L))
        assertTrue(KalshiDeadZoneStrategy.sellRetryDue(10_000L,10_000L))
        assertTrue(KalshiDeadZoneStrategy.sellRetryDue(0L,123L))
        assertEquals(1000,KalshiDeadZoneStrategy.MAX_SELL_ATTEMPTS)
    }
    @Test fun chop37to44OneBuyPerFreshCross(){
        // Live 2026-12-17 NO-side chop: crosses 38->41, 39->43, 39->44,
        // 39->41, 38->40. Jumps past mark+2 do not trigger; staying above
        // 40 does not retrigger. One BUY per fresh cross only.
        val s=KalshiDeadZoneStrategy.State()
        fun nq(noAsk:Int)=q(100-noAsk,101-noAsk)
        s.observe(nq(30));s.observe(nq(19));assertEquals("NO",s.side)
        val seq=listOf(38,41,38,43,39,44,39,41,41,38,40,41,38,40)
        val buys=seq.count{s.observe(nq(it))==KalshiDeadZoneStrategy.Signal.BUY}
        assertEquals(4,buys) // 38->41, 39->41, 38->40, 38->40
    }

    @Test fun guardPassedBeforeFillStillSellsAt40(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.observe(q(46,47)) // guard passes before fill accounting lands
        s.onBuyFilled();assertTrue(s.guardPassed)
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(39,40)))
    }
    @Test fun seedSideFromServerFillWithoutHitCross(){
        val s=KalshiDeadZoneStrategy.State()
        s.seedSide("NO");assertEquals("NO",s.side)
        s.onBuyFilled()
        // NO bid = 100-yesAsk; yesAsk 65 => NO bid 35 lower sell
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL,s.observe(q(64,65)))
    }
}
