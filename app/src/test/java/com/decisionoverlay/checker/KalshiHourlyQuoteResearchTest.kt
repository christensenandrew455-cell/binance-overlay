package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiHourlyQuoteResearchTest {
    private val close=Instant.parse("2026-11-28T23:15:00Z").epochSecond
    private fun market(vararg scores:Double)=Kalshi40Research.Market(959,true,
        scores.mapIndexed{i,p->Kalshi40Research.Quote(14-i,p,p,p,p)},close+120)
    @Test fun realAskCrossingsAndFrozenHours(){
        val s=KalshiHourlyQuoteResearch.scan("BTC",listOf(market(30.0,35.0,40.0,25.0,45.0)),close)
        assertEquals(2,s.all.size)
        assertEquals(1,s.first.size)
        assertEquals(40.0,s.first.single().ask,0.0)
        assertTrue(KalshiHourlyQuoteResearch.atLimit(s.first.single()))
        assertFalse(KalshiHourlyQuoteResearch.atLimit(s.all.last()))
        assertTrue(KalshiHourlyQuoteResearch.scan("BNB",listOf(market(30.0,40.0)),close).all.isEmpty())
        assertTrue(KalshiHourlyQuoteResearch.scan("BTC",listOf(market(25.0,45.0)),close).all.isEmpty())
    }
    @Test fun noSideUsesComplementOfYesBid(){
        val m=Kalshi40Research.Market(959,false,listOf(
            Kalshi40Research.Quote(14,70.0,75.0,null,null),
            Kalshi40Research.Quote(13,60.0,65.0,null,null)),close+120)
        val s=KalshiHourlyQuoteResearch.scan("BTC",listOf(m),close).first.single()
        assertFalse(s.yes);assertTrue(s.won);assertEquals(40.0,s.ask,0.0)
    }
    @Test fun sharedCashDoesNotSpendUnsettledProfit(){
        val a=KalshiHourlyQuoteResearch.Signal("BTC",959,close-120,close,close+120,true,true,40.0)
        val b=a.copy(coin="ETH",at=a.at+60)
        val s=KalshiHourlyQuoteResearch.simulate(listOf(a,b))
        assertEquals(2,s.trades);assertEquals(2,s.peakOpen)
        assertEquals(12682L,s.balance);assertEquals(78L,s.fees)
        assertEquals(39L,KalshiHourlyQuoteResearch.fee(23))
        assertEquals(5000L,KalshiHourlyQuoteResearch.budget(100000,100000))
        assertEquals(300L,KalshiHourlyQuoteResearch.budget(100000,300))
    }
    @Test fun compoundingOnlyAfterRelease(){
        val a=KalshiHourlyQuoteResearch.Signal("BTC",0,close-120,close,close+120,true,true,40.0)
        val b=a.copy(index=1,at=close+780,close=close+900,settle=close+1020)
        val s=KalshiHourlyQuoteResearch.simulate(listOf(a,b))
        assertEquals(2,s.trades);assertEquals(1,s.peakOpen)
        assertEquals(12915L,s.balance)
    }
}
