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
    @Test fun budgetBlocksIdentifySideAndActualCost(){
        val r=KalshiLiveMinuteRange("KXBTC15M-TEST",0L)
        assertTrue(r.budgetBlock("NO",BigDecimal("84"),24,86))
        assertFalse(r.budgetBlock("NO",BigDecimal("90"),24,92))
        r.affordableMatch()
        assertTrue(r.summary().contains("affordableMatches=1"))
        assertTrue(r.summary().contains("budgetBlockedYES=NA budgetBlockedNO=84..90 stakeCents=24..24 requiredCents=86..92"))
    }
    @Test fun partialQuotesNeverLogSentinelAsPrice(){
        val r=KalshiLiveMinuteRange("KXBTC15M-TEST",0L)
        r.addAsks(BigDecimal(100),BigDecimal(10))
        r.addAsks(BigDecimal(20),BigDecimal(100))
        r.reject("MISSING_BOOK")
        val s=r.summary()
        assertTrue(s.contains("YES_ASK_LOW_HIGH=20..20"))
        assertTrue(s.contains("NO_ASK_LOW_HIGH=10..10"))
        assertTrue(s.contains("validQuotes=2 missing=1"))
        assertTrue(s.contains("oneSided=2 missingReasons=MISSING_BOOK:1"))
    }
}
