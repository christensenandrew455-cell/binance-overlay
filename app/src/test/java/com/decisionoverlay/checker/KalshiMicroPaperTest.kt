package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test

class KalshiMicroPaperTest {
    private val at=1700000000000L
    private fun quote(t:Long,ask:Int,bid:Int,ticker:String="BTC",depth:Double=1000.0)=
        KalshiMicroPaper.Quote(ticker,at+90000,at+t,at+t,
            KalshiMicroPaper.Side(bid,ask,depth,depth),KalshiMicroPaper.Side(10000-ask,10000-bid,depth,depth))
    @Test fun budgetIncludesFees(){
        assertEquals(9,KalshiMicroPaper.quantity(100,1000.0,100000))
        for(p in KalshiMicroPaper.levels){
            val n=KalshiMicroPaper.quantity(p,1000.0,100000)
            assertTrue(KalshiMicroPaper.cost(p,n)<=100000)
            assertTrue(KalshiMicroPaper.cost(p,n+1)>100000)
        }
    }
    @Test fun targetTouchIsNotFill(){
        val m=KalshiMicroPaper{}
        m.observe(quote(0,100,90));m.observe(quote(250,100,90))
        assertEquals(900000L,m.cash)
        m.observe(quote(500,210,200));assertEquals(900000L,m.cash)
        m.observe(quote(501,220,210,depth=1.0));assertEquals(900000L,m.cash)
        m.observe(quote(502,220,210));assertEquals(1060000L,m.cash)
    }
    @Test fun movedAskDoesNotFill(){
        val m=KalshiMicroPaper{}
        m.observe(quote(0,100,90));m.observe(quote(250,110,90))
        assertEquals(1000000L,m.cash)
    }
    @Test fun concurrentSignalsCannotOverdraw(){
        val m=KalshiMicroPaper{}
        repeat(20){m.observe(quote(0,100,90,"T$it"))}
        repeat(20){m.observe(quote(250,100,90,"T$it"))}
        assertEquals(0L,m.cash)
        repeat(20){m.expire("T$it","test")}
        assertTrue(m.finished)
    }
}
