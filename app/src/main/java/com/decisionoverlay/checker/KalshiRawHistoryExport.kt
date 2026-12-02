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

    // Independent validation period: the 100 days immediately before the 10-day discovery sample.
    internal val validationSeries=listOf("KXBTC15M","KXBNB15M","KXETH15M","KXDOGE15M")
    internal const val VALIDATION_SLOTS=9600
    internal val validationHeader=(listOf("series","market_close_epoch","settlement_epoch","official_result","status")+
        (14 downTo 1).flatMap{left->listOf("yes_bid_${left}_c","yes_ask_${left}_c")}).joinToString(",")
    internal fun validationRow(series:String,close:Long,m:Kalshi40Research.Market?):String{
        val quotes=m?.quotes?.associateBy{it.left}.orEmpty()
        return csv(listOf(series,close,m?.settlementEpoch,m?.let{if(it.yesWon)"yes" else "no"},
            if(m==null)"MISSING_OR_INCOMPLETE" else "COMPLETE")+
            (14 downTo 1).flatMap{left->listOf(quotes[left]?.bid,quotes[left]?.ask)})
    }
    fun runValidation(cache:File,destination:File,cancel:()->Boolean,progress:(String)->Unit):String{
        // Fixed to the uploaded discovery CSV: 2026-11-22 19:15 UTC to Dec 2 19:15 UTC.
        val end=Instant.parse("2026-11-22T19:15:00Z").epochSecond
        val summaries=mutableListOf<String>()
        var total=0
        destination.bufferedWriter(Charsets.UTF_8).use{out->
            out.appendLine(validationHeader)
            for((i,s) in validationSeries.withIndex()){
                if(cancel())error("BACKTEST_CANCELLED")
                progress("100-day validation data • ${i+1}/4 • $s")
                var complete=emptyList<Kalshi40Research.Market>()
                val audit=KalshiStopLossBacktest(cache,s,true,true).runSeries(end,cancel,{msg->progress("${i+1}/4 • $msg")},VALIDATION_SLOTS){complete=it}
                val indexed=complete.associateBy{it.index}
                for(idx in 0 until VALIDATION_SLOTS){
                    if(cancel())error("BACKTEST_CANCELLED")
                    val close=end-(VALIDATION_SLOTS-1-idx)*900L
                    out.appendLine(validationRow(s,close,indexed[idx]))
                }
                out.flush()
                total+=complete.size
                summaries.add("$s: ${complete.size}/$VALIDATION_SLOTS complete"+if(audit.contains("PARTIAL COVERAGE"))" (partial)" else "")
            }
        }
        return buildString{
            appendLine("KALSHI FOUR-COIN RAW VALIDATION — 100 DAYS")
            appendLine("UTC ${Instant.ofEpochSecond(end-VALIDATION_SLOTS*900L)} to ${Instant.ofEpochSecond(end)}")
            appendLine("Independent period; excludes the ten-day discovery sample.")
            appendLine("Complete market coverage=$total/${VALIDATION_SLOTS*validationSeries.size}")
            if(total!=VALIDATION_SLOTS*validationSeries.size||summaries.any{it.contains("(partial)")})appendLine("PARTIAL COVERAGE: incomplete or absent markets explicitly marked.")
            summaries.forEach{appendLine(it)}
            appendLine("Compact CSV: one row per market with 14 minute-end YES bid/ask pairs in cents, official outcome and settlement timestamp. NO ask=100-YES bid; NO bid=100-YES ask. No strategy tests or live orders.")
        }
    }
}
