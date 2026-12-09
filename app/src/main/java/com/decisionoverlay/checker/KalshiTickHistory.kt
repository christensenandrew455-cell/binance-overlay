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
    const val SECOND_SELECTOR="NINE_COIN_SECONDS"
    const val BTC_100_DAY_SECOND_SELECTOR="BTC_100_DAY_SECONDS"
    fun isSelector(s:String?)=s==SELECTOR||s==FAST_SELECTOR||s==SECOND_SELECTOR||s==BTC_100_DAY_SECOND_SELECTOR||s==KalshiStrategy92Audit.SELECTOR||s==KalshiIndexVolumeHistory.BTC_SECOND_SELECTOR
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
                    String.format(java.util.Locale.US,"%.1f requests/sec • %d rate limits",pageRate,rateLimited.get())+"\nDownload partial CSV anytime.")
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

    private const val SECOND_HEADER="status,series,ticker,market_close_epoch,result,target,settlement,second_epoch,seconds_left,yes_open,yes_high,yes_low,yes_close,no_open,no_high,no_low,no_close,volume,trade_count,open_close_tie,detail\n"
    private class SecondBar {
        var first:Instant?=null
        var last:Instant?=null
        var yo=java.math.BigDecimal.ZERO; var yh=yo; var yl=yo; var yc=yo
        var no=yo; var nh=yo; var nl=yo; var nc=yo
        var volume=yo
        var count=0L
        var firstTie=false
        var lastTie=false
        fun add(t:Instant,y:java.math.BigDecimal,n:java.math.BigDecimal,q:java.math.BigDecimal){
            if(count==0L){
                first=t;last=t;yo=y;yh=y;yl=y;yc=y;no=n;nh=n;nl=n;nc=n
            }else{
                yh=yh.max(y);yl=yl.min(y);nh=nh.max(n);nl=nl.min(n)
                if(t<first!!){first=t;yo=y;no=n;firstTie=false}
                else if(t==first!!&&(y.compareTo(yo)!=0||n.compareTo(no)!=0))firstTie=true
                if(t>last!!){last=t;yc=y;nc=n;lastTie=false}
                else if(t==last!!&&(y.compareTo(yc)!=0||n.compareTo(nc)!=0))lastTie=true
            }
            count++;volume=volume.add(q)
        }
    }
    fun secondFiles(directory:File):List<File> =
        directory.listFiles()?.filter{it.isFile&&it.name.endsWith(".csv")&&it.length()>SECOND_HEADER.length}?.sortedBy{it.name}?:emptyList()
    /** Exports daily CSV rows in true chronological second order, even if downloaded newest-first. */
    fun copySecondSnapshot(source:File,dest:OutputStream){
        if(source.name.startsWith(KalshiIndexVolumeHistory.BTC_SECOND_PREFIX)){
            source.inputStream().use{it.copyTo(dest)}
            return
        }
        synchronized(writeLock){
            java.io.RandomAccessFile(source,"r").use{input->
                require(input.readLine()==SECOND_HEADER.trimEnd()){"Invalid second history header"}
                data class Block(val close:Long,val start:Long,val size:Long)
                val blocks=ArrayList<Block>()
                while(input.filePointer<input.length()){
                    val start=input.filePointer
                    val first=input.readLine()?:break
                    val fields=first.split(',',limit=9)
                    require(fields.size>=9){"Corrupted second history row"}
                    val close=fields[3].trim('"').toLongOrNull()?:error("Invalid market close")
                    val blockRows=if(source.name.startsWith("Kalshi-BTC-6m-"))KalshiStrategy92Audit.SECONDS else 900
                    repeat(blockRows-1){require(input.readLine()!=null){"Incomplete market block"}}
                    blocks.add(Block(close,start,input.filePointer-start))
                }
                dest.write(SECOND_HEADER.toByteArray(Charsets.UTF_8))
                val buffer=ByteArray(128*1024)
                for(block in blocks.sortedBy{it.close}){
                    input.seek(block.start)
                    var remaining=block.size
                    while(remaining>0L){
                        val read=input.read(buffer,0,minOf(buffer.size.toLong(),remaining).toInt())
                        if(read<=0)throw IOException("Second export truncated")
                        dest.write(buffer,0,read)
                        remaining-=read
                    }
                }
            }
        }
    }
    private fun secondDay(close:Long)=Instant.ofEpochSecond(close-1).atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString()
    private fun secondFile(directory:File,coin:String,close:Long)=File(directory,"Kalshi-"+coin+"-1s-"+secondDay(close)+".csv")
    // Every successful append contains exactly 900 rows. Discard only a torn last market on restart.
    private fun recoverSecondFile(file:File):Map<Long,String> = synchronized(writeLock){
        if(!file.isFile||file.length()==0L)return@synchronized emptyMap<Long,String>()
        val done=linkedMapOf<Long,String>()
        java.io.RandomAccessFile(file,"rw").use{f->
            require(f.readLine()==SECOND_HEADER.trimEnd()){"Unknown second CSV format"}
            var safe=f.filePointer
            var rows=0
            var market=0L
            var state=""
            while(true){
                val row=f.readLine()?:break
                val end=f.filePointer
                val fields=row.split("\",\"",limit=10)
                if(fields.size<10)break
                val close=fields[3].toLongOrNull()?:break
                val sec=fields[7].toLongOrNull()?:break
                val status=fields[0].removePrefix("\"")
                if(rows==0){market=close;state=status}
                if(close!=market||sec!=close-900L+rows)break
                rows++
                if(rows==900){
                    // Verify the last row actually ended with a newline.
                    f.seek(end-1);val newline=f.read()==10;f.seek(end)
                    if(!newline)break
                    done[market]=state;safe=end;rows=0
                }
            }
            if(f.length()!=safe)f.setLength(safe)
        }
        done
    }
    /** Recursively narrow crowded trade windows; one real trade per second is enough. */
    private fun sampleWindow(path:String,ticker:String,from:Long,until:Long,
                             cancel:()->Boolean,onRequest:()->Unit,onTrade:(JSONObject)->Unit){
        check(cancel)
        require(from<until)
        val response=get(path,mapOf("ticker" to ticker,"min_ts" to from.toString(),
            "max_ts" to (until-1L).toString(),"limit" to "1000"),cancel)
        onRequest()
        if(response.optString("cursor","").isNotEmpty()&&until-from>1L){
            val mid=from+(until-from)/2L
            sampleWindow(path,ticker,from,mid,cancel,onRequest,onTrade)
            sampleWindow(path,ticker,mid,until,cancel,onRequest,onTrade)
        }else{
            val page=response.getJSONArray("trades")
            for(i in 0 until page.length()){
                val trade=page.getJSONObject(i)
                val second=Instant.parse(trade.getString("created_time")).epochSecond
                if(second>=from&&second<until)onTrade(trade)
            }
        }
    }


    /** One completed Eastern session; only the final 360 seconds of each market.
     * Full cursor pagination, no interpolation or forward filling. */
    fun exportStrategy92(first:Long,last:Long,directory:File,cancel:()->Boolean,progress:(String)->Unit):String {
        val day=java.time.LocalDate.parse(KalshiStrategy92Audit.date(first))
        val expected=KalshiStrategy92Audit.closes(day)
        require(first==expected.first&&last==expected.last){"Invalid session"}
        require(Instant.now().epochSecond>=last){"Trading session not complete"}
        require(directory.isDirectory||directory.mkdirs()){"Cannot create audit directory"}
        synchronized(gate){next=0L;spacing=TARGET_SPACING_MS;cooldown=0L;successes=0}
        rateLimited.set(0)
        val cutoff=get("/historical/cutoff",emptyMap(),cancel)
        val marketCutoff=Instant.parse(cutoff.getString("market_settled_ts")).epochSecond
        val tradeCutoff=Instant.parse(cutoff.getString("trades_created_ts"))
        val markets=list("KXBTC15M",first,last,marketCutoff,cancel).groupBy{it.close}
        val file=File(directory,"Kalshi-BTC-6m-"+day+".csv")
        val tmp=File(directory,file.name+".tmp")
        var done=0;var matches=0;var exact=0;var late=0;var noMatch=0
        var noCheckpoint=0;var missing=0;var failed=0;var laterOnly=0;var rowsWithTrades=0
        var after430=0;var after430Matches=0
        val details=mutableListOf<String>()
        fun report():String = "BTC Strategy #92 | "+day+" | 8 AM–8 PM ET\n"+
            "$done/48 markets • $matches checkpoint matches ($exact in first second, $late in grace)\n"+
            "$noMatch out of range • $noCheckpoint missing/ambiguous checkpoint prints • $missing missing markets • $failed failed/ambiguous downloads\n"+
            "$laterOnly nonmatching markets with a later in-range print (NOT entries)\n"+
            "After 4:30 PM close: $after430Matches matches / $after430 markets\n"+
            "$rowsWithTrades observed trade seconds / "+(done*360)+" scheduled seconds\n"+
            "Trade-print proxy only; not bid/ask, fills or verified missed orders.\n\n"+
            details.joinToString("\n")
        try {
            tmp.bufferedWriter(Charsets.UTF_8).use { out ->
                out.write(SECOND_HEADER)
                for(close in first..last step 900L){
                    check(cancel)
                    val candidates=markets[close].orEmpty()
                    val market=candidates.singleOrNull()?:Market("KXBTC15M","",close,"","","")
                    val start=Instant.ofEpochSecond(close-360)
                    val end=Instant.ofEpochSecond(close)
                    val bars=arrayOfNulls<SecondBar>(360)
                    val checkpoint=mutableListOf<KalshiStrategy92Audit.Print>()
                    val ids=HashSet<String>()
                    var laterInRange=false
                    var state="OK"
                    var detail=""
                    var matched=false
                    val after=Instant.ofEpochSecond(close).atZone(java.time.ZoneId.of("America/New_York")).toLocalTime()>java.time.LocalTime.of(16,30)
                    if(after)after430++
                    if(candidates.size!=1){
                        state=if(candidates.isEmpty())"MISSING" else "AMBIGUOUS"
                        detail="Market lookup: "+candidates.size+" matches"
                        if(candidates.isEmpty())missing++ else failed++
                    }else{
                        try{
                            val paths=mutableListOf<String>()
                            if(start<tradeCutoff)paths.add("/historical/trades")
                            if(end>=tradeCutoff)paths.add("/markets/trades")
                            for(path in paths){
                                pages(path,mapOf("ticker" to market.ticker,"min_ts" to (close-361).toString(),
                                    "max_ts" to (close+1).toString()),"trades",cancel){a->
                                    for(i in 0 until a.length()){
                                        check(cancel)
                                        val q=a.getJSONObject(i)
                                        require(q.getString("ticker")==market.ticker){"Unexpected trade market"}
                                        val time=Instant.parse(q.getString("created_time"))
                                        if(time<start||time>=end||!ids.add(q.getString("trade_id")))continue
                                        val y=dollars(q,"yes_price").toBigDecimal()
                                        val n=dollars(q,"no_price").toBigDecimal()
                                        val size=str(q,"count_fp").ifEmpty{str(q,"count")}.toBigDecimal()
                                        require(y.signum()>=0&&y<=java.math.BigDecimal.ONE&&n.signum()>=0&&n<=java.math.BigDecimal.ONE&&size.signum()>=0)
                                        val sec=(time.epochSecond-start.epochSecond).toInt()
                                        val bar=bars[sec]?:SecondBar().also{bars[sec]=it}
                                        bar.add(time,y,n,size)
                                        val print=KalshiStrategy92Audit.Print(time,y,n)
                                        if(!time.isAfter(start.plusSeconds(2)))checkpoint.add(print)
                                        else if(KalshiStrategy92Audit.side(print)!=null)laterInRange=true
                                    }
                                }
                            }
                            val signal=KalshiStrategy92Audit.signal(close,checkpoint)
                            matched=signal.matched
                            if(matched){
                                matches++
                                if(signal.print!!.time.epochSecond==start.epochSecond)exact++ else late++
                                if(after)after430Matches++
                            }else{
                                if(signal.status=="NO_MATCH")noMatch++ else noCheckpoint++
                                if(laterInRange)laterOnly++
                            }
                            val print=signal.print
                            val price=if(signal.side=="YES")print?.yes else if(signal.side=="NO")print?.no else null
                            detail=signal.status+"; side="+(signal.side?:"NA")+
                                "; checkpoint="+(print?.time?.toString()?:"NA")+
                                "; yes="+(print?.yes?.toPlainString()?:"NA")+"; no="+(print?.no?.toPlainString()?:"NA")+
                                "; proxy_entry_c="+(price?.movePointRight(2)?.toPlainString()?:"NA")+
                                "; later_in_range="+laterInRange+"; settlement="+market.result
                        }catch(e:Exception){
                            check(cancel)
                            state="FAILED";failed++
                            detail=(e.message?:e.javaClass.simpleName).replace('\n',' ').replace('\r',' ').take(160)
                        }
                    }
                    check(cancel)
                    val batch=StringBuilder(64*1024)
                    for(i in 0 until 360){
                        val bar=if(state=="OK")bars[i] else null
                        val rowState=if(state!="OK")state else if(bar==null)"NO_TRADE" else "TRADE"
                        if(bar!=null)rowsWithTrades++
                        batch.append(line(rowState,market.series,market.ticker,close,market.result,market.target,market.settlement,
                            close-360+i,360-i,bar?.yo?.toPlainString(),bar?.yh?.toPlainString(),bar?.yl?.toPlainString(),bar?.yc?.toPlainString(),
                            bar?.no?.toPlainString(),bar?.nh?.toPlainString(),bar?.nl?.toPlainString(),bar?.nc?.toPlainString(),
                            if(state=="OK")bar?.volume?.toPlainString()?:"0" else "",if(state=="OK")bar?.count?:0L else "",
                            if(bar==null)"" else bar.firstTie||bar.lastTie,if(i==0)detail else ""))
                    }
                    out.write(batch.toString())
                    done++
                    details.add(KalshiStrategy92Audit.localTime(close)+" close / "+KalshiStrategy92Audit.localTime(close-360)+" checkpoint: "+detail)
                    progress(report())
                }
            }
            check(cancel)
            synchronized(writeLock){
                java.nio.file.Files.move(tmp.toPath(),file.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            return report()+"\n\n"+(if(missing+failed+noCheckpoint>0)"INCOMPLETE CHECKPOINT COVERAGE" else "All checkpoints have unambiguous prints")+
                " • 17,280 CSV rows saved. Download CSV for full per-second data."
        }finally{tmp.delete()}
    }

    fun exportSeconds(first:Long,last:Long,directory:File,cancel:()->Boolean,btcOnly:Boolean=false,progress:(String)->Unit):String{
        require(first<=last&&(last-first)%900L==0L)
        val selectedCoins=if(btcOnly)listOf("BTC") else coins
        require(directory.isDirectory||directory.mkdirs()){"Cannot create second export directory"}
        synchronized(gate){next=0L;spacing=TARGET_SPACING_MS;cooldown=0L;successes=0}
        rateLimited.set(0)
        val expected=selectedCoins.size*((last-first)/900L+1L)
        val complete=AtomicLong();val missing=AtomicLong();val failed=AtomicLong()
        val pagesRead=AtomicLong();val trades=AtomicLong();val seconds=AtomicLong()
        val perCoin=java.util.concurrent.ConcurrentHashMap<String,AtomicLong>()
        selectedCoins.forEach{perCoin[it]=AtomicLong()}
        val statusLock=Any()
        var lastStatus=0L;var lastRateTime=android.os.SystemClock.elapsedRealtime();var lastPages=0L;var rate=0.0
        fun status(force:Boolean=false)=synchronized(statusLock){
            val now=android.os.SystemClock.elapsedRealtime()
            if(force||now-lastStatus>=1000L){
                if(now-lastRateTime>=3000L){rate=(pagesRead.get()-lastPages)*1000.0/(now-lastRateTime);lastPages=pagesRead.get();lastRateTime=now}
                lastStatus=now
                progress((if(btcOnly)"BTC 1-second sampling: " else "1-second export: ")+(complete.get()+missing.get()+failed.get())+"/"+expected+" markets processed\n"+
                    complete.get()+" saved • "+missing.get()+" missing • "+failed.get()+" failed\n"+
                    trades.get()+(if(btcOnly)" sampled seconds" else " new trades processed")+" • "+seconds.get()+" second rows saved\n"+
                    String.format(java.util.Locale.US,"%.1f pages/sec • %d rate limits",rate,rateLimited.get())+"\n"+
                    selectedCoins.joinToString("  "){it+": "+perCoin.getValue(it).get()}+"\n"+
                    "Download individual daily CSVs anytime.")
            }
        }
        fun appendMarket(file:File,m:Market,bars:Array<SecondBar?>?,state:String,detail:String){
            val batch=StringBuilder(160*1024)
            for(i in 0 until 900){
                val b=bars?.get(i)
                val rowState=if(state!="OK")state else if(b==null)"NO_TRADE" else if(btcOnly)"TRADE_SAMPLE" else "TRADE"
                batch.append(line(rowState,m.series,m.ticker,m.close,m.result,m.target,m.settlement,m.close-900+i,900-i,
                    b?.yo?.toPlainString(),b?.yh?.toPlainString(),b?.yl?.toPlainString(),b?.yc?.toPlainString(),
                    b?.no?.toPlainString(),b?.nh?.toPlainString(),b?.nl?.toPlainString(),b?.nc?.toPlainString(),
                    if(state=="OK")b?.volume?.toPlainString()?:"0" else "",if(state=="OK")b?.count?:0L else "",
                    if(b==null)"" else b.firstTie||b.lastTie,
                    if(btcOnly&&state=="OK"&&i==0)"SAMPLED_ONE_TRADE_PER_SECOND; OHLC is sample only; volume and count are samples" else detail))
            }
            synchronized(writeLock){
                val start=file.length()
                try{
                    java.io.BufferedWriter(java.io.OutputStreamWriter(java.io.FileOutputStream(file,true),Charsets.UTF_8),128*1024).use{out->
                        if(start==0L)out.write(SECOND_HEADER)
                        out.write(batch.toString())
                    }
                }catch(e:Exception){
                    runCatching{java.io.RandomAccessFile(file,"rw").use{it.setLength(start)}}
                    throw e
                }
            }
            seconds.addAndGet(900)
        }
        status(true)
        val cutoff=get("/historical/cutoff",emptyMap(),cancel)
        val marketCutoff=Instant.parse(cutoff.getString("market_settled_ts")).epochSecond
        val tradeCutoff=Instant.parse(cutoff.getString("trades_created_ts"))
        // A daily CSV has one writer. Several days can download at once without
        // fighting over file append order, and completed markets resume safely.
        // Independent daily CSV writers hide network latency; the shared API rate gate remains enforced.
        val pool=Executors.newFixedThreadPool(if(btcOnly)12 else selectedCoins.size)
        val tasks=ExecutorCompletionService<Unit>(pool)
        try{
            var submitted=0
            for(coin in selectedCoins){
                check(cancel)
                val series="KX"+coin+"15M"
                val indexed=list(series,first,last,marketCutoff,cancel).groupBy{it.close}
                val dayBatches=(last downTo first step 900L).groupBy{secondDay(it)}
                for(dayCloses in dayBatches.values){
                    tasks.submit(Callable<Unit>{
                        val file=secondFile(directory,coin,dayCloses.first())
                        val saved=recoverSecondFile(file)
                        for(close in dayCloses){
                            check(cancel)
                            val old=saved[close]
                    if(old!=null){
                        when(old){"MISSING"->missing.incrementAndGet();"FAILED","AMBIGUOUS"->failed.incrementAndGet();else->complete.incrementAndGet()}
                        seconds.addAndGet(900);perCoin.getValue(coin).incrementAndGet();status();continue
                    }
                    val markets=indexed[close].orEmpty()
                    if(markets.size!=1){
                        val state=if(markets.isEmpty())"MISSING" else "AMBIGUOUS"
                        appendMarket(file,Market(series,"",close,"","",""),null,state,"Market lookup: "+markets.size+" matches")
                        if(markets.isEmpty())missing.incrementAndGet() else failed.incrementAndGet()
                    }else{
                        val m=markets.single()
                        val start=Instant.ofEpochSecond(close-900)
                        val end=Instant.ofEpochSecond(close)
                        val bars=arrayOfNulls<SecondBar>(900)
                        val seen=HashSet<String>()
                        var failure:String?=null
                        try{
                            val paths=mutableListOf<String>()
                            if(start<tradeCutoff)paths.add("/historical/trades")
                            if(end>=tradeCutoff)paths.add("/markets/trades")
                            fun receiveTrade(t:JSONObject){
                                require(t.getString("ticker")==m.ticker){"Unexpected trade market"}
                                val time=Instant.parse(t.getString("created_time"))
                                if(time<start||time>=end)return
                                if(!btcOnly&&!seen.add(t.getString("trade_id")))return
                                val y=dollars(t,"yes_price").toBigDecimal()
                                val n=dollars(t,"no_price").toBigDecimal()
                                val q=str(t,"count_fp").ifEmpty{str(t,"count")}.toBigDecimal()
                                require(y.signum()>=0&&y<=java.math.BigDecimal.ONE&&n.signum()>=0&&n<=java.math.BigDecimal.ONE&&q.signum()>=0){"Invalid trade fields"}
                                val index=(time.epochSecond-start.epochSecond).toInt()
                                if(btcOnly){
                                    val previous=bars[index]
                                    if(previous==null||time>previous.last!!){
                                        bars[index]=SecondBar().also{it.add(time,y,n,q)}
                                        if(previous==null)trades.incrementAndGet()
                                    }
                                }else{
                                    val bar=bars[index]?:SecondBar().also{bars[index]=it}
                                    bar.add(time,y,n,q)
                                    trades.incrementAndGet()
                                }
                            }
                            for(path in paths){
                                if(btcOnly){
                                    sampleWindow(path,m.ticker,start.epochSecond,end.epochSecond,cancel,
                                        onRequest={pagesRead.incrementAndGet();status()},
                                        onTrade={t->receiveTrade(t)})
                                }else{
                                    pages(path,mapOf("ticker" to m.ticker,"min_ts" to (close-901).toString(),"max_ts" to (close+1).toString()),"trades",cancel){a->
                                        check(cancel)
                                        for(i in 0 until a.length())receiveTrade(a.getJSONObject(i))
                                        pagesRead.incrementAndGet();status()
                                    }
                                }
                            }
                        }catch(e:Exception){
                            check(cancel)
                            failure=(e.message?:e.javaClass.simpleName).replace('\n',' ').replace('\r',' ').take(160)
                        }
                        check(cancel)
                        if(failure==null){
                            appendMarket(file,m,bars,"OK","")
                            complete.incrementAndGet()
                        }else{
                            appendMarket(file,m,null,"FAILED",failure)
                            failed.incrementAndGet()
                        }
                    }
                            perCoin.getValue(coin).incrementAndGet();status()
                        }
                    })
                    submitted++
                }
            }
            repeat(submitted){check(cancel);tasks.take().get()}
            status(true)
            return "1-second export finished: "+complete.get()+" complete, "+missing.get()+" missing, "+failed.get()+" failed; "+seconds.get()+" second rows in "+secondFiles(directory).size+" daily CSVs."
        }finally{
            pool.shutdownNow();client.dispatcher.cancelAll()
            while(!pool.awaitTermination(1,TimeUnit.SECONDS)){client.dispatcher.cancelAll()}
        }
    }
}
