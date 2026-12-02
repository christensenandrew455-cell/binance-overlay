package com.decisionoverlay.checker

import java.time.ZoneId
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/** Compares the original indicator against the official outcome of the SAME market.
 * All calculations are research only; no trading calls. */
internal object KalshiPairedResearch {
    private const val TRAIN=6720
    private const val SLOTS=9600
    private const val N=100L
    private fun fmt(x:Double)=String.format(Locale.US,"%.2f",x)
    private fun pct(w:Int,n:Int)=if(n==0)"NA" else fmt(100.0*w/n)
    private val variants=KalshiMultiCoinResearch.variants.filter{!it.exact}
    data class Pairing(val index:Int,val left:Int,val yes:Boolean,val proxyWon:Boolean,
        val officialWon:Boolean,val entry:Int?,val later:List<Kalshi40Research.Quote>)
    internal fun pair(proxy:Kalshi40Research.Market,actual:Kalshi40Research.Market,
        signal:KalshiPathResearch.Trade):Pairing {
        require(proxy.index==actual.index&&signal.index==actual.index)
        // Recover the selected side from the legacy engine's exact win identity.
        // Never choose the side from the actual settlement or actual quote.
        val yes=signal.won==proxy.yesWon
        val q=actual.quotes.singleOrNull{it.left==signal.left}
        val ask=q?.let{if(yes)it.ask else 100-it.bid}
        val entry=ask?.takeIf{it.isFinite()&&it>0&&it<100}?.let{ceil(it-1e-9).toInt()}?.takeIf{it in 1..99}
        return Pairing(actual.index,signal.left,yes,signal.won,actual.yesWon==yes,entry,
            actual.quotes.filter{it.left<signal.left}.sortedByDescending{it.left})
    }
    data class Exit(val net:Long,val conservative:Long,val stopped:Boolean,val unresolved:Boolean)
    internal fun exit(p:Pairing,stop:Int):Exit {
        require(stop in 0..99)
        val entry=requireNotNull(p.entry)
        val threshold=entry*(100-stop)/100.0
        var unresolved=false
        var stopped=false
        var proceeds=if(p.officialWon)100 else 0
        if(stop>0)for(q in p.later){
            val bid=if(p.yes)q.bid else 100-q.ask
            val low=if(p.yes)q.bidLow else q.askHigh?.let{100-it}
            // The entry is at completed candle close, so its earlier low is irrelevant.
            if(bid.isFinite()&&bid>=1&&bid<=threshold){
                proceeds=floor(bid+1e-9).toInt();stopped=true;break
            }
            if(low==null||!low.isFinite()||low<=threshold||!bid.isFinite())unresolved=true
        }
        val fees=KalshiPathResearch.fee(N,entry)+if(stopped)KalshiPathResearch.fee(N,proceeds) else 0L
        val net=N*(proceeds-entry)-fees
        return Exit(net,if(unresolved)minOf(net,-N*entry-fees) else net,stopped,unresolved)
    }
    private fun count(t:List<Pairing>):String {
        val q=t.filter{it.entry!=null};val cheap=q.filter{it.entry!!<=40}
        val pw=t.count{it.proxyWon};val aw=t.count{it.officialWon}
        return listOf(t.size,pw,pct(pw,t.size),aw,pct(aw,t.size),
            t.count{it.proxyWon!=it.officialWon},q.size,
            if(q.isEmpty())"NA" else fmt(q.map{it.entry!!}.average()),
            q.count{it.officialWon},pct(q.count{it.officialWon},q.size),
            cheap.size,cheap.count{it.officialWon},pct(cheap.count{it.officialWon},cheap.size)).joinToString(",")
    }
    private fun counts(t:List<Pairing>)=listOf(t,t.filter{it.index<TRAIN},t.filter{it.index>=TRAIN}).joinToString(" | "){count(it)}
    private fun stopMetrics(t:List<Pairing>,stop:Int):String {
        val exits=t.map{exit(it,stop)}
        return listOf(t.size,exits.count{it.net>0},exits.count{it.stopped},
            exits.count{it.unresolved},fmt(exits.sumOf{it.net}/100.0),fmt(exits.sumOf{it.conservative}/100.0)).joinToString(",")
    }
    private fun pairedStops(t:List<Pairing>,out:StringBuilder,cancel:()->Boolean) {
        val train=t.filter{it.index<TRAIN};val hold=t.filter{it.index>=TRAIN}
        // Show every threshold; never promote an almost-total loss as protection.
        // No automatically selected live stop: independent risk limits are not supplied.
        for(stop in 0..99){
            if(cancel())error("BACKTEST_CANCELLED")
            out.appendLine("STOP,$stop | "+stopMetrics(train,stop)+" | "+stopMetrics(hold,stop))
        }
    }
    private fun actualCounts(t:List<KalshiPathResearch.Trade>):String {
        fun row(x:List<KalshiPathResearch.Trade>,days:Int):String {
            val w=x.count{it.won}
            return "${x.size},$w,${pct(w,x.size)},${fmt(x.size.toDouble()/days)}"
        }
        return row(t,100)+" | "+row(t.filter{it.index<TRAIN},70)+" | "+row(t.filter{it.index>=TRAIN},30)
    }
    fun report(coin:String,proxy:List<Kalshi40Research.Market>,actual:List<Kalshi40Research.Market>,
        end:Long,cancel:()->Boolean,progress:(String)->Unit):String=buildString{
        val pmap=proxy.associateBy{it.index};val amap=actual.associateBy{it.index}
        val common=proxy.filter{it.index in amap}
        appendLine("\n=== $coin MATCHED ORIGINAL INDICATOR VS OFFICIAL KALSHI ===")
        appendLine("proxy_markets=${proxy.size} actual_markets=${actual.size} matched_markets=${common.size}/$SLOTS")
        appendLine("Same aligned 15-minute slots, original Binance.US ACM60 close-crossing signal, same selected side and entry minute; official result determines real win. Missing markets not losses.")
        appendLine("Each row ALL | TRAIN | HOLDOUT: signals,proxy_wins,proxy_win_pct,official_wins,official_win_pct,outcome_disagreements,priced_signals,mean_actual_ask_c,priced_wins,priced_win_pct,ask_at_most_40_signals,ask_at_most_40_wins,ask_at_most_40_win_pct. Daily signals=ALL signals/100; TRAIN/70; HOLDOUT/30.")
        appendLine("Quotes sampled at completed signal minute close, no invented 40c entry. Rounded up to cents; no depth or fill guarantee. Stop simulations use later positive bid closes and standard modeled fees; OHLC-only lows unresolved. 100 contracts, independent of bankroll.")
        for(v in variants){
            if(cancel())error("BACKTEST_CANCELLED")
            progress("$coin matched indicator ${v.label}")
            val signals=KalshiMultiCoinResearch.signals(coin,proxy,v)
            val matched=signals.mapNotNull{s->amap[s.trade.index]?.let{pair(pmap.getValue(s.trade.index),it,s.trade)}}
            appendLine("PROXY ${v.label} | original_proxy_signals=${signals.size} matched_signals=${matched.size} unmatched_signals=${signals.size-matched.size}")
            appendLine("ALL_HOURS,ALL_MINUTES | "+counts(matched))
            val grouped=matched.groupBy{KalshiHourlyResearch.hour(end,it.index,it.left) to it.left}
            for(h in 0..23)for(m in 14 downTo 1){
                if(cancel())error("BACKTEST_CANCELLED")
                val t=grouped[h to m].orEmpty()
                appendLine("$h,$m | "+counts(t))
                val train=t.filter{it.index<TRAIN}
                if(train.size>=10 && train.count{it.officialWon}*100>=60*train.size){
                    val pricedBucket=t.filter{it.entry!=null && it.entry<=40}
                    if(pricedBucket.count{it.index<TRAIN}>=10){
                        appendLine("TIMING BUCKET STOP TABLE hour=$h minute_left=$m | descriptive; no approved stop")
                        pairedStops(pricedBucket,this,cancel)
                    }
                }
            }
            val priced=matched.filter{it.entry!=null}
            for(cap in listOf(false,true)){
                val selected=if(cap)priced.filter{it.entry!!<=40} else priced
                appendLine("STOP TABLE ${if(cap)"ASK <=40c" else "ALL ACTUAL ASK PRICES"} | TRAIN and HOLDOUT: signals,profitable,stops,unresolved,net_USD,conservative_net_USD; stop 0=NONE. Descriptive only.")
                pairedStops(selected,this,cancel)
            }
        }
        appendLine("\n=== $coin ACTUAL KALSHI PRICE-ONLY CONTROL ===")
        appendLine("Separate from indicator signals. EXACT OHLC observation vs OHLC RANGE, any elapsed or <=2 min, plus first 40c without anchor. One first entry per market; ambiguous sides omitted. ALL | TRAIN | HOLDOUT: signals,wins,win_pct,signals_per_day. All time buckets including low counts, no selection.")
        for(v in KalshiMultiCoinResearch.variants){
            if(cancel())error("BACKTEST_CANCELLED")
            val t=KalshiMultiCoinResearch.signals(coin,actual,v).map{it.trade}
            appendLine("KALSHI ${v.label} | ALL_HOURS,ALL_MINUTES | "+actualCounts(t))
            val grouped=t.groupBy{KalshiHourlyResearch.hour(end,it.index,it.left) to it.left}
            for(h in 0..23)for(m in 14 downTo 1)appendLine("$h,$m | "+actualCounts(grouped[h to m].orEmpty()))
        }
    }
}
