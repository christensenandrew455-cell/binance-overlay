package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.math.BigDecimal
class KalshiDeadZoneStrategyTest {
    private val close=Instant.parse("2026-12-05T00:15:00Z")
    private fun q(yesBid:Int,yesAsk:Int)=KalshiPatternCatalog.Quote("KXBTC15M-TEST",close.minusSeconds(600),BigDecimal(yesBid),BigDecimal(yesAsk))
    @Test fun guardSellThenBuyMark45AndDipReset(){
        val s=KalshiDeadZoneStrategy.State()
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(24,25)))
        s.observe(q(19,20));assertEquals("YES",s.side) // crossed down to 20
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(38,39)))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.onBuyFilled()
        // Inside dead zone crossing 40 does nothing before guard passes.
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(41,42)))
        assertEquals(KalshiDeadZoneStrategy.Signal.NONE,s.observe(q(39,40)))
        s.observe(q(45,46)) // guard passes, not a sell
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL_GUARD,s.observe(q(40,41)))
        s.onSold(KalshiDeadZoneStrategy.Signal.SELL_GUARD)
        assertEquals(45,s.buyMark)
        // Dip past 35 while flat resets buy mark to 40.
        s.observe(q(34,35));assertEquals(40,s.buyMark)
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
    }
    @Test fun lowerSellWhenGuardNeverPassed(){
        val s=KalshiDeadZoneStrategy.State()
        s.observe(q(24,25));s.observe(q(19,20));s.observe(q(38,39))
        assertEquals(KalshiDeadZoneStrategy.Signal.BUY,s.observe(q(39,40)))
        s.onBuyFilled()
        assertEquals(KalshiDeadZoneStrategy.Signal.SELL_LOWER,s.observe(q(35,36)))
        s.onSold(KalshiDeadZoneStrategy.Signal.SELL_LOWER)
        assertEquals(40,s.buyMark)
    }
    @Test fun percentStake(){
        assertEquals(170L,KalshiDeadZoneStrategy.stake(8500,2))
        assertEquals(85L,KalshiDeadZoneStrategy.stake(8500,1))
        assertEquals(850L,KalshiDeadZoneStrategy.stake(8500,10))
        assertEquals(4700L,KalshiDeadZoneStrategy.stake(10_000_000,10)) // 100-contract cap
        assertEquals(20L,KalshiDeadZoneStrategy.stake(1000,2)) // $10 at 2%: exact percent, no floor, cannot trade
        assertEquals(20L,KalshiDeadZoneStrategy.percentStake(1000,2))
        assertEquals(50L,KalshiDeadZoneStrategy.stake(1000,5)) // 5% of $10 fits 1 contract
        assertEquals(4L,KalshiDeadZoneStrategy.stake(46,10))
        assertEquals(0L,KalshiDeadZoneStrategy.stake(47,1)) // no rounding up to 47c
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
}
