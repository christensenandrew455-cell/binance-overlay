package com.decisionoverlay.checker

import kotlin.math.abs

/** Candle-close proxy; never reads expiry as an entry signal. */
internal object BtcOvernightBandMath {
    private const val M=60_000L
    data class Signal(val side:Int,val minutesLeft:Int,val won:Boolean)
    data class Market(val signal:Signal?,val tied:Boolean,val target:Double)
    fun analyze(candles:Map<Long,BtcAcmMath.Candle>,start:Long):Market? {
        val target=BtcAcmMath.quarterTargetCandle(candles,start)?.midpoint ?: return null
        // Full 60-minute warmup plus all fifteen market candles.
        for(t in start-60*M until start+15*M step M)
            if(candles[t]?.valid()!=true)return null
        val finalClose=candles.getValue(start+14*M).close
        val tied=finalClose==target
        var previous=candles.getValue(start).open
        var previousAt=start
        var anchor:Long?=if(previous==target)start else null
        for(i in 0..13){
            val t=start+i*M
            val at=t+M
            val price=candles.getValue(t).close
            val left=14-i
            val acm=BtcAcmMath.averageRange(candles,t,60) ?: return null
            if(acm<=0.0)return null
            // Exact center or adjacent observations bracketing a crossing.
            // A crossing is dated at the earlier point (conservative).
            if(price==target && previous!=target)anchor=at
            else if((previous<target&&price>target)||(previous>target&&price<target))anchor=previousAt
            val age=anchor?.let{at-it}
            val signed=BtcChartProxyMath.signedStrength(price,target,acm,left.toDouble())
            if(age!=null && age in 1L..120_000L && abs(signed)>=60.0-1e-9){
                val side=if(signed>0)1 else -1
                return Market(Signal(side,left,if(side==1)finalClose>target else finalClose<target),tied,target)
            }
            if(age!=null&&age>=120_000L)anchor=null
            previous=price
            previousAt=at
        }
        return Market(null,tied,target)
    }
}
