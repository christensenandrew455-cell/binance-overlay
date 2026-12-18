package com.decisionoverlay.checker

import org.json.JSONObject

/** Separate read-only source; an index feed failure cannot interrupt order execution. */
internal class KalshiBrtiRecorder(private val api:KalshiPhoneApi,private val trace:KalshiLivePriceTrace,private val ledger:KalshiPhoneLedger):AutoCloseable{
    companion object{
        /** 429 arrives two ways: the local cooldown error from brtiCall()
         * and a real BRTI_HTTP_429 response; both need the 60s backoff.
         * The old check only matched the first. */
        internal fun isRateLimited(message:String?):Boolean=
            message=="HTTP_429_KALSHI_RATE_LIMITED"||message=="BRTI_HTTP_429"
        /** After a 60s rate-limit sleep the delay must stay 60s until a
         * tick is received, not drop to the 30s ordinary cap. */
        internal fun delayAfterFailure(delay:Long,received:Boolean):Long=
            if(received||delay>=60_000L)delay else (delay*2).coerceAtMost(30_000L)
    }
    @Volatile private var running=true
    @Volatile private var call:okhttp3.Call?=null
    private val thread=Thread({loop()},"KalshiBRTI").apply{isDaemon=true}
    fun start(){thread.start()}
    private fun loop(){
        var delay=1000L
        while(running){
            var received=false
            try{
                val request=api.brtiCall()
                call=request
                if(!running){request.cancel();break}
                var lastRejected:Long?=null
                request.execute().use{response->
                    if(!response.isSuccessful){
                        if(response.code==429)
                            KalshiPhoneApi.noteRateLimited(response.header("Retry-After"))
                        error("BRTI_HTTP_"+response.code)
                    }
                    val source=response.body?.source()?:error("BRTI_EMPTY")
                    while(running&&!source.exhausted()){
                        val frame=JSONObject(source.readUtf8LineStrict(8192))
                        when(frame.getString("type")){
                            "brti"->{
                                val ts=frame.getLong("sourceMs")
                                val price=frame.getString("price").toBigDecimal()
                                val at=frame.getLong("at")
                                val fresh=KalshiServerClock.relayFresh(at,5000L)&&at-ts in -2000L..10000L&&KalshiServerClock.relayFresh(ts,10000L)
                                if(price.signum()>0&&fresh){
                                    trace.brti(price,ts,System.currentTimeMillis())
                                    if(!received)ledger.log("BRTI_CONNECTED","actual CF Benchmarks BTC index ticks received")
                                    received=true;delay=1000L
                                }else{
                                    val elapsed=android.os.SystemClock.elapsedRealtime()
                                    val last=lastRejected
                                    if(last==null||elapsed-last>=30_000L){
                                        lastRejected=elapsed
                                        ledger.log("BRTI_TIMESTAMP_REJECTED","reason=${if(price.signum()>0)"STALE" else "INVALID_PRICE"} sourceMs=$ts serverAt=$at phoneAt=${System.currentTimeMillis()} sourceAgeMs=${KalshiServerClock.nowMs()-ts} ${KalshiServerClock.diagnostic()}")
                                    }
                                }
                            }
                            "heartbeat"->Unit
                            "end"->{
                                val reason=frame.optString("reason","BRTI_STREAM_END")
                                if(KalshiApiErrors.isRateLimitedMessage(reason))
                                    KalshiPhoneApi.noteRateLimited()
                                error(reason)
                            }
                            // Unknown frames (e.g. a server error type) must
                            // surface as a GAP + reconnect, not be silently
                            // ignored while the feed looks connected.
                            else->error("BRTI_BAD_MESSAGE")
                        }
                    }
                }
            }catch(e:Exception){
                if(isRateLimited(e.message))delay=60_000L
                if(running)ledger.log("BRTI_GAP",e.message?.takeIf{Regex("^[A-Z0-9_]{1,100}$").matches(it)}?:e.javaClass.simpleName)
            }finally{call=null;trace.brtiDisconnected()}
            if(running)try{Thread.sleep(delay)}catch(_:InterruptedException){break}
            delay=delayAfterFailure(delay,received)
        }
    }
    override fun close(){running=false;call?.cancel();thread.interrupt();runCatching{thread.join(1500)}}
}
