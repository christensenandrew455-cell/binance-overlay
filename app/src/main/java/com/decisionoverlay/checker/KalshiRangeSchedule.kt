package com.decisionoverlay.checker

import java.time.Instant
import java.time.ZoneId

/** Research-derived 85% full-sample shortlist, Aug 22-Nov 29 2026.
 * 74 exact starts, 1648 historical signals, 1444 wins. NOT a live accuracy estimate.
 * Encoded high*100+low minutes remaining; zero is excluded.
 */
internal object KalshiRangeSchedule {
    private val ET=ZoneId.of("America/New_York")
    private val ranges=intArrayOf(
        1401, 1201, 501, 1102, // 00:00 ET
        0, 1401, 1401, 801, // 01:00 ET
        1101, 1310, 1201, 801, // 02:00 ET
        501, 1409, 1205, 0, // 03:00 ET
        0, 0, 501, 1401, // 04:00 ET
        1406, 0, 1007, 0, // 05:00 ET
        701, 0, 1301, 0, // 06:00 ET
        1206, 603, 1205, 501, // 07:00 ET
        1206, 1207, 1412, 1401, // 08:00 ET
        601, 0, 1413, 0, // 09:00 ET
        501, 501, 1201, 901, // 10:00 ET
        0, 0, 1401, 1401, // 11:00 ET
        0, 1308, 0, 1001, // 12:00 ET
        801, 601, 1201, 1205, // 13:00 ET
        0, 502, 0, 1004, // 14:00 ET
        1411, 0, 501, 1411, // 15:00 ET
        1001, 0, 1401, 701, // 16:00 ET
        0, 0, 401, 1404, // 17:00 ET
        1101, 501, 1412, 1407, // 18:00 ET
        1207, 301, 301, 1407, // 19:00 ET
        0, 0, 601, 1302, // 20:00 ET
        701, 1110, 801, 601, // 21:00 ET
        1408, 1401, 801, 906, // 22:00 ET
        1001, 1001, 1201, 1202 // 23:00 ET
    )
    private fun slot(at:Instant):Int {
        val local=at.atZone(ET)
        return local.hour*4+local.minute/15
    }
    fun selectedMarket(now:Instant)=ranges[slot(now)]!=0
    private fun bounds(close:Instant)=ranges[slot(close.minusSeconds(900))]
    fun allowed(now:Instant,close:Instant):Boolean {
        if(now.isBefore(close.minusSeconds(900)) || !now.isBefore(close))return false
        val code=bounds(close)
        if(code==0)return false
        val remaining=java.time.Duration.between(now,close).toMillis()/60000L
        return remaining in (code%100).toLong()..(code/100).toLong()
    }
    // Monitor from market open so a genuine preceding 50c observation is retained.
    // Entries remain restricted to the exact configured window.
}
