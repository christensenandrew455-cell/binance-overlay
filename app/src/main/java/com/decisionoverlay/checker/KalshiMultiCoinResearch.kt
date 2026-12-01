package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.util.Locale

/** Research only. Same path engine as the original BTC experiment. */
internal object KalshiMultiCoinResearch {
    val coins=listOf("BTC","ETH","SOL","XRP","DOGE","BNB","HYPE","NEAR","ZEC")
    val entryMinutes=(14 downTo 1).toList()
    data class Variant(val pattern:KalshiPathResearch.Pattern,val limit:Int?,val exact:Boolean){
        val label get()="${if(exact)"EXACT" else "RANGE"} | ${pattern.label} | ${if(limit==null)"any elapsed time" else "<=$limit minutes"}"
    }
    val variants=listOf(true,false).flatMap{exact->
        KalshiPathResearch.Pattern.values().flatMap{p->
            (if(p==KalshiPathResearch.Pattern.ANY)listOf<Int?>(null) else listOf<Int?>(null,2))
                .map{Variant(p,it,exact)}
        }
    }
    data class Signal(val coin:String,val trade:KalshiPathResearch.Trade)
    data class CoinData(val coin:String,val complete:Int,val byVariant:Map<Variant,List<Signal>>)
    fun signals(coin:String,markets:List<Kalshi40Research.Market>,variant:Variant):List<Signal> =
        markets.sortedBy{it.index}.mapNotNull{m->
            KalshiPathResearch.first(m,variant.pattern,variant.exact,variant.limit).trade
                ?.takeIf{it.left in entryMinutes}?.let{Signal(coin,it)}
        }
    fun analyze(coin:String,markets:List<Kalshi40Research.Market>)=
        CoinData(coin,markets.size,variants.associateWith{signals(coin,markets,it)})
    private fun num(x:Double)=String.format(Locale.US,"%.2f",x)
    private fun pct(n:Int,d:Int)=if(d==0)"NA" else num(100.0*n/d)
    private fun money(x:Long)=num(x/100.0)
    private fun count(s:List<Signal>,slots:Int):String{
        val wins=s.count{it.trade.won}
        val delay=s.mapNotNull{it.trade.delay}
        return "signals=${s.size} wins=$wins losses=${s.size-wins} win_pct=${pct(wins,s.size)} signals_per_day=${num(s.size*96.0/slots)} avg_delay_min=${if(delay.isEmpty())"NA" else num(delay.average())}"
    }
    private fun summary(label:String,s:List<Signal>):String =
        "$label | ALL ${count(s,1000)} | TRAIN ${count(s.filter{it.trade.index<700},700)} | HOLDOUT ${count(s.filter{it.trade.index>=700},300)}"
    data class Bucket(val coin:String,val variant:Variant,val minute:Int,val signals:List<Signal>)
    fun buckets(data:List<CoinData>):List<Bucket> = data.flatMap{d->
        variants.flatMap{v->entryMinutes.map{m->Bucket(d.coin,v,m,d.byVariant[v].orEmpty().filter{it.trade.left==m})}}
    }
    fun qualified(b:Bucket,training:Boolean):Boolean{
        val s=if(training)b.signals.filter{it.trade.index<700} else b.signals
        return s.size>=3&&s.count{it.trade.won}*100>=60*s.size
    }
    // Alternative paths/limits may describe the same opportunity. Never add their counts
    // blindly. For each coin/market retain earliest eligible entry, omit conflicting ties.
    data class Combined(val signals:List<Signal>,val conflicts:Int)
    fun combine(b:List<Bucket>):Combined{
        var conflicts=0
        val picked=b.flatMap{it.signals}.groupBy{it.coin to it.trade.index}.values.mapNotNull{group->
            val first=group.maxOf{it.trade.left}
            val tied=group.filter{it.trade.left==first}
            if(tied.map{it.trade.won}.distinct().size>1){conflicts++;null}
            else tied.first()
        }
        return Combined(picked,conflicts)
    }
    private fun StringBuilder.selection(title:String,selected:List<Bucket>){
        appendLine("\n=== $title ===")
        if(selected.isEmpty())appendLine("None")
        for(b in selected)appendLine(summary("${b.coin} | ${b.variant.label} | ${b.minute} min",b.signals))
        val c=combine(selected)
        appendLine(summary("Deduplicated selected opportunities",c.signals))
        val times=c.signals.groupBy{it.trade.index}
        val mins=c.signals.groupBy{it.trade.index to it.trade.left}
        appendLine("distinct_market_intervals=${times.size} intervals_per_day=${num(times.size*96.0/1000)} distinct_entry_minutes=${mins.size} simultaneous_entry_minutes=${mins.values.count{it.size>1}} conflicting_same_coin_ties=${c.conflicts}")
    }
    private fun result(s:List<Signal>,stop:Int):KalshiPathResearch.Result=
        KalshiPathResearch.simulate(s.sortedBy{it.trade.index}.map{KalshiPathResearch.Sample(it.trade,KalshiPathResearch.exit(it.trade,stop))})
    private fun compact(r:KalshiPathResearch.Result)=listOf(money(r.end),money(r.end-10000),r.trades,r.profitable,money(r.gross),money(r.fees),r.stops,r.stoppedWinners,r.unresolved,num(r.maxDD),r.skipped).joinToString(",")
    fun report(data:List<CoinData>,cancel:()->Boolean={false},progress:(String)->Unit={}):String=buildString{
        appendLine("NINE-COIN FULL BTC PATH EXPERIMENT | 30c -> 40c AND 50c -> 40c")
        appendLine("Same engine as BTC: unfiltered 40c baseline plus both paths with any elapsed time and <=2 minutes, independently in exact OHLC and OHLC range models. All 14..1 minute labels, no maximum time in unrestricted tests. Anchor must be in earlier completed candle. First qualifying entry per path per coin/market; not necessarily monotonic; same-candle sequence unknown.")
        appendLine("Coverage: ${data.sumOf{it.complete}}/${coins.size*1000} scheduled coin-markets; per coin 1000 aligned slots. Rates use scheduled duration (96 markets/day). Settlement wins differ from profitable exits. Each simulation independently starts $100, fixed 10% of current balance incl modeled taker fees, 1000 contract cap. Stops NONE and 1..99%; later positive bid closes only; unresolved touches flagged. No depth, actual fills or settlement delay modeled. No shared bankroll replay.")
        if(data.any{it.complete<1000})appendLine("PARTIAL COVERAGE: missing markets excluded, not losses.")
        val all=buckets(data)
        val candidates=all.filter{it.variant.exact&&it.variant.pattern!=KalshiPathResearch.Pattern.ANY}
        selection("DESCRIPTIVE 60%+ EXACT PATH BUCKETS (minimum 3 total signals, selected on full sample)",candidates.filter{qualified(it,false)})
        selection("TRAINING-ONLY 60%+ EXACT PATH BUCKETS (minimum 3 training signals; holdout unfiltered)",candidates.filter{qualified(it,true)})
        appendLine("Full-sample shortlist is retrospective; even training shortlist can overfit. Small samples and correlated coins limit reliability. Range proxy and baseline are kept separate and excluded from the exact-path shortlist.")
        appendLine("\n=== PER COIN / VARIANT / MINUTE SUMMARY ===")
        for(d in data){
            appendLine("\n${d.coin} complete=${d.complete}/1000")
            for(v in variants){
                val s=d.byVariant[v].orEmpty()
                appendLine(summary(v.label,s))
                for(m in entryMinutes)appendLine(summary("$m min",s.filter{it.trade.left==m}))
            }
        }
        appendLine("\n=== ALL COINS, EACH VARIANT SEPARATELY ===")
        for(v in variants){
            val s=data.flatMap{it.byVariant[v].orEmpty()}
            appendLine(summary(v.label,s))
            for(m in entryMinutes)appendLine(summary("$m min",s.filter{it.trade.left==m}))
        }
        appendLine("\n=== EVERY STOP, EVERY COIN/VARIANT/MINUTE (compact CSV) ===")
        appendLine("Columns: coin,variant_id,minute (0=all minutes),stop (0=none),signals,settlement_wins,avg_net_cents_per_contract_before_rounding, TRAIN[ending_balance,net,trades,profitable,gross,fees,stops,stopped_winners,unresolved,maxDD_pct,skipped], HOLDOUT[same 11 fields], ALL[same 11 fields]. All dollar fields in USD.")
        for((i,v) in variants.withIndex())appendLine("variant_$i=${v.label}")
        for(d in data)for((i,v) in variants.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            progress("${d.coin} variant ${i+1}/${variants.size}")
            val entries=d.byVariant[v].orEmpty()
            for(m in entryMinutes+listOf(0)){
                if(cancel())error("BACKTEST_CANCELLED")
                val s=if(m==0)entries else entries.filter{it.trade.left==m}
                val train=s.filter{it.trade.index<700};val hold=s.filter{it.trade.index>=700}
                val w=s.count{it.trade.won}
                for(stop in KalshiPathResearch.stops){
                    val unit=if(s.isEmpty())"NA" else num(s.map{
                        val e=KalshiPathResearch.exit(it.trade,stop)
                        e.price-40-1.68-(if(e.stopped)7.0*e.price*(100-e.price)/10000 else 0.0)
                    }.average())
                    appendLine("${d.coin},$i,$m,$stop,${s.size},$w,$unit,${compact(result(train,stop))},${compact(result(hold,stop))},${compact(result(s,stop))}")
                }
            }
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
            data.add(analyze(coin,rows))
        }
        if(cancel())error("BACKTEST_CANCELLED")
        return "Aligned sample UTC: ${Instant.ofEpochSecond(end-1000*900L)} to ${Instant.ofEpochSecond(end)}\n"+report(data,cancel,progress)+"\n"+audits.toString()
    }
}
