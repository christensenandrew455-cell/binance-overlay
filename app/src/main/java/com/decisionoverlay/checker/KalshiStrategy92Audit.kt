package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Historical public trade prints, never executable quotes or live orders. */
internal object KalshiStrategy92Audit {
    const val SELECTOR = "BTC_STRATEGY92_SESSION_SECONDS"
    const val SECONDS = 360
    private val et = ZoneId.of("America/New_York")
    fun latestDay(now: Instant): LocalDate {
        val local = now.atZone(et)
        return if (local.hour >= 20) local.toLocalDate() else local.toLocalDate().minusDays(1)
    }
    fun closes(day: LocalDate): LongRange =
        day.atTime(8,15).atZone(et).toEpochSecond()..day.atTime(20,0).atZone(et).toEpochSecond()
    fun localTime(epoch: Long): String =
        Instant.ofEpochSecond(epoch).atZone(et).toLocalTime().toString()
    fun date(close: Long): String = Instant.ofEpochSecond(close).atZone(et).toLocalDate().toString()

    data class Print(val time: Instant, val yes: BigDecimal, val no: BigDecimal)
    data class Signal(val status: String, val print: Print? = null, val side: String? = null) {
        val matched get() = side != null
    }
    private fun inBand(p: BigDecimal) = p >= BigDecimal("0.55") && p <= BigDecimal("0.74")
    fun side(p: Print): String? = listOf("YES","NO").singleOrNull {
        inBand(if (it == "YES") p.yes else p.no)
    }
    /** Only the earliest print within the existing inclusive two-second grace.
     * Never search forward for a qualifying price if the earliest print fails.
     * Trade prints cannot establish whether an executable quote existed. */
    fun signal(close: Long, prints: List<Print>): Signal {
        val target = Instant.ofEpochSecond(close - SECONDS)
        val end = target.plusSeconds(2)
        val eligible = prints.filter { !it.time.isBefore(target) && !it.time.isAfter(end) }
        val first = eligible.minByOrNull { it.time } ?: return Signal("NO_CHECKPOINT_PRINT")
        if (eligible.any { it.time == first.time && (it.yes.compareTo(first.yes) != 0 || it.no.compareTo(first.no) != 0) })
            return Signal("AMBIGUOUS_CHECKPOINT")
        val side = side(first)
        return Signal(if (side == null) "NO_MATCH" else "MATCH", first, side)
    }
}
