package com.decisionoverlay.checker

import java.time.Instant
import java.time.ZoneId

/** Identical completed-candle 30->40 proxy used by the frozen hourly study.
 * Scores are chart indices; a separate exchange limit controls actual cost.
 */
internal object KalshiHourlyLiveStrategy {
    const val MAX_BUDGET_CENTS=5000L
    const val MAX_ENTRY_CENTS=40
    const val FEE_RESERVE_CENTS=2
    const val COST_CEILING_CENTS=42L
    const val MAX_SIGNAL_AGE_MS=30_000L
    private const val M=60_000L
    private val zone=ZoneId.of("America/New_York")
    data class Signal(val coin:String,val outcome:String,val signalEnd:Long,val score:Double)
    fun budget(equity:Long,cash:Long)=minOf(MAX_BUDGET_CENTS,equity.coerceAtLeast(0)/10,cash.coerceAtLeast(0))
    fun count(budget:Long)=(budget.coerceIn(0,MAX_BUDGET_CENTS)/COST_CEILING_CENTS).toInt()
    fun coinsAt(end:Long):List<String>{
        val hour=Instant.ofEpochMilli(end).atZone(zone).hour
        return BinanceFullTimingResearch.hourlySchedule.filterValues{hour in it}.keys.toList()
    }
    fun validSignal(signalEnd:Long,now:Long,close:Long):Boolean =
        signalEnd%M==0L && close%(15*M)==0L &&
            signalEnd in (close-13*M)..(close-M) && now-signalEnd in 0L..MAX_SIGNAL_AGE_MS && now<close
    fun signals(coin:String, candles:Map<Long,BtcAcmMath.Candle>, end:Long):List<Signal>{
        if(end%M!=0L || coin !in coinsAt(end))return emptyList()
        val start=(end/(15*M))*(15*M)
        val elapsed=((end-start)/M).toInt()
        if(elapsed !in 2..14)return emptyList()
        for(t in start-60*M until end step M)if(candles[t]?.valid()!=true)return emptyList()
        val target=BtcAcmMath.quarterTargetCandle(candles,start)?.midpoint?:return emptyList()
        val samples=BtcChartProxyMath.completedMinuteSamples(candles,target,start,end-M)
        if(samples.size!=elapsed)return emptyList()
        val scores=samples.map{ s->when {
            s.signedLevel==0.0->50.0
            s.signedLevel>0.0->s.signedLevel
            else->100.0+s.signedLevel
        }}
        return entries(coin,scores,end)
    }
    internal fun entries(coin:String,scores:List<Double>,end:Long):List<Signal>{
        val result=mutableListOf<Signal>()
        for(yes in listOf(true,false)){
            var anchor:Int?=null
            var prior:Double?=null
            for((i,value) in scores.withIndex()){
                val score=if(yes)value else 100-value
                if(!score.isFinite()){anchor=null;prior=null;continue}
                val prev=prior?:score
                if(i==scores.lastIndex && prev<40 && score>=40 &&
                    anchor?.let{i-it in 1..13}==true)
                    result.add(Signal(coin,if(yes)"YES" else "NO",end,score))
                if(score==30.0 || (prev<30 && score>30) || (prev>30 && score<30))anchor=i
                prior=score
            }
        }
        return result
    }
}
