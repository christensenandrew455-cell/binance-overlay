package com.decisionoverlay.checker

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiTenDayPairingTest {
    private val close=Instant.parse("2026-11-28T23:15:00Z").epochSecond
    private fun q(left:Int,bid:Double,ask:Double)=Kalshi40Research.Quote(left,bid,ask,null,null)
    @Test fun exactMinuteAndSideJoinUsesOfficialOutcome(){
        val b=Kalshi40Research.Market(959,true,listOf(q(14,30.0,30.0),q(13,40.0,40.0)))
        val k=Kalshi40Research.Market(959,false,listOf(q(14,29.0,30.0),q(13,43.0,45.0)),close+4)
        val p=KalshiTenDayPairing.pair("BTC",listOf(b),listOf(k),close)
        assertEquals(1,p.matched);assertEquals(0,p.agree);assertEquals(2,p.minutes.size)
        val e=p.entries.single()
        assertEquals(close-13*60,e.key.at)
        assertTrue(e.key.yes);assertTrue(e.binance);assertTrue(e.kalshi)
        assertTrue(e.proxyWon);assertFalse(e.officialWon)
        assertEquals(45.0,e.ask,0.0);assertEquals(44.0,e.mid,0.0)
        assertEquals(close+4,e.settle!!)
    }
    @Test fun noSideAndMissingMarketsNeverFabricated(){
        val b=Kalshi40Research.Market(959,false,listOf(q(14,70.0,70.0),q(13,60.0,60.0)))
        val k=Kalshi40Research.Market(959,false,listOf(q(14,70.0,72.0),q(13,58.0,62.0)),close+4)
        val p=KalshiTenDayPairing.pair("BTC",listOf(b,b.copy(index=958)),listOf(k),close)
        assertEquals(2,p.bCount);assertEquals(1,p.matched);assertEquals(1,p.agree)
        val e=p.entries.single()
        assertFalse(e.key.yes);assertEquals(42.0,e.ask,0.0)
        assertEquals(40.0,e.score,0.0);assertTrue(e.officialWon)
        assertTrue(KalshiTenDayPairing.report(listOf(p)).contains("Matched markets=1/960"))
        assertTrue(KalshiTenDayPairing.pair("BTC",listOf(b),emptyList(),close).entries.isEmpty())
    }
}
