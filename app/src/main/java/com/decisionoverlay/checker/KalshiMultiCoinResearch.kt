package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.util.Locale

/** Research only, identical path rules and coin-specific minute research across all supported coin series. */
internal object KalshiMultiCoinResearch {
    val coins=listOf("BTC","ETH","SOL","XRP","DOGE","BNB","HYPE","NEAR","ZEC")
    val entryMinutes=(14 downTo 1).toList()
    data class Signal(val coin:String,val trade:KalshiPathResearch.Trade)
    data class CoinData(val coin:String,val complete:Int,val signals:List<Signal>)
    fun signals(coin:String,markets:List<Kalshi40Research.Market>):List<Signal> =
        markets.sortedBy{it.index}.mapNotNull{m->
            KalshiPathResearch.first(m,KalshiPathResearch.Pattern.DOWN,true,2).trade
                ?.takeIf{it.left in entryMinutes}?.let{Signal(coin,it)}
        }
    private fun num(x:Double)=String.format(Locale.US,"%.2f",x)
    private fun pct(n:Int,d:Int)=if(d==0)"NA" else num(100.0*n/d)
    private fun money(x:Long)=num(x/100.0)
    private fun count(s:List<Signal>,slots:Int):String{
        val wins=s.count{it.trade.won}
        return "signals=${s.size} wins=$wins losses=${s.size-wins} win_pct=${pct(wins,s.size)} signals_per_day=${num(s.size*96.0/slots)}"
    }
    private fun summary(label:String,s:List<Signal>):String =
        "$label | ALL ${count(s,1000)} | TRAIN ${count(s.filter{it.trade.index<700},700)} | HOLDOUT ${count(s.filter{it.trade.index>=700},300)}"
    private fun simulation(s:List<Signal>,stop:Int):String{
        val r=KalshiPathResearch.simulate(s.sortedBy{it.trade.index}.map{KalshiPathResearch.Sample(it.trade,KalshiPathResearch.exit(it.trade,stop))})
        return "end=${money(r.end)} net=${money(r.end-10000)} trades=${r.trades} profitable=${r.profitable} fees=${money(r.fees)} stops=${r.stops} unresolved=${r.unresolved} maxDD=${num(r.maxDD)} skipped=${r.skipped}"
    }
    fun report(data:List<CoinData>):String=buildString{
        appendLine("NINE-COIN 50c -> 40c | EXACT OHLC | WITHIN TWO MINUTES")
        appendLine("All 14 through 1 completed minute labels are evaluated separately. 14 cannot qualify because no earlier completed anchor is available. Single-signal and two-signal buckets are excluded from the shortlist regardless of rate. One first qualifying path per coin/market; separate earlier anchor candle and entry candle. Same 1000 scheduled slots per coin, 24h/day. No range-only inferred entries. No assumption that coin movements or outcomes are independent.")
        appendLine("Signals/day uses 1000 scheduled intervals, including missing slots. Win rate is settlement wins, not profit after stop/fees. BTC rules were previously selected on overlapping history; no independent validation claimed.")
        appendLine("Coverage: ${data.sumOf{it.complete}}/${coins.size*1000} coin-markets. Each per-coin simulation starts separately at $100, 10% current balance including standard modeled taker fees; whole contracts, 1000 contract cap. No pooled bankroll simulated.")
        if(data.any{it.complete<1000})appendLine("PARTIAL COVERAGE: missing markets excluded, not losses.")
        appendLine("\nPER-COIN SUMMARY — ALL ENTRY MINUTES")
        for(d in data){
            appendLine("\n${d.coin} complete=${d.complete}/1000")
            for(m in entryMinutes)appendLine(summary("$m min",d.signals.filter{it.trade.left==m}))
            appendLine(summary("Combined",d.signals))
            for(stop in listOf(0,33))appendLine("stop=${if(stop==0)"NONE" else "$stop%"} | ${simulation(d.signals,stop)}")
        }
        val all=data.flatMap{it.signals}
        appendLine("\nALL COINS COMBINED — signal counts only, not a shared-account return")
        for(m in entryMinutes)appendLine(summary("$m min",all.filter{it.trade.left==m}))
        appendLine(summary("All minutes",all))
        val slots=all.groupBy{it.trade.index}
        val minutes=all.groupBy{it.trade.index to it.trade.left}
        appendLine("Distinct 15-minute intervals with signals=${slots.size} per_day=${num(slots.size*96.0/1000)} | distinct entry minutes=${minutes.size} per_day=${num(minutes.size*96.0/1000)} | simultaneous coin entries in same minute=${minutes.values.count{it.size>1}} | max coins in same minute=${minutes.values.maxOfOrNull{it.size}?:0}")
        appendLine("\nDESCRIPTIVE 60%+ COIN/MINUTE BUCKETS (at least 3 signals; not independently validated)")
        val qualified=data.flatMap{d->entryMinutes.map{m->Triple(d.coin,m,d.signals.filter{it.trade.left==m})}}
            .filter{(_,_,s)->s.size>=3&&s.count{it.trade.won}*100>=60*s.size}
        if(qualified.isEmpty())appendLine("None")
        for((coin,m,s) in qualified)appendLine(summary("$coin $m min",s))
        appendLine(summary("Retrospective selected buckets",qualified.flatMap{it.third}))
        val chosen=data.flatMap{d->entryMinutes.map{m->Triple(d.coin,m,d.signals.filter{it.trade.left==m})}}
            .filter{(_,_,s)->val train=s.filter{it.trade.index<700}; train.size>=3&&train.count{it.trade.won}*100>=60*train.size}
        appendLine("\\nTRAINING-ONLY 60%+ COIN/MINUTE BUCKETS (at least 3 training signals; holdout reported without selection)")
        if(chosen.isEmpty())appendLine("None")
        for((coin,m,s) in chosen)appendLine(summary("$coin $m min",s))
        appendLine(summary("Training-selected pooled signals",chosen.flatMap{it.third}))
        val selected=qualified.flatMap{it.third}
        val distinct=selected.groupBy{it.trade.index}
        appendLine("Retrospective shortlist distinct intervals=${distinct.size} per_day=${num(distinct.size*96.0/1000)}")
        appendLine("Selection above uses full sample and is descriptive only. Small samples, correlated signals, spread/depth, order timing and unresolved intraminute stops limit inference.")
        appendLine("\nPER COIN AND MINUTE — EVERY STOP (independent $100 replays)")
        for(d in data)for(m in entryMinutes+listOf(0)){
            val s=if(m==0)d.signals else d.signals.filter{it.trade.left==m}
            appendLine("\n${d.coin} ${if(m==0)"all minutes" else "$m min"} | ${count(s,1000)}")
            for(stop in KalshiPathResearch.stops)appendLine("stop=${if(stop==0)"NONE" else "$stop%"} | TRAIN ${simulation(s.filter{it.trade.index<700},stop)} | HOLDOUT ${simulation(s.filter{it.trade.index>=700},stop)} | ALL ${simulation(s,stop)}")
        }
    }
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        val snapshot=File(cache,"multi-coin-sample-end-v1.txt")
        val end=runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0&&it%900==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{cache.mkdirs();snapshot.writeText(it.toString())}
        val data=mutableListOf<CoinData>()
        val audits=StringBuilder()
        for((i,coin) in coins.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            var rows=emptyList<Kalshi40Research.Market>()
            val status="Coin ${i+1}/${coins.size} $coin"
            progress(status)
            val audit=KalshiStopLossBacktest(cache,"KX${coin}15M").runSeries(end,cancel,{progress("$status • $it")}){rows=it}
            audits.appendLine(audit)
            data.add(CoinData(coin,rows.size,signals(coin,rows)))
        }
        if(cancel())error("BACKTEST_CANCELLED")
        progress("Summarizing nine coins")
        return "Aligned sample UTC: ${Instant.ofEpochSecond(end-1000*900L)} to ${Instant.ofEpochSecond(end)}\n"+report(data)+"\n"+audits.toString()
    }
}
