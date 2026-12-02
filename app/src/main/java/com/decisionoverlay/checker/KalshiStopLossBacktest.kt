package com.decisionoverlay.checker

import android.os.SystemClock
import android.util.AtomicFile
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService

/** Password-authorized read-only session; never persist password, token or Kalshi private key. */
internal object KalshiHistoryAuth {
    private const val URL="https://binance-overlay.vercel.app/api/kalshi"
    private val client=OkHttpClient.Builder().callTimeout(35,TimeUnit.SECONDS).followRedirects(false).build()
    @Volatile private var token:String?=null
    @Volatile var spacingFloor=50L
        private set
    fun hasSession()=token!=null
    fun clear(){token=null;spacingFloor=50L}
    private fun post(payload:JSONObject,bearer:String?=null):Request {
        val b=Request.Builder().url(URL).post(payload.toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
        if(bearer!=null)b.header("Authorization","Bearer $bearer")
        return b.build()
    }
    fun upgrade(password:String):String {
        val request=post(JSONObject().put("action","upgrade_api_tier").put("password",password))
        // Do not retry the account mutation automatically after an uncertain response.
        val response=client.newBuilder().retryOnConnectionFailure(false)
            .callTimeout(60,TimeUnit.SECONDS).build().newCall(request).execute().use{r->
            if(!r.isSuccessful)error("UPGRADE_HTTP_"+r.code)
            JSONObject(r.body?.string().orEmpty())
        }
        val granted=response.optBoolean("granted",false)
        val limits=response.optJSONObject("limits")
        val tier=limits?.optString("usage_tier")?.takeIf{it in setOf("basic","advanced","expert","premier","paragon","prime","prestige")} ?: "unverified"
        val refill=limits?.optJSONObject("read")?.optDouble("refill_rate",0.0)?:0.0
        val cap=if(refill.isFinite()&&refill>0.0)1000.0/targetSpacing(refill) else 0.0
        val result=if(granted)"Advanced grant confirmed." else "Upgrade not granted (not eligible or forbidden)."
        return result+"\nEffective API tier: "+tier.uppercase(Locale.US)+
            if(cap>0.0)"\nRead allowance: "+String.format(Locale.US,"%.1f",refill/10.0)+
                " standard requests/sec\nBacktest target: "+String.format(Locale.US,"%.1f",cap)+" requests/sec"
            else "\nAccount limits could not be verified. Reopen BACKTEST to read current limits."
    }
    internal fun targetSpacing(refill:Double):Long {
        require(refill.isFinite()&&refill>0.0){"HISTORY_LIMITS_INVALID"}
        // 10-token default request; leave 10% headroom. Never exceed 50 req/s.
        return kotlin.math.ceil(10000.0/(refill*0.9)).toLong().coerceAtLeast(20L)
    }
    fun authorize(password:String){
        clear()
        val t=client.newCall(post(JSONObject().put("action","history_session").put("password",password))).execute().use{r->
            if(!r.isSuccessful)error("HISTORY_AUTH_HTTP_"+r.code)
            JSONObject(r.body?.string().orEmpty()).getString("sessionToken")
        }
        require(t.length in 60..2048){"INVALID_HISTORY_SESSION"}
        // Read the account's budget before starting; reserve headroom for other requests.
        val limits=client.newCall(post(JSONObject().put("action","history_get").put("path","/account/limits"),t)).execute().use{r->
            if(!r.isSuccessful)error("HISTORY_LIMITS_HTTP_"+r.code)
            JSONObject(r.body?.string().orEmpty())
        }
        val refill=limits.optJSONObject("read")?.optDouble("refill_rate",0.0)?:0.0
        require(refill.isFinite()&&refill>0.0){"HISTORY_LIMITS_INVALID"}
        spacingFloor=targetSpacing(refill)
        token=t
    }
    fun request(path:String):Request {
        val t=token?:error("HISTORY_AUTH_REQUIRED")
        return post(JSONObject().put("action","history_get").put("path",path),t)
    }
}
/** Read-only historical GET endpoints; signed through the history bridge for six-coin research. */
internal class KalshiStopLossBacktest(private val cache:File,private val series:String="KXBTC15M",private val authenticated:Boolean=false,private val closeOnly:Boolean=false,private val rawRows:((String)->Unit)?=null){
    private val zone=ZoneId.of("America/New_York")
    private val http=OkHttpClient.Builder().callTimeout(30,TimeUnit.SECONDS).followRedirects(false).build()
    // One shared public-API pacing gate across all workers and all coin scans.
    // Ramp from 4 to at most 50 requests/sec on successful responses.
    // Public limits are not published; honor backoff rather than bypass it.
    private companion object {
        const val WORKERS=50
        const val MIN_SPACING=20L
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
                    if(now>=nextRequest){nextRequest=now+maxOf(spacing,KalshiHistoryAuth.spacingFloor.takeIf{KalshiHistoryAuth.hasSession()}?:MIN_SPACING);0L}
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
        fun rateText()=synchronized(gate){"%.1f".format(Locale.US,1000.0/maxOf(spacing,KalshiHistoryAuth.spacingFloor.takeIf{KalshiHistoryAuth.hasSession()}?:MIN_SPACING))}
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
    private data class Market(val ticker:String,val close:Long,val result:String,val archived:Boolean,val open:String,val target:String,val settlementEpoch:Long?)
    private fun get(path:String,cancel:()->Boolean,progress:(String)->Unit):JSONObject{
        repeat(4){attempt->
            acquire(cancel)
            try{
                val request=if(authenticated)KalshiHistoryAuth.request(path) else Request.Builder().url("https://external-api.kalshi.com/trade-api/v2"+path).build()
                http.newCall(request).execute().use{r->
                    if(r.isSuccessful){
                        val data=JSONObject(r.body?.string().orEmpty())
                        success()
                        return data
                    }
                    if(authenticated&&r.code in listOf(401,403))error("HISTORY_AUTH_EXPIRED")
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
                    result[ticker]=Market(ticker,close,side,archived,m.optString("open_time","MISSING"),target,runCatching{Instant.parse(m.getString("settlement_ts")).epochSecond}.getOrNull()?.takeIf{it>=close})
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
    private data class Parsed(val quotes:List<Kalshi40Research.Quote>,val reason:String,val ohlcMissing:Int,val opening:Boolean,val expiry:Boolean,val raw:JSONObject?=null)
    private fun parse(r:JSONObject,m:Market):Parsed{
        val a=r.optJSONArray("candlesticks")?:return Parsed(emptyList(),"NO_CANDLE_ARRAY",0,false,false,r)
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
                ohlcMissing++;if(!closeOnly)continue
            }
            val left=((m.close-t)/60).toInt()
            val q=Kalshi40Research.Quote(left,bid,ask,bidLow,askHigh,bidOpen,bidHigh,askOpen,askLow)
            if(map[left]?.let{it!=q}==true)conflicts++
            map[left]=q
        }
        val missing=(1..14).filter{it !in map}
        val reason=if(missing.isEmpty()&&conflicts==0)"OK" else
            "MISSING_MINUTES=${missing.joinToString(",")} INVALID_TIMESTAMP=$invalidTime INVALID_BID_ASK=$invalidBidAsk INVALID_OHLC=$ohlcMissing CONFLICTS=$conflicts"
        return Parsed(map.values.toList(),reason,ohlcMissing,opening,expiry,r)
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
        val exported=java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        var found=0;var attempted=0;var fallback=0;var recovered=0;var missingTargets=0;var missingOhlc=0
        try{
            val cutoff=runCatching{Instant.parse(get("/historical/cutoff",cancel,progress).getString("market_settled_ts")).epochSecond}.getOrElse{
                if(cancel()||it.message=="HISTORY_AUTH_EXPIRED"||it.message=="HISTORY_AUTH_REQUIRED")throw it
                errors.add("Cutoff: "+it.message);Long.MIN_VALUE
            }
            val markets=mutableListOf<Market>()
            try{
                markets+=list("/markets?series_ticker=$series&limit=1000&min_close_ts=${expected.first()-1}&max_close_ts=${expected.last()+1}",false,indexes.keys,cancel,progress)
            }catch(e:Exception){if(cancel()||e.message=="HISTORY_AUTH_EXPIRED"||e.message=="HISTORY_AUTH_REQUIRED")throw e;errors.add("Recent index: "+e.message)}
            if(expected.first()<cutoff){
                try{markets+=list("/historical/markets?series_ticker=$series&limit=1000",true,indexes.keys,cancel,progress)}
                catch(e:Exception){if(cancel()||e.message=="HISTORY_AUTH_EXPIRED"||e.message=="HISTORY_AUTH_REQUIRED")throw e;errors.add("Archive index: "+e.message)}
            }
            val grouped=markets.distinctBy{it.ticker}.groupBy{it.close}
            val chosen=grouped.values.filter{it.size==1}.map{it.single()}.sortedBy{it.close}
            for(t in expected){
                val rows=grouped[t]
                if(rows==null)audit[t]="INDEX_MISSING_OR_UNSETTLED"
                else if(rows.size!=1)audit[t]="CONFLICTING_MARKET_TICKERS"
            }
            found=chosen.size
            // Recent markets use the existing 25-market / 375-minute limit
            // (25*375=9375 periods). Archive endpoint takes one ticker; run
            // independent groups concurrently, continuously refilling available workers.
            val groups=mutableListOf<List<Market>>()
            var idx=0
            while(idx<chosen.size){
                val first=chosen[idx]
                val group=chosen.subList(idx,minOf(chosen.size,idx+(if(first.archived)1 else 25)))
                    .takeWhile{it.archived==first.archived&&it.close-first.close<=360*60}
                groups.add(group)
                idx+=group.size
            }
            data class GroupResult(val attempted:Int,val valid:List<Kalshi40Research.Market>,
                val audit:Map<Long,String>,val errors:List<String>,val fallback:Int,val recovered:Int,
                val missingTargets:Int,val missingOhlc:Int)
            val pool=Executors.newFixedThreadPool(WORKERS)
            val completion=ExecutorCompletionService<GroupResult>(pool)
            try{
                fun submit(group:List<Market>){
                    completion.submit(Callable{
                        val first=group.first()
                        val groupValid=mutableListOf<Kalshi40Research.Market>()
                        val groupAudit=linkedMapOf<Long,String>()
                        val groupErrors=mutableListOf<String>()
                        var groupFallback=0;var groupRecovered=0;var groupMissingTargets=0;var groupMissingOhlc=0
                        val parsed=linkedMapOf<String,Parsed>()
                        for(m in group)cached(m)?.let{parsed[m.ticker]=it}
                        val missing=group.filter{it.ticker !in parsed}
                        if(missing.isNotEmpty()&&!first.archived){
                            try{
                                val tickers=missing.joinToString(","){it.ticker}
                                val from=missing.first().close-900;val to=missing.last().close
                                val a=get("/markets/candlesticks?market_tickers=$tickers&start_ts=$from&end_ts=$to&period_interval=1",cancel,progress).getJSONArray("markets")
                                val rows=(0 until a.length()).map{a.getJSONObject(it)}.associateBy{it.optString("market_ticker",it.optString("ticker"))}
                                for(m in missing){
                                    val row=rows[m.ticker]?:continue
                                    val p=parse(row,m);parsed[m.ticker]=p
                                    if(p.reason=="OK")save(m,row)
                                }
                            }catch(e:Exception){if(cancel()||e.message=="HISTORY_AUTH_EXPIRED"||e.message=="HISTORY_AUTH_REQUIRED")throw e;groupErrors.add("Batch ${first.ticker}: "+e.message)}
                        }
                        for(m in group){
                            if(cancel())error("BACKTEST_CANCELLED")
                            var p=parsed[m.ticker]
                            val prior=p
                            var singleError=""
                            if(p?.reason!="OK"){
                                groupFallback++
                                try{
                                    val row=single(m,cancel,progress);p=parse(row,m)
                                    if(p.reason=="OK"){groupRecovered++;save(m,row)}
                                }catch(e:Exception){if(cancel()||e.message=="HISTORY_AUTH_EXPIRED"||e.message=="HISTORY_AUTH_REQUIRED")throw e;singleError=" SINGLE_HTTP="+e.message}
                            }
                            val reason=p?.reason?:"NO_MARKET_CANDLE_RESPONSE"
                            rawRows?.let{emit->
                                val seen=hashSetOf<String>()
                                val times=hashSetOf<Long>()
                                var count=0
                                fun emitResponse(response:JSONObject?,source:String){
                                    val a=response?.optJSONArray("candlesticks")?:return
                                    for(j in 0 until a.length()){
                                        val candle=a.optJSONObject(j)?:continue
                                        val at=candle.optLong("end_period_ts",Long.MIN_VALUE)
                                        if(at !in (m.close-900)..m.close || (m.close-at)%60L!=0L)continue
                                        if(!seen.add(candle.toString()))continue
                                        val bid=quote(candle,"yes_bid","close",m.archived)
                                        val ask=quote(candle,"yes_ask","close",m.archived)
                                        val status=if(!times.add(at))"DUPLICATE_MINUTE_OBSERVATION" else if(bid==null||ask==null||bid>ask)"INVALID_OR_MISSING_CLOSE" else if(at==m.close)"EXPIRY" else if(at==m.close-900)"OPEN_BOUNDARY" else "OBSERVED"
                                        emit(KalshiRawHistoryExport.row(series,m.ticker,m.close,m.open.takeUnless{it=="MISSING"},m.settlementEpoch,
                                            m.target.takeUnless{it=="MISSING"},m.result,candle,status,source){c,f,k->quote(c,f,k,m.archived)})
                                        count++
                                    }
                                }
                                emitResponse(p?.raw,"PRIMARY")
                                if(prior!==p)emitResponse(prior?.raw,"PRIOR_BATCH")
                                if(count==0)emit(KalshiRawHistoryExport.row(series,m.ticker,m.close,m.open.takeUnless{it=="MISSING"},m.settlementEpoch,
                                    m.target.takeUnless{it=="MISSING"},m.result,null,reason+singleError,"NO_CANDLE"){_,_,_->null})
                                for(left in 14 downTo 1){
                                    val at=m.close-left*60L
                                    if(at !in times)emit(KalshiRawHistoryExport.row(series,m.ticker,m.close,m.open.takeUnless{it=="MISSING"},m.settlementEpoch,
                                        m.target.takeUnless{it=="MISSING"},m.result,JSONObject().put("end_period_ts",at),"MISSING_MINUTE","NO_CANDLE"){_,_,_->null})
                                }
                                exported.add(m.close)
                            }
                            if(m.target=="MISSING")groupMissingTargets++
                            groupMissingOhlc+=p?.ohlcMissing?:0
                            if(reason=="OK"&&p!=null){
                                groupValid.add(Kalshi40Research.Market(indexes.getValue(m.close),m.result=="yes",p.quotes,m.settlementEpoch))
                            }
                            groupAudit[m.close]="ticker=${m.ticker} official_open=${m.open} episode_open=${Instant.ofEpochSecond(m.close-900)} close=${Instant.ofEpochSecond(m.close)} target=${m.target} result=${m.result} valid_minutes=${p?.quotes?.size?:0} ohlc_missing=${p?.ohlcMissing?:0} opening_candle=${p?.opening?:false} expiry_candle=${p?.expiry?:false} status=$reason$singleError"
                        }

                        GroupResult(group.size,groupValid,groupAudit,groupErrors,groupFallback,groupRecovered,groupMissingTargets,groupMissingOhlc)
                    })
                }
                var submitted=0
                var finished=0
                var lastProgress=0L
                while(submitted<minOf(WORKERS,groups.size))submit(groups[submitted++])
                while(finished<groups.size){
                    if(cancel())error("BACKTEST_CANCELLED")
                    val future=completion.poll(200,TimeUnit.MILLISECONDS)?:continue
                    val r=future.get()
                    finished++
                    attempted+=r.attempted;valid.addAll(r.valid);audit.putAll(r.audit);errors.addAll(r.errors)
                    fallback+=r.fallback;recovered+=r.recovered;missingTargets+=r.missingTargets;missingOhlc+=r.missingOhlc
                    if(submitted<groups.size)submit(groups[submitted++])
                    val now=SystemClock.elapsedRealtime()
                    if(now-lastProgress>=1000||finished==groups.size){
                        progress("Kalshi $series • $WORKERS workers • target ${rateText()} req/s • $attempted/$found markets • ${valid.size}/$slotCount complete")
                        lastProgress=now
                    }
                }
            }finally{
                pool.shutdownNow()
                pool.awaitTermination(35,TimeUnit.SECONDS)
            }
        }catch(e:Exception){
            val cause=e.cause?:e
            if(cause.message=="HISTORY_AUTH_EXPIRED"||cause.message=="HISTORY_AUTH_REQUIRED")throw cause
            errors.add(e.message?:e.javaClass.simpleName)
        }
        if(cancel())error("BACKTEST_CANCELLED")
        rawRows?.let{emit->
            for(t in expected)if(t !in exported){
                emit(KalshiRawHistoryExport.row(series,"",t,null,null,null,null,null,audit[t]?:"NOT_ATTEMPTED","MISSING_SLOT"){_,_,_->null})
            }
        }
        valid.sortBy{it.index}
        collect?.invoke(valid.toList())
        val research=if(collect==null)KalshiPathResearch.report(valid,cancel,progress) else ""
        return buildString{
            appendLine("KALSHI $series 15-MIN — HISTORICAL DATA AUDIT")
            appendLine("$slotCount consecutive scheduled markets • 24 hours • ${Instant.ofEpochSecond(expected.first()-900)} through ${Instant.ofEpochSecond(end)} UTC")
            appendLine("Expected=$slotCount found=$found attempted=$attempted complete=${valid.size} | single-market retries=$fallback recovered=$recovered | missing target=$missingTargets | valid close rows missing OHLC=$missingOhlc")
            if(valid.size!=slotCount||errors.isNotEmpty())appendLine("PARTIAL COVERAGE: no invented prices; incomplete markets excluded. Reopen BACKTEST to retry missing data.")
            appendLine("Target uses official floor_strike when present; official settlement result used even when target unavailable. Open/close timestamps, quotes and OHLC audited separately.")
            appendLine(research)
            appendLine("\nMARKET DATA AUDIT (all slots for 1000-market run; missing or failed slots only for extended run; missing data is not a losing trade)")
            for(t in expected)if(slotCount==1000 || audit[t]?.endsWith("status=OK")!=true)appendLine("${indexes.getValue(t)+1} ${Instant.ofEpochSecond(t).atZone(zone)} ${audit[t]?:"NOT_ATTEMPTED"}")
            if(errors.isNotEmpty()){appendLine("\nREQUEST ERRORS");errors.forEach{appendLine(it)}}
        }
    }
}
