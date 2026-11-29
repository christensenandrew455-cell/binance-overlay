package com.decisionoverlay.checker

import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import android.util.AtomicFile
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Public historical market data only. No credentials or orders. */
internal class KalshiOvernightBacktest(private val checkpointDir:File?=null) {
    private val zone=ZoneId.of("America/New_York")
    private val hours=listOf(23)+(0..9).toList()
    private val http=OkHttpClient.Builder().callTimeout(45,TimeUnit.SECONDS).build()
    private var nextRequest=0L
    private data class Market(val ticker:String,val close:Long,val result:String,val archived:Boolean=false)
    private data class Hit(val minute:Int,val side:String,val won:Boolean)
    private class Stats {
        var eligible=0;var yes=0;var yw=0;var no=0;var nw=0
        val count get()=yes+no
        val wins get()=yw+nw
        fun add(h:Hit){if(h.side=="yes"){yes++;if(h.won)yw++}else{no++;if(h.won)nw++}}
        private fun pct(n:Int,d:Int)=if(d==0)"—" else String.format(Locale.US,"%.1f%%",100.0*n/d)
        fun line()="signals=$count/$eligible ("+pct(count,eligible)+") wins=$wins/$count ("+pct(wins,count)+") | YES $yw/$yes ("+pct(yw,yes)+") NO $nw/$no ("+pct(nw,no)+")"
    }
    private class Watch {
        private var prior:Int?=null
        private var priorAt:Long?=null
        private var anchor:Long?=null
        private var fired=false
        fun read(p:Int?,t:Long):Boolean {
            if(fired)return false
            if(p==null||p<=0||p>=10000){prior=null;priorAt=null;anchor=null;return false}
            val last=priorAt
            if(last!=null&&t-last>60){prior=null;anchor=null}
            if(anchor?.let{t-it>120}==true)anchor=null
            val old=prior
            val touch=(p==5000&&old!=5000)||(old!=null&&((old<5000&&p>5000)||(old>5000&&p<5000)))
            prior=p;priorAt=t
            if(anchor==null&&touch)anchor=t
            if(anchor!=null&&p>=6000){fired=true;return p<=6900}
            return false
        }
    }
    // Reuse successful settled candle downloads across interrupted runs.
    private fun checkpoint(path:String):AtomicFile? {
        if(!path.contains("/candlesticks?"))return null
        val dir=checkpointDir?:return null
        val key=MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
            .joinToString(""){String.format(Locale.US,"%02x",it.toInt() and 255)}
        return AtomicFile(File(dir,key+".json"))
    }
    private fun get(path:String,cancel:()->Boolean,progress:(String)->Unit):JSONObject{
        if(cancel())error("BACKTEST_CANCELLED")
        val saved=checkpoint(path)
        if(saved!=null){
            runCatching{JSONObject(String(saved.readFully(),Charsets.UTF_8))}.getOrNull()?.let{return it}
        }
        repeat(4){attempt->
            while(SystemClock.elapsedRealtime()<nextRequest){
                if(cancel())error("BACKTEST_CANCELLED")
                SystemClock.sleep(200)
            }
            if(cancel())error("BACKTEST_CANCELLED")
            val request=Request.Builder().url("https://external-api.kalshi.com/trade-api/v2"+path).build()
            try{
                http.newCall(request).execute().use{r->
                    nextRequest=SystemClock.elapsedRealtime()+1100
                    val body=r.body?.string().orEmpty()
                    if(r.isSuccessful){
                        val json=JSONObject(body)
                        if(saved!=null){
                            runCatching{
                                checkpointDir?.mkdirs()
                                val stream=saved.startWrite()
                                try{stream.write(body.toByteArray(Charsets.UTF_8));saved.finishWrite(stream)}
                                catch(e:Exception){saved.failWrite(stream);throw e}
                            }.onFailure{progress("Candle cache write failed; continuing")}
                        }
                        return json
                    }
                    val retryable=r.code==429||r.code==408||r.code in 500..599
                    if(!retryable)error("Kalshi HTTP "+r.code)
                    val delay=if(r.code==429)(r.header("Retry-After")?.toLongOrNull()?:60L).coerceIn(60L,3600L)
                        else (2L shl attempt)
                    nextRequest=SystemClock.elapsedRealtime()+delay*1000L
                    if(attempt==3)error("Kalshi HTTP "+r.code)
                    progress("Kalshi HTTP "+r.code+" • retry "+(attempt+2)+"/4 in "+delay+"s")
                }
            }catch(e:IOException){
                if(cancel())error("BACKTEST_CANCELLED")
                val delay=2L shl attempt
                nextRequest=SystemClock.elapsedRealtime()+delay*1000L
                if(attempt==3)throw e
                progress("Network timeout/error • retry "+(attempt+2)+"/4 in "+delay+"s")
            }
        }
        error("Request failed")
    }
    private fun marketList(start:Long,end:Long,cancel:()->Boolean,progress:(String)->Unit):List<Market>{
        val out=linkedMapOf<String,Market>()
        var cursor=""
        val seen=hashSetOf<String>()
        do{
            val q=if(cursor.isBlank())"" else "&cursor="+java.net.URLEncoder.encode(cursor,"UTF-8")
            val r=get("/markets?series_ticker=KXBTC15M&limit=100&min_close_ts=$start&max_close_ts="+(end+1)+q,cancel,progress)
            val a=r.getJSONArray("markets")
            for(i in 0 until a.length()){
                val m=a.getJSONObject(i);val ticker=m.optString("ticker")
                val close=runCatching{Instant.parse(m.getString("close_time")).epochSecond}.getOrNull()?:continue
                val result=m.optString("result").lowercase(Locale.US)
                if(ticker.startsWith("KXBTC15M-")&&close>start&&close<=end&&result in setOf("yes","no"))out[ticker]=Market(ticker,close,result)
            }
            cursor=r.optString("cursor")
            if(cursor.isNotBlank()&&!seen.add(cursor))error("Repeated market cursor")
        }while(cursor.isNotBlank())
        return out.values.sortedBy{it.close}
    }
    private fun archivedMarkets(start:Long,end:Long,cancel:()->Boolean,progress:(String)->Unit):List<Market>{
        val out=linkedMapOf<String,Market>()
        val seen=hashSetOf<String>()
        var cursor=""
        do{
            val q=if(cursor.isBlank())"" else "&cursor="+java.net.URLEncoder.encode(cursor,"UTF-8")
            val r=get("/historical/markets?series_ticker=KXBTC15M&limit=1000"+q,cancel,progress)
            val a=r.getJSONArray("markets")
            for(i in 0 until a.length()){
                val m=a.getJSONObject(i);val ticker=m.optString("ticker")
                val close=runCatching{Instant.parse(m.getString("close_time")).epochSecond}.getOrNull()?:continue
                val result=m.optString("result").lowercase(Locale.US)
                if(ticker.startsWith("KXBTC15M-")&&close>start&&close<=end&&result in setOf("yes","no"))
                    out[ticker]=Market(ticker,close,result,true)
            }
            progress("Reading archived market index • "+out.size+" matching markets")
            cursor=r.optString("cursor")
            if(cursor.isNotBlank()&&!seen.add(cursor))error("Repeated historical market cursor")
        }while(cursor.isNotBlank())
        return out.values.toList()
    }
    private fun price(c:JSONObject,field:String):Int? =
        c.optJSONObject(field)?.let{q->q.optString("close_dollars").toBigDecimalOrNull() ?: q.optString("close").toBigDecimalOrNull()}?.let{
            if(it>java.math.BigDecimal.ZERO&&it<java.math.BigDecimal.ONE)it.movePointRight(4).toInt() else null
        }
    fun run(cancel:()->Boolean,progress:(String)->Unit):String{
        val days=100
        val total=Stats()
        val hourStats=hours.associateWith{Stats()}
        val errors=mutableListOf<String>()
        var found=0;var scanned=0;var missing=0;var ambiguous=0;var completed=0;var expected=0
        var attempted=0;var failedQuotes=0;var stopped=false
        val now=Instant.now().atZone(zone)
        val last=if(now.hour>=10)now.toLocalDate() else now.toLocalDate().minusDays(1)
        val first=last.minusDays(days.toLong()-1)
        val rangeStart=first.minusDays(1).atTime(23,0).atZone(zone).toEpochSecond()
        val rangeEnd=last.atTime(10,0).atZone(zone).toEpochSecond()
        val cutoff=Instant.parse(get("/historical/cutoff",cancel,progress).getString("market_settled_ts")).epochSecond
        val archive=if(rangeStart<cutoff)archivedMarkets(rangeStart,rangeEnd,cancel,progress) else emptyList()
        for(d in 0 until days){
            val day=first.plusDays(d.toLong())
            val start=day.minusDays(1).atTime(23,0).atZone(zone).toEpochSecond()
            val end=day.atTime(10,0).atZone(zone).toEpochSecond()
            if(cancel()){stopped=true;break}
            attempted++
            expected+=((end-start)/900).toInt()
            var nightFailed=false
            try{
                progress("Night "+(d+1)+"/$days • $day • $scanned markets")
                val historical=archive.filter{it.close>start&&it.close<=end}
                val recent=if(end>=cutoff-86400L || historical.size<((end-start)/900).toInt()) marketList(start,end,cancel,progress) else emptyList()
                val markets=(recent+historical).associateBy{it.ticker}.values.sortedBy{it.close}
                found+=markets.size
                var idx=0
                while(idx<markets.size){
                    val group=markets.drop(idx).take(if(markets[idx].archived)1 else 12).takeWhile{it.archived==markets[idx].archived&&it.close-markets[idx].close<=165*60}
                    idx+=group.size
                    val from=group.first().close-900;val to=group.last().close
                    val tickers=group.joinToString(","){it.ticker}
                    val quotes=try{if(group.first().archived){
                        val m=group.first()
                        val r=get("/historical/markets/"+m.ticker+"/candlesticks?start_ts=$from&end_ts=$to&period_interval=1",cancel,progress)
                        mapOf(m.ticker to r)
                    }else{
                        val r=get("/markets/candlesticks?market_tickers=$tickers&start_ts=$from&end_ts=$to&period_interval=1",cancel,progress)
                        val rows=r.getJSONArray("markets")
                        (0 until rows.length()).map{rows.getJSONObject(it)}.associateBy{it.optString("market_ticker")}
                    }}catch(e:Exception){
                        if(cancel())throw e
                        nightFailed=true;failedQuotes+=group.size
                        errors.add("$day "+group.first().ticker+" ("+group.size+" markets): "+(e.message?:e.javaClass.simpleName).take(120))
                        progress("Night "+(d+1)+"/$days • failed batch recorded; continuing")
                        continue
                    }
                    for(m in group){
                        val cs=quotes[m.ticker]?.optJSONArray("candlesticks")
                        if(cs==null){missing++;continue}
                        val samples=sortedMapOf<Long,Pair<Int?,Int?>>()
                        for(i in 0 until cs.length()){
                            val c=cs.getJSONObject(i);val t=c.optLong("end_period_ts")
                            if(t<m.close-900||t>=m.close||(m.close-t)%60!=0L)continue
                            samples[t]=Pair(price(c,"yes_ask"),price(c,"yes_bid")?.let{10000-it})
                        }
                        // Require all 14 pre-expiry minute closes, excluding the optional opening sample.
                        if((1..14).any{minute->samples[m.close-minute*60L]?.let{it.first==null||it.second==null}!=false}){
                            missing++;continue
                        }
                        val hour=Instant.ofEpochSecond(m.close-900).atZone(zone).hour
                        val hs=hourStats[hour]?:continue
                        scanned++;total.eligible++;hs.eligible++
                        val y=Watch();val n=Watch();var firstHit:Hit?=null
                        for((t,pair) in samples){
                            val yes=y.read(pair.first,t);val no=n.read(pair.second,t)
                            if(yes&&no){ambiguous++;continue}
                            if(firstHit==null&&(yes||no)&&pair.first!=null&&pair.second!=null){
                                val side=if(yes)"yes" else "no"
                                firstHit=Hit(((m.close-t)/60).toInt(),side,m.result==side)
                            }
                        }
                        firstHit?.let{total.add(it);hs.add(it)}
                    }
                    progress("Night "+(d+1)+"/$days • $day • $scanned markets")
                }
                if(!nightFailed)completed++
            }catch(e:Exception){
                if(cancel()){stopped=true;break}
                errors.add("$day market list/scan: "+(e.message?:e.javaClass.simpleName).take(120))
                progress("Night "+(d+1)+"/$days • incomplete; continuing")
            }
        }
        return buildString{
            append("BTC 15-MIN OVERNIGHT BACKTEST\n11 PM–10 AM ET | $first through $last (night ending dates)\n")
            append("50c touch/cross → 60–69c within 120s | YES and NO | official settlement\n")
            append("One-minute ask close samples; NO ask = 1 minus YES bid. Not tick replay or verified fills.\n")
            append("Nights attempted: $attempted/$days | Nights without request errors: $completed/$days | Settled markets found: $found/$expected expected | Analyzed: $scanned | Missing quotes: $missing | Failed quote requests (markets): $failedQuotes | Ambiguous signals skipped: $ambiguous\n")
            if(stopped||completed<days||found!=expected||scanned!=found)append("PARTIAL COVERAGE: check missing markets, missing quotes and request errors.\n")
            append("\nFIRST SIGNAL PER MARKET\n"+total.line()+"\n")
            if(attempted==days&&completed==days&&scanned==expected)append(String.format(Locale.US,"Average signals/night: %.2f\n",total.count.toDouble()/days))
            append("\nBY HOUR ET (first signal per market)\n")
            for(h in hours)append(String.format(Locale.US,"%02d:00–%02d:00 ",h,(h+1)%24)+hourStats.getValue(h).line()+"\n")
            if(errors.isNotEmpty()){
                append("\nREQUEST ERRORS ("+errors.size+")\n")
                errors.take(100).forEach{append(it+"\n")}
                if(errors.size>100)append("Additional errors: "+(errors.size-100)+"\n")
            }
            append("\nHourly report only. Cached successful candle downloads are reusable for a later minute analysis. Missing data excluded, not counted as losses. No fees or fill model.")
        }
    }
}
