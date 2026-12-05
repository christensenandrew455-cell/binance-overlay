package com.decisionoverlay.checker

import android.os.SystemClock
import java.math.BigDecimal

/**
 * Read-only research collector. Never submits, amends or cancels an order.
 * Connect during the final three minutes; sample the locally maintained best
 * quotes on a monotonic 500 ms grid. No invented samples for missed intervals.
 * Every row carries actual capture time and source sequence/time; unchanged
 * quotes are not new exchange updates. Missing and disconnected rows stay empty.
 * The audit CSV includes these batched records; normal dashboard logs omit them.
 */
internal class KalshiBtcMicroRecorder(
    private val api:KalshiPhoneApi,
    private val ledger:KalshiPhoneLedger
):AutoCloseable {
    @Volatile var market:KalshiPhoneApi.PatternMarket?=null
    @Volatile private var running=false
    @Volatile private var stream:KalshiQuoteStream?=null
    private var thread:Thread?=null

    fun start(){
        check(thread==null)
        running=true
        thread=Thread({collect()},"KalshiBtcMicroRecorder").apply{isDaemon=true;start()}
    }

    private fun collect(){
        var ticker:String?=null
        var last:KalshiQuoteStream.Quote?=null
        var nextSample=0L
        var retryAt=0L
        var changes=0L
        val rows=ArrayList<String>(10)
        fun flush(){
            if(rows.isEmpty())return
            val message="market=$ticker fields=captureMs|secondsLeftMs|seq|exchangeMs|yesAsk|yesBid|noAsk|noBid|quoteAgeMs|changes|state rows="+rows.joinToString(";")
            rows.clear()
            ledger.log("BTC_MICRO_QUOTES",message)
        }
        fun reset(){
            flush()
            stream?.close()
            stream=null
            ticker=null
            last=null
            nextSample=0L
            retryAt=0L
            changes=0L
        }
        fun decimal(value:BigDecimal?)=value?.toPlainString().orEmpty()
        fun opposite(value:BigDecimal?)=value?.let{BigDecimal.ONE.subtract(it)}
        try{
            while(running){
                val m=market
                val wall=System.currentTimeMillis()
                val left=m?.close?.toEpochMilli()?.minus(wall) ?: 0L
                if(m==null || left !in 1L..180_000L){
                    if(ticker!=null)reset()
                    Thread.sleep(100)
                    continue
                }
                if(ticker!=m.ticker){
                    reset()
                    ticker=m.ticker
                }
                val mono=SystemClock.elapsedRealtime()
                if(stream?.closed==true){
                    stream=null
                    last=null
                    retryAt=mono+1000L
                }
                if(stream==null && mono>=retryAt){
                    retryAt=mono+1000L
                    if(!KalshiPhoneApi.inRateLimitCooldown())
                        stream=runCatching{api.quoteStream(m.ticker)}.getOrNull()
                }
                val live=stream
                val wait=if(nextSample==0L) 50L else (nextSample-mono).coerceIn(0L,100L)
                if(live!=null){
                    val q=live.next(wait)
                    if(q!=null && !live.closed){last=q;changes++}
                }else if(wait>0L) Thread.sleep(wait)
                val now=System.currentTimeMillis()
                val nowMono=SystemClock.elapsedRealtime()
                val remaining=m.close.toEpochMilli()-now
                if(remaining !in 1L..180_000L)continue
                if(nextSample==0L)nextSample=nowMono
                if(nowMono<nextSample)continue
                nextSample+=((nowMono-nextSample)/500L+1L)*500L
                val q=last?.takeIf{live!=null && !live.closed}
                val state=when{
                    live==null || live.closed -> "DISCONNECTED"
                    q==null -> "WAITING"
                    q.yes==null || q.no==null -> "INCOMPLETE_BOOK"
                    else -> "QUOTE"
                }
                rows.add(listOf(now,remaining,q?.seq ?: "",q?.wall ?: "",
                    decimal(q?.yes),decimal(opposite(q?.no)),decimal(q?.no),decimal(opposite(q?.yes)),
                    q?.let{nowMono-it.received} ?: "",changes,state).joinToString("|"))
                changes=0L
                if(rows.size>=10)flush()
            }
        }catch(_:InterruptedException){
            // Normal stop; finally flushes the last partial batch.
        }catch(ex:Exception){
            runCatching{ledger.log("BTC_MICRO_ERROR",ex.javaClass.simpleName)}
        }finally{
            runCatching{flush()}
            stream?.close()
            stream=null
        }
    }

    override fun close(){
        running=false
        stream?.close()
        thread?.interrupt()
        // Collector is independent of the order worker.
        runCatching{thread?.join(1000L)}
    }
}
