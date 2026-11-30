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
    private val slots=0 until 96
    private val minute=60_000L
    private val http=OkHttpClient.Builder().callTimeout(40,TimeUnit.SECONDS).followRedirects(false).build()
    internal class Stats {
        var expected=0;var eligible=0;var up=0;var upWins=0;var down=0;var downWins=0;var ties=0;var signalTies=0
        val hits get()=up+down
        val wins get()=upWins+downWins
        fun add(m:BtcOvernightBandMath.Market,onlyMinute:Int?=null){
            eligible++
            if(m.tied)ties++
            val s=m.signal?:return
            if(onlyMinute!=null&&s.minutesLeft!=onlyMinute)return
            if(m.tied)signalTies++
            if(s.side==1){up++;if(s.won)upWins++}else{down++;if(s.won)downWins++}
        }
        private fun pct(n:Int,d:Int)=if(d==0)"N/A" else String.format(Locale.US,"%.2f%%",100.0*n/d)
        fun line()="markets=$eligible/$expected | hit rate=$hits/$eligible ("+pct(hits,eligible)+") | win rate=$wins/$hits ("+pct(wins,hits)+") | UP hits=$up ("+pct(up,eligible)+") wins=$upWins/$up ("+pct(upWins,up)+") | DOWN hits=$down ("+pct(down,eligible)+") wins=$downWins/$down ("+pct(downWins,down)+") | ties=$ties signal ties=$signalTies"
    }
    internal companion object {
        fun slot(t:Long):Int {
            val local=Instant.ofEpochMilli(t).atZone(ZoneId.of("America/New_York"))
            return local.hour*4+local.minute/15
        }
    }
    private fun slotName(slot:Int):String=String.format(Locale.US,"%02d:%02d",slot/4,(slot%4)*15)
    private fun parse(body:String,from:Long,to:Long):Map<Long,BtcAcmMath.Candle>{
        val j=JSONObject(body)
        require(j.getString("source")=="Binance.US"&&j.getString("symbol")=="BTCUSD"&&j.getString("interval")=="1m")
        val rows=j.getJSONArray("candles")
        val map=linkedMapOf<Long,BtcAcmMath.Candle>()
        for(i in 0 until rows.length()){
            val a=rows.getJSONArray(i)
            // A bad candle must invalidate only windows relying on that candle, not an entire batch.
            val t=a.optLong(0,Long.MIN_VALUE)
            if(t !in from until to || t%minute!=0L || a.optLong(6)!=t+minute-1)continue
            val c=BtcAcmMath.Candle(t,a.optDouble(1),a.optDouble(2),a.optDouble(3),a.optDouble(4),a.optDouble(5))
            if(!c.valid()||c.open !in c.low..c.high||c.close !in c.low..c.high)continue
            val existing=map[t]
            if(existing!=null && existing!=c)error("Conflicting duplicate candle at $t")
            map[t]=c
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
        val last=now.toLocalDate().minusDays(1)
        val first=last.minusDays(99)
        val total=Stats()
        val quarterly=slots.associateWith{Stats()}
        val byMinute=slots.associateWith{(1..14).associateWith{Stats()}}
        val errors=mutableListOf<String>()
        var complete=0;var attempted=0;var stopped=false
        val windows=(0 until days).map{d->
            val day=first.plusDays(d.toLong())
            Triple(day,day.atStartOfDay(zone).toInstant().toEpochMilli(),
                day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
        }
        for((_,start,end) in windows)for(t in start until end step 15*minute){
            total.expected++
            val q=slot(t)
            quarterly.getValue(q).expected++
            byMinute.getValue(q).values.forEach{it.expected++}
        }
        val daily=linkedMapOf<java.time.LocalDate,BtcDailyConsistency.Day>()
        for((day,start,end) in windows){
            if(cancel()){stopped=true;break}
            attempted++
            val before=total.eligible
            val hits=mutableListOf<BtcDailyConsistency.Hit>()
            try{
                // Two market-aligned batches per ordinary day. Each has 60 warmup
                // candles; a failed batch does not discard the other half.
                var batchStart=start
                while(batchStart<end){
                    if(cancel()){stopped=true;break}
                    val batchEnd=minOf(end,batchStart+12*60*minute)
                    progress("Day $attempted/$days • $day • ${slotName(slot(batchStart))} ET • ${total.eligible}/${total.expected} markets")
                    val candles=try{
                        load(batchStart-60*minute,batchEnd,cancel,progress)
                    }catch(e:Exception){
                        if(cancel())throw e
                        val reason=(e.message?:e.javaClass.simpleName).take(150)
                        if(reason.contains("BINANCE_API_KEY_NOT_CONFIGURED")||reason.contains("HTTP 404")||reason.contains("BINANCE_HTTP_401")||reason.contains("BINANCE_HTTP_403"))throw e
                        errors.add("$day ${slotName(slot(batchStart))}: $reason")
                        batchStart=batchEnd
                        continue
                    }
                    for(t in batchStart until batchEnd step 15*minute){
                        if(cancel()){stopped=true;break}
                        val m=BtcOvernightBandMath.analyze(candles,t)?:continue
                        total.add(m)
                        val q=slot(t)
                        m.signal?.let{hit->hits.add(BtcDailyConsistency.Hit(BtcDailyConsistency.Key(q,hit.minutesLeft),hit.won,t+(15-hit.minutesLeft)*minute))}
                        quarterly.getValue(q).add(m)
                        for((left,stats) in byMinute.getValue(q)){
                            stats.add(m,left)
                        }
                    }
                    if(stopped)break
                    batchStart=batchEnd
                }
                if(total.eligible-before==((end-start)/(15*minute)).toInt())complete++
                else errors.add("$day missing or invalid candle windows")
                if(stopped)break
            }catch(e:Exception){
                if(cancel()){stopped=true;break}
                val reason=(e.message?:e.javaClass.simpleName).take(150)
                errors.add("$day: $reason")
                if(reason.contains("BINANCE_API_KEY_NOT_CONFIGURED")||reason.contains("HTTP 404")||reason.contains("BINANCE_HTTP_401")||reason.contains("BINANCE_HTTP_403"))break
            }finally{
                daily[day]=BtcDailyConsistency.Day(day,total.eligible-before==((end-start)/(15*minute)).toInt(),hits.toList())
            }
        }
        val allDays=windows.map{(day,_,_)->daily[day]?:BtcDailyConsistency.Day(day,false,emptyList())}
        return buildString{
            appendLine("BTCUSD 100-DAY BINANCE QUARTER-MINUTE BACKTEST")
            appendLine("24 hours Eastern | $first through $last (100 complete local calendar days)")
            appendLine("Markets every 15 minutes; 15 one-minute candles per market plus 60 warmup candles.")
            appendLine("Target = (previous 1m high + low)/2. ACM = mean (high-low)/open of latest 60 completed candles; recalculate every minute.")
            appendLine("Center 50; signed +60/+70/+80/+90 and -60/-70/-80/-90. 90 distance = ACM × minutes remaining; 60 = one quarter of that distance.")
            appendLine("First observed center touch/cross → ±60 or beyond within 2 minutes; candle-close proxy, crossings dated conservatively at earlier sample. First signal per market only; no entry at expiry.")
            appendLine("Win = final candle close strictly on signaled side of target; signal ties counted as non-wins. Not actual Kalshi odds, fills or settlement; no intraminute sequencing.")
            appendLine("Days attempted: $attempted/$days | Fully analyzed: $complete/$days | Missing markets: ${total.expected-total.eligible}")
            if(stopped||complete!=days||total.eligible!=total.expected)appendLine("PARTIAL COVERAGE: missing markets excluded from hit rate; no invented data.")
            appendLine("\nTOTAL "+total.line())
            appendLine()
            appendLine("QUALIFYING EXACT MARKET-MINUTE TIMINGS — historical win rate >=80%")
            appendLine("All 24 hours Eastern; each row is one exact quarter-hour market start and exact minutes remaining. No hourly grouping, no minimum hit rate. First signal per market only. Selected on this same dataset; not independently validated.")
            var qualifyingKeys=0
            var qualifyingHits=0
            var qualifyingWins=0
            val allowed=mutableSetOf<BtcDailyConsistency.Key>()
            for(q in slots){
                val qualifying=byMinute.getValue(q).entries.filter{(_,stats)->stats.hits>0&&stats.wins*5>=stats.hits*4}.sortedByDescending{it.key}
                if(qualifying.isEmpty())continue
                appendLine("\n${slotName(q)} MARKET (ET)")
                for((left,stats) in qualifying){
                    qualifyingKeys++
                    qualifyingHits+=stats.hits
                    qualifyingWins+=stats.wins
                    allowed.add(BtcDailyConsistency.Key(q,left))
                    appendLine("$left mins left | "+stats.line())
                }
            }
            appendLine("\nQUALIFYING TOTAL: $qualifyingKeys exact timings | $qualifyingHits signals | $qualifyingWins wins | "+
                "win rate="+(if(qualifyingHits==0)"N/A" else String.format(Locale.US,"%.2f%%",100.0*qualifyingWins/qualifyingHits))+
                " | observed signals per requested day="+String.format(Locale.US,"%.2f",qualifyingHits.toDouble()/days))
            val selectedDaily=BtcDailyConsistency.summarize(allDays,allowed)
            appendLine("DAILY FREQUENCY (same-data selected timings; complete days only)")
            appendLine(BtcDailyConsistency.frequencyLine(selectedDaily))
            appendLine("Days reaching 40 signals: ${selectedDaily.daysAtLeast(40)}/${selectedDaily.complete.size} complete days")
            for(row in selectedDaily.rows){
                appendLine("${row.day.date} | ${if(row.day.complete)"complete" else "INCOMPLETE"} | signals=${row.hits.size} | wins=${row.hits.count{it.won}}")
            }
            appendLine("40/day is a research target, not a forced quota. Below-threshold timings are excluded even if frequency is below target.")
            // Keep the complete raw table below for audit, but omit the grouped timing research from this report.
            appendLine("\nBY 15-MINUTE MARKET START AND EXACT SIGNAL MINUTE (ET)")
            appendLine("Hit rate = signals at this exact minute / all analyzed markets for this start time. Win rate = wins / signals at this minute. Only first signal per market; later signals are not counted. No direction filtering. Repeated DST hour included.")
            appendLine("15 minutes left is not observable as a completed in-market signal; N/A, not a measured 0%.")
            for(q in slots){
                appendLine("\n${slotName(q)} MARKET (ET) • "+quarterly.getValue(q).line())
                appendLine("15 mins left | hit rate=N/A | win rate=N/A (market just opened)")
                for(left in 14 downTo 1)appendLine("$left mins left | "+byMinute.getValue(q).getValue(left).line())
            }
            if(errors.isNotEmpty()){appendLine("\nDATA ERRORS");errors.forEach{appendLine(it)}}
        }
    }
}
