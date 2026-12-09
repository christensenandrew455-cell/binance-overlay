package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import org.junit.Test
import org.junit.Assert.*

class KalshiBtcMomentumStrategyTest {
    private val close=Instant.parse("2026-11-27T01:30:00Z")
    private val target=close.minusSeconds(420).toEpochMilli()
    private val ticker="KXBTC15M-CURRENT"
    private val previous="KXBTC15M-PREVIOUS"
    private fun quote(bid:Int,ask:Int)=KalshiPatternCatalog.Quote(ticker,Instant.ofEpochMilli(target+1300),BigDecimal(bid),BigDecimal(ask))
    @Test fun yesAndSettlementOnly(){
        val rule=KalshiBtcMomentumStrategy.match(ticker,close,previous,close.minusSeconds(900),target,quote(21,23),2200,3900,8700)!!
        assertEquals("YES",rule.side)
        assertEquals(0,rule.tp);assertEquals(0,rule.sl);assertEquals(0,rule.trail)
        assertNull(KalshiPatternCatalog.PaperPosition(rule,ticker,BigDecimal(23)).observe(quote(1,2)))
    }
    @Test fun noAndMissingOrMoved(){
        assertEquals("NO",KalshiBtcMomentumStrategy.match(ticker,close,previous,close.minusSeconds(900),target,quote(77,79),7800,6100,1300)?.side)
        assertNull(KalshiBtcMomentumStrategy.match(ticker,close,previous,close.minusSeconds(900),target,quote(21,24),2200,3900,8700))
        assertNull(KalshiBtcMomentumStrategy.match(ticker,close,previous,close.minusSeconds(1800),target,quote(21,23),2200,3900,8700))
        assertNull(KalshiBtcMomentumStrategy.target(close,target+6000))
    }
}
