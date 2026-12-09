package com.decisionoverlay.checker

import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicReference

internal object KalshiHistoryAuth {
    private const val URL="https://binance-overlay.vercel.app/api/kalshi"
    private val client=OkHttpClient.Builder().callTimeout(35,TimeUnit.SECONDS).followRedirects(false).build()
    @Volatile private var token:String?=null
    @Volatile private var expiresAt:Long=0L
    @Synchronized fun clear(){token=null;expiresAt=0L}
    private fun post(payload:JSONObject,bearer:String?=null):Request {
        val b=Request.Builder().url(URL).post(payload.toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
        if(bearer!=null)b.header("Authorization","Bearer $bearer")
        return b.build()
    }
    @Synchronized fun authorize(){
        clear()
        val session=client.newCall(post(JSONObject().put("action","history_session"))).execute().use{r->
            if(!r.isSuccessful)error("HISTORY_AUTH_HTTP_"+r.code)
            JSONObject(r.body?.string().orEmpty())
        }
        val t=session.getString("sessionToken")
        val expiry=session.getLong("expiresAt")
        require(t.length in 60..2048&&expiry>System.currentTimeMillis()+60_000L){"INVALID_HISTORY_SESSION"}
        token=t
        expiresAt=expiry
    }
    @Synchronized fun request(path:String):Request {
        if(token!=null&&System.currentTimeMillis()>=expiresAt-60_000L)authorize()
        val t=token?:error("HISTORY_AUTH_REQUIRED")
        return post(JSONObject().put("action","history_get").put("path",path),t)
    }
}

internal object BtcRawHistory {
    const val SERIES="KXBTC15M"
    const val TITLE="BTC 100-day raw Kalshi history (UTC)"
    fun closes(now:Instant):LongRange {
        val end=now.truncatedTo(java.time.temporal.ChronoUnit.DAYS).epochSecond
        return (end-100L*86400+900)..end
    }
}

internal object MultiCoinRawHistory {
    // Internal export selector, never sent to Kalshi as a series ticker.
    const val SELECTOR="ETH_SOL_XRP_RAW"
    const val TITLE="ETH/SOL/XRP 100-day raw Kalshi history (UTC)"
    val SERIES=listOf("KXETH15M","KXSOL15M","KXXRP15M")
    fun closes(now:Instant):LongRange = BtcRawHistory.closes(now)
}

internal object BtcHundredDaySeconds {
    /** 100 complete UTC days, 96 fifteen-minute markets per day. */
    fun closes(now:Instant):LongRange {
        val midnight=now.truncatedTo(java.time.temporal.ChronoUnit.DAYS).epochSecond
        return (midnight-100L*86400L+900L)..midnight
    }
}

internal object TenDayCoins {
    fun closes(now:Instant):LongRange {
        val midnight=now.truncatedTo(java.time.temporal.ChronoUnit.DAYS).epochSecond
        return (midnight-10*86400+900)..midnight
    }

    fun series(catalog:JSONArray):List<String> {
        val contests=setOf("KXCRYPTOCOMP15M","KXCRYPTOLEAD15M")
        return (0 until catalog.length()).map { catalog.getJSONObject(it).getString("ticker") }
            .filter { it.matches(Regex("KX[A-Z0-9]{1,16}15M")) && it !in contests }
            .distinct().sorted().also { require(it.isNotEmpty()) { "No 15-minute coin series returned" } }
    }
}

/** Limits are based on requested window * tickers, not the number of returned candles. */
internal object KalshiHistoryBatchPlan {
    data class Item(val ticker:String,val close:Long)
    fun path(items:List<Item>):String {
        require(items.isNotEmpty())
        val first=items.minOf{it.close};val last=items.maxOf{it.close}
        return "/markets/candlesticks?market_tickers="+items.joinToString(","){it.ticker}+
            "&start_ts=${first-900}&end_ts=$last&period_interval=1"
    }
    fun batches(items:List<Item>):List<List<Item>> {
        val result=mutableListOf<List<Item>>()
        var current=mutableListOf<Item>()
        for(item in items.sortedWith(compareBy<Item>{it.close}.thenBy{it.ticker})){
            val next=current+item
            val span=(item.close-next.first().close+900)/60
            if(current.isNotEmpty()&&(next.size>100||span*next.size>10000||path(next).length>5800)){
                result+=current
                current=mutableListOf()
            }
            current.add(item)
        }
        if(current.isNotEmpty())result+=current
        return result
    }
}
internal class KalshiRawHistoryExport {
    private val http=OkHttpClient.Builder().callTimeout(30,TimeUnit.SECONDS).followRedirects(false).build()
    private data class Market(val ticker:String,val close:Long,val result:String,val archived:Boolean,val settlementEpoch:Long?,val raw:JSONObject)
    private companion object {
        const val MIN_SPACING=100L
        const val MAX_SPACING=4000L
        val gate=Any()
        var nextRequest=0L
        var spacing=250L
        var successes=0
        var blockedUntil=0L
        fun acquire(cancel:()->Boolean){
            while(true){
                if(cancel()||Thread.currentThread().isInterrupted)error("BACKTEST_CANCELLED")
                val wait=synchronized(gate){
                    val now=SystemClock.elapsedRealtime()
                    if(now>=nextRequest){nextRequest=now+spacing;0L}
                    else nextRequest-now
                }
                if(wait==0L)return
                Thread.sleep(minOf(wait,50L))
            }
        }
        fun success(){
            synchronized(gate){
                if(SystemClock.elapsedRealtime()<blockedUntil)return
                successes++
                if(successes>=32){
                    spacing=(spacing*4/5).coerceAtLeast(MIN_SPACING)
                    successes=0
                }
            }
        }
        fun defer(ms:Long,rateLimited:Boolean){
            synchronized(gate){
                val now=SystemClock.elapsedRealtime()
                if(rateLimited){
                    // In-flight requests can all get 429 together. Reduce once per cooldown.
                    if(now>=blockedUntil)spacing=(spacing*2).coerceAtMost(MAX_SPACING)
                    successes=0
                    blockedUntil=maxOf(blockedUntil,now+ms)
                }
                nextRequest=maxOf(nextRequest,now+ms)
            }
        }
    }
    private fun get(path:String,cancel:()->Boolean,progress:(String)->Unit):JSONObject{
        repeat(4){attempt->
            acquire(cancel)
            try{
                val request=KalshiHistoryAuth.request(path)
                http.newCall(request).execute().use{r->
                    if(r.isSuccessful){
                        val data=JSONObject(r.body?.string().orEmpty())
                        success()
                        return data
                    }
                    if(r.code in listOf(401,403))error("HISTORY_AUTH_EXPIRED")
                    if(r.code!=429&&r.code !in 500..599&&r.code!=408)error("Kalshi HTTP "+r.code)
                    val retry=if(r.code==429){
                        val header=r.header("Retry-After")
                        val delay=header?.toLongOrNull() ?: header?.let{
                            runCatching{java.time.ZonedDateTime.parse(it,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()-Instant.now().epochSecond}.getOrNull()
                        }
                        (delay ?: (2L shl attempt)).coerceAtLeast(2L)
                    } else (2L shl attempt)
                    defer(retry.coerceAtMost(Long.MAX_VALUE/2000)*1000,r.code==429)
                    if(attempt==3)error("Kalshi HTTP "+r.code)
                    progress("Kalshi retry ${attempt+2}/4 in ${retry}s")
                }
            }catch(e:IOException){if(attempt==3)throw e;defer((2L shl attempt)*1000,false)}
        }
        error("Kalshi request failed")
    }
    private fun list(series:String,path:String,archived:Boolean,first:Long,last:Long,cancel:()->Boolean,progress:(String)->Unit,allowUnsettled:Boolean=false,compact:Boolean=false):List<Market>{
        val result=linkedMapOf<String,Market>()
        val seen=hashSetOf<String>()
        var cursor=""
        do{
            val suffix=if(cursor.isBlank())"" else "&cursor="+java.net.URLEncoder.encode(cursor,"UTF-8")
            val r=get(path+suffix,cancel,progress)
            val a=r.getJSONArray("markets")
            for(i in 0 until a.length()){
                val m=a.getJSONObject(i);val ticker=m.optString("ticker")
                val close=runCatching{Instant.parse(m.getString("close_time")).epochSecond}.getOrNull()?:continue
                val side=m.optString("result").lowercase(Locale.US)
                if(close in first..last&&ticker.matches(Regex(Regex.escape(series)+"-[A-Z0-9-]+"))&&(allowUnsettled||side in setOf("yes","no"))){
                    val raw=if(compact)JSONObject().put("floor_strike",m.opt("floor_strike")?:JSONObject.NULL).put("expiration_value",m.opt("expiration_value")?:JSONObject.NULL) else m
                    result[ticker]=Market(ticker,close,side,archived,runCatching{Instant.parse(m.getString("settlement_ts")).epochSecond}.getOrNull()?.takeIf{it>=close},raw)
                }
            }
            cursor=r.optString("cursor")
            if(cursor.isNotBlank()&&!seen.add(cursor))error("Repeated market cursor")
            // The caller reports completed coin indexes, not individual cursor pages.
        }while(cursor.isNotBlank())
        return result.values.toList()
    }
    internal fun quote(c:JSONObject,field:String,key:String,archived:Boolean=false):Double?{
        val obj=c.optJSONObject(field)?:return null
        // Explicit units: dollars in modern schema, integer cents in legacy schema.
        val p=obj.optString(key+"_dollars").toBigDecimalOrNull()?.movePointRight(2)
            ?:obj.optString(key).toBigDecimalOrNull()?.let{v->
                // Archived API documents unsuffixed fixed-point dollar strings; legacy numeric fields are cents.
                if(archived && obj.opt(key) is String && obj.optString(key).contains("."))v.movePointRight(2) else v
            }
        return p?.toDouble()?.takeIf{it.isFinite()&&it in 0.0..100.0}
    }

    internal fun minuteQuotes(candles:org.json.JSONArray,close:Long,archived:Boolean):Map<Int,Pair<Double,Double>> {
        val quotes=mutableMapOf<Int,Pair<Double,Double>>()
        val conflicts=mutableSetOf<Int>()
        for(i in 0 until candles.length()){
            val candle=candles.getJSONObject(i)
            val delta=close-candle.optLong("end_period_ts",-1)
            if(delta !in 60L..840L || delta%60!=0L)continue
            val left=(delta/60).toInt()
            val bid=quote(candle,"yes_bid","close",archived)?:continue
            val ask=quote(candle,"yes_ask","close",archived)?:continue
            if(bid>ask)continue
            val pair=bid to ask
            val previous=quotes.put(left,pair)
            if(previous!=null && previous!=pair)conflicts.add(left)
        }
        conflicts.forEach{quotes.remove(it)}
        return quotes
    }

    private data class Indexed(val series:String,val selected:List<Market>,val missing:List<Long>)
    private data class Row(val series:String,val close:Long,val market:Market?,val quotes:Map<Int,Pair<Double,Double>>,val candles:JSONArray=JSONArray()){
        val complete get()=market!=null&&quotes.size==14
        fun csv(raw:Boolean):String {
            val m=market
            val status=if(m==null)"MISSING_MARKET" else if(complete)"COMPLETE" else "MISSING_OR_INCOMPLETE"
            val base=(listOf(series,close,m?.settlementEpoch,m?.result,status)+
                (14 downTo 1).flatMap{listOf(quotes[it]?.first,quotes[it]?.second)})
                .joinToString(","){it?.toString().orEmpty()}
            if(!raw)return base
            fun csvCell(value:String)="\""+value.replace("\"","\"\"")+"\""
            return base+","+listOf(m?.ticker.orEmpty(),m?.raw?.toString().orEmpty(),candles.toString()).joinToString(","){csvCell(it)}
        }
    }
    private data class Job(val path:String,val markets:List<Market>,val archived:Boolean)
    private fun index(series:String,first:Long,last:Long,cutoff:Long,allCoins:Boolean,
                      cancel:()->Boolean,progress:(String)->Unit,allowUnsettled:Boolean=false,compact:Boolean=false):Indexed {
        val query="series_ticker=$series&limit=1000"
        val markets=list(series,"/markets?$query&min_close_ts=${first-1}&max_close_ts=${last+1}",false,first,last,cancel,progress,allowUnsettled,compact).toMutableList()
        if(first<=cutoff)markets+=list(series,"/historical/markets?$query",true,first,last,cancel,progress,compact=compact)
        val selected=markets.distinctBy{it.ticker}.sortedBy{it.close}
        val byClose=selected.groupBy{it.close}
        if(allCoins)require(byClose.all{(close,rows)->close%900L==0L&&rows.size==1}){"Ambiguous 15-minute market schedule for $series"}
        val missing=if(allCoins)(first..last step 900L).filter{it !in byClose} else emptyList()
        return Indexed(series,selected,missing)
    }
    // Batch requests span multiple markets; retain only this market's own 15-minute window.
    internal fun rawWindow(candles:JSONArray,close:Long):JSONArray {
        val result=JSONArray()
        for(i in 0 until candles.length()){
            val candle=candles.getJSONObject(i)
            val end=candle.optLong("end_period_ts",-1)
            if(end in (close-900)..close)result.put(candle)
        }
        return result
    }
    private fun download(job:Job,cancel:()->Boolean,progress:(String)->Unit):List<Row>{
        val data=get(job.path,cancel,progress)
        if(job.archived){
            val m=job.markets.single()
            require(data.optString("ticker")==m.ticker){"Unexpected historical market ticker"}
            val candles=data.getJSONArray("candlesticks")
            return listOf(Row(m.ticker.substringBefore("-"),m.close,m,minuteQuotes(candles,m.close,true),rawWindow(candles,m.close)))
        }
        val expected=job.markets.associateBy{it.ticker}
        val batch=mutableMapOf<String,JSONArray>()
        val entries=data.getJSONArray("markets")
        for(i in 0 until entries.length()){
            val entry=entries.getJSONObject(i)
            val ticker=entry.getString("market_ticker")
            require(ticker in expected&&batch.put(ticker,entry.getJSONArray("candlesticks"))==null){"Unexpected or duplicate batch market"}
        }
        return job.markets.map{m->
            val candles=batch[m.ticker]?:JSONArray()
            Row(m.ticker.substringBefore("-"),m.close,m,minuteQuotes(candles,m.close,false),rawWindow(candles,m.close))
        }
    }
    fun export(series:String?,first:Long,last:Long,destination:File,cancel:()->Boolean,research:Boolean=false,progress:(String)->Unit):String {
        val indexFlow=!research&&series==KalshiIndexVolumeHistory.SELECTOR
        val recentReplay=!research&&series==KalshiRecentBacktest.SELECTOR
        val replayRows=mutableListOf<KalshiRecentBacktest.Result>()
        val multiRaw=!research&&series==MultiCoinRawHistory.SELECTOR
        val btcRaw=!research&&series==BtcRawHistory.SERIES
        val raw=btcRaw||multiRaw||recentReplay
        val coins=if(indexFlow)KalshiIndexVolumeHistory.SERIES else if(research)KalshiPatternCatalog.monitoredCoins.sorted().map{"KX${it}15M"}
            else if(recentReplay)KalshiRecentBacktest.SERIES
            else if(multiRaw)MultiCoinRawHistory.SERIES
            else if(series==null)TenDayCoins.series(get("/series?category=Crypto",cancel,progress).getJSONArray("series")) else listOf(series)
        val cutoff=Instant.parse(get("/historical/cutoff",cancel,progress).getString("market_settled_ts")).epochSecond
        // Shared rate gate remains in get(); concurrency hides network latency, not rate limits.
        val pool=Executors.newFixedThreadPool(6)
        val aborted=java.util.concurrent.atomic.AtomicBoolean(false)
        val stopped={cancel()||aborted.get()||Thread.currentThread().isInterrupted}
        try{
            val indexes=ExecutorCompletionService<Indexed>(pool)
            val lastRetry=AtomicReference<String?>(null)
            val retryNotice:(String)->Unit={lastRetry.set(it)}
            fun <T> awaitResult(future:java.util.concurrent.Future<T>):T =
                try{future.get()}catch(e:ExecutionException){throw (e.cause?:e)}
            progress("Finding markets: 0/${coins.size} coins")
            for(coin in coins)indexes.submit(Callable{
                index(coin,first,last,cutoff,series==null||raw||indexFlow,stopped,retryNotice,recentReplay,compact=indexFlow)
            })
            val all=mutableListOf<Indexed>()
            while(all.size<coins.size){
                if(stopped())error("BACKTEST_CANCELLED")
                val future=indexes.poll(1,TimeUnit.SECONDS)
                if(future!=null){
                    all+=awaitResult(future)
                    lastRetry.set(null)
                }
                val retry=lastRetry.get()?.let{"\nLast retry: $it"}.orEmpty()
                progress("Finding markets: ${all.size}/${coins.size} coins • ${all.sumOf{it.selected.size}} found"+retry)
            }
            if(indexFlow){
                val inputs=all.flatMap{index->index.selected.map{m->
                    KalshiIndexVolumeHistory.Market(index.series,m.ticker,m.close,m.result,m.raw.optDouble("floor_strike",Double.NaN),m.raw.optDouble("expiration_value",Double.NaN))
                }+index.missing.map{close->KalshiIndexVolumeHistory.Market(index.series,"",close,"",Double.NaN,Double.NaN)}}
                return KalshiIndexVolumeHistory.export(inputs,first,last,destination,stopped,progress)
            }
            val markets=all.flatMap{it.selected}
            val recent=markets.filterNot{it.archived}
            val byTicker=recent.associateBy{it.ticker}
            require(byTicker.size==recent.size){"Duplicate market ticker"}
            val jobs=KalshiHistoryBatchPlan.batches(recent.map{KalshiHistoryBatchPlan.Item(it.ticker,it.close)}).map{
                Job(KalshiHistoryBatchPlan.path(it),it.map{item->byTicker.getValue(item.ticker)},false)
            }+markets.filter{it.archived}.sortedBy{it.close}.map{m->
                Job("/historical/markets/${m.ticker}/candlesticks?start_ts=${m.close-900}&end_ts=${m.close}&period_interval=1",listOf(m),true)
            }
            val total=markets.size+all.sumOf{it.missing.size}
            val completeByCoin=mutableMapOf<String,Int>()
            val incompleteByCoin=mutableMapOf<String,Int>()
            var processed=0;var complete=0;var incomplete=0;var missing=0
            var lastUpdate=0L
            fun update(force:Boolean=false){
                val now=SystemClock.elapsedRealtime()
                if(force||now-lastUpdate>=1000){
                    lastUpdate=now
                    val pct=if(total==0)100 else processed*100L/total
                    val retry=lastRetry.get()?.let{"\nLast retry: $it"}.orEmpty()
                    progress("Markets: $processed/$total ($pct%)\nComplete: $complete | Incomplete: $incomplete | Missing: $missing"+retry)
                }
            }
            destination.bufferedWriter().use{out->
                out.appendLine((listOf("series","market_close_epoch","settlement_epoch","official_result","status")+
                    (14 downTo 1).flatMap{listOf("yes_bid_${it}_c","yes_ask_${it}_c")}+
                    (if(raw)listOf("market_ticker","raw_market_json","raw_candlesticks_json") else emptyList())).joinToString(","))
                for(i in all)for(close in i.missing){
                    if(stopped())error("BACKTEST_CANCELLED")
                    out.appendLine(Row(i.series,close,null,emptyMap()).csv(raw))
                    missing++;processed++
                }
                update(true)
                val queue=ExecutorCompletionService<List<Row>>(pool)
                val pending=jobs.iterator()
                var inflight=0
                fun submit(){
                    if(pending.hasNext()){
                        val job=pending.next()
                        queue.submit(Callable{download(job,stopped,retryNotice)})
                        inflight++
                    }
                }
                repeat(6){submit()}
                while(inflight>0){
                    if(stopped())error("BACKTEST_CANCELLED")
                    val future=queue.poll(250,TimeUnit.MILLISECONDS)
                    if(future==null){update();continue}
                    val rows=awaitResult(future)
                    lastRetry.set(null)
                    inflight--
                    for(row in rows){
                        out.appendLine(row.csv(raw))
                        if(recentReplay)replayRows+=KalshiRecentBacktest.evaluate(row.series,row.close,row.candles,row.market?.archived==true,::quote)
                        processed++
                        if(row.complete){
                            complete++;completeByCoin[row.series]=(completeByCoin[row.series]?:0)+1
                        }else{
                            incomplete++;incompleteByCoin[row.series]=(incompleteByCoin[row.series]?:0)+1
                        }
                    }
                    update()
                    submit()
                }
                check(processed==total){"HISTORY_COUNT_MISMATCH"}
                update(true)
            }
            if(recentReplay)return KalshiRecentBacktest.report(first,last,replayRows)
            return (if(raw)(if(multiRaw)MultiCoinRawHistory.TITLE else BtcRawHistory.TITLE)+"\nExpected scheduled markets: $total\nRaw market and one-minute candle JSON included; COMPLETE means all 14 interior bid/ask closes, not tick-level coverage.\n" else "")+"Market closes: ${Instant.ofEpochSecond(first)} through ${Instant.ofEpochSecond(last)}\n"+
                coins.joinToString("\n"){coin->
                    val i=all.single{it.series==coin}
                    "$coin • ${completeByCoin[coin]?:0} complete, ${incompleteByCoin[coin]?:0} incomplete, ${i.missing.size} missing"
                }
        }finally{
            aborted.set(true)
            pool.shutdownNow()
            // Stop all requests before the service clears/renews its history token.
            pool.awaitTermination(60,TimeUnit.SECONDS)
        }
    }
}
