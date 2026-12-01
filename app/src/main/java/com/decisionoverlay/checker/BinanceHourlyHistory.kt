package com.decisionoverlay.checker

import java.io.File
import kotlin.math.min

/** Continuous Binance.US spot candles, never Kalshi candle API calls.
 * Chart-proxy observations use the original BTC ACM60 scale, not actual quotes.
 */
internal object BinanceHourlyHistory {
    private const val M=60_000L
    const val MARKETS_PER_BATCH=60
    private fun score(price:Double,target:Double,acm:Double,left:Int):Double{
        val s=BtcChartProxyMath.signedStrength(price,target,acm,left.toDouble())
        return when{!s.isFinite()->Double.NaN;s==0.0->50.0;s>0->s;else->100.0+s}
    }
    fun market(candles:Map<Long,BtcAcmMath.Candle>,start:Long,index:Int):Kalshi40Research.Market?{
        val target=BtcAcmMath.quarterTargetCandle(candles,start)?.midpoint?:return null
        for(t in start-60*M until start+15*M step M)if(candles[t]?.valid()!=true)return null
        val final=candles.getValue(start+14*M).close
        if(final==target)return null // neither side is a strict proxy win
        val quotes=mutableListOf<Kalshi40Research.Quote>()
        // Only completed observations; adjacent closes bracket proxy levels.
        // Do not fabricate spot OHLC-derived Kalshi bid/ask histories.
        var prior:Double?=null
        for(i in 0..13){
            val t=start+i*M
            val left=14-i
            val acm=BtcAcmMath.averageRange(candles,t,60)?:return null
            val value=score(candles.getValue(t).close,target,acm,left)
            if(!value.isFinite())return null
            val prev=prior?:value
            val low=minOf(prev,value);val high=maxOf(prev,value)
            quotes.add(Kalshi40Research.Quote(left,value,value,low,high,prev,high,prev,low))
            prior=value
        }
        return Kalshi40Research.Market(index,final>target,quotes)
    }
    data class Loaded(val markets:List<Kalshi40Research.Market>,val audit:String)
    fun load(cache:File,coin:String,end:Long,slots:Int,cancel:()->Boolean,progress:(String)->Unit):Loaded{
        val loader=KalshiOvernightBacktest(cache,coin+"USD")
        val first=(end-slots*900L)*1000L
        val result=mutableListOf<Kalshi40Research.Market>()
        val errors=mutableListOf<String>()
        var batches=0
        for(i in 0 until slots step MARKETS_PER_BATCH){
            if(cancel())error("BACKTEST_CANCELLED")
            val count=min(MARKETS_PER_BATCH,slots-i)
            val from=first+i*15*M;val to=from+count*15*M
            batches++
            progress("Binance $coin • batch $batches/${(slots+MARKETS_PER_BATCH-1)/MARKETS_PER_BATCH} • $i/$slots markets • requesting ${count*15+60} candles")
            val candles=try{loader.load(from-60*M,to,cancel,progress)}catch(e:Exception){
                if(cancel())throw e
                val reason=e.message.orEmpty()
                errors.add("slot=$i count=$count: $reason")
                if(reason.contains("BINANCE_API_KEY_NOT_CONFIGURED")||reason.contains("HTTP 404")||reason.contains("BINANCE_HTTP_401")||reason.contains("BINANCE_HTTP_403")||reason.contains("BINANCE_HTTP_400"))break
                continue
            }
            for(j in 0 until count){
                if(cancel())error("BACKTEST_CANCELLED")
                market(candles,from+j*15*M,i+j)?.let{result.add(it)}
            }
        }
        return Loaded(result,buildString{
            appendLine("$coin Binance.US ${coin}USD: complete=${result.size}/$slots | batch_requests=$batches | missing_or_tied=${slots-result.size}")
            if(result.size<slots)appendLine("PARTIAL COVERAGE: invalid/missing warmup, missing candles, or target ties omitted.")
            errors.forEach{appendLine(it)}
        })
    }
}
