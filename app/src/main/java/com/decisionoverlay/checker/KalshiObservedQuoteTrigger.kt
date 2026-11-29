package com.decisionoverlay.checker

import java.math.BigDecimal

/** Exact observed 50c, followed by a separate quote reaching 60c in <=120s.
 * An initial or bracketed jump across 50c is not evidence of a 50c observation.
 */
internal class KalshiObservedQuoteTrigger {
    private val fifty=BigDecimal("0.50")
    private val sixty=BigDecimal("0.60")
    private val seventy=BigDecimal("0.70")
    var anchor: Long?=null
        private set
    var firstSeenAt: Long?=null
        private set
    var startedWatch=false
        private set
    private var previous: BigDecimal?=null
    private var lastAt: Long?=null
    private var fired=false
    fun read(ask: BigDecimal?, now: Long, wallMs: Long): String? {
        startedWatch=false
        if(fired) return null
        val last=lastAt
        if(last!=null && now<last) {
            anchor=null; firstSeenAt=null; previous=null; lastAt=null
            return null
        }
        lastAt=now
        if(ask==null || ask<=BigDecimal.ZERO || ask>=BigDecimal.ONE) {
            anchor=null; firstSeenAt=null; previous=null
            return null
        }
        val prior=previous
        previous=ask
        if(anchor?.let { now-it>120_000L }==true || ask<fifty) {
            anchor=null; firstSeenAt=null
        }
        if(ask.compareTo(fifty)==0 && prior?.compareTo(fifty)!=0) {
            anchor=now
            firstSeenAt=wallMs
            startedWatch=true
            return "WATCH_50" // Never trigger on the anchor observation itself.
        }
        if(anchor!=null && ask>=sixty) {
            fired=true
            return if(ask<seventy) "BUY" else "MISSED_70"
        }
        return null
    }
}
