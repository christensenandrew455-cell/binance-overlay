package com.decisionoverlay.checker

import android.os.SystemClock

/** Trusted HTTPS time, advanced using elapsedRealtime rather than wall time. */
internal data class KalshiClockAnchor private constructor(
    val serverMs:Long,val midpointElapsed:Long,val uncertaintyMs:Long
){
    fun estimate(elapsed:Long):Long=serverMs+elapsed-midpointElapsed
    fun relayFresh(frameAt:Long,elapsed:Long,maxAgeMs:Long):Boolean =
        estimate(elapsed)-frameAt in (-2000L-uncertaintyMs)..(maxAgeMs+uncertaintyMs)
    companion object{
        fun sample(serverMs:Long,started:Long,received:Long):KalshiClockAnchor?{
            val rtt=received-started
            if(serverMs<=0L||started<0L||rtt !in 0L..4000L)return null
            return KalshiClockAnchor(serverMs,started+rtt/2L,(rtt+1L)/2L)
        }
    }
}
internal object KalshiServerClock{
    @Volatile private var anchor:KalshiClockAnchor?=null
    fun update(serverMs:Long,started:Long,received:Long):Boolean{
        val a=KalshiClockAnchor.sample(serverMs,started,received)?:return false
        anchor=a;return true
    }
    fun ready()=anchor!=null
    fun nowMs():Long=anchor?.estimate(SystemClock.elapsedRealtime())?:System.currentTimeMillis()
    fun instant():java.time.Instant=java.time.Instant.ofEpochMilli(nowMs())
    fun uncertaintyMs():Long=anchor?.uncertaintyMs?:0L
    fun relayFresh(at:Long,maxAgeMs:Long):Boolean=
        anchor?.relayFresh(at,SystemClock.elapsedRealtime(),maxAgeMs)?:false
    fun diagnostic():String="serverMinusPhoneMs=${nowMs()-System.currentTimeMillis()} uncertaintyMs=${uncertaintyMs()}"
}
