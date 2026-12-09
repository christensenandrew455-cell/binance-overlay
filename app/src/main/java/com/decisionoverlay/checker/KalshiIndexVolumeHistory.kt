package com.decisionoverlay.checker

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.abs

/** Read-only synchronized historical index / aggressive volume study. */
internal object KalshiIndexVolumeHistory {
    const val SELECTOR="INDEX_VOLUME_FOUR_COIN"
    const val BTC_SECOND_SELECTOR="BRTI_FIXED_SECONDS_20261126_20261205"
    const val BTC_SECOND_HEADER="second_epoch,utc_timestamp,bitcoin_price_usd,status"
    const val BTC_SECOND_PREFIX="Kalshi-BRTI-1s-"
    fun btcSecondRange():LongRange =
        Instant.parse("2026-11-26T00:00:00Z").epochSecond..Instant.parse("2026-12-06T00:00:00Z").epochSecond

    /** Fixed UTC range, upper endpoint excluded. Only the actual BRTI observations
     * at exact second boundaries are accepted; gaps are explicit, never interpolated. */
    fun exportBtcSeconds(first:Long,last:Long,directory:File,cancel:()->Boolean,progress:(String)->Unit):String {
        require(first==btcSecondRange().first && last==btcSecondRange().last)
        require(directory.isDirectory||directory.mkdirs())
        val workers=java.util.concurrent.Executors.newFixedThreadPool(PARALLEL_REQUESTS)
        val aborted=java.util.concurrent.atomic.AtomicBoolean(false)
        val stopped={cancel()||aborted.get()||Thread.currentThread().isInterrupted}
        var totalValid=0
        var hoursDone=0
        try {
            for(day in first until last step 86400L) {
                check(stopped)
                val date=Instant.ofEpochSecond(day).atOffset(ZoneOffset.UTC).toLocalDate().toString()
                val file=File(directory,BTC_SECOND_PREFIX+date+".csv")
                val price=DoubleArray(86400){Double.NaN}
                // Resume a fully validated completed UTC day without requesting it again.
                val cached=runCatching {
                    if(!file.isFile)false else file.bufferedReader().use { reader ->
                        if(reader.readLine()!=BTC_SECOND_HEADER)false else {
                            var i=0
                            var valid=true
                            while(i<86400){
                                if(i%1024==0)check(stopped)
                                val fields=reader.readLine()?.split(',')?:break
                                if(fields.size!=4||fields[0].toLongOrNull()!=day+i||
                                    fields[1]!=Instant.ofEpochSecond(day+i).toString()||
                                    fields[3]!="OK"||fields[2].toDoubleOrNull()?.let{it.isFinite()&&it>0}!=true){valid=false;break}
                                i++
                            }
                            valid&&i==86400&&reader.readLine()==null
                        }
                    }
                }.getOrDefault(false)
                check(stopped)
                if(cached){
                    totalValid+=86400;hoursDone+=24
                    progress("BRTI: $hoursDone/240 hours • $date cached; $totalValid/864000 valid seconds")
                    continue
                }
                val completed=java.util.concurrent.ExecutorCompletionService<Boolean>(workers)
                for(hour in day until day+86400L step 3600L)
                    completed.submit(java.util.concurrent.Callable{indexHour("BRTI",hour,day,price,stopped)})
                repeat(24){
                    var f:java.util.concurrent.Future<Boolean>?=null
                    while(f==null){check(stopped);f=completed.poll(250,TimeUnit.MILLISECONDS)}
                    try{f!!.get()}catch(e:java.util.concurrent.ExecutionException){throw (e.cause?:e)}
                    hoursDone++
                    progress("BRTI: $hoursDone/240 hours • $date • exact one-second USD index")
                }
                val valid=price.count{it.isFinite()}
                val tmp=File(directory,file.name+".tmp")
                try{
                    tmp.bufferedWriter().use { out ->
                        out.appendLine(BTC_SECOND_HEADER)
                        for(i in price.indices){
                            if(i%1024==0)check(stopped)
                            val second=day+i
                            val value=price[i]
                            out.appendLine("$second,${Instant.ofEpochSecond(second)},${if(value.isFinite())value.toString() else ""},${if(value.isFinite())"OK" else "MISSING"}")
                        }
                    }
                    check(stopped)
                    check(tmp.renameTo(file)){"Could not publish BRTI day"}
                }finally{tmp.delete()}
                totalValid+=valid
                progress("BRTI: $hoursDone/240 hours • $date saved; $totalValid/864000 valid seconds")
            }
        }finally{
            aborted.set(true)
            workers.shutdownNow()
            workers.awaitTermination(120,TimeUnit.SECONDS)
        }
        val missing=864000-totalValid
        return "BRTI export ${if(missing==0)"complete" else "INCOMPLETE"}: $totalValid/864000 actual seconds; $missing missing. Nov 26–Dec 5 UTC (10 daily CSVs). Download CSV files. Missing values are not filled."
    }
    const val TITLE="BTC/ETH/SOL/XRP 10-day index and volume study"
    fun closes(now:Instant):LongRange=TenDayCoins.closes(now)
    val SERIES=listOf("KXBTC15M","KXETH15M","KXSOL15M","KXXRP15M")
    private val ids=mapOf("KXBTC15M" to "BRTI","KXETH15M" to "ETHUSD_RTI","KXSOL15M" to "SOLUSD_RTI","KXXRP15M" to "XRPUSD_RTI")
    private const val endpoint="https://binance-overlay.vercel.app/api/kalshi"
    private const val PARALLEL_REQUESTS=4
    private val rateGate=Any()
    private var nextIndexRequest=0L
    private val http=OkHttpClient.Builder().callTimeout(120,TimeUnit.SECONDS).followRedirects(false).build()
    @Volatile private var token:String?=null
    fun clear(){token=null}
    private fun request(body:JSONObject,auth:String?=null):Request {
        val r=Request.Builder().url(endpoint).post(body.toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
        if(auth!=null)r.header("Authorization","Bearer "+auth)
        return r.build()
    }
    fun authorize(password:String){
        clear()
        http.newCall(request(JSONObject().put("action","index_history_session").put("password",password))).execute().use{r->
            require(r.isSuccessful){"INDEX_AUTH_HTTP_"+r.code}
            val session=JSONObject(r.body?.string().orEmpty())
            val t=session.getString("sessionToken")
            require(t.length in 60..2048)
            token=t
        }
    }
    data class Market(val series:String,val ticker:String,val close:Long,val result:String,val strike:Double,val finalValue:Double)
    private data class Volume(val buy:DoubleArray=DoubleArray(86400){Double.NaN},val sell:DoubleArray=DoubleArray(86400){Double.NaN})
    private fun check(cancel:()->Boolean){if(cancel()||Thread.currentThread().isInterrupted)error("BACKTEST_CANCELLED")}
    private fun pause(ms:Long,cancel:()->Boolean){
        var left=ms
        while(left>0){check(cancel);val n=minOf(200L,left);Thread.sleep(n);left-=n}
    }
    private fun acquireIndex(cancel:()->Boolean){
        while(true){
            check(cancel)
            val wait=synchronized(rateGate){
                val now=android.os.SystemClock.elapsedRealtime()
                if(now>=nextIndexRequest){nextIndexRequest=now+400L;0L}else nextIndexRequest-now
            }
            if(wait==0L)return
            pause(minOf(wait,200L),cancel)
        }
    }
    private fun deferIndex(ms:Long){
        synchronized(rateGate){
            nextIndexRequest=maxOf(nextIndexRequest,android.os.SystemClock.elapsedRealtime()+ms)
        }
    }
    internal fun archiveSecond(raw:Long):Long = when {
        raw>=1000000000000000L->raw/1000000
        raw>=1000000000000L->raw/1000
        else->raw
    }
    private fun volume(symbol:String,day:Long,cancel:()->Boolean):Volume {
        val date=Instant.ofEpochSecond(day).atOffset(ZoneOffset.UTC).toLocalDate().toString()
        val pair=symbol+"USDT"
        val name="$pair-1s-$date"
        val url="https://data.binance.vision/data/spot/daily/klines/$pair/1s/$name.zip"
        repeat(3){attempt->
            check(cancel)
            try{
                http.newCall(Request.Builder().url(url).build()).execute().use{r->
                    if(r.code==404)return Volume()
                    if(!r.isSuccessful)throw IOException("BINANCE_ARCHIVE_HTTP_"+r.code)
                    val out=Volume()
                    val seen=BooleanArray(86400)
                    val body=r.body?:throw IOException("EMPTY_BINANCE_ARCHIVE")
                    ZipInputStream(body.byteStream()).use{zip->
                        val entry=zip.nextEntry?:throw IOException("EMPTY_BINANCE_ZIP")
                        require(entry.name.substringAfterLast('/')=="$name.csv"){"UNEXPECTED_BINANCE_ARCHIVE"}
                        val reader=zip.bufferedReader()
                        var lines=0
                        while(true){
                            val line=reader.readLine()?:break
                            if(++lines%512==0)check(cancel)
                            val f=line.split(',')
                            if(f.size<11)continue
                            val raw=f[0].toLongOrNull()?:continue
                            val at=archiveSecond(raw)-day
                            if(at !in 0L..86399L)continue
                            val i=at.toInt()
                            // Quote asset volume, not maker volume or order-book size.
                            val total=f[7].toDoubleOrNull()?:continue
                            val buy=f[10].toDoubleOrNull()?:continue
                            if(!total.isFinite()||!buy.isFinite()||buy<0||total<buy||seen[i]){
                                out.buy[i]=Double.NaN;out.sell[i]=Double.NaN;seen[i]=true;continue
                            }
                            seen[i]=true
                            out.buy[i]=buy;out.sell[i]=total-buy
                        }
                    }
                    return out
                }
            }catch(e:IOException){if(attempt==2)throw e;pause(2000L*(attempt+1),cancel)}
        }
        error("BINANCE_ARCHIVE_FAILED")
    }
    private fun indexHour(id:String,hour:Long,day:Long,prices:DoubleArray,cancel:()->Boolean):Boolean {
        val auth=token?:error("INDEX_HISTORY_AUTH_REQUIRED")
        repeat(4){attempt->
            check(cancel)
            try{
                acquireIndex(cancel)
                val req=request(JSONObject().put("action","index_history_hour").put("id",id).put("hour",hour),auth)
                http.newCall(req).execute().use{r->
                    if(r.code==401||r.code==403)error("INDEX_HISTORY_ACCESS_DENIED_"+r.code)
                    if(r.code==404)return false
                    if(r.code==429){
                        val delay=(r.header("Retry-After")?.toLongOrNull()?: (2L shl attempt)).coerceIn(2L,3600L)*1000
                        deferIndex(delay)
                        throw IOException("INDEX_HISTORY_RATE_LIMITED")
                    }
                    if(!r.isSuccessful)throw IOException("INDEX_HISTORY_HTTP_"+r.code)
                    val data=JSONObject(r.body?.string().orEmpty()).getJSONObject("data")
                    val a=data.optJSONArray("payload")?:return false
                    val seen=BooleanArray(3600)
                    var valid=0
                    for(i in 0 until a.length()){
                        if(i%1024==0)check(cancel)
                        val v=a.getJSONObject(i)
                        val ms=v.optLong("time",-1)
                        // Keep only exact one-second boundaries, never use a later subsecond tick.
                        if(ms<0||ms%1000L!=0L)continue
                        val sec=ms/1000
                        if(sec<hour||sec>=hour+3600)continue
                        val value=v.optDouble("value",Double.NaN)
                        if(!value.isFinite()||value<=0)continue
                        val j=(sec-day).toInt()
                        val k=(sec-hour).toInt()
                        if(seen[k]&&prices[j]!=value){prices[j]=Double.NaN;continue}
                        if(!seen[k]){seen[k]=true;prices[j]=value;valid++}
                    }
                    return valid>0
                }
            }catch(e:IOException){if(attempt==3)throw e;pause(2000L*(1L shl attempt),cancel)}
        }
        return false
    }
    private fun fmt(v:Double)=if(v.isFinite())v.toString() else ""
    private fun values(a:DoubleArray,start:Int,end:Int)= (start until end).joinToString(";"){i->fmt(a.getOrElse(i){Double.NaN})}
    private data class Stat(var n:Int=0,var reversed:Int=0){
        fun add(win:Boolean){n++;if(win)reversed++}
        override fun toString()=if(n==0)"no observations" else "$reversed/$n ("+String.format(java.util.Locale.US,"%.2f",100.0*reversed/n)+"%)"
    }
    internal fun aggressiveShare(buy:Double,sell:Double,againstAbove:Boolean):Double =
        if(!buy.isFinite()||!sell.isFinite()||buy<0||sell<0||buy+sell<=0)Double.NaN else (if(againstAbove)sell else buy)/(buy+sell)
    private fun sum(a:DoubleArray,start:Int,end:Int):Double {
        if(start<0||end>a.size||start>=end)return Double.NaN
        var x=0.0
        for(i in start until end){if(!a[i].isFinite())return Double.NaN;x+=a[i]}
        return x
    }
    private fun stats(m:Market,p:DoubleArray,v:Volume,close:Int,seconds:Int,group:MutableMap<String,Stat>,split:String){
        val at=close-seconds
        val price=p.getOrElse(at){Double.NaN}
        if(!price.isFinite()||!m.strike.isFinite()||m.strike<=0||price==m.strike||m.result !in setOf("yes","no"))return
        val buy=sum(v.buy,at-5,at);val sell=sum(v.sell,at-5,at)
        val base=sum(v.buy,at-65,at-5)+sum(v.sell,at-65,at-5)
        val above=price>m.strike
        val share=aggressiveShare(buy,sell,above)
        val surge=(buy+sell)*12/base
        if(!share.isFinite()||!surge.isFinite()||base<=0)return
        val reversed=if(above)m.result=="no" else m.result=="yes"
        val near=abs(price-m.strike)/m.strike*10000<=2.0
        val pressure=share>=0.75&&surge>=3.0
        val key="$split ${m.series} ${seconds}s"
        group.getOrPut("$key all"){Stat()}.add(reversed)
        if(near)group.getOrPut("$key near"){Stat()}.add(reversed)
        if(near&&pressure)group.getOrPut("$key near+pressure"){Stat()}.add(reversed)
        if(near&&!pressure)group.getOrPut("$key near without pressure"){Stat()}.add(reversed)
    }
    fun export(markets:List<Market>,first:Long,last:Long,destination:File,cancel:()->Boolean,progress:(String)->Unit):String{
        val byDay=markets.groupBy{it.series to Math.floorDiv(it.close-1,86400L)*86400L}
        val groups=byDay.toSortedMap(compareBy<Pair<String,Long>>{it.first}.thenBy{it.second})
        val stats=linkedMapOf<String,Stat>()
        var done=0;var complete=0;var noMarket=0
        val coverage=linkedMapOf<String,Int>()
        val holdout=last-3L*86400
        val workers=java.util.concurrent.Executors.newFixedThreadPool(PARALLEL_REQUESTS)
        val aborted=java.util.concurrent.atomic.AtomicBoolean(false)
        val stopped={cancel()||aborted.get()||Thread.currentThread().isInterrupted}
        fun <T> await(f:java.util.concurrent.Future<T>):T {
            while(true){
                check(stopped)
                try{return f.get(250,TimeUnit.MILLISECONDS)}catch(_:java.util.concurrent.TimeoutException){}catch(e:java.util.concurrent.ExecutionException){throw (e.cause?:e)}
            }
        }
        try{
        destination.bufferedWriter().use{out->
            out.appendLine("series,market_ticker,close_epoch,official_result,target_index,official_final_index,index_id,volume_source,start_epoch,seconds,index_valid_seconds,volume_valid_seconds,status,index_prices_semicolon,aggressive_buy_quote_volume_semicolon,aggressive_sell_quote_volume_semicolon")
            for((key,rows) in groups){
                check(cancel)
                val (series,day)=key
                val id=ids.getValue(series)
                val coin=series.removePrefix("KX").removeSuffix("15M")
                val date=Instant.ofEpochSecond(day).atOffset(ZoneOffset.UTC).toLocalDate()
                progress("Volume study: $done/${markets.size} markets • $coin $date\nDownloading Binance one-second volume")
                val volumeFuture=workers.submit(java.util.concurrent.Callable{volume(coin,day,stopped)})
                val price=DoubleArray(86400){Double.NaN}
                val hours=rows.filter{it.ticker.isNotBlank()}.map{Math.floorDiv(it.close-1,3600L)*3600L}.distinct().sorted()
                val completed=java.util.concurrent.ExecutorCompletionService<Boolean>(workers)
                // Each hourly worker writes a disjoint region of the daily price array.
                for(hour in hours)completed.submit(java.util.concurrent.Callable{indexHour(id,hour,day,price,stopped)})
                var received=0
                while(received<hours.size){
                    check(stopped)
                    val f=completed.poll(250,TimeUnit.MILLISECONDS)?:continue
                    if(!await(f))coverage[series]=(coverage[series]?:0)+1
                    received++
                    progress("Volume study: $done/${markets.size} markets • $coin $date\nKalshi index hours $received/${hours.size} • parallel downloads")
                }
                val vol=await(volumeFuture)
                for(m in rows.sortedBy{it.close}){
                    check(cancel)
                    val end=(m.close-day).toInt()
                    val start=end-180
                    val pc=(start until end).count{price.getOrElse(it){Double.NaN}.isFinite()}
                    val vc=(start until end).count{vol.buy.getOrElse(it){Double.NaN}.isFinite()&&vol.sell.getOrElse(it){Double.NaN}.isFinite()}
                    val status=when{
                        m.ticker.isBlank()->"MISSING_MARKET"
                        !m.strike.isFinite()||!m.finalValue.isFinite()->"MISSING_MARKET_TERMS"
                        pc==180&&vc==180->"COMPLETE"
                        else->"INCOMPLETE"
                    }
                    if(status=="COMPLETE")complete++
                    if(status=="MISSING_MARKET")noMarket++
                    out.appendLine(listOf(series,m.ticker,m.close,m.result,fmt(m.strike),fmt(m.finalValue),id,"BINANCE_GLOBAL_SPOT_${coin}USDT_QUOTE",m.close-180,180,pc,vc,status,values(price,start,end),values(vol.buy,start,end),values(vol.sell,start,end)).joinToString(","))
                    if(m.ticker.isNotBlank())for(t in listOf(60,30,15,5))stats(m,price,vol,end,t,stats,if(m.close<=holdout)"First 7d" else "Last 3d")
                    done++
                }
                out.flush()
            }
        }
        }finally{
            aborted.set(true)
            workers.shutdownNow()
            workers.awaitTermination(120,TimeUnit.SECONDS)
        }
        return buildString{
            appendLine(TITLE)
            appendLine("UTC closes: ${Instant.ofEpochSecond(first)} through ${Instant.ofEpochSecond(last)}")
            appendLine("Markets: $done; complete 180s: $complete; missing markets: $noMarket; missing index hours: $coverage")
            appendLine("DOWNLOAD includes every market, 180 one-second index prices and Binance aggressive buy/sell quote volumes. Empty cells are missing, not zero. Binance global spot USDT volume is not Binance.US volume.")
            appendLine("Exploratory reversal comparison: final settlement opposite index side at 60/30/15/5s. Near = <=2 basis points from strike. Pressure = >=75% opposite aggressive volume in prior 5s and >=3x prior 60s volume rate. No actual order or fill claims.")
            for((k,v) in stats)appendLine("$k: $v")
        }
    }
}
