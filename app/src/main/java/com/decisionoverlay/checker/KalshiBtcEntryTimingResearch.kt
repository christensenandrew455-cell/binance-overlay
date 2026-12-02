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

    /** Exploratory diagnostics. Each 24h UTC block starts independently with $100.
     * Training (oldest 70 days) selects candidates; newest 30 days are reported separately.
     * The original selection day is a separate reproduction check, never a ranking input. */
    internal fun profitDrivers(markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean,progress:(String)->Unit):String {
        val source=KalshiBtcTrailingResearch
        val first=source.entries(markets,end,30,slots=VALIDATION_SLOTS).trades
        fun left(t:KalshiBtcTrailingResearch.Trade)=((t.close-t.entryAt)/60).toInt()
        val baseline=first.filter{left(it) in 7..13}
        val coverage=markets.groupingBy{it.index/96}.eachCount()
        val byIndex=markets.associateBy{it.index}
        data class Stats(val days:Int,val active:Int,val positive:Int,val trades:Int,val opportunities:Int,val wins:Int,
            val net:Long,val median:Double,val fees:Long,val fixed:Long,val drawdown:Double)
        data class Candidate(val name:String,val trades:List<KalshiBtcTrailingResearch.Trade>,val trail:Int)
        data class Score(val candidate:Candidate,val train:Stats,val test:Stats)
        fun daily(c:Candidate):List<KalshiBtcTrailingResearch.Result>{
            if(cancel())error("BACKTEST_CANCELLED")
            val groups=c.trades.groupBy{it.index/96}
            val cfg=KalshiBtcTrailingResearch.Config(30,c.trail,0)
            return (0 until VALIDATION_DAYS).map{day->source.simulate(groups[day].orEmpty(),cfg)}
        }
        fun stats(rows:List<KalshiBtcTrailingResearch.Result>):Stats{
            val nets=rows.map{it.end-10000L}.sorted()
            val median=if(nets.isEmpty())0.0 else (nets[(nets.size-1)/2].toDouble()+nets[nets.size/2].toDouble())/2
            return Stats(rows.size,rows.count{it.oneContractTrades>0},rows.count{it.end>10000L},
                rows.sumOf{it.trades},rows.sumOf{it.oneContractTrades},rows.sumOf{it.profits},nets.sum(),median,
                rows.sumOf{it.fees},rows.sumOf{it.oneContractNet},rows.maxOfOrNull{it.maxDD}?:0.0)
        }
        fun score(c:Candidate):Score {
            val rows=daily(c)
            return Score(c,stats(rows.take(70)),stats(rows.drop(70)))
        }
        fun fields(s:Stats)=listOf(s.days,s.active,s.positive,s.trades,s.opportunities,s.wins,
            if(s.trades==0)"NA" else f(100.0*s.wins/s.trades),
            money(s.net),f(s.net/100.0/s.days),f(s.median/100.0),money(s.fees),
            if(s.opportunities==0)"NA" else f(s.fixed.toDouble()/s.opportunities),f(s.drawdown)).joinToString(",")
        val base=Candidate("BASELINE 13..7 left all hours",baseline,11)
        val hold=Candidate("BASELINE hold to settlement",baseline,0)
        val baseDaily=daily(base)
        val holdDaily=daily(hold)
        val timing=windows().filter{it.type!="BASELINE"}.map{w->
            // Hour restrictions retain the original 13..7 minute rule; minute tests explore 14..1.
            val rows=first.filter{t->w.allows(t.entryAt,left(t)) &&
                (w.type !in listOf("HOUR","HOUR_RANGE") || left(t) in 7..13)}
            Candidate(w.type+" "+w.name()+(if(w.type in listOf("HOUR","HOUR_RANGE"))" restricted to 13..7" else ""),rows,11)
        }
        val timingScores=timing.mapIndexed{i,c->
            if(i%50==0)progress("BTC profit drivers • timing "+(i+1)+"/"+timing.size)
            score(c)
        }
        // Rank on training only, require recurring opportunities on at least 30 training days.
        val top=timingScores.filter{it.train.active>=30&&it.train.opportunities>=100}
            .sortedByDescending{it.train.net}.take(10)
        val stopScores=(0..40).map{gap->score(Candidate(base.name,baseline,gap))}
        val combined=top.flatMap{s->(0..40).map{gap->score(s.candidate.copy(trail=gap))}}
        // Pre-entry-only features. Never filter on future prices or official results.
        fun spread(t:KalshiBtcTrailingResearch.Trade):Double? {
            val q=byIndex[t.index]?.quotes?.firstOrNull{it.left==left(t)}?:return null
            return q.ask-q.bid
        }
        fun move(t:KalshiBtcTrailingResearch.Trade):Double? {
            val qs=byIndex[t.index]?.quotes?:return null
            val q=qs.firstOrNull{it.left==left(t)}?:return null
            val prev=qs.firstOrNull{it.left==left(t)+1}?:return null
            return if(t.yes)q.ask-prev.ask else prev.bid-q.bid
        }
        val features=mutableListOf<Candidate>()
        fun feature(name:String,p:(KalshiBtcTrailingResearch.Trade)->Boolean){
            features.add(Candidate(name,baseline.filter(p),11))
        }
        feature("YES"){it.yes};feature("NO"){!it.yes}
        for(d in 1..7)feature("weekday "+d){Instant.ofEpochSecond(it.entryAt).atZone(zone).dayOfWeek.value==d}
        for(lo in listOf(0,10,20))feature("entry cents >"+lo+" to "+(lo+10)){it.entry>lo*100&&it.entry<=(lo+10)*100}
        feature("spread <=2c"){(spread(it)?:Double.POSITIVE_INFINITY)<=2.0}
        feature("spread >2c to 5c"){val v=spread(it);v!=null&&v>2&&v<=5}
        feature("spread >5c"){(spread(it)?:Double.NEGATIVE_INFINITY)>5.0}
        feature("previous minute ask decline >=10c"){(move(it)?:Double.POSITIVE_INFINITY)<=-10}
        feature("previous minute ask decline <10c"){val v=move(it);v!=null&&v> -10&&v<0}
        feature("previous minute ask flat or rising"){(move(it)?:Double.NEGATIVE_INFINITY)>=0}
        val featureScores=features.map{score(it)}
        val baseByDay=baseline.groupBy{it.index/96}
        return buildString{
            appendLine("=== 100-DAY PROFIT DRIVER STUDY ===")
            appendLine("Each day starts at $100; original 10% aggregate risk and $50 order cap; same fees. Entry cohorts are 24h UTC blocks from the original study, hours Eastern. Exits are attributed to entry cohort even if settlement is delayed. Missing markets excluded; no live orders.")
            appendLine("Train days 1..70; holdout days 71..100. Original selection day excluded. Holdout results are diagnostic, not proof of future profitability. A day with no opportunities counts as flat.")
            appendLine("=== DAILY BASELINE VS HOLD AND POST-TRADE DIAGNOSTICS (not entry signals) ===")
            appendLine("day,start_UTC,coverage,opportunities,baseline_trades,baseline_net_USD,hold_net_USD,baseline_fees_USD,avg_entry_c,avg_exit_c,settlement_win_pct,stop_count,stop_loss_then_settle_win,stop_exit_then_settle_loss,mean_entry_spread_c")
            for(day in 0 until VALIDATION_DAYS){
                if(cancel())error("BACKTEST_CANCELLED")
                val ts=baseByDay[day].orEmpty()
                val xs=ts.map{source.exit(it,config)}
                val spreads=ts.mapNotNull{spread(it)}
                val pairs=ts.zip(xs)
                appendLine(listOf(day+1,Instant.ofEpochSecond(end-VALIDATION_SLOTS*900L+day*86400L),coverage[day]?:0,
                    ts.size,baseDaily[day].trades,money(baseDaily[day].end-10000L),money(holdDaily[day].end-10000L),money(baseDaily[day].fees),
                    if(ts.isEmpty())"NA" else f(ts.map{it.entry/100.0}.average()),
                    if(xs.isEmpty())"NA" else f(xs.map{it.price/100.0}.average()),
                    if(ts.isEmpty())"NA" else f(100.0*ts.count{it.won}/ts.size),
                    xs.count{it.reason=="STOP"},pairs.count{(t,x)->x.reason=="STOP"&&x.price<t.entry&&t.won},
                    pairs.count{(t,x)->x.reason=="STOP"&&!t.won},if(spreads.isEmpty())"NA" else f(spreads.average())).joinToString(","))
            }
            appendLine("=== CONFIGURATION COMPARISON — TRAIN AND HOLDOUT ===")
            appendLine("configuration,trail_c (0=hold),split,days,active_days,profitable_days,executed_trades,opportunities,winning_trades,win_pct,total_net_USD,mean_daily_net_USD,median_daily_net_USD,total_fees_USD,one_contract_net_c_per_opportunity,max_daily_drawdown_pct")
            fun emit(s:Score){
                appendLine(s.candidate.name+","+s.candidate.trail+",TRAIN,"+fields(s.train))
                appendLine(s.candidate.name+","+s.candidate.trail+",HOLDOUT,"+fields(s.test))
            }
            appendLine("BASELINE AND HOLD");emit(score(base));emit(score(hold))
            appendLine("ALL STOP GAPS ON BASELINE ENTRY COHORT");stopScores.forEach{emit(it)}
            appendLine("ALL TIMING FILTERS AT 11c STOP");timingScores.forEach{emit(it)}
            appendLine("PRE-ENTRY FEATURE FILTERS AT 11c STOP");featureScores.forEach{emit(it)}
            appendLine("TOP 10 TIMING FILTERS SELECTED ON TRAINING ONLY, ALL STOP GAPS");combined.forEach{emit(it)}
            val eligible=(stopScores+timingScores+featureScores+combined).filter{it.train.active>=30&&it.train.opportunities>=100}
            appendLine("TOP 20 TRAINING-ONLY RANKING (holdout not used to select)")
            eligible.sortedByDescending{it.train.net}.take(20).forEach{emit(it)}
        }
    }


    /** Same first-touch entries and fee/exposure engine as the 100-day study.
     * Select on the first 70 days only; final 30 days remain a diagnostic comparison. */
    internal fun takeProfitReport(markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean,progress:(String)->Unit):String {
        val source=KalshiBtcTrailingResearch
        val first=source.entries(markets,end,30,slots=VALIDATION_SLOTS).trades
        fun left(t:KalshiBtcTrailingResearch.Trade)=((t.close-t.entryAt)/60).toInt()
        val cohorts=listOf(
            "FIRST_TOUCH_EXACTLY_5" to first.filter{left(it)==5},
            "ORIGINAL_FIRST_TOUCH_13_TO_7" to first.filter{left(it) in 7..13}
        )
        data class Stats(val days:Int,val active:Int,val positive:Int,val trades:Int,val wins:Int,
            val takes:Int,val stops:Int,val settled:Int,val net:Long,val fees:Long,val fixed:Long,
            val opportunities:Int,val maxDD:Double,val median:Double){
            fun csv()=listOf(days,active,positive,trades,wins,
                if(trades==0)"NA" else f(100.0*wins/trades),takes,stops,settled,
                money(net),f(net/100.0/days),f(median/100.0),money(fees),opportunities,
                if(opportunities==0)"NA" else f(fixed.toDouble()/opportunities),f(maxDD)).joinToString(",")
        }
        fun summarize(rows:List<KalshiBtcTrailingResearch.Result>):Stats{
            val nets=rows.map{it.end-10000L}.sorted()
            return Stats(rows.size,rows.count{it.oneContractTrades>0},rows.count{it.end>10000L},
                rows.sumOf{it.trades},rows.sumOf{it.profits},rows.sumOf{it.takes},rows.sumOf{it.stops},
                rows.sumOf{it.settled},nets.sum(),rows.sumOf{it.fees},rows.sumOf{it.oneContractNet},
                rows.sumOf{it.oneContractTrades},rows.maxOfOrNull{it.maxDD}?:0.0,
                (nets[(nets.size-1)/2].toDouble()+nets[nets.size/2].toDouble())/2)
        }
        data class Score(val trail:Int,val take:Int,val train:Stats,val test:Stats,val all:Stats)
        val header="cohort,trail_c_zero_off,take_c_zero_off,split,days,active_days,profitable_days,trades,wins,win_pct,take_exits,stop_exits,settled,total_net_USD,mean_daily_net_USD,median_daily_net_USD,fees_USD,opportunities,one_contract_net_c_per_opportunity,max_daily_drawdown_pct"
        return buildString{
            appendLine("=== 100-DAY TAKE PROFIT GRID ===")
            appendLine("Coverage=${markets.size}/$VALIDATION_SLOTS; missing markets excluded. First touch at positive ask <=30c; no re-entry. Exactly 5 minutes and original 13..7 minutes tested separately, all hours.")
            appendLine("Take profit absolute closing executable bid 31..99c or OFF, trailing gap 1..40c or OFF. Same exit engine: first later positive bid that triggers take or stop, otherwise official settlement; actual observed bid used, no same-minute exits. Minute sampling is not a guaranteed fill.")
            appendLine("Each day starts at $100, 10% aggregate exposure, $50 order cap, original rounded fees; 70 training days and 30 holdout days. ALL is a descriptive daily-reset total, not continuous compounding.")
            for((name,trades) in cohorts){
                val groups=trades.groupBy{it.index/96}
                val empty=source.simulate(emptyList(),KalshiBtcTrailingResearch.Config(30,0,0))
                val scores=ArrayList<Score>(2870)
                for(trail in 0..40){
                    if(cancel())error("BACKTEST_CANCELLED")
                    for(take in listOf(0)+(31..99)){
                        if(cancel())error("BACKTEST_CANCELLED")
                        val cfg=KalshiBtcTrailingResearch.Config(30,trail,take)
                        val rows=(0 until VALIDATION_DAYS).map{d->groups[d]?.let{source.simulate(it,cfg)}?:empty}
                        scores.add(Score(trail,take,summarize(rows.take(70)),summarize(rows.drop(70)),summarize(rows)))
                    }
                    progress("BTC take profit • $name • trailing gap $trail/40")
                }
                fun emit(s:Score){
                    appendLine("$name,${s.trail},${s.take},TRAIN,"+s.train.csv())
                    appendLine("$name,${s.trail},${s.take},HOLDOUT,"+s.test.csv())
                    appendLine("$name,${s.trail},${s.take},ALL,"+s.all.csv())
                }
                appendLine("=== $name CONTROL: NO TAKE PROFIT ===")
                appendLine(header)
                scores.filter{it.take==0&&it.trail in listOf(0,11,40)}.forEach{emit(it)}
                appendLine("=== $name TOP 20 TAKE PROFIT CONFIGURATIONS BY TRAINING NET ONLY ===")
                appendLine(header)
                scores.filter{it.take>0}.sortedWith(compareByDescending<Score>{it.train.net}.thenBy{it.train.maxDD}.thenBy{it.trail}.thenBy{it.take}).take(20).forEach{emit(it)}
                appendLine("=== $name EVERY TAKE PROFIT AND TRAILING COMBINATION ===")
                appendLine(header)
                scores.forEach{emit(it)}
            }
        }
    }

    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        var markets=emptyList<Kalshi40Research.Market>()
        val audit=KalshiStopLossBacktest(cache,"KXBTC15M",true,true).runSeries(validationEnd,cancel,progress,VALIDATION_SLOTS){markets=it}
        if(cancel())error("BACKTEST_CANCELLED")
        val validation=validationReport(markets,validationEnd,cancel,progress)
        val drivers=profitDrivers(markets,validationEnd,cancel,progress)
        val takeProfits=takeProfitReport(markets,validationEnd,cancel,progress)
        // Independently refetch/replay the original 96 markets with the same current engine.
        var control=emptyList<Kalshi40Research.Market>()
        val controlAudit=KalshiStopLossBacktest(cache,"KXBTC15M",true,true).runSeries(sampleEnd,cancel,progress,96){control=it}
        val controlTrades=KalshiBtcTrailingResearch.entries(control,sampleEnd,30).trades
            .filter{((it.close-it.entryAt)/60).toInt() in 7..13}
        val controlResult=KalshiBtcTrailingResearch.simulate(controlTrades,config)
        val matched=control.size==96&&controlResult.trades==70&&controlResult.end==56472L
        val controlReport="=== ORIGINAL DAY REPRODUCTION CHECK ===\ncoverage="+control.size+"/96 trades="+controlResult.trades+
            " ending_USD="+money(controlResult.end)+" expected_USD=564.72 matched="+matched+
            "\nIf false, investigate historical data or engine differences before interpreting the study.\n"
        return controlReport+"\n"+takeProfits+"\n"+drivers+"\n"+validation+"\n=== DATA AUDIT ===\n"+audit+"\n=== CONTROL DATA AUDIT ===\n"+controlAudit
    }
}
