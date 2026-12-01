package com.decisionoverlay.checker

import android.os.SystemClock
import android.util.AtomicFile
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/** Public Kalshi GET endpoints only. No credentials, order calls or live changes. */
internal class KalshiStopLossBacktest(private val cache:File,private val series:String="KXBTC15M"){
    private val zone=ZoneId.of("America/New_York")
    private val http=OkHttpClient.Builder().callTimeout(30,TimeUnit.SECONDS).followRedirects(false).build()
    private val requestLock=Any()
    private var nextRequest=0L
    private var requestSpacing=500L
    private fun reserveRequest(cancel:()->Boolean){
        while(true){
            if(cancel()||Thread.currentThread().isInterrupted)error("BACKTEST_CANCELLED")
            val wait=synchronized(requestLock){
                val now=SystemClock.elapsedRealtime()
                if(now>=nextRequest){nextRequest=now+requestSpacing;0L} else nextRequest-now
            }
            if(wait==0L)return
            SystemClock.sleep(minOf(wait,200L))
        }
    }
    private fun cooldown(ms:Long,limited:Boolean=false)=synchronized(requestLock){
        if(limited)requestSpacing=(requestSpacing*2).coerceAtMost(4000L)
        nextRequest=maxOf(nextRequest,SystemClock.elapsedRealtime()+ms)
    }
    companion object {
        // 25 consecutive quarter-hour markets = 9,375 requested 1m periods.
        // API also permits max 100 tickers, but 10,000 total requested periods.
        internal fun batchFits(count:Int,firstClose:Long,lastClose:Long):Boolean =
            count in 1..100 && lastClose>=firstClose && ((lastClose-firstClose)/60+16)*count<=10000
    }
    private data class Market(val ticker:String,val close:Long,val result:String,val archived:Boolean,val open:String,val target:String)
    private fun get(path:String,cancel:()->Boolean,progress:(String)->Unit):JSONObject{
        repeat(4){attempt->
            reserveRequest(cancel)
            try{
                http.newCall(Request.Builder().url("https://external-api.kalshi.com/trade-api/v2"+path).build()).execute().use{r->
                    if(r.isSuccessful)return JSONObject(r.body?.string().orEmpty())
                    if(r.code!=429&&r.code !in 500..599&&r.code!=408)error("Kalshi HTTP "+r.code)
                    val retry=if(r.code==429)(r.header("Retry-After")?.toLongOrNull()?:60L).coerceIn(2,3600) else (2L shl attempt)
                    cooldown(retry*1000,r.code==429)
                    if(attempt==3)error("Kalshi HTTP "+r.code)
                    progress("Kalshi retry ${attempt+2}/4 in ${retry}s")
                }
            }catch(e:IOException){if(attempt==3)throw e;cooldown((2L shl attempt)*1000)}
        }
        error("Kalshi request failed")
    }
    private fun list(path:String,archived:Boolean,expected:Set<Long>,cancel:()->Boolean,progress:(String)->Unit):List<Market>{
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
                if(close in expected&&ticker.matches(Regex(Regex.escape(series)+"-[A-Z0-9-]+"))&&side in setOf("yes","no")){
                    val target=m.optString("floor_strike","").takeIf{it.toBigDecimalOrNull()!=null} ?: "MISSING"
                    result[ticker]=Market(ticker,close,side,archived,m.optString("open_time","MISSING"),target)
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
    private data class Parsed(val quotes:List<Kalshi40Research.Quote>,val reason:String,val ohlcMissing:Int,val opening:Boolean,val expiry:Boolean)
    private fun parse(r:JSONObject,m:Market):Parsed{
        val a=r.optJSONArray("candlesticks")?:return Parsed(emptyList(),"NO_CANDLE_ARRAY",0,false,false)
        val map=sortedMapOf<Int,Kalshi40Research.Quote>()
        var invalidTime=0;var invalidBidAsk=0;var conflicts=0;var ohlcMissing=0
        var opening=false;var expiry=false
        for(i in 0 until a.length()){
            val c=a.optJSONObject(i)?:continue
            val t=c.optLong("end_period_ts",Long.MIN_VALUE)
            if(t==m.close-900){opening=true;continue}
            if(t==m.close){expiry=true;continue}
            if(t !in (m.close-840)..(m.close-60)||(m.close-t)%60!=0L){invalidTime++;continue}
            val bid=quote(c,"yes_bid","close",m.archived);val ask=quote(c,"yes_ask","close",m.archived)
            if(bid==null||ask==null||bid>ask){invalidBidAsk++;continue}
            val bidOpen=quote(c,"yes_bid","open",m.archived)
            val bidHigh=quote(c,"yes_bid","high",m.archived)
            val bidLow=quote(c,"yes_bid","low",m.archived)
            val askOpen=quote(c,"yes_ask","open",m.archived)
            val askHigh=quote(c,"yes_ask","high",m.archived)
            val askLow=quote(c,"yes_ask","low",m.archived)
            if(bidOpen==null||bidHigh==null||bidLow==null||askOpen==null||askHigh==null||askLow==null||
                bidLow>minOf(bid,bidOpen)||bidHigh<maxOf(bid,bidOpen)||
                askLow>minOf(ask,askOpen)||askHigh<maxOf(ask,askOpen)){
                ohlcMissing++;continue
            }
            val left=((m.close-t)/60).toInt()
            val q=Kalshi40Research.Quote(left,bid,ask,bidLow,askHigh,bidOpen,bidHigh,askOpen,askLow)
            if(map[left]?.let{it!=q}==true)conflicts++
            map[left]=q
        }
        val missing=(1..14).filter{it !in map}
        val reason=if(missing.isEmpty()&&conflicts==0)"OK" else
            "MISSING_MINUTES=${missing.joinToString(",")} INVALID_TIMESTAMP=$invalidTime INVALID_BID_ASK=$invalidBidAsk INVALID_OHLC=$ohlcMissing CONFLICTS=$conflicts"
        return Parsed(map.values.toList(),reason,ohlcMissing,opening,expiry)
    }
    private fun cached(m:Market):Parsed?=runCatching{
        parse(JSONObject(String(AtomicFile(File(cache,m.ticker+".json")).readFully(),Charsets.UTF_8)),m).takeIf{it.reason=="OK"}
    }.getOrNull()
    private fun save(m:Market,r:JSONObject){
        runCatching{
            cache.mkdirs()
            val file=AtomicFile(File(cache,m.ticker+".json"));val stream=file.startWrite()
            try{stream.write(r.toString().toByteArray(Charsets.UTF_8));file.finishWrite(stream)}
            catch(e:Exception){file.failWrite(stream);throw e}
        }
    }
    private fun single(m:Market,cancel:()->Boolean,progress:(String)->Unit):JSONObject{
        val path=if(m.archived)"/historical/markets/${m.ticker}/candlesticks" else
            "/series/$series/markets/${m.ticker}/candlesticks"
        return get("$path?start_ts=${m.close-900}&end_ts=${m.close}&period_interval=1",cancel,progress)
    }
    fun run(cancel:()->Boolean,progress:(String)->Unit):String = runSeries(null,cancel,progress,collect=null)
    fun runSeries(fixedEnd:Long?,cancel:()->Boolean,progress:(String)->Unit,slotCount:Int=1000,collect:((List<Kalshi40Research.Market>)->Unit)?):String{
        require(slotCount>0 && (collect!=null || slotCount==1000))
        // Leave one full interval for official settlement. Freeze exactly 1000 scheduled slots,
        // 24 hours/day, with no cherry-picking replacements for failed data.
        val snapshot=File(cache,"sample-end.txt")
        val end=fixedEnd?:runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0&&it%900==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{cache.mkdirs();snapshot.writeText(it.toString())}
        val expected=(0 until slotCount).map{end-(slotCount-1-it)*900L}
        val indexes=expected.withIndex().associate{it.value to it.index}
        val valid=mutableListOf<Kalshi40Research.Market>()
        val audit=linkedMapOf<Long,String>()
        val errors=mutableListOf<String>()
        var found=0;var attempted=0;var fallback=0;var recovered=0;var missingTargets=0;var missingOhlc=0
        var cachedCount=0;var batchRequests=0;var archivedRequests=0;var recentSingles=0
        val workers=Executors.newFixedThreadPool(4)
        try{
            val cutoff=runCatching{Instant.parse(get("/historical/cutoff",cancel,progress).getString("market_settled_ts")).epochSecond}.getOrElse{
                if(cancel())throw it
                errors.add("Cutoff: "+it.message);Long.MIN_VALUE
            }
            val markets=mutableListOf<Market>()
            try{
                markets+=list("/markets?series_ticker=$series&limit=1000&min_close_ts=${expected.first()-1}&max_close_ts=${expected.last()+1}",false,indexes.keys,cancel,progress)
            }catch(e:Exception){if(cancel())throw e;errors.add("Recent index: "+e.message)}
            if(expected.first()<cutoff){
                try{markets+=list("/historical/markets?series_ticker=$series&limit=1000",true,indexes.keys,cancel,progress)}
                catch(e:Exception){if(cancel())throw e;errors.add("Archive index: "+e.message)}
            }
            val grouped=markets.distinctBy{it.ticker}.groupBy{it.close}
            val chosen=grouped.values.filter{it.size==1}.map{it.single()}.sortedBy{it.close}
            for(t in expected){
                val rows=grouped[t]
                if(rows==null)audit[t]="INDEX_MISSING_OR_UNSETTLED"
                else if(rows.size!=1)audit[t]="CONFLICTING_MARKET_TICKERS"
            }
            found=chosen.size
            var idx=0
            while(idx<chosen.size){
                if(cancel())error("BACKTEST_CANCELLED")
                val first=chosen[idx]
                val group=mutableListOf<Market>()
                for(j in idx until minOf(chosen.size,idx+25)){
                    val m=chosen[j]
                    if(m.archived!=first.archived||(!first.archived&&!batchFits(group.size+1,first.close,m.close)))break
                    group.add(m)
                }
                idx+=group.size
                val parsed=linkedMapOf<String,Parsed>()
                for(m in group)cached(m)?.let{parsed[m.ticker]=it;cachedCount++}
                val missing=group.filter{it.ticker !in parsed}
                // Split rejected multi-market requests before falling back to individual markets.
                fun batch(ms:List<Market>){
                    if(ms.size<2)return
                    if(cancel())error("BACKTEST_CANCELLED")
                    batchRequests++
                    progress("Kalshi batch • ${ms.size} markets • $attempted/$found")
                    try{
                        val tickers=ms.joinToString(","){it.ticker}
                        val from=ms.first().close-900;val to=ms.last().close
                        val a=get("/markets/candlesticks?market_tickers=$tickers&start_ts=$from&end_ts=$to&period_interval=1",cancel,progress).getJSONArray("markets")
                        val rows=(0 until a.length()).map{a.getJSONObject(it)}.associateBy{it.optString("market_ticker",it.optString("ticker"))}
                        for(m in ms){
                            val row=rows[m.ticker]?:continue
                            val p=parse(row,m);parsed[m.ticker]=p
                            if(p.reason=="OK")save(m,row)
                        }
                    }catch(e:Exception){
                        if(cancel())throw e
                        errors.add("Batch ${ms.first().ticker} (${ms.size}): "+e.message)
                        if(ms.size>2 && e.message in setOf("Kalshi HTTP 400","Kalshi HTTP 404","Kalshi HTTP 413","Kalshi HTTP 414")){
                            val mid=ms.size/2
                            batch(ms.take(mid));batch(ms.drop(mid))
                        }
                    }
                }
                if(!first.archived)batch(missing)
                val retry=group.filter{parsed[it.ticker]?.reason!="OK"}
                fallback+=retry.size
                if(first.archived)archivedRequests+=retry.size else recentSingles+=retry.size
                if(retry.isNotEmpty())progress("Kalshi ${if(first.archived)"archive" else "single fallback"} • ${retry.size} markets • up to 4 concurrent, paced • $attempted/$found")
                val futures=retry.associate{m->m.ticker to workers.submit(java.util.concurrent.Callable{
                    try{
                        val row=single(m,cancel,progress);val p=parse(row,m)
                        if(p.reason=="OK")save(m,row)
                        Pair(p,"")
                    }catch(e:Exception){
                        if(cancel()||Thread.currentThread().isInterrupted)throw e
                        Pair(null," SINGLE_HTTP="+e.message)
                    }
                })}
                for(m in group){
                    if(cancel())error("BACKTEST_CANCELLED")
                    attempted++
                    var p=parsed[m.ticker]
                    var singleError=""
                    futures[m.ticker]?.let{future->
                        val response=future.get()
                        p=response.first?:p;singleError=response.second
                        if(response.first?.reason=="OK")recovered++
                    }
                    val reason=p?.reason?:"NO_MARKET_CANDLE_RESPONSE"
                    if(m.target=="MISSING")missingTargets++
                    missingOhlc+=p?.ohlcMissing?:0
                    val accepted=p
                    if(reason=="OK"&&accepted!=null){
                        valid.add(Kalshi40Research.Market(indexes.getValue(m.close),m.result=="yes",accepted.quotes))
                    }
                    audit[m.close]="ticker=${m.ticker} official_open=${m.open} episode_open=${Instant.ofEpochSecond(m.close-900)} close=${Instant.ofEpochSecond(m.close)} target=${m.target} result=${m.result} valid_minutes=${p?.quotes?.size?:0} ohlc_missing=${p?.ohlcMissing?:0} opening_candle=${p?.opening?:false} expiry_candle=${p?.expiry?:false} status=$reason$singleError"
                }
                progress("Kalshi history • $attempted/$found • ${valid.size}/$slotCount complete • cached=$cachedCount batches=$batchRequests archive=$archivedRequests fallback=$recentSingles")
            }
        }catch(e:Exception){errors.add(e.message?:e.javaClass.simpleName)}finally{workers.shutdownNow()}
        if(cancel())error("BACKTEST_CANCELLED")
        collect?.invoke(valid.toList())
        val research=if(collect==null)KalshiPathResearch.report(valid,cancel,progress) else ""
        return buildString{
            appendLine("KALSHI $series 15-MIN — HISTORICAL DATA AUDIT")
            appendLine("$slotCount consecutive scheduled markets • 24 hours • ${Instant.ofEpochSecond(expected.first()-900)} through ${Instant.ofEpochSecond(end)} UTC")
            appendLine("Expected=$slotCount found=$found attempted=$attempted complete=${valid.size} | cached=$cachedCount batch_requests=$batchRequests archive_market_requests=$archivedRequests recent_single_fallback=$recentSingles | single-market requests=$fallback recovered=$recovered | missing target=$missingTargets | valid close rows missing OHLC=$missingOhlc")
            if(valid.size!=slotCount||errors.isNotEmpty())appendLine("PARTIAL COVERAGE: no invented prices; incomplete markets excluded. Reopen BACKTEST to retry missing data.")
            appendLine("Target uses official floor_strike when present; official settlement result used even when target unavailable. Open/close timestamps, quotes and OHLC audited separately.")
            appendLine(research)
            appendLine("\nMARKET DATA AUDIT (all slots for 1000-market run; missing or failed slots only for extended run; missing data is not a losing trade)")
            for(t in expected)if(slotCount==1000 || audit[t]?.endsWith("status=OK")!=true)appendLine("${indexes.getValue(t)+1} ${Instant.ofEpochSecond(t).atZone(zone)} ${audit[t]?:"NOT_ATTEMPTED"}")
            if(errors.isNotEmpty()){appendLine("\nREQUEST ERRORS");errors.forEach{appendLine(it)}}
        }
    }
}
