package com.decisionoverlay.checker

import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.Writer
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit

internal object KalshiHistoryAuth {
    private const val URL="https://binance-overlay.vercel.app/api/kalshi"
    private val client=OkHttpClient.Builder().callTimeout(35,TimeUnit.SECONDS).followRedirects(false).build()
    @Volatile private var token:String?=null
    @Volatile private var expiresAt:Long=0L
    fun clear(){token=null;expiresAt=0L}
    private fun post(payload:JSONObject,bearer:String?=null):Request {
        val b=Request.Builder().url(URL).post(payload.toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
        if(bearer!=null)b.header("Authorization","Bearer $bearer")
        return b.build()
    }
    fun authorize(){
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
    fun request(path:String):Request {
        if(token!=null&&System.currentTimeMillis()>=expiresAt-60_000L)authorize()
        val t=token?:error("HISTORY_AUTH_REQUIRED")
        return post(JSONObject().put("action","history_get").put("path",path),t)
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

internal class KalshiRawHistoryExport {
    private val http=OkHttpClient.Builder().callTimeout(30,TimeUnit.SECONDS).followRedirects(false).build()
    private data class Market(val ticker:String,val close:Long,val result:String,val archived:Boolean,val settlementEpoch:Long?)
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
    private fun list(series:String,path:String,archived:Boolean,first:Long,last:Long,cancel:()->Boolean,progress:(String)->Unit):List<Market>{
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
                if(close in first..last&&ticker.matches(Regex(Regex.escape(series)+"-[A-Z0-9-]+"))&&side in setOf("yes","no")){
                    result[ticker]=Market(ticker,close,side,archived,runCatching{Instant.parse(m.getString("settlement_ts")).epochSecond}.getOrNull()?.takeIf{it>=close})
                }
            }
            cursor=r.optString("cursor")
            if(cursor.isNotBlank()&&!seen.add(cursor))error("Repeated market cursor")
            progress("Reading Kalshi market index • ${result.size} matching markets")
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

    fun export(series:String?,first:Long,last:Long,destination:File,cancel:()->Boolean,research:Boolean=false,progress:(String)->Unit):String {
        // Include all nine currently monitored coins, even when a series has no historical rows.
        val coins=if(research) KalshiPatternCatalog.monitoredCoins.sorted().map{"KX${it}15M"}
            else if(series==null) TenDayCoins.series(get("/series?category=Crypto",cancel,progress).getJSONArray("series")) else listOf(series)
        val cutoff=Instant.parse(get("/historical/cutoff",cancel,progress).getString("market_settled_ts")).epochSecond
        val reports=mutableListOf<String>()
        destination.bufferedWriter().use { out ->
            out.appendLine((listOf("series","market_close_epoch","settlement_epoch","official_result","status")+
                (14 downTo 1).flatMap{listOf("yes_bid_${it}_c","yes_ask_${it}_c")}).joinToString(","))
            for((i,coin) in coins.withIndex()){
                reports+=writeSeries(coin,first,last,cutoff,series==null,out,cancel){ message ->
                    progress("${i+1}/${coins.size} • $coin • $message")
                }
            }
        }
        return "Market closes: ${Instant.ofEpochSecond(first)} through ${Instant.ofEpochSecond(last)}\n"+reports.joinToString("\n")
    }

    private fun writeSeries(series:String,first:Long,last:Long,cutoff:Long,allCoins:Boolean,out:Writer,
                            cancel:()->Boolean,progress:(String)->Unit):String {
        val query="series_ticker=$series&limit=1000"
        val markets=list(series,"/markets?$query&min_close_ts=${first-1}&max_close_ts=${last+1}",false,first,last,cancel,progress).toMutableList()
        if(first<=cutoff) markets+=list(series,"/historical/markets?$query",true,first,last,cancel,progress)
        val selected=markets.distinctBy{it.ticker}.sortedBy{it.close}
        val byClose=selected.groupBy{it.close}
        if(allCoins) require(byClose.all{(close,rows)->close%900L==0L && rows.size==1}) { "Ambiguous 15-minute market schedule for $series" }
        val closes=if(allCoins) (first..last step 900L).toList() else byClose.keys.toList()
        var complete=0
        var missing=0
        // Sixteen adjacent slots stay within the bridge's batch candle limit.
        for(group in closes.groupBy{it/(16*900L)}.values){
            if(cancel())error("BACKTEST_CANCELLED")
            val recent=group.flatMap{byClose[it].orEmpty()}.filterNot{it.archived}
            val batch=mutableMapOf<String,JSONArray>()
            for(chunk in recent.chunked(16)){
                val ids=chunk.joinToString(","){it.ticker}
                val path="/markets/candlesticks?market_tickers=$ids&start_ts=${chunk.first().close-900}&end_ts=${chunk.last().close}&period_interval=1"
                val data=get(path,cancel,progress).getJSONArray("markets")
                for(i in 0 until data.length()){
                    val entry=data.getJSONObject(i)
                    require(batch.put(entry.getString("market_ticker"),entry.getJSONArray("candlesticks"))==null) { "Duplicate candle response" }
                }
            }
            for(close in group){
                val matches=byClose[close].orEmpty()
                if(matches.isEmpty()){
                    missing++
                    out.appendLine((listOf(series,close,"","","MISSING_MARKET")+List(28){""}).joinToString(","))
                }
                for(m in matches){
                    val candles=if(m.archived) get("/historical/markets/${m.ticker}/candlesticks?start_ts=${close-900}&end_ts=$close&period_interval=1",cancel,progress).getJSONArray("candlesticks")
                        else batch[m.ticker]?:JSONArray()
                    val quotes=minuteQuotes(candles,close,m.archived)
                    val status=if(quotes.size==14){complete++;"COMPLETE"}else "MISSING_OR_INCOMPLETE"
                    val row=listOf(series,close,m.settlementEpoch,m.result,status)+(14 downTo 1).flatMap{listOf(quotes[it]?.first,quotes[it]?.second)}
                    out.appendLine(row.joinToString(","){it?.toString().orEmpty()})
                }
            }
            progress("Read through ${Instant.ofEpochSecond(group.last())}")
        }
        return "$series • $complete complete, ${selected.size-complete} incomplete, $missing missing"
    }
}
