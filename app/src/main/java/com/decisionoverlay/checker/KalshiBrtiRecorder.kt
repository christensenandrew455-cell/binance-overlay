package com.decisionoverlay.checker

import org.json.JSONObject

/** Separate read-only source; an index feed failure cannot interrupt order execution. */
internal class KalshiBrtiRecorder(private val api:KalshiPhoneApi,private val trace:KalshiLivePriceTrace,private val ledger:KalshiPhoneLedger):AutoCloseable{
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
                    if(!response.isSuccessful)error("BRTI_HTTP_"+response.code)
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
                                        ledger.log("BRTI_TIMESTAMP_REJECTED","sourceMs=$ts serverAt=$at phoneAt=${System.currentTimeMillis()} sourceAgeMs=${KalshiServerClock.nowMs()-ts} ${KalshiServerClock.diagnostic()}")
                                    }
                                }
                            }
                            "heartbeat"->Unit
                            "end"->error(frame.optString("reason","BRTI_STREAM_END"))
                        }
                    }
                }
            }catch(e:Exception){
                if(e.message=="HTTP_429_KALSHI_RATE_LIMITED")delay=60_000L
                if(running)ledger.log("BRTI_GAP",e.message?.takeIf{Regex("^[A-Z0-9_]{1,100}$").matches(it)}?:e.javaClass.simpleName)
            }finally{call=null;trace.brtiDisconnected()}
            if(running)try{Thread.sleep(delay)}catch(_:InterruptedException){break}
            if(!received)delay=(delay*2).coerceAtMost(30_000L)
        }
    }
    override fun close(){running=false;call?.cancel();thread.interrupt();runCatching{thread.join(1500)}}
}
