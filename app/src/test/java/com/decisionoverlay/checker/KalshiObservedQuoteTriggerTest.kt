package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class KalshiObservedQuoteTriggerTest {
    private fun KalshiObservedQuoteTrigger.q(cents:Int,t:Long)=read(BigDecimal(cents).movePointLeft(2),t,1000L+t)
    @Test fun startupAboveFiftyIsNotAWatch() {
        val t=KalshiObservedQuoteTrigger()
        assertNull(t.q(65,0)); assertNull(t.q(66,1))
    }
    @Test fun crossingFiftyAndSixtyInSameObservationCannotBuy() {
        val t=KalshiObservedQuoteTrigger()
        assertNull(t.q(46,0)); assertNull(t.q(65,3000))
        assertFalse(t.startedWatch)
    }
    @Test fun actualSequenceBuysOnce() {
        val t=KalshiObservedQuoteTrigger()
        assertEquals("WATCH_50",t.q(50,1))
        assertNull(t.q(55,1000)); assertEquals("BUY",t.q(60,2000))
        assertNull(t.q(61,2001))
    }
    @Test fun exactFiftyDoesNotRefreshWhileFlat() {
        val t=KalshiObservedQuoteTrigger()
        assertEquals("WATCH_50",t.q(50,0))
        assertNull(t.q(50,100000)); assertNull(t.q(60,120001))
    }
    @Test fun dipInvalidatesAndNewTouchCanArm() {
        val t=KalshiObservedQuoteTrigger()
        t.q(50,0); t.q(49,10)
        assertNull(t.q(60,20)); assertEquals("WATCH_50",t.q(50,30))
        assertEquals("BUY",t.q(60,40))
    }
    @Test fun expiredOrTooExpensiveNeverBuys() {
        val t=KalshiObservedQuoteTrigger()
        t.q(50,0); assertNull(t.q(60,120001))
        val u=KalshiObservedQuoteTrigger()
        u.q(50,0); assertEquals("MISSED_70",u.q(70,10))
    }
}
