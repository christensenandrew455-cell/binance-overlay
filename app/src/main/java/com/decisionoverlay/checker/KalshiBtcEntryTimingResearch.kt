package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Keep exits fixed, change only time of entry. No live trading calls. */
internal object KalshiBtcEntryTimingResearch {
    private val zone=ZoneId.of("America/New_York")
    private val config=KalshiBtcTrailingResearch.Config(30,11,0)
    // Same 96 scheduled markets as the previous one-day exit-grid report.
    private val sampleEnd=Instant.parse("2026-12-02T15:15:00Z").epochSecond
    private fun f(x:Double)=String.format(Locale.US,"%.2f",x)
    private fun money(c:Long)=f(c/100.0)
    internal fun hour(at:Long)=Instant.ofEpochSecond(at).atZone(zone).hour
    internal data class Window(val type:String,val start:Int=0,val length:Int=24,val high:Int=14,val low:Int=1){
        fun allows(at:Long,left:Int)=left in low..high && (hour(at)-start+24)%24<length
        fun name():String{
            val hours=if(length==24)"ALL" else String.format(Locale.US,"%02d:00–%02d:00",start,(start+length)%24)
            return "$hours | $high..$low left"
        }
    }
    private data class Row(val window:Window,val policy:String,val available:Int,val r:KalshiBtcTrailingResearch.Result){
        fun csv()=listOf(policy,window.type,window.start,window.length,window.high,window.low,window.name(),
            available,r.trades,r.profits,r.losses,r.flat,if(r.trades==0)"NA" else f(100.0*r.profits/r.trades),
            r.zeroPayout,r.stops,r.settled,money(r.end),money(r.end-10000),money(r.end-10000+r.fees),money(r.fees),
            f(r.maxDD),money(r.oneContractNet),if(r.oneContractTrades==0)"NA" else f(r.oneContractNet.toDouble()/r.oneContractTrades),
            r.skipped,f(r.peakExposure)).joinToString(",")
    }
    internal fun windows():List<Window> = buildList {
        add(Window("BASELINE"))
        for(left in 14 downTo 1)add(Window("MINUTE",high=left,low=left))
        for(high in 14 downTo 2)for(low in 1 until high)if(high!=14||low!=1)add(Window("MINUTE_RANGE",high=high,low=low))
        for(h in 0..23)add(Window("HOUR",start=h,length=1))
        for(h in 0..23)for(left in 14 downTo 1)add(Window("HOUR_MINUTE",start=h,length=1,high=left,low=left))
        for(length in 2..23)for(h in 0..23)add(Window("HOUR_RANGE",start=h,length=length))
    }
    internal fun report(markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean,progress:(String)->Unit):String{
        val source=KalshiBtcTrailingResearch
        val base=source.entries(markets,end,30).trades
        val windows=windows()
        val rows=ArrayList<Row>(windows.size*2)
        for((i,w) in windows.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            val first=base.filter{w.allows(it.entryAt,((it.close-it.entryAt)/60).toInt())}
            rows.add(Row(w,"FIRST_TOUCH_FILTER",first.size,source.simulate(first,config)))
            // Wait for the first eligible observation inside the allowed time window.
            // Earlier cheap observations outside the window do not count as buys.
            val wait=source.entries(markets,end,30,w::allows).trades
            rows.add(Row(w,"WAIT_IN_WINDOW",wait.size,source.simulate(wait,config)))
            if(i%50==0)progress("BTC timing • ${i+1}/${windows.size} windows")
        }
        val header="policy,window_type,start_hour_ET,hour_length,high_minutes_left,low_minutes_left,window,opportunities,trades,profitable,losses,flat,profit_rate_pct,zero_payout_trades,stop_exits,settled,ending_USD,net_USD,gross_before_fees_USD,fees_USD,max_book_drawdown_pct,one_contract_net_USD,one_contract_net_c_per_trade,skipped,peak_entry_exposure_pct"
        fun ranked(rs:List<Row>)=rs.sortedWith(compareByDescending<Row>{it.r.end}.thenByDescending{it.r.trades}.thenBy{it.r.maxDD})
        return buildString{
            appendLine("KALSHI BTC ONLY — ONE DAY ENTRY TIMING STUDY")
            appendLine("UTC ${Instant.ofEpochSecond(end-96*900L)} to ${Instant.ofEpochSecond(end)} | same 96 scheduled markets as exit-grid study")
            appendLine("Coverage=${markets.size}/96; timing windows=${windows.size}; scenarios=${rows.size}")
            if(markets.size!=96)appendLine("PARTIAL COVERAGE: missing markets excluded.")
            appendLine("FIXED: actual positive ask <=30c, 11c trailing gap, no take profit, later observed bid exits or official settlement. One purchase per market, YES/NO checked. No Binance, no old hour filters. Same $100 start, 10% aggregate exposure, $50 per order cap including modeled fees.")
            appendLine("FIRST_TOUCH_FILTER accepts the original first entry only if its completed-minute end is in the window. WAIT_IN_WINDOW searches for the first qualifying ask inside the window. Neither uses future price data for entry. Hour is Eastern, based on entry observation time; minute left is 14..1. End hour exclusive; windows may wrap midnight.")
            appendLine("One day has at most four opportunities per hour and one observation per market/minute. Rankings are exploratory, not validated. The minimum 10-trade screen is a descriptive filter, not proof of a repeatable edge.")
            appendLine("=== BASELINE (must reproduce original 30c/11c trail replay when coverage matches) ===")
            appendLine(header);rows.filter{it.window.type=="BASELINE"}.forEach{appendLine(it.csv())}
            appendLine("=== TOP TIMING WINDOWS WITH AT LEAST 10 EXECUTED TRADES (IN SAMPLE) ===")
            appendLine(header)
            for(policy in listOf("FIRST_TOUCH_FILTER","WAIT_IN_WINDOW")){
                appendLine("POLICY=$policy")
                ranked(rows.filter{it.policy==policy&&it.window.type!="BASELINE"&&it.r.trades>=10}).take(20).forEach{appendLine(it.csv())}
            }
            appendLine("=== EXACT MINUTES REMAINING — ALL HOURS ===")
            appendLine(header);rows.filter{it.window.type=="MINUTE"}.forEach{appendLine(it.csv())}
            appendLine("=== EXACT HOURS EASTERN — ALL MINUTES ===")
            appendLine(header);rows.filter{it.window.type=="HOUR"}.forEach{appendLine(it.csv())}
            appendLine("=== EXACT HOUR AND MINUTE COMBINATIONS ===")
            appendLine(header);rows.filter{it.window.type=="HOUR_MINUTE"}.forEach{appendLine(it.csv())}
            appendLine("=== ALL CONTIGUOUS MINUTE RANGES AND HOUR RANGES ===")
            appendLine(header);rows.filter{it.window.type in listOf("MINUTE_RANGE","HOUR_RANGE")}.forEach{appendLine(it.csv())}
            appendLine("=== ORIGINAL FIRST ENTRY / EXIT LEDGER (ONE CONTRACT) ===")
            appendLine("market_close_UTC,entry_UTC,hour_ET,minutes_left,side,entry_c,exit_UTC,exit_c,exit_reason,official_won,zero_exit_price,one_contract_net_USD")
            for(t in base){
                val x=source.exit(t,config);val net=source.simulate(listOf(t),config).oneContractNet
                appendLine(listOf(Instant.ofEpochSecond(t.close),Instant.ofEpochSecond(t.entryAt),hour(t.entryAt),
                    (t.close-t.entryAt)/60,if(t.yes)"YES" else "NO",f(t.entry/100.0),Instant.ofEpochSecond(x.at),
                    f(x.price/100.0),x.reason,t.won,x.price==0,money(net)).joinToString(","))
            }
        }
    }
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        var markets=emptyList<Kalshi40Research.Market>()
        val audit=KalshiStopLossBacktest(cache,"KXBTC15M",true,true).runSeries(sampleEnd,cancel,progress,96){markets=it}
        if(cancel())error("BACKTEST_CANCELLED")
        return report(markets,sampleEnd,cancel,progress)+"\n=== DATA AUDIT ===\n"+audit
    }
}
