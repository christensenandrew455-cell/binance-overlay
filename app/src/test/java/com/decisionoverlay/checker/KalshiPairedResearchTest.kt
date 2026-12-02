package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiPairedResearchTest {
    private fun quote(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,bid,ask)
    private fun market(index:Int,yes:Boolean,vararg q:Kalshi40Research.Quote)=Kalshi40Research.Market(index,yes,q.toList())
    private fun signal(won:Boolean)=KalshiPathResearch.Trade(7,10,won,2,false,emptyList(),emptyList(),null)
    @Test fun actualSettlementDoesNotChangeOriginalDirection(){
        val proxy=market(7,true)
        val actual=market(7,false,quote(11,20.0,25.0),quote(10,35.0,38.0),quote(9,31.0,34.0))
        val p=KalshiPairedResearch.pair(proxy,actual,signal(true))
        assertTrue(p.yes)
        assertTrue(p.proxyWon)
        assertFalse(p.officialWon)
        assertEquals(38,p.entry!!)
        assertEquals(listOf(9),p.later.map{it.left})
    }
    @Test fun noUsesComplementaryAskAndOfficialOutcome(){
        val p=KalshiPairedResearch.pair(market(7,true),market(7,false,quote(10,63.0,65.0)),signal(false))
        assertFalse(p.yes)
        assertFalse(p.proxyWon)
        assertTrue(p.officialWon)
        assertEquals(37,p.entry!!)
        assertTrue(KalshiPairedResearch.exit(p,0).net>0)
    }
    @Test fun missingQuoteDoesNotInventPriceOrLoseSettlement(){
        val p=KalshiPairedResearch.pair(market(7,true),market(7,true,quote(9,30.0,35.0)),signal(true))
        assertNull(p.entry)
        assertTrue(p.officialWon)
    }
    @Test fun stopUsesActualEntryAndOnlyLaterBids(){
        val p=KalshiPairedResearch.pair(market(7,true),market(7,true,quote(10,10.0,50.0),quote(9,35.0,40.0)),signal(true))
        val e=KalshiPairedResearch.exit(p,20)
        assertTrue(e.stopped)
        assertTrue(e.net<0)
        assertFalse(KalshiPairedResearch.exit(p,50).stopped)
    }
    @Test(expected=IllegalArgumentException::class) fun refusesMismatchedMarket(){
        KalshiPairedResearch.pair(market(7,true),market(8,true),signal(true))
    }
}
