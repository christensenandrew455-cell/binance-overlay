package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class BtcOvernightBandMathTest {
    private val m=60_000L
    private val start=900_000L*100
    private fun candles(changes:Map<Int,Double> = emptyMap(), open:Double=100.0):MutableMap<Long,BtcAcmMath.Candle>{
        return (-60..14).associate { i ->
            val price=changes[i]?:100.0
            val t=start+i*m
            val o=if(i==0)open else price
            t to BtcAcmMath.Candle(t,o,maxOf(o,price)+0.05,minOf(o,price)-0.05,price)
        }.toMutableMap()
    }
    @Test fun priorMidpointNotClose(){
        val c=candles(mapOf(0 to 101.0,14 to 101.0))
        c[start-m]=BtcAcmMath.Candle(start-m,100.0,101.0,99.0,100.8)
        assertEquals(100.0,BtcOvernightBandMath.analyze(c,start)!!.target,0.0001)
    }
    @Test fun upAndDownSignals(){
        val up=BtcOvernightBandMath.analyze(candles(mapOf(0 to 101.0,14 to 101.0)),start)!!.signal!!
        assertEquals(1,up.side)
        assertTrue(up.won)
        assertEquals(14,up.minutesLeft)
        val down=BtcOvernightBandMath.analyze(candles(mapOf(1 to 99.0,14 to 101.0)),start)!!.signal!!
        assertEquals(-1,down.side)
        assertFalse(down.won)
    }
    @Test fun timeoutAndNoExpirySignal(){
        val late=candles((2..14).associateWith{101.0})
        // Center holds do not continually restart the original two-minute clock.
        assertNull(BtcOvernightBandMath.analyze(late,start)!!.signal)
        assertNull(BtcOvernightBandMath.analyze(candles(mapOf(14 to 103.0)),start)!!.signal)
    }
    @Test fun missingAndTies(){
        val missing=candles()
        missing.remove(start-60*m)
        assertNull(BtcOvernightBandMath.analyze(missing,start))
        val tied=BtcOvernightBandMath.analyze(candles(mapOf(0 to 101.0)),start)!!
        assertTrue(tied.tied)
        assertFalse(tied.signal!!.won)
    }
    @Test fun exactBands(){
        assertEquals(90.0,BtcChartProxyMath.signedStrength(115.0,100.0,1.0,15.0),0.000001)
        assertEquals(-90.0,BtcChartProxyMath.signedStrength(85.0,100.0,1.0,15.0),0.000001)
        assertEquals(60.0,BtcChartProxyMath.signedStrength(103.75,100.0,1.0,15.0),0.000001)
        assertEquals(-60.0,BtcChartProxyMath.signedStrength(96.25,100.0,1.0,15.0),0.000001)
    }
}
