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

/** Public Kalshi GET endpoints only. No credentials, order calls or live changes. */
internal class KalshiStopLossBacktest(private val cache:File){
    private val zone=ZoneId.of("America/New_York")
    private val http=OkHttpClient.Builder().callTimeout(30,TimeUnit.SECONDS).followRedirects(false).build()
    private var nextRequest=0L
    private data class Market(val ticker:String,val close:Long,val result:String,val archived:Boolean)
    private fun get(path:String,cancel:()->Boolean,progress:(String)->Unit):JSONObject{
        repeat(4){attempt->
            while(SystemClock.elapsedRealtime()<nextRequest){
                if(cancel())error("BACKTEST_CANCELLED")
                SystemClock.sleep(200)
            }
            if(cancel())error("BACKTEST_CANCELLED")
            nextRequest=SystemClock.elapsedRealtime()+1100
            try{
                http.newCall(Request.Builder().url("https://external-api.kalshi.com/trade-api/v2"+path).build()).execute().use{r->
                    if(r.isSuccessful)return JSONObject(r.body?.string().orEmpty())
                    if(r.code!=429&&r.code !in 500..599&&r.code!=408||attempt==3)error("Kalshi HTTP "+r.code)
                    val retry=if(r.code==429)(r.header("Retry-After")?.toLongOrNull()?:60L).coerceIn(2,3600) else (2L shl attempt)
                    nextRequest=SystemClock.elapsedRealtime()+retry*1000
                    progress("Kalshi retry ${attempt+2}/4 in ${retry}s")
                }
            }catch(e:IOException){if(attempt==3)throw e;nextRequest=SystemClock.elapsedRealtime()+(2L shl attempt)*1000}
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
                if(close in expected && ticker.matches(Regex("KXBTC15M-[A-Z0-9-]+")) && side in setOf("yes","no"))
                    result[ticker]=Market(ticker,close,side,archived)
            }
            cursor=r.optString("cursor")
            if(cursor.isNotBlank()&&!seen.add(cursor))error("Repeated market cursor")
            progress("Reading Kalshi market index • ${result.size} matching markets")
        }while(cursor.isNotBlank())
        return result.values.toList()
    }
    private fun quote(c:JSONObject,field:String):BigDecimal? =
        c.optJSONObject(field)?.optString("close_dollars")?.toBigDecimalOrNull()?.takeIf{it>=BigDecimal.ZERO&&it<=BigDecimal.ONE}
    private fun parse(r:JSONObject,m:Market):List<KalshiStopLossMath.Quote>?{
        val a=r.optJSONArray("candlesticks")?:return null
        val map=sortedMapOf<Long,KalshiStopLossMath.Quote>()
        for(i in 0 until a.length()){
            val c=a.getJSONObject(i);val t=c.optLong("end_period_ts")
            if(t !in (m.close-840)..(m.close-60)||(m.close-t)%60!=0L)continue
            val bid=quote(c,"yes_bid")?:continue
            val ask=quote(c,"yes_ask")?:continue
            if(bid>ask)continue
            val q=KalshiStopLossMath.Quote(t,bid,ask)
            if(map[t]?.let{it!=q}==true)return null
            map[t]=q
        }
        // No forward-filling holes; use same complete sample for every threshold.
        if(map.size!=14)return null
        return map.values.toList()
    }
    private fun cached(m:Market):List<KalshiStopLossMath.Quote>?=runCatching{
        parse(JSONObject(String(AtomicFile(File(cache,m.ticker+".json")).readFully(),Charsets.UTF_8)),m)
    }.getOrNull()
    private fun save(m:Market,r:JSONObject){
        runCatching{
            cache.mkdirs()
            val file=AtomicFile(File(cache,m.ticker+".json"));val stream=file.startWrite()
            try{stream.write(r.toString().toByteArray(Charsets.UTF_8));file.finishWrite(stream)}
            catch(e:Exception){file.failWrite(stream);throw e}
        }
    }
    fun run(cancel:()->Boolean,progress:(String)->Unit):String{
        val last=Instant.now().atZone(zone).toLocalDate().minusDays(1)
        val first=last.minusDays(99)
        val expected=linkedSetOf<Long>()
        for(d in 0 until 100){
            val day=first.plusDays(d.toLong())
            for(h in listOf(10,11,12,17,18))for(q in 0..3)
                expected.add(day.atTime(h,q*15).atZone(zone).toEpochSecond()+900)
        }
        val stats=KalshiStopLossMath.thresholds.map{KalshiStopLossMath.Stats(it)}
        val older=KalshiStopLossMath.thresholds.map{KalshiStopLossMath.Stats(it)}
        val newer=KalshiStopLossMath.thresholds.map{KalshiStopLossMath.Stats(it)}
        val split=first.plusDays(70).atStartOfDay(zone).toEpochSecond()
        val errors=mutableListOf<String>()
        var found=0;var scanned=0;var attempted=0;var wins=0
        try{
            val cutoff=Instant.parse(get("/historical/cutoff",cancel,progress).getString("market_settled_ts")).epochSecond
            val markets=mutableListOf<Market>()
            try{
                markets+=list("/markets?series_ticker=KXBTC15M&limit=1000&min_close_ts=${expected.first()-1}&max_close_ts=${expected.last()+1}",false,expected,cancel,progress)
            }catch(e:Exception){if(cancel())throw e;errors.add("Recent index: "+e.message)}
            if(expected.first()<cutoff||markets.map{it.close}.toSet().size<expected.size){
                try{markets+=list("/historical/markets?series_ticker=KXBTC15M&limit=1000",true,expected,cancel,progress)}
                catch(e:Exception){if(cancel())throw e;errors.add("Archive index: "+e.message)}
            }
            // Duplicate tickers across endpoints: prefer recent endpoint. Conflicting
            // different tickers for one expected close are not silently double counted.
            val chosen=markets.distinctBy{it.ticker}.groupBy{it.close}.values.filter{it.size==1}.map{it.single()}.sortedBy{it.close}
            found=chosen.size
            var idx=0
            while(idx<chosen.size){
                if(cancel())error("BACKTEST_CANCELLED")
                val firstMarket=chosen[idx]
                val group=chosen.drop(idx).take(if(firstMarket.archived)1 else 12)
                    .takeWhile{it.archived==firstMarket.archived&&it.close-firstMarket.close<=165*60}
                idx+=group.size
                val quotes=linkedMapOf<String,List<KalshiStopLossMath.Quote>>()
                for(m in group)cached(m)?.let{quotes[m.ticker]=it}
                val missing=group.filter{it.ticker !in quotes}
                if(missing.isNotEmpty()){
                    try{
                        val from=missing.first().close-900;val to=missing.last().close-60
                        val rows=if(firstMarket.archived){
                            val m=missing.single()
                            mapOf(m.ticker to get("/historical/markets/${m.ticker}/candlesticks?start_ts=$from&end_ts=$to&period_interval=1",cancel,progress))
                        }else{
                            val tickers=missing.joinToString(","){it.ticker}
                            val a=get("/markets/candlesticks?market_tickers=$tickers&start_ts=$from&end_ts=$to&period_interval=1",cancel,progress).getJSONArray("markets")
                            (0 until a.length()).map{a.getJSONObject(it)}.associateBy{it.optString("market_ticker")}
                        }
                        for(m in missing){
                            val row=rows[m.ticker]?:continue
                            val samples=parse(row,m)?:continue
                            quotes[m.ticker]=samples;save(m,row)
                        }
                    }catch(e:Exception){if(cancel())throw e;errors.add("${firstMarket.ticker}: "+e.message)}
                }
                for(m in group){
                    attempted++
                    val samples=quotes[m.ticker]?:continue
                    scanned++
                    val trade=KalshiStopLossMath.trade(m.close,samples,m.result=="yes")?:continue
                    if(trade.won)wins++
                    for(s in stats)s.add(trade)
                    for(s in if(m.close<split)older else newer)s.add(trade)
                }
                progress("Stop-loss backtest • $attempted/$found markets • $scanned complete • ${stats.first().trades} signals")
            }
        }catch(e:Exception){errors.add(e.message?:e.javaClass.simpleName)}
        return buildString{
            appendLine("KALSHI BTC 15-MIN STOP-LOSS COMPARISON")
            appendLine("$first through $last | 100 completed ET days | 10 AM–1 PM and 5 PM–7 PM")
            appendLine("Exact 50c observed -> 60–69c within 120 seconds | entry minutes 12, 10, 9, 8, 7, 5 | first qualifying side per market.")
            appendLine("Official market settlement and 1-minute YES bid/ask closes; NO ask=1−YES bid, NO bid=1−YES ask. Entry at observed ask; exit at first subsequent positive bid at/below entry × (1−stop%). No opening or expiry quote used; 14 complete pre-expiry minute closes required. Zero bid is not fillable. Missing quote markets excluded equally.")
            appendLine("Fixed 100 contracts per trade; gross excludes fees; stressed net assumes 2c/contract per entry and per stop exit (not actual fees). No position compounding, order size/depth, live fill or intra-minute replay.")
            appendLine("Markets expected=${expected.size} found=$found attempted=$attempted complete=$scanned | entries=${stats.first().trades} | settlement wins=$wins")
            if(scanned!=expected.size||errors.isNotEmpty())appendLine("PARTIAL COVERAGE: do not treat missing data as losses or complete results.")
            appendLine("Compare all thresholds on the same chronological trades. Drawdown is peak-to-trough cumulative stressed P&L.")
            stats.forEach{appendLine(it.line())}
            appendLine("\nOLDER 70 DAYS: threshold comparison")
            older.forEach{appendLine(it.line())}
            appendLine("\nNEWER 30 DAYS: chronological holdout comparison")
            newer.forEach{appendLine(it.line())}
            if(errors.isNotEmpty()){appendLine("DATA ERRORS:");errors.take(100).forEach{appendLine(it)};appendLine("Total errors=${errors.size}")}
        }
    }
}
