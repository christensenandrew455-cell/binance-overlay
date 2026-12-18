package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
import java.math.BigDecimal

class KalshiSettlementQtyTest {
    private fun bd(s:String)=BigDecimal(s)

    /** Live bug 2026-12-17 23:15 ET: buy 2, sell 2 (flat), cycle2 buy
     * rejected 429 (no fill), settlement verified=2. Ledger qty must be 2,
     * not 4, and settlement must not throw/force-stop. */
    @Test fun buySellRejectedRebuySettlesFlat(){
        var qty:BigDecimal?=null; var rem:BigDecimal?=null
        // Cycle 1 buy receipt: no qty change. Fill accounted once.
        val a=KalshiSettlementQty.afterBuy(qty,rem,bd("2")); qty=a.first; rem=a.second
        assertEquals(0,bd("2").compareTo(qty)); assertEquals(0,bd("2").compareTo(rem))
        // Sell all at lower line: remaining 0, aggregate qty unchanged.
        rem=bd("0")
        // Cycle 2 rejected (429): no receipt, no fill, no change.
        assertEquals(KalshiSettlementQty.SettlementDecision.MATCH,
            KalshiSettlementQty.settlementDecision(qty!!,bd("2"),rem))
    }

    /** Even if a legacy row is double-counted, flat mismatch reconciles. */
    @Test fun flatMismatchReconcilesNotEscalates(){
        assertEquals(KalshiSettlementQty.SettlementDecision.RECONCILE_FLAT,
            KalshiSettlementQty.settlementDecision(bd("4"),bd("2"),bd("0")))
        assertEquals(KalshiSettlementQty.SettlementDecision.RECONCILE_FLAT,
            KalshiSettlementQty.settlementDecision(bd("4"),bd("2"),null))
    }

    /** Multi-cycle: buy2 sell2, buy2 held to settlement. Aggregate=4. */
    @Test fun multiCycleBuySellBuyHeld(){
        var qty:BigDecimal?=null; var rem:BigDecimal?=null
        var a=KalshiSettlementQty.afterBuy(qty,rem,bd("2")); qty=a.first; rem=a.second
        rem=bd("0") // guard/lower sell all
        a=KalshiSettlementQty.afterBuy(qty,rem,bd("2")); qty=a.first; rem=a.second
        assertEquals(0,bd("4").compareTo(qty)); assertEquals(0,bd("2").compareTo(rem))
        assertEquals(KalshiSettlementQty.SettlementDecision.MATCH,
            KalshiSettlementQty.settlementDecision(qty,bd("4"),rem))
    }

    /** Partial buy and partial sell. */
    @Test fun partialFills(){
        var a=KalshiSettlementQty.afterBuy(null,null,bd("1.5"))
        assertEquals(0,bd("1.5").compareTo(a.first)); assertEquals(0,bd("1.5").compareTo(a.second))
        val rem=a.second-bd("0.5") // partial sell
        a=KalshiSettlementQty.afterBuy(a.first,rem,bd("2"))
        assertEquals(0,bd("3.5").compareTo(a.first)); assertEquals(0,bd("3").compareTo(a.second))
    }

    /** Holding unexplained qty still escalates. */
    @Test fun holdingMismatchEscalates(){
        assertEquals(KalshiSettlementQty.SettlementDecision.ESCALATE,
            KalshiSettlementQty.settlementDecision(bd("4"),bd("2"),bd("2")))
    }

    /** Partial sell leaves the rest; sell-to-zero is flat. */
    @Test fun afterSellPartialAndFull(){
        assertEquals(0,bd("1.5").compareTo(KalshiSettlementQty.afterSell(bd("2"),bd("0.5"))))
        assertEquals(0,bd("0").compareTo(KalshiSettlementQty.afterSell(bd("2"),bd("2"))))
        assertEquals(0,bd("2").compareTo(KalshiSettlementQty.afterSell(bd("2"),bd("0"))))
    }

    /** Oversell is an identity mismatch, never silently clamped. */
    @Test(expected=IllegalArgumentException::class)
    fun afterSellOversellThrows(){
        KalshiSettlementQty.afterSell(bd("2"),bd("2.01"))
    }

    /** Corrupt remaining / empty verified aggregate escalate, not reconcile. */
    @Test fun corruptQuantitiesEscalate(){
        assertEquals(KalshiSettlementQty.SettlementDecision.ESCALATE,
            KalshiSettlementQty.settlementDecision(bd("2"),bd("2"),bd("-1")))
        assertEquals(KalshiSettlementQty.SettlementDecision.ESCALATE,
            KalshiSettlementQty.settlementDecision(bd("2"),bd("0"),bd("0")))
    }
}
