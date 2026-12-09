package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class KalshiStrategy92AuditTest {
    private val day=LocalDate.of(2026,12,8)
    private val closes=KalshiStrategy92Audit.closes(day)
    private val close=closes.first
    private val target=Instant.ofEpochSecond(close-360)
    private fun p(ms:Long,yes:String)=KalshiStrategy92Audit.Print(target.plusMillis(ms),BigDecimal(yes),BigDecimal.ONE-BigDecimal(yes))
    @Test fun session() {
        assertEquals(48L,(closes.last-closes.first)/900+1)
        assertEquals("08:15",KalshiStrategy92Audit.localTime(close))
        assertEquals("08:09",KalshiStrategy92Audit.localTime(close-360))
        assertEquals("20:00",KalshiStrategy92Audit.localTime(closes.last))
        assertEquals(day,KalshiStrategy92Audit.latestDay(Instant.parse("2026-12-09T06:00:00Z")))
    }
    @Test fun checkpoint() {
        assertEquals("YES",KalshiStrategy92Audit.signal(close,listOf(p(0,"0.55"))).side)
        assertEquals("NO",KalshiStrategy92Audit.signal(close,listOf(p(2000,"0.26"))).side)
        assertEquals("NO_CHECKPOINT_PRINT",KalshiStrategy92Audit.signal(close,listOf(p(2001,"0.60"))).status)
        assertEquals("NO_MATCH",KalshiStrategy92Audit.signal(close,listOf(p(100,"0.80"),p(500,"0.60"))).status)
        assertEquals("AMBIGUOUS_CHECKPOINT",KalshiStrategy92Audit.signal(close,listOf(p(0,"0.60"),p(0,"0.65"))).status)
    }
}
