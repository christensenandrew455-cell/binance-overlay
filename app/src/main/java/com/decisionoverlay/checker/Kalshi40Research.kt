package com.decisionoverlay.checker

import java.util.Locale
import kotlin.math.floor

/** Offline-only 40c limit research. Prices are cents, bankroll is integer cents. */
internal object Kalshi40Research {
    val stops=listOf(0)+(5..95 step 5)
    val sizes=listOf(1,2)+(5..100 step 5)
    data class Quote(val left:Int,val bid:Double,val ask:Double,val bidLow:Double?,val askHigh:Double?)
    data class Market(val index:Int,val yesWon:Boolean,val quotes:List<Quote>)
    data class Window(val high:Int,val low:Int) { override fun toString()="$high..$low min left" }
    val windows=(1..14).flatMap{high->(1..high).map{low->Window(high,low)}} 
    data class Trade(val index:Int,val left:Int,val won:Boolean,val bids:List<Double>,val lows:List<Double?>)
    data class Outcome(val index:Int,val won:Boolean,val stopped:Boolean,val proceeds:Int,val unseenTouch:Boolean)
    fun trade(m:Market,w:Window):Trade?{
        val q=m.quotes.sortedByDescending{it.left}
        for((i,c) in q.withIndex()){
            if(c.left !in w.low..w.high)continue
            val yes=c.ask>0 && c.ask<=40
            val no=100-c.bid>0 && 100-c.bid<=40
            if(yes==no)continue // no entry or ambiguous quotes
            val later=q.drop(i+1)
            return Trade(m.index,c.left,m.yesWon==yes,
                later.map{if(yes)it.bid else 100-it.ask},
                later.map{if(yes)it.bidLow else it.askHigh?.let{h->100-h}})
        }
        return null
    }
    fun outcome(t:Trade,stop:Int):Outcome{
        val threshold=40.0*(100-stop)/100
        var missed=false
        if(stop>0)for(i in t.bids.indices){
            val bid=t.bids[i]
            if(bid>0 && bid<=threshold)
                return Outcome(t.index,t.won,true,floor(bid).toInt(),missed)
            if(t.lows.getOrNull(i)?.let{it<=threshold}==true)missed=true
        }
        return Outcome(t.index,t.won,false,if(t.won)100 else 0,missed)
    }
    data class Result(val balance:Long,val trades:Int,val wins:Int,val stops:Int,val winnersStopped:Int,val unseen:Int,val drawdown:Double,val skipped:Int,val gross:Long,val fees:Long)
    fun simulate(outcomes:List<Outcome>,size:Int):Result{
        require(size in 1..100)
        var balance=10000L;var peak=balance;var dd=0.0
        var trades=0;var wins=0;var stops=0;var premature=0;var unseen=0;var skipped=0
        var gross=0L;var fees=0L
        for(o in outcomes){
            // Entry assumption: fixed 40c, plus 2c/contract fee stress.
            // Whole contracts, max 1000 per trade, no borrowing, no unsettled proceeds recycled within market.
            val count=minOf(1000L,(balance*size/100)/42)
            if(count<1){skipped++;continue}
            val g=count*(o.proceeds-40)
            // Exit fee is capped by exit proceeds, so cash cannot go below zero.
            val actualFee=if(o.stopped)count*(2+minOf(2,o.proceeds)) else count*2
            balance+=g-actualFee
            gross+=g;fees+=actualFee
            trades++;if(g-actualFee>0)wins++
            if(o.stopped){stops++;if(o.won)premature++}
            if(o.unseenTouch)unseen++
            peak=maxOf(peak,balance);dd=maxOf(dd,100.0*(peak-balance)/peak)
        }
        return Result(balance,trades,wins,stops,premature,unseen,dd,skipped,gross,fees)
    }
    data class Choice(val window:Window,val stop:Int,val size:Int,val train:Result,val test:Result,val full:Result)
    private fun money(c:Long)=String.format(Locale.US,"%.2f",c/100.0)
    private fun Result.summary()="end="+money(balance)+" net="+money(balance-10000)+" trades=$trades profitable=$wins stops=$stops stopped_winners=$winnersStopped intraminute_unresolved=$unseen maxDD="+String.format(Locale.US,"%.2f%%",drawdown)+" skipped=$skipped gross="+money(gross)+" modeled_fees="+money(fees)
    private fun Choice.line()="window=$window | stop="+(if(stop==0)"NONE" else "$stop%")+" | stake=$size% | TRAIN "+train.summary()+" | HOLDOUT "+test.summary()+" | ALL "+full.summary()
    fun report(markets:List<Market>,cancel:()->Boolean,progress:(String)->Unit):String{
        val ordered=markets.sortedBy{it.index}
        val byStop=linkedMapOf<Int,Choice>();val bySize=linkedMapOf<Int,Choice>();val byWindow=linkedMapOf<Window,Choice>();val fixed10=linkedMapOf<Int,Choice>()
        fun better(a:Choice,b:Choice?)=b==null||a.train.balance>b.train.balance||
            (a.train.balance==b.train.balance&&a.train.drawdown<b.train.drawdown)
        // Select on training only. Holdout starts independently at $100.
        for((wi,w) in windows.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            val trades=ordered.mapNotNull{trade(it,w)}
            if(trades.count{it.index<700}<30)continue
            for(stop in stops){
                val all=trades.map{outcome(it,stop)}
                val training=all.filter{it.index<700};val holdout=all.filter{it.index>=700}
                for(size in sizes){
                    val tr=simulate(training,size)
                    if(tr.trades<30)continue
                    // Holdout is never used for ranking.
                    val candidate=Choice(w,stop,size,tr,simulate(holdout,size),simulate(all,size))
                    if(better(candidate,byStop[stop]))byStop[stop]=candidate
                    if(better(candidate,bySize[size]))bySize[size]=candidate
                    if(better(candidate,byWindow[w]))byWindow[w]=candidate
                    if(size==10&&better(candidate,fixed10[stop]))fixed10[stop]=candidate
                }
            }
            progress("Research simulation ${wi+1}/${windows.size} entry windows")
        }
        val overall=byStop.values.sortedWith(compareByDescending<Choice>{it.train.balance}.thenBy{it.train.drawdown}).firstOrNull()
        return buildString{
            appendLine("RESEARCH ONLY: $100 starting balance in each independent scenario. Not a live recommendation.")
            appendLine("40c limit proxy: first observed minute-close ask at or below 40c, charged 40c even if quote is cheaper. YES/NO both eligible; one entry per market. No 50->60 rule or time-of-day restriction.")
            appendLine("Test 105 continuous remaining-minute ranges (14..1, no opening/expiry fill), 20 stops (none, 5..95%), 22 bankroll sizes (1%, 2%, 5..100% by 5). Max 1000 whole contracts per trade (research cap); wager includes illustrative 2c/contract entry cost; 2c/contract exit fee capped by proceeds. No depth/fill or intraminute ordering available. Settlement proceeds assumed available by the next market; actual settlement delay is not modeled.")
            appendLine("Stop price = 40c × (1−stop%). Exit first later positive closing bid at/below stop, rounded DOWN to cents; otherwise official settlement. OHLC lows that touch a stop without closing below it are flagged but not invented as fills.")
            appendLine("Training=oldest 700 scheduled markets, holdout=newest 300; both start at $100. ALL compounds chronological available markets. Select only on training ending balance, tie-break lower training drawdown, minimum 30 executed training trades. Holdout may be negative; no guarantee.")
            appendLine("Eligible complete markets: ${ordered.size}; training ${ordered.count{it.index<700}} /700; holdout ${ordered.count{it.index>=700}} /300")
            appendLine("\nTRAINING SELECTED SCENARIO (NOT VALIDATED LIVE)")
            appendLine(overall?.line()?:"No configuration met the 30-trade training minimum.")
            appendLine("\nBEST TRAINING CONFIGURATION PER STOP (timing and stake may vary)")
            stops.forEach{appendLine(byStop[it]?.line()?:"stop=$it | insufficient trades")}
            appendLine("\nSTOP COMPARISON AT FIXED 10% STAKE (timing selected separately on training)")
            stops.forEach{appendLine(fixed10[it]?.line()?:"stop=$it | insufficient trades")}
            appendLine("\nCONTROLLED STOP AND STAKE COMPARISON AT ONE FROZEN ENTRY WINDOW")
            if(overall!=null){
                val t=ordered.mapNotNull{trade(it,overall.window)}
                for(stop in stops){
                    val a=t.map{outcome(it,stop)}
                    val tr=a.filter{it.index<700};val ho=a.filter{it.index>=700}
                    appendLine(Choice(overall.window,stop,10,simulate(tr,10),simulate(ho,10),simulate(a,10)).line())
                }
                appendLine("\nSTAKE COMPARISON AT FROZEN ENTRY WINDOW AND STOP")
                val a=t.map{outcome(it,overall.stop)}
                for(size in sizes)appendLine(Choice(overall.window,overall.stop,size,simulate(a.filter{it.index<700},size),simulate(a.filter{it.index>=700},size),simulate(a,size)).line())
            }
            appendLine("\nBEST TRAINING CONFIGURATION PER STAKE")
            sizes.forEach{appendLine(bySize[it]?.line()?:"stake=$it | insufficient trades")}
            appendLine("\nBEST TRAINING CONFIGURATION PER ENTRY WINDOW (including exact minutes)")
            windows.forEach{appendLine(byWindow[it]?.line()?:"window=$it | insufficient trades")}
        }
    }
}
