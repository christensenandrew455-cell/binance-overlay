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
            val wait=source.entries(markets,end,30,allowed=w::allows).trades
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
    internal const val VALIDATION_DAYS=100
    internal const val VALIDATION_SLOTS=VALIDATION_DAYS*96
    // Exclude the entire day used to select the strategy.
    private val validationEnd=sampleEnd-96*900L
    internal fun validationReport(markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean,progress:(String)->Unit):String{
        val start=end-VALIDATION_SLOTS*900L
        val source=KalshiBtcTrailingResearch
        val first=source.entries(markets,end,30,slots=VALIDATION_SLOTS).trades
        val selected=first.filter{((it.close-it.entryAt)/60).toInt() in 7..13}
        // Continuous bankroll, no daily reset. Profit is assigned to the actual modeled release day.
        val daily=sortedMapOf<Long,MutableList<Long>>()
        val r=source.simulate(selected,config){at,net->
            if(cancel())error("BACKTEST_CANCELLED")
            val day=Math.floorDiv(at-start,86400L)
            daily.getOrPut(day){mutableListOf()}.add(net)
        }
        check(daily.values.sumOf{it.sum()}==r.end-10000L)
        val completeByDay=markets.groupingBy{it.index/96}.eachCount()
        val eligibleByDay=selected.groupingBy{it.index/96}.eachCount()
        val fullDays=(0 until VALIDATION_DAYS).count{completeByDay[it]==96}
        progress("BTC 100-day replay complete • ${r.trades} simulated trades")
        return buildString{
            appendLine("KALSHI BTC ONLY — 100 DAY FIXED STRATEGY VALIDATION")
            appendLine("UTC ${Instant.ofEpochSecond(start)} to ${Instant.ofEpochSecond(end)} | ${VALIDATION_SLOTS} scheduled markets | original selection day excluded")
            appendLine("Coverage=${markets.size}/$VALIDATION_SLOTS; full 24h sample days=$fullDays/$VALIDATION_DAYS")
            if(markets.size!=VALIDATION_SLOTS)appendLine("PARTIAL COVERAGE: missing markets excluded, not counted as losses; do not treat this as a full validation.")
            appendLine("FIXED: first observed positive ask <=30c must occur with 13..7 minutes left inclusive. Skip markets with first touch earlier. YES/NO, one purchase per market, all hours. 11c trailing gap, no fixed take profit, observed subsequent bid or official settlement. No parameter search or Binance.")
            appendLine("One continuous $100 starting bankroll, 10% aggregate open exposure at entry, $50 all-in order cap, whole contracts, modeled entry and exit taker fees, no daily reset. Quotes are one-minute samples, not verified fills or order depth.")
            appendLine("=== CONTINUOUS 100-DAY RESULTS ===")
            appendLine("ending_USD=${money(r.end)} net_USD=${money(r.end-10000)} gross_before_fees_USD=${money(r.end-10000+r.fees)} fees_USD=${money(r.fees)}")
            appendLine("opportunities=${selected.size} trades=${r.trades} trades_per_calendar_day=${f(r.trades.toDouble()/VALIDATION_DAYS)} profitable=${r.profits} losses=${r.losses} flat=${r.flat} win_rate_pct=${if(r.trades==0)"NA" else f(100.0*r.profits/r.trades)}")
            appendLine("stop_exits=${r.stops} settled=${r.settled} zero_payout_trades=${r.zeroPayout} skipped=${r.skipped} max_book_drawdown_pct=${f(r.maxDD)} peak_entry_exposure_pct=${f(r.peakExposure)}")
            appendLine("average_net_per_calendar_day_USD=${f((r.end-10000)/100.0/VALIDATION_DAYS)} one_contract_net_USD=${money(r.oneContractNet)}")
            appendLine("=== DAILY REALIZED NET (both fees attributed to modeled exit/release; not cash available or mark-to-market) ===")
            appendLine("day,start_UTC,complete_markets,eligible_entries,closed_trades,profitable,losses,flat,net_USD,cumulative_realized_balance_USD")
            var running=10000L
            for(day in 0L until maxOf(VALIDATION_DAYS.toLong(),(daily.keys.lastOrNull()?:-1L)+1)){
                val outcomes=daily[day].orEmpty()
                val net=outcomes.sum();running+=net
                appendLine(listOf(day+1,Instant.ofEpochSecond(start+day*86400L),completeByDay[day.toInt()]?:0,eligibleByDay[day.toInt()]?:0,
                    outcomes.size,outcomes.count{it>0},outcomes.count{it<0},outcomes.count{it==0L},money(net),money(running)).joinToString(","))
            }
            val dayNets=(0L until VALIDATION_DAYS.toLong()).map{daily[it].orEmpty().sum()}
            appendLine("profitable_sample_days=${dayNets.count{it>0}} losing_sample_days=${dayNets.count{it<0}} flat_sample_days=${dayNets.count{it==0L}} late_release_net_USD=${money(daily.filterKeys{it>=VALIDATION_DAYS}.values.sumOf{it.sum()})}")
            appendLine("=== QUALIFYING ENTRY / EXIT LEDGER (opportunities, not guaranteed executed trades) ===")
            appendLine("market_close_UTC,entry_UTC,minutes_left,side,entry_c,exit_UTC,exit_c,exit_reason,official_won")
            for(t in selected){
                if(cancel())error("BACKTEST_CANCELLED")
                val x=source.exit(t,config)
                appendLine(listOf(Instant.ofEpochSecond(t.close),Instant.ofEpochSecond(t.entryAt),(t.close-t.entryAt)/60,
                    if(t.yes)"YES" else "NO",f(t.entry/100.0),Instant.ofEpochSecond(x.at),f(x.price/100.0),x.reason,t.won).joinToString(","))
            }
        }
    }
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        var markets=emptyList<Kalshi40Research.Market>()
        val audit=KalshiStopLossBacktest(cache,"KXBTC15M",true,true).runSeries(validationEnd,cancel,progress,VALIDATION_SLOTS){markets=it}
        if(cancel())error("BACKTEST_CANCELLED")
        return validationReport(markets,validationEnd,cancel,progress)+"\n=== DATA AUDIT ===\n"+audit
    }
}
