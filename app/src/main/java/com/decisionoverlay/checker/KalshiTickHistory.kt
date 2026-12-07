package com.decisionoverlay.checker

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.io.IOException
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal object KalshiTickHistory {
    const val SELECTOR="NINE_COIN_TICKS"
    const val FAST_SELECTOR="NINE_COIN_TICKS_FAST"
    fun isSelector(s:String?)=s==SELECTOR||s==FAST_SELECTOR
    val coins=listOf("BTC","ETH","SOL","XRP","BNB","DOGE","ZEC","NEAR","HYPE")
    private const val BASE="https://external-api.kalshi.com/trade-api/v2"
    private val writeLock=Any()
    private val gate=Any()
    private var next=0L
    private const val TARGET_SPACING_MS=25L
    private var spacing=TARGET_SPACING_MS
    private var cooldown=0L
    private var successes=0
    private val rateLimited=AtomicLong()
    private val client=OkHttpClient.Builder().callTimeout(35,TimeUnit.SECONDS).build()
    private data class Market(val series:String,val ticker:String,val close:Long,val result:String,val target:String,val settlement:String)
    private fun check(cancel:()->Boolean){if(cancel()||Thread.currentThread().isInterrupted)throw InterruptedException("BACKTEST_CANCELLED")}
    private fun pause(ms:Long,cancel:()->Boolean){
        val end=android.os.SystemClock.elapsedRealtime()+ms
        while(android.os.SystemClock.elapsedRealtime()<end){check(cancel);Thread.sleep(minOf(100L,(end-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1L)))}
    }
    private fun acquire(cancel:()->Boolean){
        while(true){
            check(cancel)
            val wait=synchronized(gate){
                val now=android.os.SystemClock.elapsedRealtime()
                if(now>=next){next=now+spacing;0L}else next-now
            }
            if(wait==0L)return
            pause(minOf(wait,100L),cancel)
        }
    }
    private fun get(path:String,params:Map<String,String>,cancel:()->Boolean):JSONObject{
        val url=(BASE+path).toHttpUrl().newBuilder().apply{params.forEach{(k,v)->addQueryParameter(k,v)}}.build()
        repeat(6){attempt->
            acquire(cancel)
            try{
                client.newCall(Request.Builder().url(url).get().build()).execute().use{r->
                    if(r.isSuccessful){
                        synchronized(gate){
                            if(android.os.SystemClock.elapsedRealtime()>=cooldown&&++successes>=50){
                                spacing=(spacing*9/10).coerceAtLeast(TARGET_SPACING_MS);successes=0
                            }
                        }
                        return JSONObject(r.body?.string()?:error("Empty Kalshi response"))
                    }
                    if(r.code!=429&&r.code!=408&&r.code !in 500..599)error("Kalshi HTTP "+r.code+" "+path)
                    val delay=(r.header("Retry-After")?.toLongOrNull()?: (2L shl attempt)).coerceIn(1L,300L)*1000L
                    synchronized(gate){
                        val now=android.os.SystemClock.elapsedRealtime()
                        if(r.code==429){
                            rateLimited.incrementAndGet()
                            if(now>=cooldown){spacing=(spacing*3/2).coerceAtLeast(spacing+5L).coerceAtMost(4000L);successes=0;cooldown=now+delay}
                            next=maxOf(next,now+delay)
                        }
                    }
                    if(attempt==5)error("Kalshi HTTP "+r.code+" "+path)
                    if(r.code!=429)pause(delay,cancel)
                }
            }catch(e:IOException){if(attempt==5)throw e;pause(1000L shl attempt,cancel)}
        }
        error("Kalshi request exhausted")
    }
    private fun pages(path:String,query:Map<String,String>,key:String,cancel:()->Boolean,maxPages:Int=Int.MAX_VALUE,consume:(org.json.JSONArray)->Unit):Boolean{
        var pageCount=0
        var cursor=""
        val seen=HashSet<String>()
        do{
            check(cancel)
            val q=query+mapOf("limit" to "1000")+(if(cursor.isEmpty())emptyMap() else mapOf("cursor" to cursor))
            val r=get(path,q,cancel)
            consume(r.getJSONArray(key))
            cursor=r.optString("cursor","")
            if(++pageCount>=maxPages)return cursor.isEmpty()
            if(cursor.isNotEmpty()&&!seen.add(cursor))error("Repeated cursor: "+path)
        }while(cursor.isNotEmpty())
        return true
    }
    private fun str(j:JSONObject,k:String)=if(j.isNull(k))"" else j.optString(k,"")
    private fun list(series:String,first:Long,last:Long,marketCutoff:Long,cancel:()->Boolean):List<Market>{
        val found=linkedMapOf<String,Market>()
        fun read(a:org.json.JSONArray){
            for(i in 0 until a.length()){
                val m=a.getJSONObject(i)
                val ticker=m.getString("ticker")
                val close=Instant.parse(m.getString("close_time")).epochSecond
                if(close in first..last&&ticker.startsWith(series+"-")){
                    found[ticker]=Market(series,ticker,close,str(m,"result"),str(m,"floor_strike"),str(m,"expiration_value"))
                }
            }
        }
        val q=mapOf("series_ticker" to series)
        pages("/markets",q+mapOf("min_close_ts" to (first-1).toString(),"max_close_ts" to (last+1).toString()),"markets",cancel,consume=::read)
        if(first<=marketCutoff)pages("/historical/markets",q,"markets",cancel,consume=::read)
        return found.values.sortedByDescending{it.close}
    }
    internal fun cell(s:Any?):String="\""+(s?.toString()?:"").replace("\"","\"\"")+"\""
    private fun line(vararg fields:Any?)=fields.joinToString(","){cell(it)}+"\n"
    internal const val HEADER="record_type,series,ticker,market_close_epoch,result,target,settlement,trade_id,created_time,yes_price_dollars,no_price_dollars,count_fp,taker_outcome_side,taker_book_side,is_block_trade,source,page_order,detail\n"
    private fun dollars(t:JSONObject,key:String):String{
        val raw=str(t,key+"_dollars")
        if(raw.isNotEmpty())return raw
        return str(t,key).toBigDecimalOrNull()?.movePointLeft(2)?.toPlainString().orEmpty()
    }
    fun copySnapshot(source:File,dest:OutputStream){
        var left=synchronized(writeLock){source.length()}
        source.inputStream().buffered().use{input->
            val buf=ByteArray(128*1024)
            while(left>0){
                val n=input.read(buf,0,minOf(buf.size.toLong(),left).toInt())
                if(n<0)throw IOException("Export truncated during copy")
                dest.write(buf,0,n);left-=n
            }
        }
    }
    fun export(first:Long,last:Long,destination:File,cancel:()->Boolean,fast:Boolean=false,progress:(String)->Unit):String{
        val expected=coins.size*((last-first)/900+1)
        val trades=AtomicLong();val completed=AtomicLong();val missing=AtomicLong();val failed=AtomicLong()
        val pagesSaved=AtomicLong()
        val sampled=AtomicLong()
        synchronized(gate){next=0L;spacing=TARGET_SPACING_MS;cooldown=0L;successes=0};rateLimited.set(0)
        val pool=Executors.newFixedThreadPool(48)
        val tasks=ExecutorCompletionService<Unit>(pool)
        val statusLock=Any()
        var lastStatus=0L
        var lastPageTime=android.os.SystemClock.elapsedRealtime()
        var lastPageCount=0L
        var pageRate=0.0
        fun status(force:Boolean=false)=synchronized(statusLock){
            val now=android.os.SystemClock.elapsedRealtime()
            if(force||now-lastStatus>=1000){
                if(now-lastPageTime>=5000){pageRate=(pagesSaved.get()-lastPageCount)*1000.0/(now-lastPageTime);lastPageTime=now;lastPageCount=pagesSaved.get()}
                lastStatus=now
                progress((if(fast)"Fast price sample: " else "Tick export: ")+completed.get()+"/"+expected+" markets processed\n"+
                    (if(fast)sampled.get().toString()+" page-limited markets (partial coverage)\n" else "")+
                    trades.get().toString()+" trades saved • "+pagesSaved.get()+" pages\n"+
                    missing.get().toString()+" missing intervals • "+failed.get()+" failed markets/series\n"+
                    String.format(java.util.Locale.US,"%.1f pages/sec • %d rate limits",pageRate,rateLimited.get())+"\nDownload partial CSV anytime.")
            }
        }
        // Resume only from complete CSV rows; an abrupt process stop may leave a torn last row.
        val done=HashSet<String>()
        val unfinished=HashMap<String,HashSet<String>>()
        val previouslyMissing=HashSet<String>()
        val existing=destination.isFile&&destination.length()>0
        if(existing){
            java.io.RandomAccessFile(destination,"rw").use{f->
                var pos=f.length()-1
                while(pos>=0){f.seek(pos);if(f.read()==10)break;pos--}
                if(pos+1<f.length())f.setLength(pos+1)
            }
            if(destination.length()>0)destination.bufferedReader(Charsets.UTF_8,256*1024).use{input->
                require(input.readLine()==HEADER.trimEnd()){ "Unrecognized tick CSV; refusing to overwrite" }
                var scanned=0L
                while(true){
                    val row=input.readLine()?:break
                    if(++scanned%100000L==0L){check(cancel);if(scanned%1000000L==0L)progress("Resuming: "+scanned+" existing rows checked; no trades redownloaded yet")}
                    val f=row.split("\",\"",limit=9)
                    if(f.size<9)continue
                    val ticker=f[2]
                    when(f[0].removePrefix("\"")){
                        "TRADE"->if(ticker !in done&&unfinished.getOrPut(ticker){HashSet()}.add(f[7]))trades.incrementAndGet()
                        "COMPLETE","SAMPLED"->{if(f[0]=="\"SAMPLED"&&done.add(ticker))sampled.incrementAndGet() else done.add(ticker);unfinished.remove(ticker)}
                        "MISSING"->previouslyMissing.add(f[1]+":"+f[3])
                    }
                }
            }
        }
        completed.set(done.size.toLong())
        status(true)
        java.io.BufferedWriter(java.io.OutputStreamWriter(java.io.FileOutputStream(destination,true),Charsets.UTF_8),128*1024).use{out->
            fun append(data:String){synchronized(writeLock){out.write(data);out.flush()}}
            if(destination.length()==0L)append(HEADER)
            try{
                val cutoff=get("/historical/cutoff",emptyMap(),cancel)
                val marketCutoff=Instant.parse(cutoff.getString("market_settled_ts")).epochSecond
                val tradeCutoff=Instant.parse(cutoff.getString("trades_created_ts"))
                fun marker(kind:String,m:Market,detail:String="")=line(kind,m.series,m.ticker,m.close,m.result,m.target,m.settlement,"","","","","","","","","","",detail)
                fun collect(m:Market){
                    check(cancel)
                    val start=Instant.ofEpochSecond(m.close-900)
                    val end=Instant.ofEpochSecond(m.close)
                    val seen=synchronized(unfinished){unfinished.remove(m.ticker)}?:HashSet<String>()
                    var order=seen.size.toLong()
                    try{
                        append(marker("MARKET",m))
                        val paths=mutableListOf<String>()
                        if(start<tradeCutoff)paths.add("/historical/trades")
                        if(end>=tradeCutoff)paths.add("/markets/trades")
                        var exhausted=true
                        for(path in paths){
                            val all=pages(path,mapOf("ticker" to m.ticker,"min_ts" to (start.epochSecond-1).toString(),"max_ts" to (end.epochSecond+1).toString()),"trades",cancel,maxPages=if(fast)1 else Int.MAX_VALUE){a->
                                val batch=StringBuilder()
                                var count=0L
                                for(i in 0 until a.length()){
                                    val t=a.getJSONObject(i)
                                    require(t.getString("ticker")==m.ticker){"Unexpected trade market"}
                                    val time=t.getString("created_time")
                                    val instant=Instant.parse(time)
                                    if(instant<start||instant>=end)continue
                                    val id=t.getString("trade_id")
                                    if(!seen.add(id))continue
                                    val yes=dollars(t,"yes_price");val no=dollars(t,"no_price")
                                    val qty=str(t,"count_fp").ifEmpty{str(t,"count")}
                                    require(yes.isNotEmpty()&&no.isNotEmpty()&&qty.isNotEmpty()){"Missing trade fields"}
                                    batch.append(line("TRADE",m.series,m.ticker,m.close,m.result,m.target,m.settlement,id,time,yes,no,qty,
                                        str(t,"taker_outcome_side").ifEmpty{str(t,"taker_side")},str(t,"taker_book_side"),str(t,"is_block_trade"),path,++order,""))
                                    count++
                                }
                                append(batch.toString());trades.addAndGet(count);pagesSaved.incrementAndGet();status()
                            }
                            if(!all)exhausted=false
                        }
                        if(!exhausted)sampled.incrementAndGet()
                        append(marker(if(exhausted)"COMPLETE" else "SAMPLED",m,seen.size.toString()+(if(exhausted)"" else "; page cap, full time coverage not guaranteed")))
                        completed.incrementAndGet()
                    }catch(e:Exception){
                        check(cancel)
                        append(marker("FAILED",m,(e.message?:e.javaClass.simpleName).take(300)))
                        failed.incrementAndGet()
                    }
                    status()
                }
                val indexes=ExecutorCompletionService<List<Market>>(pool)
                coins.forEach{coin->indexes.submit(Callable{
                    val series="KX"+coin+"15M"
                    try{
                        val markets=list(series,first,last,marketCutoff,cancel)
                        val byClose=markets.groupBy{it.close}
                        for(close in first..last step 900L){
                            if(close !in byClose){
                                if((series+":"+close) !in previouslyMissing)append(marker("MISSING",Market(series,"",close,"","",""),"No market returned"))
                                missing.incrementAndGet()
                            }else if(byClose.getValue(close).size>1){
                                append(marker("AMBIGUOUS",Market(series,"",close,"","",""),"Multiple market tickers"))
                                failed.incrementAndGet()
                            }
                        }
                        status(true)
                        markets.filter{byClose.getValue(it.close).size==1}
                    }catch(e:Exception){
                        check(cancel);failed.incrementAndGet()
                        append(marker("INDEX_FAILED",Market(series,"",0,"","",""),(e.message?:e.javaClass.simpleName).take(300)))
                        status(true);emptyList<Market>()
                    }
                })}
                val allMarkets=ArrayList<Market>()
                repeat(coins.size){check(cancel);allMarkets.addAll(indexes.take().get())}
                val ordered=allMarkets.filter{it.ticker !in done}.sortedByDescending{it.close}
                // Keep the queue bounded and prioritize the newest time intervals across all coins.
                var submitted=0
                var finished=0
                while(submitted<minOf(96,ordered.size)){val m=ordered[submitted++];tasks.submit(Callable{collect(m)})}
                while(finished<ordered.size){
                    check(cancel);tasks.take().get();finished++
                    if(submitted<ordered.size){val m=ordered[submitted++];tasks.submit(Callable{collect(m)})}
                }
                status(true)
                return (if(fast)"Fast price export" else "Tick export")+" finished: "+completed.get()+"/"+expected+" markets processed; "+trades.get()+" trades; "+sampled.get()+" page-limited; "+missing.get()+" missing; "+failed.get()+" failures. CSV saved."
            }finally{
                pool.shutdownNow()
                client.dispatcher.cancelAll()
                while(!pool.awaitTermination(1,TimeUnit.SECONDS)){client.dispatcher.cancelAll()}
            }
        }
    }
}
