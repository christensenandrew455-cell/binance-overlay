package com.decisionoverlay.checker

import java.io.File
import java.io.Writer
import java.time.Instant
import org.json.JSONObject

/** Export observations, not trades. The same UTC window is used for all series. */
internal object KalshiRawHistoryExport {
    val series=listOf("KXBTC15M","KXETH15M","KXXRP15M","KXSOL15M","KXHYPE15M","KXDOGE15M","KXBNB15M","KXZEC15M","KXNEAR15M")
    const val SLOTS=960
    val fields=listOf("open","high","low","close")
    val priceFields=fields+listOf("mean","previous")
    val header=(listOf("series","market_ticker","market_close_epoch","official_open_utc","settlement_epoch","floor_strike","official_result","minute_end_epoch","minutes_left","status","source")+
        fields.map{"yes_bid_${it}_c"}+fields.map{"yes_ask_${it}_c"}+
        fields.map{"no_bid_${it}_c"}+fields.map{"no_ask_${it}_c"}+
        priceFields.map{"trade_price_${it}_c"}+listOf("volume_contracts","open_interest_contracts")).joinToString(",")
    internal fun csv(values:List<Any?>)=values.joinToString(","){v->
        val s=v?.toString().orEmpty()
        if(s.any{it==','||it=='"'||it=='\n'||it=='\r'}) "\""+s.replace("\"","\"\"")+"\"" else s
    }
    internal fun row(series:String,ticker:String,close:Long,open:String?,settlement:Long?,target:String?,result:String?,
        candle:JSONObject?,status:String,source:String,price:(JSONObject,String,String)->Double?):String{
        val at=candle?.optLong("end_period_ts",Long.MIN_VALUE)?.takeIf{it!=Long.MIN_VALUE}
        fun prices(field:String,keys:List<String>)=keys.map{key->candle?.let{price(it,field,key)}}
        val bid=prices("yes_bid",fields);val ask=prices("yes_ask",fields)
        // Complement the opposing YES quote. Reverse high/low for NO.
        fun complement(p:List<Double?>)=listOf(p[0],p[2],p[1],p[3]).map{it?.let{v->java.math.BigDecimal.valueOf(100).subtract(java.math.BigDecimal.valueOf(v)).stripTrailingZeros().toPlainString()}}
        fun count(key:String):String?=candle?.let{c->listOf(key+"_fp",key).firstNotNullOfOrNull{k->c.optString(k).takeIf{it.toBigDecimalOrNull()!=null}}}
        return csv(listOf(series,ticker,close,open,settlement,target,result,at,at?.let{(close-it)/60},status,source)+
            bid+ask+complement(ask)+complement(bid)+prices("price",priceFields)+listOf(count("volume"),count("open_interest")))
    }
    fun run(cache:File,destination:File,cancel:()->Boolean,progress:(String)->Unit):String{
        cache.mkdirs()
        // Keep the same ten-day sample on retry; reuse the old per-ticker candle cache.
        val snapshot=File(cache,"raw-nine-coin-export-end-v1.txt")
        val end=runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0L&&it%900L==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{snapshot.writeText(it.toString())}
        val summaries=mutableListOf<String>()
        var total=0
        destination.bufferedWriter(Charsets.UTF_8).use{out->
            val lock=Any()
            out.appendLine(header)
            for((i,s) in series.withIndex()){
                if(cancel())error("BACKTEST_CANCELLED")
                progress("Raw Kalshi history • ${i+1}/${series.size} • $s")
                var complete=0
                val audit=KalshiStopLossBacktest(cache,s,true,true,rawRows={line->
                    synchronized(lock){out.appendLine(line)}
                }).runSeries(end,cancel,{msg->progress("${i+1}/${series.size} • $msg")},SLOTS){complete=it.size}
                synchronized(lock){out.flush()}
                total+=complete
                summaries.add("$s: $complete/$SLOTS complete"+if(audit.contains("PARTIAL COVERAGE"))" (partial)" else "")
            }
        }
        if(cancel())error("BACKTEST_CANCELLED")
        return buildString{
            appendLine("KALSHI RAW 10-DAY EXPORT — NO STRATEGY TESTS")
            appendLine("UTC ${Instant.ofEpochSecond(end-SLOTS*900L)} to ${Instant.ofEpochSecond(end)}")
            appendLine("Complete market coverage=$total/${SLOTS*series.size}")
            if(total!=SLOTS*series.size||summaries.any{it.contains("(partial)")})appendLine("PARTIAL COVERAGE: available observations retained; missing slots/minutes are not invented.")
            summaries.forEach{appendLine(it)}
            appendLine("CSV contains one-minute observations, original timestamps, YES and derived NO bid/ask OHLC in cents, trade OHLC/mean/previous, volume, open interest, official market result, target and settlement timestamp when available. Missing fields are blank. Missing or conflicting observations are labeled; opening/expiry observations retained if returned. No inferred fills.")
            appendLine("Download the CSV and upload it for offline research. No live orders or strategy calculations were run.")
        }
    }
}
