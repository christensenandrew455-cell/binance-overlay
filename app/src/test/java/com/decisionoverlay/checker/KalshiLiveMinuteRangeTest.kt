package com.decisionoverlay.checker
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test
class KalshiLiveMinuteRangeTest{
    @Test fun actualQuotesOnly(){
        val r=KalshiLiveMinuteRange("KXBTC15M-TEST",0L)
        assertTrue(r.summary().contains("YES_ASK_LOW_HIGH=NA"))
        r.entryChecks=3;r.missing=1
        r.addAsks(BigDecimal("59.50"),BigDecimal("41"))
        r.addAsks(BigDecimal("62"),BigDecimal("39"))
        r.matches=1;r.block("BUDGET_BELOW_ORDER_COST")
        r.exitChecks=1;r.addHeldBid("YES",BigDecimal("40"))
        val s=r.summary()
        assertTrue(s.contains("YES_ASK_LOW_HIGH=59.50..62"))
        assertTrue(s.contains("NO_ASK_LOW_HIGH=39..41"))
        assertTrue(s.contains("YES_HELD_BID_LOW_HIGH=40..40"))
        assertTrue(s.contains("entryChecks=3 exitChecks=1 validQuotes=3 missing=1 matches=1"))
        assertTrue(s.contains("blocked=BUDGET_BELOW_ORDER_COST:1"))
    }
}
