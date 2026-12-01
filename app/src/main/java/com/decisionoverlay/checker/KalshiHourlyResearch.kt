package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Research only. Chronological 70/30 split; hourly labels use actual Eastern entry timestamps. */
internal object KalshiHourlyResearch {
    const val SLOTS=1000
    const val TRAIN=700
    const val MIN_SIGNALS=3
    private val zone=ZoneId.of("America/New_York")
    private val variants=KalshiMultiCoinResearch.variants.filter{!it.exact}
    private fun fmt(v:Double)=String.format(Locale.US,"%.2f",v)
    private fun pct(w:Int,n:Int)=if(n==0)"NA" else fmt(w*100.0/n)
    fun hour(end:Long,index:Int,left:Int):Int=
        Instant.ofEpochSecond(end-(SLOTS-1-index)*900L-left*60L).atZone(zone).hour
    private data class Key(val coin:String,val variant:Int,val hour:Int,val minute:Int)
    private data class Bucket(val key:Key,val trades:List<KalshiPathResearch.Trade>)
    private data class Event(val coin:String,val index:Int,val minute:Int,val won:Boolean)
    private fun counts(t:List<KalshiPathResearch.Trade>):String{
        val a=t.filter{it.index<TRAIN};val b=t.filter{it.index>=TRAIN}
        val w=t.count{it.won};val aw=a.count{it.won};val bw=b.count{it.won}
        return "${t.size},$w,${pct(w,t.size)},${fmt(t.size*96.0/SLOTS)},${a.size},$aw,${pct(aw,a.size)},${fmt(a.size*96.0/TRAIN)},${b.size},$bw,${pct(bw,b.size)},${fmt(b.size*96.0/(SLOTS-TRAIN))}"
    }
    private fun qualifies(t:List<KalshiPathResearch.Trade>)=
        t.size>=MIN_SIGNALS&&t.count{it.won}*100>=60*t.size
    private fun label(k:Key)="${k.coin} | ${variants[k.variant].label.replace("RANGE","PROXY CLOSE CROSSING")} | ${k.hour.toString().padStart(2,'0')}:00 ET | ${k.minute} min left"
    private fun result(t:List<KalshiPathResearch.Trade>,stop:Int)=
        KalshiPathResearch.simulate(t.sortedBy{it.index}.map{KalshiPathResearch.Sample(it,KalshiPathResearch.exit(it,stop))})
    private fun compact(r:KalshiPathResearch.Result)=listOf(fmt(r.end/100.0),fmt((r.end-10000)/100.0),r.trades,r.profitable,fmt(r.fees/100.0),r.stops,r.unresolved,fmt(r.maxDD)).joinToString(",")
    private fun pooled(events:List<Event>):String{
        var conflicts=0
        val selected=events.groupBy{it.coin to it.index}.values.mapNotNull{g->
            val earliest=g.maxOf{it.minute};val tied=g.filter{it.minute==earliest}
            if(tied.map{it.won}.distinct().size>1){conflicts++;null}else tied.first()
        }
        val a=selected.filter{it.index<TRAIN};val b=selected.filter{it.index>=TRAIN}
        fun line(x:List<Event>,slots:Int):String{
            val wins=x.count{it.won}
            return "signals=${x.size} wins=$wins losses=${x.size-wins} win_pct=${pct(wins,x.size)} signals_per_day=${fmt(x.size*96.0/slots)} distinct_intervals_per_day=${fmt(x.map{it.index}.distinct().size*96.0/slots)}"
        }
        return "ALL ${line(selected,SLOTS)} | TRAIN ${line(a,TRAIN)} | HOLDOUT ${line(b,SLOTS-TRAIN)} | conflicting_ties=$conflicts"
    }
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        val snapshot=File(cache,"binance-hourly-1000-market-sample-end-v1.txt")
        val end=runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0&&it%900==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{cache.mkdirs();snapshot.writeText(it.toString())}
        val descriptive=mutableListOf<Event>()
        val training=mutableListOf<Event>()
        val shortlist=StringBuilder()
        val details=StringBuilder()
        val audits=StringBuilder()
        var coverage=0
        val expected=IntArray(24)
        val expectedTrain=IntArray(24)
        for(i in 0 until SLOTS){
            val h=hour(end,i,14);expected[h]++
            if(i<TRAIN)expectedTrain[h]++
        }
        for((ci,coin) in KalshiMultiCoinResearch.coins.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            val status="Coin ${ci+1}/9 $coin"
            val loaded=BinanceHourlyHistory.load(cache,coin,end,SLOTS,cancel){progress("$status • $it")}
            val markets=loaded.markets
            audits.appendLine(loaded.audit)
            coverage+=markets.size
            val covered=IntArray(24);val coveredTrain=IntArray(24)
            for(m in markets){
                val h=hour(end,m.index,14);covered[h]++
                if(m.index<TRAIN)coveredTrain[h]++
            }
            details.appendLine("\n=== $coin HOURLY COVERAGE ===")
            details.appendLine("hour_ET,expected,complete,train_expected,train_complete,holdout_expected,holdout_complete")
            for(h in 0..23)details.appendLine("$h,${expected[h]},${covered[h]},${expectedTrain[h]},${coveredTrain[h]},${expected[h]-expectedTrain[h]},${covered[h]-coveredTrain[h]}")
            for((vi,v) in variants.withIndex()){
                if(cancel())error("BACKTEST_CANCELLED")
                progress("$status • hourly pattern ${vi+1}/${variants.size}")
                val t=KalshiMultiCoinResearch.signals(coin,markets,v).map{it.trade}
                val grouped=t.groupBy{hour(end,it.index,it.left) to it.left}
                val byHour=t.groupBy{hour(end,it.index,it.left)}
                val byMinute=t.groupBy{it.left}
                details.appendLine("\n=== $coin | ${v.label.replace("RANGE","PROXY CLOSE CROSSING")} ===")
                details.appendLine("hour_ET (-1=all hours),minute_left (0=all minutes),signals,wins,win_pct,signals_per_day,train_signals,train_wins,train_win_pct,train_per_day,holdout_signals,holdout_wins,holdout_win_pct,holdout_per_day")
                details.appendLine("-1,0,${counts(t)}")
                for(m in 14 downTo 1)details.appendLine("-1,$m,${counts(byMinute[m].orEmpty())}")
                for(h in 0..23){
                    details.appendLine("$h,0,${counts(byHour[h].orEmpty())}")
                    for(m in 14 downTo 1){
                        val s=grouped[h to m].orEmpty()
                        details.appendLine("$h,$m,${counts(s)}")
                        if(v.pattern==KalshiPathResearch.Pattern.ANY)continue
                        val train=s.filter{it.index<TRAIN}
                        val fullOK=qualifies(s);val trainOK=qualifies(train)
                        if(!fullOK&&!trainOK)continue
                        val key=Key(coin,vi,h,m)
                        val event=s.map{Event(coin,it.index,it.left,it.won)}
                        if(fullOK)descriptive.addAll(event)
                        if(trainOK)training.addAll(event)
                        shortlist.appendLine("${label(key)} | full_selected=$fullOK train_selected=$trainOK | ${counts(s)}")
                        // Run all stops on shortlisted buckets; choose solely from older trades.
                        // Report no-stop, prior 33%, and best training stop, rather than millions of rows.
                        val hold=s.filter{it.index>=TRAIN}
                        var best=0
                        var bestResult=result(train,0)
                        for(stop in 1..99){
                            val r=result(train,stop)
                            if(r.end>bestResult.end||(r.end==bestResult.end&&r.maxDD<bestResult.maxDD)){
                                best=stop;bestResult=r
                            }
                        }
                        for(stop in listOf(0,33,best).distinct()){
                            details.appendLine("STOP,${h},${m},$stop,train=${compact(result(train,stop))},holdout=${compact(result(hold,stop))},all=${compact(result(s,stop))}")
                        }
                    }
                }
            }
        }
        if(cancel())error("BACKTEST_CANCELLED")
        return buildString{
            appendLine("BINANCE.US NINE-COIN 1000-MARKET EASTERN HOURLY PROXY RESEARCH")
            appendLine("UTC sample: ${Instant.ofEpochSecond(end-SLOTS*900L)} through ${Instant.ofEpochSecond(end)}; 1000 scheduled slots per coin, oldest 700 markets / newest 300 markets. Hours are entry-candle end timestamps in America/New_York including DST. Daily frequency uses elapsed days, not number of populated hours.")
            appendLine("Coverage=$coverage/9000; missing, tied or unlisted slots excluded, not losses.")
            if(coverage<9000)appendLine("PARTIAL COVERAGE: check per-coin hourly coverage and request audits; some coins may have incomplete USD candle history. Tied proxy outcomes omitted.")
            appendLine("Binance.US spot candles ONLY; previous-minute high/low midpoint target and existing ACM60 chart proxy, YES score 10..90, NO=100-YES. Adjacent completed close crossings of proxy 30→40 and 50→40 anytime/<=2 minute candles, unfiltered 40 baseline, every minute 14..1. First qualifying entry per path. Anchor and entry must be in separate completed observations; crossed levels are not actual contract quotes or executable prices. Proxy win = final spot close strictly on selected side of target. No actual Kalshi odds or settlement.")
            appendLine("Selection: at least $MIN_SIGNALS signals and >=60% proxy direction wins; small hourly samples are exploratory. Full-sample selection is retrospective; training selection is frozen before holdout. Both are research, not independently confirmed edges. Overlapping variants deduplicated per coin/market at earliest qualifying minute; simultaneous coins can be correlated.")
            appendLine("RETROSPECTIVE HOURLY SHORTLIST (not validation): ${pooled(descriptive)}")
            appendLine("TRAINING-SELECTED HOURLY SHORTLIST (holdout not used to choose): ${pooled(training)}")
            appendLine("Hypothetical proxy payout/stop tests (NOT measured Kalshi returns): each shortlisted bucket independently starts $100, 10% current balance including modeled taker fees. Test all 100 stop settings on training; report no stop, 33%, and training-best stop on all three samples. Other buckets report settlement rates only. STOP result fields: ending USD,net USD,trades,profitable,fees USD,stops,unresolved,max drawdown %. No pooled bankroll; OHLC fills and depth unverified.")
            appendLine("\n=== QUALIFYING PROXY HOURLY BUCKETS ===")
            appendLine("Counts columns: signals,wins,win_pct,signals/day,train_signals,train_wins,train_win_pct,train/day,holdout_signals,holdout_wins,holdout_win_pct,holdout/day")
            append(shortlist)
            append(details)
            appendLine("\n=== DATA AUDITS ===")
            append(audits)
        }
    }
}
