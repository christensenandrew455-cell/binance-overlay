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
        assertTrue(KalshiHourlyQuoteResearch.atLimit(s.all.last()))
        assertFalse(KalshiHourlyQuoteResearch.atLimit(s.all.last().copy(ask=49.0)))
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
        assertEquals(1,s.trades);assertEquals(1,s.peakOpen)
        assertEquals(11341L,s.balance);assertEquals(39L,s.fees)
        assertEquals(1,s.exposureSkipped)
        assertTrue(s.peakExposurePct<=10.0)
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

    @Test fun laterEligibleCrossingSurvivesMissedFirstEntry(){
        val s=KalshiHourlyQuoteResearch.scan("BTC",listOf(market(30.0,52.0,25.0,46.0)),close)
        assertEquals(2,s.all.size)
        assertFalse(KalshiHourlyQuoteResearch.atLimit(s.first.single()))
        assertEquals(46.0,KalshiHourlyQuoteResearch.firstEligible(s.all).single().ask,0.0)
    }
    @Test fun variablePriceAndFeeFitBudget(){
        val s=KalshiHourlyQuoteResearch
        val a=s.scan("BTC",listOf(market(30.0,48.99)),close).first.single()
        assertTrue(s.atLimit(a))
        assertFalse(s.atLimit(a.copy(ask=49.0)))
        assertEquals(20,s.contracts(1000,4800))
        assertEquals(35L,s.fee(20,4800))
        assertEquals(995L,s.cost(20,4800))
        assertTrue(s.cost(21,4800)>1000L)
        for(p in 4000..4899){
            val n=s.contracts(5000,p)
            assertTrue(s.cost(n,p)<=5000L)
            assertTrue(s.cost(n+1,p)>5000L)
        }
    }
    @Test fun fullReplayDoesNotStopAtHalfBalance(){
        val s=KalshiHourlyQuoteResearch
        val losses=(0..19).map{i->
            val at=close+i*900L-120L
            KalshiHourlyQuoteResearch.Signal("BTC",i,at,at+120,at+124,true,false,48.0)
        }
        val full=s.simulate(losses)
        val locked=s.simulate(losses,applyDrawdownLock=true)
        assertEquals(20,full.trades)
        assertFalse(full.locked)
        assertTrue(locked.locked)
        assertTrue(locked.trades<full.trades)
        assertTrue(full.balance<locked.balance)
    }

    @Test fun sameMarketCannotBePurchasedAgainEvenOnOppositeSide(){
        val a=KalshiHourlyQuoteResearch.Signal("BTC",959,close-120,close,close+120,true,true,40.0)
        val b=a.copy(at=a.at+60,yes=false,won=false,ask=44.0)
        val s=KalshiHourlyQuoteResearch.simulate(listOf(a,b))
        assertEquals(1,s.trades)
        assertEquals(1,s.duplicateSkipped)
        assertEquals(11341L,s.balance)
        assertTrue(s.peakExposurePct<=10.0)
    }
    @Test fun missedPriceDoesNotConsumeMarketPurchase(){
        val a=KalshiHourlyQuoteResearch.Signal("BTC",959,close-180,close,close+120,true,true,49.0)
        val b=a.copy(at=a.at+60,ask=42.0)
        val s=KalshiHourlyQuoteResearch.simulate(listOf(a,b))
        assertEquals(1,s.trades)
        assertEquals(0,s.duplicateSkipped)
        assertTrue(s.peakExposurePct<=10.0)
    }
    @Test fun budgetFreedOnlyAtOfficialSettlement(){
        val a=KalshiHourlyQuoteResearch.Signal("BTC",1,close-120,close,close+120,true,true,40.0)
        val b=a.copy(coin="ETH",index=2,at=close+60,close=close+900,settle=close+1020)
        val c=b.copy(at=close+180)
        val s=KalshiHourlyQuoteResearch.simulate(listOf(a,b,c))
        assertEquals(2,s.trades)
        assertEquals(1,s.exposureSkipped)
        assertEquals(12915L,s.balance)
        assertTrue(s.peakExposurePct<=10.0)
    }
}
