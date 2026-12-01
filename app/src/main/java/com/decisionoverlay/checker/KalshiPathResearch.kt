package com.decisionoverlay.checker

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/** Historical research only. No trading or order calls. */
internal object KalshiPathResearch {
    enum class Pattern(val label:String,val anchor:Int?) {
        ANY("Unfiltered first 40c",null), UP("30c -> 40c",30), DOWN("50c -> 40c",50)
    }
    val stops=0..99
    data class Trade(val index:Int,val left:Int,val won:Boolean,val delay:Int?,val exact:Boolean,
        val bids:List<Double>,val lows:List<Double?>,val entryLow:Double?)
    data class Entry(val trade:Trade?,val ambiguous:Boolean=false)
    private fun eq(p:Double?,level:Int)=p!=null&&abs(p-level)<1e-6
    private fun points(q:Kalshi40Research.Quote,yes:Boolean):List<Double?> =
        if(yes)listOf(q.askOpen,q.askHigh,q.askLow,q.ask)
        else listOf(q.bidOpen,q.bidLow,q.bidHigh,q.bid).map{it?.let{v->100-v}}
    private fun touches(p:List<Double?>,level:Int,exactOnly:Boolean):Boolean =
        p.any{eq(it,level)} || (!exactOnly && p[1]!=null && p[2]!=null && p[2]!!<=level && p[1]!!>=level)
    fun first(m:Kalshi40Research.Market,pattern:Pattern,exactOnly:Boolean=false,maxDelay:Int?=null):Entry{
        val qs=m.quotes.sortedByDescending{it.left}
        val anchor=pattern.anchor
        val anchors=mutableMapOf<Boolean,Int>()
        for((i,q) in qs.withIndex()){
            val eligible=mutableListOf<Boolean>()
            for(yes in listOf(true,false)){
                val p=points(q,yes)
                val previous=anchors[yes]
                // A completed earlier candle must establish the anchor. Never infer
                // the order of two touches in one OHLC candle.
                if(touches(p,40,exactOnly) && (anchor==null ||
                        previous!=null && previous>q.left && (maxDelay==null||previous-q.left<=maxDelay))){
                    eligible.add(yes)
                }
            }
            if(eligible.size>1)return Entry(null,true)
            if(eligible.size==1){
                val yes=eligible.single()
                val later=qs.drop(i+1)
                return Entry(Trade(m.index,q.left,m.yesWon==yes,anchors[yes]?.minus(q.left),
                    points(q,yes).any{eq(it,40)},later.map{if(yes)it.bid else 100-it.ask},
                    later.map{if(yes)it.bidLow else it.askHigh?.let{h->100-h}},
                    if(yes)q.bidLow else q.askHigh?.let{100-it}))
            }
            if(anchor!=null)for(yes in listOf(true,false)){
                if(touches(points(q,yes),anchor,exactOnly))anchors[yes]=q.left
            }
        }
        return Entry(null)
    }
    data class Exit(val price:Int,val stopped:Boolean,val unresolved:Boolean)
    fun exit(t:Trade,stop:Int):Exit{
        require(stop in stops)
        val threshold=40.0*(100-stop)/100
        var unknown=stop>0&&t.entryLow?.let{it<=threshold}==true
        if(stop>0)for(i in t.bids.indices){
            val b=t.bids[i]
            if(b>=1&&b<=threshold)return Exit(floor(b+1e-9).toInt(),true,unknown)
            if(t.lows.getOrNull(i)?.let{it<=threshold}==true)unknown=true
        }
        return Exit(if(t.won)100 else 0,false,unknown)
    }
    // Standard taker multiplier 1. Round up to whole cent per modeled order
    // (conservative relative to centicent rounding/refunds).
    fun fee(n:Long,p:Int):Long=(7L*n*p*(100-p)+9999)/10000
    fun contracts(budget:Long):Long{
        var low=0L;var high=minOf(1000L,budget/40)
        while(low<high){
            val mid=(low+high+1)/2
            if(mid*40+fee(mid,40)<=budget)low=mid else high=mid-1
        }
        return low
    }
    data class Result(val end:Long,val trades:Int,val profitable:Int,val fees:Long,val gross:Long,
        val stops:Int,val stoppedWinners:Int,val unresolved:Int,val maxDD:Double,val skipped:Int)
    data class Sample(val t:Trade,val e:Exit)
    fun simulate(samples:List<Sample>):Result{
        var balance=10000L;var peak=balance;var dd=0.0;var fees=0L;var gross=0L
        var trades=0;var profitable=0;var stops=0;var stoppedWinners=0;var unresolved=0;var skipped=0
        for(s in samples){
            val n=contracts(balance/10)
            if(n==0L){skipped++;continue}
            val g=n*(s.e.price-40)
            val f=fee(n,40)+(if(s.e.stopped)fee(n,s.e.price) else 0L)
            balance+=g-f;gross+=g;fees+=f;trades++
            if(g>f)profitable++
            if(s.e.stopped){stops++;if(s.t.won)stoppedWinners++}
            if(s.e.unresolved)unresolved++
            peak=maxOf(peak,balance);dd=maxOf(dd,100.0*(peak-balance)/peak)
        }
        return Result(balance,trades,profitable,fees,gross,stops,stoppedWinners,unresolved,dd,skipped)
    }
    private fun num(x:Double)=String.format(Locale.US,"%.2f",x)
    private fun money(x:Long)=num(x/100.0)
    private fun pct(n:Int,d:Int)=if(d==0)"NA" else num(100.0*n/d)
    private fun mean(n:Long,d:Int)=if(d==0)"NA" else num(n/100.0/d)
    private fun Result.line()="end=${money(end)} net=${money(end-10000)} gross=${money(gross)} fees=${money(fees)} trades=$trades profitable=$profitable profitable_pct=${pct(profitable,trades)} avg_net_per_trade=${mean(end-10000,trades)} avg_fee_per_trade=${mean(fees,trades)} stops=$stops stopped_winners=$stoppedWinners unresolved=$unresolved drawdown_pct=${num(maxDD)} skipped=$skipped"
    private data class Row(val stop:Int,val train:Result,val test:Result,val full:Result,val unitNet:Double){
        fun line()="stop=${if(stop==0)"NONE" else "$stop%"} | avg_net_cents_per_contract_before_rounding=${if(unitNet.isFinite())num(unitNet) else "NA"} | TRAIN ${train.line()} | HOLDOUT ${test.line()} | ALL ${full.line()}"
    }
    private fun rows(entries:List<Trade>):List<Row> = stops.map{s->
        val a=entries.map{Sample(it,exit(it,s))}
        // Unweighted per-contract expectancy includes every signal, even after simulated ruin.
        val unit=if(a.isEmpty())Double.NaN else a.map{it.e.price-40-7.0*40*60/10000-
            (if(it.e.stopped)7.0*it.e.price*(100-it.e.price)/10000 else 0.0)}.average()
        Row(s,simulate(a.filter{it.t.index<700}),simulate(a.filter{it.t.index>=700}),simulate(a),unit)
    }
    private fun countLine(entries:List<Trade>):String{
        val older=entries.filter{it.index<700};val newer=entries.filter{it.index>=700}
        val delays=entries.mapNotNull{it.delay}
        return "signals=${entries.size} signals_per_day=${num(entries.size*96.0/1000)} settlement_wins=${entries.count{it.won}} settlement_win_pct=${pct(entries.count{it.won},entries.size)} avg_anchor_to_entry_min=${if(delays.isEmpty())"NA" else num(delays.average())} train_signals=${older.size} train_daily=${num(older.size*96.0/700)} holdout_signals=${newer.size} holdout_daily=${num(newer.size*96.0/300)}"
    }
    private fun best(rows:List<Row>,entries:List<Trade>):Row? =
        if(entries.count{it.index<700}<30)null else rows.filter{it.train.trades>=30}
            .maxWithOrNull(compareBy<Row>{it.train.end}.thenByDescending{it.train.maxDD})
    fun report(markets:List<Kalshi40Research.Market>,cancel:()->Boolean,progress:(String)->Unit):String{
        val ordered=markets.sortedBy{it.index}
        return buildString{
            appendLine("30c -> 40c vs 50c -> 40c | $100 initial | fixed 10% CURRENT balance incl entry fee")
            appendLine("All 24 hours, one first qualifying entry per pattern per market. Anchor in an earlier completed minute; entry at 40c later in the SAME market. Each path is tested independently, so the same market can qualify for both separate simulations. These are ordered level touches, not necessarily monotonic moves. No inferred order within a candle. Main test no maximum elapsed time; separate <=2 minute test. Ambiguous YES/NO first entry omitted.")
            appendLine("OHLC range proxy and exact OHLC observation model reported separately. Both may miss real ticks. Stop=1..99% or NONE; first later positive bid close at/below threshold. No same-candle stop fills invented; unresolved touches counted. Actual fills, depth and settlement delay not modeled.")
            appendLine("Standard taker fee formula 0.07*C*P*(1-P), multiplier 1, conservatively rounded up to cents per execution. No settlement fee modeled. Whole contracts, max 1000 per trade; separate $100 for train 700, holdout 300, and all 1000 slots.")
            appendLine("Signals/day uses scheduled elapsed time (96 markets/day), not executed trades. Unweighted per-contract expectancy uses all signals and theoretical fee before rounding. Actual compounded averages use executed trades after rounding. Missing slots excluded; coverage=${ordered.size}/1000.")
            for(exact in listOf(false,true))for(pattern in Pattern.values()){
                for(limit in if(pattern==Pattern.ANY)listOf<Int?>(null) else listOf<Int?>(null,2)){
                    if(cancel())error("BACKTEST_CANCELLED")
                    val name="${if(exact)"EXACT OHLC" else "OHLC RANGE"} | ${pattern.label} | ${if(limit==null)"any elapsed time" else "<=2 minutes"}"
                    progress(name)
                    val found=ordered.map{first(it,pattern,exact,limit)}
                    val entries=found.mapNotNull{it.trade}
                    appendLine("\n=== $name ===")
                    appendLine(countLine(entries)+" ambiguous=${found.count{it.ambiguous}}")
                    val all=rows(entries)
                    appendLine("NO STOP: "+all.first().line())
                    appendLine("TRAINING SELECTED STOP: "+(best(all,entries)?.line()?:"Insufficient training trades (30 minimum)"))
                    appendLine("EVERY STOP, ALL MINUTES COMBINED")
                    all.forEach{appendLine(it.line())}
                    appendLine("EVERY ENTRY MINUTE — counts, average outcome, and every stop")
                    for(left in 14 downTo 1){
                        if(cancel())error("BACKTEST_CANCELLED")
                        val subset=entries.filter{it.left==left}
                        appendLine("\n$left minutes left | "+countLine(subset))
                        val rr=rows(subset)
                        appendLine("TRAINING SELECTED STOP: "+(best(rr,subset)?.line()?:"Insufficient training trades (30 minimum)"))
                        rr.forEach{appendLine(it.line())}
                    }
                }
            }
        }
    }
}
