package com.decisionoverlay.checker

import android.os.SystemClock
import okhttp3.Call
import org.json.JSONObject
import java.math.BigDecimal
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** A bounded FIFO, not a latest-price-only poll: preserve each distinct quote.
 * An overflow, stale message, malformed message or disconnect invalidates the
 * entire price path. No REST snapshot is used as a silent fallback.
 */
internal class KalshiQuoteStream(val ticker:String,private val call:Call):AutoCloseable {
    data class Quote(val yes:BigDecimal?,val no:BigDecimal?,val seq:Long,
        val wall:Long,val received:Long) {
        fun ask(outcome:String)=if(outcome=="YES")yes else no
    }
    private val queue=ArrayBlockingQueue<Quote>(256)
    @Volatile var closed=false
        private set
    @Volatile var failure:String?=null
        private set
    @Volatile private var latest:Quote?=null
    private val worker=Thread({
        try {
            call.execute().use { response ->
                if(!response.isSuccessful) {
                    val code=runCatching {JSONObject(response.body?.string().orEmpty()).optString("error")}
                        .getOrNull()?.takeIf {Regex("^[A-Z0-9_]{1,120}$").matches(it)} ?: "STREAM_HTTP_ERROR"
                    error("HTTP_${response.code}_$code")
                }
                val source=response.body?.source() ?: error("STREAM_EMPTY")
                var previousSeq:Long?=null
                while(!closed && !source.exhausted()) {
                    val msg=JSONObject(source.readUtf8LineStrict(8192))
                    val now=System.currentTimeMillis()
                    val wall=msg.getLong("at")
                    require(now-wall in -2000L..5000L) {"STREAM_STALE"}
                    when(msg.getString("type")) {
                        "heartbeat" -> Unit
                        "quote" -> {
                            require(msg.getString("ticker")==ticker) {"STREAM_WRONG_MARKET"}
                            val seq=msg.getLong("seq")
                            require(previousSeq?.let {seq>it} ?: true) {"STREAM_OUT_OF_ORDER"}
                            previousSeq=seq
                            val exchangeAt=msg.getLong("exchangeAt")
                            require(now-exchangeAt in -2000L..5000L) {"STREAM_EXCHANGE_STALE"}
                            fun price(name:String):BigDecimal? =
                                if(msg.isNull(name)) null else msg.getString(name).toBigDecimal().also {
                                    require(it>BigDecimal.ZERO && it<BigDecimal.ONE) {"STREAM_BAD_PRICE"}
                                }
                            val sample=Quote(price("yes"),price("no"),seq,exchangeAt,SystemClock.elapsedRealtime())
                            latest=sample
                            if(!queue.offer(sample))error("STREAM_OVERFLOW")
                        }
                        else -> error("STREAM_BAD_MESSAGE")
                    }
                }
            }
        } catch(ex:Exception) {
            if(!closed)failure=ex.message?.takeIf {Regex("^[A-Z0-9_]{1,160}$").matches(it)}
                ?: "STREAM_DISCONNECTED"
        } finally {close()}
    },"KalshiLiveOrderbook").apply {start()}

    fun next(timeoutMs:Long=250L):Quote? {
        if(closed)return null
        val quote=queue.poll(timeoutMs,TimeUnit.MILLISECONDS)
        return if(closed)null else quote
    }

    fun canSubmit(outcome:String,signalAt:Long):Boolean {
        val quote=latest ?: return false
        val price=quote.ask(outcome) ?: return false
        return !closed && SystemClock.elapsedRealtime()-signalAt in 0L..6000L &&
            price>=BigDecimal("0.60") && price<=BigDecimal("0.69")
    }
    override fun close() {
        closed=true
        latest=null
        queue.clear()
        call.cancel()
    }
}
