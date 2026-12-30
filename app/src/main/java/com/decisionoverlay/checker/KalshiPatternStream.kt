package com.decisionoverlay.checker

import okhttp3.Call
import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Offer into a bounded quote queue, dropping the OLDEST stale frames
 * when full instead of killing the stream. Live 2026-12-18 22:43:
 * fast market queued 4096 frames while the worker rotated cycles;
 * STREAM_OVERFLOW killed the reader, the server sell arm died with
 * it, and the worker force-stopped holding a position. The server
 * arms evaluate every tick server-side; the phone queue is a backup
 * state feed, so freshest frames win and overflow is never fatal.
 * Returns how many stale frames were dropped. */
internal fun <T> offerCoalescing(queue:ArrayBlockingQueue<T>,item:T):Int{
    var dropped=0
    while(!queue.offer(item)){
        if(queue.poll()==null)break
        dropped++
    }
    return dropped
}

/** Ordered live entry observations; the only producer is the authenticated bridge. */
internal class KalshiPatternStream(
    val markets:List<KalshiPhoneApi.PatternMarket>, private val call:Call,
    private val onFrame:(Frame,Long)->Unit={_,_->},
    private val onFastEvent:(JSONObject)->Unit={},
    private val onDiagnostic:(String)->Unit={},
    private val onHeartbeat:()->Unit={}
):AutoCloseable {
    data class Frame(val ticker:String,val sample:KalshiPhoneApi.PatternSample?,val at:Long,
                     val connection:String,val seq:Long,val exchangeAt:Long?,val receivedAt:Long,val entryEnabled:Boolean)
    private val connection=java.util.UUID.randomUUID().toString()
    private val evaluationLock=Any()
    @Volatile private var evaluating=true
    fun setEvaluationEnabled(enabled:Boolean)=synchronized(evaluationLock){
        if(evaluating!=enabled){queue.clear();evaluating=enabled}
    }
    private val queue=ArrayBlockingQueue<Frame>(4096)
    @Volatile var droppedStaleFrames=0L
        private set
    @Volatile var closed=false
        private set
    @Volatile var failure:String?=null
        private set
    @Volatile var ready=0
        private set
    // Explicit close (STOP/cancel) discards queued frames; a natural end
    // (285s rotation, market close) must not discard frames already
    // received but not yet consumed by the worker.
    @Volatile private var discard=false
    private val reader=Thread({
        try{
            call.execute().use{response->
                if(!response.isSuccessful){
                    val remote=runCatching{JSONObject(response.peekBody(4096).string()).optString("error")}.getOrNull()
                    // A stream 429 seals the shared cooldown: REST and
                    // urgent order paths pause too, not just this stream.
                    if(KalshiApiErrors.isRateLimited(response.code,remote))
                        KalshiPhoneApi.noteRateLimited(response.header("Retry-After"))
                    val code=remote?.takeIf{Regex("^[A-Z0-9_]{1,80}$").matches(it)}?:"NON_JSON_RESPONSE"
                    error("STREAM_HTTP_${response.code}_$code")
                }
                val source=response.body?.source()?:error("STREAM_EMPTY")
                var lastSeq=0L
                var streamId:String?=null
                var lastDiagnostic:Long?=null
                fun report(kind:String,at:Long,exchangeAt:Long?=null){
                    val elapsed=android.os.SystemClock.elapsedRealtime()
                    val last=lastDiagnostic
                    if(last==null||elapsed-last>=30_000L){
                        lastDiagnostic=elapsed
                        // A logging/recorder failure must never kill the quote stream.
                        runCatching{onDiagnostic("kind=$kind serverAt=$at exchangeAt=$exchangeAt phoneAt=${System.currentTimeMillis()} relayAgeMs=${KalshiServerClock.nowMs()-at} ${KalshiServerClock.diagnostic()}")}
                    }
                }
                while(!closed&&!source.exhausted()){
                    val frame=JSONObject(source.readUtf8LineStrict(16384))
                    val at=frame.getLong("at")
                    // Control frames carry actual order outcomes. Do not
                    // discard a receipt because the handset clock differs.
                    val relayFresh=KalshiServerClock.relayFresh(at,5000L)
                    if(!relayFresh)report(frame.getString("type"),at)
                    when(frame.getString("type")){
                        "heartbeat"->{ready=frame.optInt("ready",0);onHeartbeat()}
                        "brti","fast_result","fast_idle","fast_unknown","fast_cycle","fast_rejected","sell_result","sell_armed","repeat_armed","buy_armed","buyback_armed","classification","sell_idle","sell_unknown","sell_rejected","fill_corrected"->synchronized(evaluationLock){
                            if(!closed)onFastEvent(frame)
                        }
                        "end"->{
                            val reason=frame.optString("reason","STREAM_END")
                            if(KalshiApiErrors.isRateLimitedMessage(reason))
                                KalshiPhoneApi.noteRateLimited()
                            error(reason)
                        }
                        "quote","unavailable"->{
                            val seq=frame.getLong("seq")
                            require(seq==lastSeq+1){"RELAY_SEQUENCE_GAP"}
                            lastSeq=seq
                            val j=frame.optJSONObject("sample")
                            val ticker=j?.getString("ticker")?:frame.getString("ticker")
                            val market=markets.singleOrNull{it.ticker==ticker}?:error("STREAM_WRONG_MARKET")
                            val sample=if(j==null)null else {
                                val id=j.getString("streamId")
                                require(id.isNotBlank()&&(streamId==null||streamId==id)){"STREAM_ID_CHANGED"}
                                streamId=id
                                require(j.getLong("streamSeq")==seq&&j.getLong("observedAt")==at&&
                                    Instant.parse(j.getString("closeTime"))==market.close&&
                                    j.getInt("exchangeIndex")==market.exchangeIndex){"STREAM_INVALID_SAMPLE"}
                                val exchangeAt=j.getLong("exchangeAt")
                                val quoteFresh=relayFresh&&at-exchangeAt in -2000L..2000L
                                if(!quoteFresh)report("QUOTE_WITHHELD",at,exchangeAt)
                                val bid=BigDecimal(j.getInt("yesBid")).movePointLeft(2)
                                val ask=BigDecimal(j.getInt("yesAsk")).movePointLeft(2)
                                val proof=j.getString("proof")
                                require(bid>=BigDecimal.ZERO&&bid<ask&&ask<=BigDecimal(100)&&
                                    (bid>BigDecimal.ZERO||ask<BigDecimal(100))&&proof.length in 40..8192){"STREAM_BAD_QUOTE"}
                                if(quoteFresh)KalshiPhoneApi.PatternSample(KalshiPatternCatalog.Quote(ticker,Instant.ofEpochMilli(at),bid,ask,id,seq),proof,market.close) else null
                            }
                            synchronized(evaluationLock){
                                if(closed)return@use
                                val received=Frame(ticker,sample,at,connection,seq,j?.takeIf{it.has("exchangeAt")}?.getLong("exchangeAt"),System.currentTimeMillis(),evaluating)
                                // Recorder (trace) failure must not interrupt trading quotes.
                                runCatching{onFrame(received,market.close.toEpochMilli())}
                                // Repeated best prices are audit observations, not new phone entry decisions.
                                if(evaluating&&!frame.optBoolean("auditOnly",false))
                                    droppedStaleFrames+=offerCoalescing(queue,received)
                            }
                        }
                        // Unknown frame type = newer server than phone
                        // (live 2026-12-22 10:09: server deployed
                        // fill_corrected mid-run, 1050 phone killed the
                        // stream, sell arm died, force-stop holding 2).
                        // Ignore it; never kill a sell-armed stream for
                        // a frame this build does not know yet.
                        else->report("UNKNOWN_FRAME_IGNORED:"+frame.optString("type"),at)
                    }
                }
            }
        }catch(e:Exception){
            if(!closed)failure=e.message?.takeIf{Regex("^[A-Z0-9_]{1,120}$").matches(it)}?:"STREAM_DISCONNECTED"
        }finally{synchronized(evaluationLock){closed=true}}
    },"KalshiPatternStreamReader").apply{isDaemon=true;start()}
    /** Drop all but the freshest [keep] queued frames. Draining
     * thousands of stale quotes on rotation delays the replacement
     * stream (and its server arm) for no benefit: stale buy/sell
     * signals are age-gated anyway. Returns frames dropped. */
    fun trimToLatest(keep:Int):Int{
        var dropped=0
        while(queue.size>keep){if(queue.poll()==null)break;dropped++}
        droppedStaleFrames+=dropped
        return dropped
    }
    fun next(waitMs:Long):Frame?{
        if(discard)return null
        // Drain frames received before a natural end/rotation; only an
        // explicit close discards them. Callers replacing a closed stream
        // should drain it first or those frames are still lost.
        val frame=queue.poll(if(closed)0L else waitMs,TimeUnit.MILLISECONDS)
        return if(discard)null else frame
    }
    override fun close(){
        synchronized(evaluationLock){discard=true;closed=true;queue.clear()}
        call.cancel()
    }
}
