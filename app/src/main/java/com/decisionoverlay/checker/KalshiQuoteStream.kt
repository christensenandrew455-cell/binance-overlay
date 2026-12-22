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
    companion object{
        /** Server timestamps must be judged against the synced server clock,
         * not the handset wall clock (observed ~55s behind): with the phone
         * clock every frame looked stale and the stream died on frame one.
         * Falls back to the phone clock only before any sync. */
        internal fun timestampsFresh(at:Long,exchangeAt:Long,phoneNow:Long,serverNow:Long?):Boolean{
            val reference=serverNow?:phoneNow
            return reference-at in -2000L..5000L && at-exchangeAt in -2000L..5000L
        }
        /** The quote itself must be fresh, not just the signal: a silent
         * stream (bounded only by the 16s read timeout) must not let an
         * old latest price authorise a submit. */
        internal fun submitAllowed(closed:Boolean,price:BigDecimal,signalAt:Long,quoteReceived:Long,nowElapsed:Long):Boolean=
            !closed && nowElapsed-signalAt in 0L..6000L && nowElapsed-quoteReceived in 0L..6000L &&
                price>=BigDecimal("0.60") && price<=BigDecimal("0.69")
    }
    data class Quote(val yes:BigDecimal?,val no:BigDecimal?,val seq:Long,
        val wall:Long,val received:Long) {
        fun ask(outcome:String):BigDecimal?{
            require(outcome=="YES"||outcome=="NO"){"STREAM_BAD_OUTCOME"}
            return if(outcome=="YES")yes else no
        }
    }
    private val queue=ArrayBlockingQueue<Quote>(256)
    @Volatile var closed=false
        private set
    // Explicit close (STOP/cancel) discards queued quotes; a natural stream
    // end must not discard quotes already received but not yet consumed.
    @Volatile private var discard=false
    @Volatile var failure:String?=null
        private set
    @Volatile private var latest:Quote?=null
    private val worker=Thread({
        try {
            call.execute().use { response ->
                if(!response.isSuccessful) {
                    val remote=runCatching {JSONObject(response.body?.string().orEmpty()).optString("error")}.getOrNull()
                    if(KalshiApiErrors.isRateLimited(response.code,remote))
                        KalshiPhoneApi.noteRateLimited(response.header("Retry-After"))
                    val code=remote?.takeIf {Regex("^[A-Z0-9_]{1,120}$").matches(it)} ?: "STREAM_HTTP_ERROR"
                    error("HTTP_${response.code}_$code")
                }
                val source=response.body?.source() ?: error("STREAM_EMPTY")
                var previousSeq:Long?=null
                while(!closed && !source.exhausted()) {
                    val msg=JSONObject(source.readUtf8LineStrict(8192))
                    val wall=msg.getLong("at")
                    val serverNow=if(KalshiServerClock.ready())KalshiServerClock.nowMs() else null
                    require(timestampsFresh(wall,wall,System.currentTimeMillis(),serverNow)) {"STREAM_STALE"}
                    when(msg.getString("type")) {
                        "heartbeat" -> Unit
                        "quote" -> {
                            require(msg.getString("ticker")==ticker) {"STREAM_WRONG_MARKET"}
                            val seq=msg.getLong("seq")
                            require(previousSeq?.let {seq>it} ?: true) {"STREAM_OUT_OF_ORDER"}
                            previousSeq=seq
                            val exchangeAt=msg.getLong("exchangeAt")
                            require(timestampsFresh(wall,exchangeAt,System.currentTimeMillis(),serverNow)) {"STREAM_EXCHANGE_STALE"}
                            fun price(name:String):BigDecimal? =
                                if(msg.isNull(name)) null else msg.getString(name).toBigDecimal().also {
                                    require(it>BigDecimal.ZERO && it<BigDecimal.ONE) {"STREAM_BAD_PRICE"}
                                }
                            val sample=Quote(price("yes"),price("no"),seq,exchangeAt,SystemClock.elapsedRealtime())
                            latest=sample
                            if(!queue.offer(sample))error("STREAM_OVERFLOW")
                        }
                        // Unknown frame from a newer server: ignore,
                        // never kill the quote stream (2026-12-22).
                        else -> Unit
                    }
                }
            }
        } catch(ex:Exception) {
            if(!closed)failure=ex.message?.takeIf {Regex("^[A-Z0-9_]{1,160}$").matches(it)}
                ?: "STREAM_DISCONNECTED"
        } finally {closed=true;latest=null}
    },"KalshiLiveOrderbook").apply {start()}

    fun next(timeoutMs:Long=250L):Quote? {
        if(discard)return null
        // Drain quotes received before a natural end/rotation; only an
        // explicit close discards them.
        val quote=queue.poll(if(closed)0L else timeoutMs,TimeUnit.MILLISECONDS)
        return if(discard)null else quote
    }

    fun canSubmit(outcome:String,signalAt:Long):Boolean {
        val quote=latest ?: return false
        val price=quote.ask(outcome) ?: return false
        return submitAllowed(closed,price,signalAt,quote.received,SystemClock.elapsedRealtime())
    }
    override fun close() {
        discard=true
        closed=true
        latest=null
        queue.clear()
        call.cancel()
    }
}
