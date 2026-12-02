package com.decisionoverlay.checker

import java.util.Locale
import kotlin.math.ceil

/** Compares the original indicator against the official outcome of the SAME market.
 * All calculations are research only; no trading calls. */
internal object KalshiPairedResearch {
    private const val TRAIN=6720
    private const val SLOTS=9600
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
    fun report(coin:String,proxy:List<Kalshi40Research.Market>,actual:List<Kalshi40Research.Market>,
        end:Long,cancel:()->Boolean,progress:(String)->Unit):String=buildString{
        val pmap=proxy.associateBy{it.index};val amap=actual.associateBy{it.index}
        val common=proxy.filter{it.index in amap}
        appendLine("\n=== $coin MATCHED ORIGINAL INDICATOR VS OFFICIAL KALSHI ===")
        appendLine("proxy_markets=${proxy.size} actual_markets=${actual.size} matched_markets=${common.size}/$SLOTS")
        appendLine("Same aligned 15-minute slots, original Binance.US ACM60 close-crossing signal, same selected side and entry minute; official result determines real win. Missing markets not losses.")
        appendLine("Each row ALL | TRAIN | HOLDOUT: signals,proxy_wins,proxy_win_pct,official_wins,official_win_pct,outcome_disagreements,priced_signals,mean_actual_ask_c,priced_wins,priced_win_pct,ask_at_most_40_signals,ask_at_most_40_wins,ask_at_most_40_win_pct. Daily signals=ALL signals/100; TRAIN/70; HOLDOUT/30.")
        appendLine("Quotes sampled at completed signal minute close, no invented 40c entry. Rounded up to cents; no depth or fill guarantee. Official win rates are independent of quote availability; no stop-loss or P&L simulation.")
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
            }
        }
    }
}
