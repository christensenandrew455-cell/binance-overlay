package com.decisionoverlay.checker

import java.time.Instant
import java.time.ZoneId
import java.time.Duration

/** Original Eastern trading windows; monitor from open, restrict only entry. */
internal object KalshiRangeSchedule {
    private val ET=ZoneId.of("America/New_York")
    private val LEFT=setOf(12L,10L,9L,8L,7L,5L)
    fun selectedMarket(now:Instant):Boolean {
        val hour=now.atZone(ET).hour
        return hour in 10..12 || hour in 17..18
    }
    fun allowed(now:Instant,close:Instant):Boolean {
        if(now.isBefore(close.minusSeconds(900)) || !now.isBefore(close))return false
        val left=Duration.between(now,close).toMillis()/60000L
        return selectedMarket(close.minusSeconds(900)) && selectedMarket(now) && left in LEFT
    }
}
