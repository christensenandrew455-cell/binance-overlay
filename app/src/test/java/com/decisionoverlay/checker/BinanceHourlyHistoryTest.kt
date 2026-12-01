package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class BinanceHourlyHistoryTest {
    private val minute=60_000L
    private val start=900*minute
    @Test fun usesCompletedWarmupAndProxyObservations(){
        val candles=(-60..14).associate{i->
            val t=start+i*minute
            val close=if(i==14)101.0 else if(i==0)100.0 else 99.5
            t to BtcAcmMath.Candle(t,100.0,102.0,98.0,close,1.0)
        }
        val m=BinanceHourlyHistory.market(candles,start,0)!!
        assertTrue(m.yesWon)
        assertEquals(14,m.quotes.size)
        assertEquals(50.0,m.quotes.first().ask,1e-8)
        assertTrue(m.quotes[1].ask<50)
        assertNull(BinanceHourlyHistory.market(candles-start.minus(60*minute),start,0))
    }
    @Test fun staysWithinBinanceLimit(){
        assertEquals(960,BinanceHourlyHistory.MARKETS_PER_BATCH*15+60)
    }
}
