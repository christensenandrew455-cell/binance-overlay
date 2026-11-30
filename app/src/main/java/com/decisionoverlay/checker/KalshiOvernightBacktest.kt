package com.decisionoverlay.checker

import android.os.SystemClock
import android.util.AtomicFile
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Read-only BTCUSD candle scan through the Vercel Binance bridge. */
internal class KalshiOvernightBacktest(private val checkpointDir:File?=null) {
    private val zone=ZoneId.of("America/New_York")
    private val hours=listOf(23)+(0..9).toList()
    private val minute=60_000L
    private val http=OkHttpClient.Builder().callTimeout(40,TimeUnit.SECONDS).followRedirects(false).build()
    private class Stats {
        var expected=0;var eligible=0;var up=0;var upWins=0;var down=0;var downWins=0;var ties=0;var signalTies=0
        val hits get()=up+down
        val wins get()=upWins+downWins
        fun add(m:BtcOvernightBandMath.Market){
            eligible++
            if(m.tied)ties++
            val s=m.signal?:return
            if(m.tied)signalTies++
            if(s.side==1){up++;if(s.won)upWins++}else{down++;if(s.won)downWins++}
        }
        private fun pct(n:Int,d:Int)=if(d==0)"N/A" else String.format(Locale.US,"%.2f%%",100.0*n/d)
        fun line()="markets=$eligible/$expected | hit rate=$hits/$eligible ("+pct(hits,eligible)+") | win rate=$wins/$hits ("+pct(wins,hits)+") | UP hits=$up ("+pct(up,eligible)+") wins=$upWins/$up ("+pct(upWins,up)+") | DOWN hits=$down ("+pct(down,eligible)+") wins=$downWins/$down ("+pct(downWins,down)+") | ties=$ties signal ties=$signalTies"
    }
    private fun parse(body:String,from:Long,to:Long):Map<Long,BtcAcmMath.Candle>{
        val j=JSONObject(body)
        require(j.getString("source")=="Binance.US"&&j.getString("symbol")=="BTCUSD"&&j.getString("interval")=="1m")
        val rows=j.getJSONArray("candles")
        val map=linkedMapOf<Long,BtcAcmMath.Candle>()
        for(i in 0 until rows.length()){
            val a=rows.getJSONArray(i)
            val t=a.getLong(0)
            require(t in from until to && t%minute==0L && a.getLong(6)==t+minute-1)
            val c=BtcAcmMath.Candle(t,a.getDouble(1),a.getDouble(2),a.getDouble(3),a.getDouble(4),a.getDouble(5))
            require(c.valid()&&c.open in c.low..c.high&&c.close in c.low..c.high)
            require(map.put(t,c)==null){"Duplicate candle"}
        }
        return map
    }
    private fun load(from:Long,to:Long,cancel:()->Boolean,progress:(String)->Unit):Map<Long,BtcAcmMath.Candle>{
        val saved=checkpointDir?.let{AtomicFile(File(it,"btc-usd-$from-$to.json"))}
        if(saved!=null){
            val cached=runCatching{parse(String(saved.readFully(),Charsets.UTF_8),from,to)}.getOrNull()
            if(cached!=null&&cached.size.toLong()==(to-from)/minute)return cached
        }
        val request=Request.Builder().url("https://binance-overlay.vercel.app/api/binance-candles?start=$from&end=$to").build()
        repeat(4){attempt->
            if(cancel())error("BACKTEST_CANCELLED")
            var delay=2L shl attempt
            try{
                http.newCall(request).execute().use{r->
                    val body=r.body?.string().orEmpty()
                    if(r.isSuccessful){
                        val candles=parse(body,from,to)
                        if(saved!=null&&candles.size.toLong()==(to-from)/minute){
                            runCatching{
                                checkpointDir?.mkdirs()
                                val stream=saved.startWrite()
                                try{stream.write(body.toByteArray(Charsets.UTF_8));saved.finishWrite(stream)}
                                catch(e:Exception){saved.failWrite(stream);throw e}
                            }
                        }
                        return candles
                    }
                    val code=runCatching{JSONObject(body).optString("error")}.getOrDefault("")
                    if(r.code==429)delay=(r.header("Retry-After")?.toLongOrNull()?:60L).coerceIn(60L,3600L)
                    if(code=="BINANCE_API_KEY_NOT_CONFIGURED"||r.code in 400..499&&r.code!=429&&r.code!=408||attempt==3)
                        error("Binance bridge HTTP ${r.code} $code")
                }
            }catch(e:IOException){if(attempt==3)throw e}
            progress("Binance request retry ${attempt+2}/4 in ${delay}s")
            val until=SystemClock.elapsedRealtime()+delay*1000
            while(SystemClock.elapsedRealtime()<until){
                if(cancel())error("BACKTEST_CANCELLED")
                SystemClock.sleep(200)
            }
        }
        error("Binance request failed")
    }
    fun run(cancel:()->Boolean,progress:(String)->Unit):String{
        val days=100
        val now=Instant.now().atZone(zone)
        val last=if(now.hour>=10)now.toLocalDate() else now.toLocalDate().minusDays(1)
        val first=last.minusDays(99)
        val total=Stats()
        val hourly=hours.associateWith{Stats()}
        val errors=mutableListOf<String>()
        var complete=0;var attempted=0;var stopped=false
        val windows=(0 until days).map{d->
            val day=first.plusDays(d.toLong())
            Triple(day,day.minusDays(1).atTime(23,0).atZone(zone).toInstant().toEpochMilli(),
                day.atTime(10,0).atZone(zone).toInstant().toEpochMilli())
        }
        for((_,start,end) in windows)for(t in start until end step 15*minute){
            total.expected++
            hourly.getValue(Instant.ofEpochMilli(t).atZone(zone).hour).expected++
        }
        for((day,start,end) in windows){
            if(cancel()){stopped=true;break}
            attempted++
            val before=total.eligible
            try{
                progress("Night $attempted/$days • $day • ${total.eligible}/${total.expected} markets")
                // At most 780 candles including the repeated fall-back hour and warmup.
                val candles=load(start-60*minute,end,cancel,progress)
                for(t in start until end step 15*minute){
                    if(cancel()){stopped=true;break}
                    val m=BtcOvernightBandMath.analyze(candles,t)?:continue
                    total.add(m)
                    hourly.getValue(Instant.ofEpochMilli(t).atZone(zone).hour).add(m)
                }
                if(total.eligible-before==((end-start)/(15*minute)).toInt())complete++
                else errors.add("$day missing or invalid candle windows")
                if(stopped)break
            }catch(e:Exception){
                if(cancel()){stopped=true;break}
                val reason=(e.message?:e.javaClass.simpleName).take(150)
                errors.add("$day: $reason")
                if(reason.contains("BINANCE_API_KEY_NOT_CONFIGURED")||reason.contains("HTTP 404")||reason.contains("BINANCE_HTTP_401")||reason.contains("BINANCE_HTTP_403"))break
            }
        }
        return buildString{
            appendLine("BTCUSD 100-NIGHT BINANCE CHART BACKTEST")
            appendLine("11 PM–10 AM Eastern | $first through $last (night ending dates)")
            appendLine("Markets every 15 minutes; 15 one-minute candles per market plus 60 warmup candles.")
            appendLine("Target = (previous 1m high + low)/2. ACM = mean (high-low)/open of latest 60 completed candles; recalculate every minute.")
            appendLine("Center 50; signed +60/+70/+80/+90 and -60/-70/-80/-90. 90 distance = ACM × minutes remaining; 60 = one quarter of that distance.")
            appendLine("First observed center touch/cross → ±60 or beyond within 2 minutes; candle-close proxy, crossings dated conservatively at earlier sample. First signal per market only; no entry at expiry.")
            appendLine("Win = final candle close strictly on signaled side of target; signal ties counted as non-wins. Not actual Kalshi odds, fills or settlement; no intraminute sequencing.")
            appendLine("Nights attempted: $attempted/$days | Fully analyzed: $complete/$days | Missing markets: ${total.expected-total.eligible}")
            if(stopped||complete!=days||total.eligible!=total.expected)appendLine("PARTIAL COVERAGE: missing markets excluded from hit rate; no invented data.")
            appendLine("\nTOTAL "+total.line())
            appendLine("\nBY HOUR ET (market opening hour; repeated DST hour included)")
            for(h in hours)appendLine(String.format(Locale.US,"%02d:00–%02d:00 ",h,(h+1)%24)+hourly.getValue(h).line())
            if(errors.isNotEmpty()){appendLine("\nDATA ERRORS");errors.forEach{appendLine(it)}}
        }
    }
}
