package com.decisionoverlay.checker

import java.util.Locale
import kotlin.math.floor
import kotlin.math.abs

/** Read-only 40c first-touch research; all prices and bankroll units are cents. */
internal object Kalshi40Research {
    const val STAKE=10
    val stops=0..99
    data class Quote(val left:Int,val bid:Double,val ask:Double,val bidLow:Double?,val askHigh:Double?,
        val bidOpen:Double?=null,val bidHigh:Double?=null,val askOpen:Double?=null,val askLow:Double?=null)
    data class Market(val index:Int,val yesWon:Boolean,val quotes:List<Quote>,val settlementEpoch:Long?=null)
    data class Window(val high:Int,val low:Int){override fun toString()="$high..$low min left"}
    val windows=(1..14).flatMap{high->(1..high).map{low->Window(high,low)}}
    data class Trade(val index:Int,val left:Int,val won:Boolean,val bids:List<Double>,val lows:List<Double?>,
        val exact:Boolean,val sameCandleLow:Double?)
    data class Entry(val trade:Trade?,val ambiguous:Boolean=false)
    private fun exact(p:Double?)=p!=null&&abs(p-40.0)<0.000001
    private fun touch(low:Double?,high:Double?,points:List<Double?>):Boolean =
        points.any{exact(it)} || (low!=null&&high!=null&&low<=40.0&&high>=40.0)
    fun first(m:Market):Entry{
        val q=m.quotes.sortedByDescending{it.left}
        for((i,c) in q.withIndex()){
            val yp=listOf(c.askOpen,c.askHigh,c.askLow,c.ask)
            val np=listOf(c.bidOpen,c.bidHigh,c.bidLow,c.bid).map{it?.let{v->100-v}}
            val yes=touch(c.askLow,c.askHigh,yp)
            val no=touch(c.bidHigh?.let{100-it},c.bidLow?.let{100-it},np)
            if(!yes&&!no)continue
            // No arbitrary side priority or later re-entry when first candle is ambiguous.
            if(yes&&no)return Entry(null,true)
            val later=q.drop(i+1)
            return Entry(Trade(m.index,c.left,m.yesWon==yes,
                later.map{if(yes)it.bid else 100-it.ask},
                later.map{if(yes)it.bidLow else it.askHigh?.let{h->100-h}},
                (if(yes)yp else np).any{exact(it)},if(yes)c.bidLow else c.askHigh?.let{100-it}))
        }
        return Entry(null)
    }
    // Window filters the first touch of the entire market. Never search again inside a window.
    fun trade(m:Market,w:Window):Trade?=first(m).trade?.takeIf{it.left in w.low..w.high}
    data class Outcome(val index:Int,val won:Boolean,val stopped:Boolean,val proceeds:Int,val unseenTouch:Boolean)
    fun outcome(t:Trade,stop:Int):Outcome{
        require(stop in stops)
        val threshold=40.0*(100-stop)/100
        var missed=stop>0&&t.sameCandleLow?.let{it<=threshold}==true
        if(stop>0)for(i in t.bids.indices){
            val bid=t.bids[i]
            if(bid>0 && bid<=threshold)return Outcome(t.index,t.won,true,floor(bid+1e-9).toInt(),missed)
            if(t.lows.getOrNull(i)?.let{it<=threshold}==true)missed=true
        }
        return Outcome(t.index,t.won,false,if(t.won)100 else 0,missed)
    }
    data class Result(val balance:Long,val trades:Int,val wins:Int,val stops:Int,val winnersStopped:Int,
        val unseen:Int,val drawdown:Double,val skipped:Int,val gross:Long,val fees:Long)
    fun simulate(outcomes:List<Outcome>):Result{
        var balance=10000L;var peak=balance;var dd=0.0
        var trades=0;var wins=0;var stops=0;var premature=0;var unseen=0;var skipped=0
        var gross=0L;var fees=0L
        for(o in outcomes){
            // Exactly 10% budget ceiling including entry fees; whole contracts and research cap.
            val count=minOf(1000L,(balance*STAKE/100)/42)
            if(count<1){skipped++;continue}
            val g=count*(o.proceeds-40)
            val actualFee=if(o.stopped)count*(2+minOf(2,o.proceeds)) else count*2
            balance+=g-actualFee;gross+=g;fees+=actualFee
            trades++;if(g-actualFee>0)wins++
            if(o.stopped){stops++;if(o.won)premature++}
            if(o.unseenTouch)unseen++
            peak=maxOf(peak,balance);dd=maxOf(dd,100.0*(peak-balance)/peak)
        }
        return Result(balance,trades,wins,stops,premature,unseen,dd,skipped,gross,fees)
    }
    private fun money(c:Long)=String.format(Locale.US,"%.2f",c/100.0)
    private fun Result.summary()="end="+money(balance)+" net="+money(balance-10000)+" trades=$trades profitable=$wins stops=$stops stopped_winners=$winnersStopped unresolved_stop=$unseen maxDD="+String.format(Locale.US,"%.2f%%",drawdown)+" skipped=$skipped gross="+money(gross)+" modeled_fees="+money(fees)
    private data class Row(val w:Window,val stop:Int,val signals:Int,val trainSignals:Int,val settledWins:Int,
        val train:Result,val test:Result,val full:Result){
        fun line()="window=$w | stop="+(if(stop==0)"NONE" else "$stop%")+" | signals=$signals train_signals=$trainSignals settlement_wins=$settledWins | TRAIN "+train.summary()+" | HOLDOUT "+test.summary()+" | ALL "+full.summary()
    }
    private fun section(entries:List<Trade>,name:String,cancel:()->Boolean,progress:(String)->Unit):String{
        val allWindow=Window(14,1)
        val byStop=linkedMapOf<Int,Row>()
        val byMinute=linkedMapOf<Int,Row>()
        val rows=ArrayList<Row>()
        fun better(a:Row,b:Row?)=b==null||a.train.balance>b.train.balance||
            (a.train.balance==b.train.balance&&a.train.drawdown<b.train.drawdown)
        val outcomes=stops.associateWith{s->entries.map{t->t.left to outcome(t,s)}}
        for((wi,w) in windows.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            val eligible=entries.filter{it.left in w.low..w.high}
            val trainN=eligible.count{it.index<700}
            for(stop in stops){
                val a=outcomes.getValue(stop).filter{it.first in w.low..w.high}.map{it.second}
                val row=Row(w,stop,a.size,trainN,eligible.count{it.won},
                    simulate(a.filter{it.index<700}),simulate(a.filter{it.index>=700}),simulate(a))
                rows.add(row)
                // Keep all rows visible; rank only those with at least 30 training signals.
                if(trainN>=30&&row.train.trades>=30){
                    if(better(row,byStop[stop]))byStop[stop]=row
                    if(w.high==w.low&&better(row,byMinute[w.high]))byMinute[w.high]=row
                }
            }
            if(wi%10==0)progress("$name • ${wi+1}/${windows.size} windows")
        }
        return buildString{
            appendLine("\n=== $name ===")
            appendLine("First-touch signals=${entries.size}, settlement wins=${entries.count{it.won}}")
            appendLine("ALL MINUTES COMBINED — every stop, no time filtering")
            rows.filter{it.w==allWindow}.forEach{appendLine(it.line())}
            appendLine("\nBEST TRAINING STOP PER EXACT MINUTE (minimum 30 executed training trades; no filtering for full table)")
            for(left in 14 downTo 1)appendLine(byMinute[left]?.line()?:"$left min left | insufficient training trades")
            appendLine("\nBEST TRAINING WINDOW PER STOP")
            for(s in stops)appendLine(byStop[s]?.line()?:"stop=$s | insufficient training trades")
            appendLine("\nEVERY EXACT MINUTE × STOP (including zero signals and losses)")
            for(left in 14 downTo 1)rows.filter{it.w.high==left&&it.w.low==left}.forEach{appendLine(it.line())}
            appendLine("\nEVERY OTHER CONTINUOUS WINDOW × STOP")
            rows.filter{it.w.high!=it.w.low}.forEach{appendLine(it.line())}
        }
    }
    fun report(markets:List<Market>,cancel:()->Boolean,progress:(String)->Unit):String{
        val ordered=markets.sortedBy{it.index}
        val first=ordered.map{first(it)}
        val entries=first.mapNotNull{it.trade}
        return buildString{
            appendLine("RESEARCH ONLY | Start $100 | Fixed 10% of CURRENT balance including entry fee. Profits/losses compound.")
            appendLine("Entry: earliest minute containing a 40c ask touch on either YES or NO. Already below 40 without a recorded touch/range is NOT a buy. Buy at 40c; no re-entry. Ambiguous both-side first minute excluded, not shifted to later minute.")
            appendLine("OHLC range can bracket 40 without an exact quote; not proof of an executable fill. Exact 40c OHLC observation subset reported separately; no depth or intraminute sequencing.")
            appendLine("14..1 labels are completed minute samples; no opening snapshot or expiry entry. Stop at first later positive closing bid at/below 40c × (1−stop%); same-minute and other OHLC-only stops flagged, not assumed filled. Settlement delay not modeled.")
            appendLine("All 105 windows × 100 stop settings (NONE plus 1–99% in 1-point steps) in each model. 2c/contract entry and exit fee stress (exit fee capped by proceeds), whole contracts, max 1000 per trade. Each scenario starts independently at $100.")
            appendLine("Oldest 700 scheduled slots TRAIN, newest 300 HOLDOUT; full chronological replay ALL. Rank by training only. No threshold is hidden from detailed tables. Eligible=${ordered.size}/1000; ambiguous=${first.count{it.ambiguous}}; no first touch=${first.count{it.trade==null&&!it.ambiguous}}; range-only first touches=${entries.count{!it.exact}}")
            appendLine(section(entries,"OHLC FIRST-TOUCH PROXY",cancel,progress))
            appendLine(section(entries.filter{it.exact},"EXACT 40c OBSERVATION AT FIRST POSSIBLE TOUCH",cancel,progress))
        }
    }
}
