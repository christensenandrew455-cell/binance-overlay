package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Binance-only research. Scores are chart indices, not calibrated probabilities or quotes. */
internal object BinanceFullTimingResearch {
    const val SLOTS=9600
    const val TRAIN=6720
    private val zone=ZoneId.of("America/New_York")
    private fun fmt(x:Double)=String.format(Locale.US,"%.2f",x)
    internal fun qualifies(n:Int,w:Int)=n>=30 && 100L*w>60L*n
    // mode: 0=baseline, 1=exact elapsed minutes, 2=maximum elapsed minutes.
    internal data class Key(val hour:Int,val elapsed:Int,val yes:Boolean,val pattern:Int,val mode:Int,val delay:Int)
    internal data class Event(val index:Int,val key:Key,val won:Boolean)
    private class Counts {
        var n=0;var w=0;var tn=0;var tw=0
        fun add(e:Event){n++;if(e.won)w++;if(e.index<TRAIN){tn++;if(e.won)tw++}}
        fun fields():String {
            fun part(n:Int,w:Int,days:Int)=listOf(n,w,n-w,if(n==0)"NA" else fmt(100.0*w/n),fmt(n.toDouble()/days)).joinToString(",")
            return part(n,w,100)+","+part(tn,tw,70)+","+part(n-tn,w-tw,30)
        }
    }
    private fun crosses(a:Double,b:Double,level:Int)=b==level.toDouble() || (a<level && b>level) || (a>level && b<level)
    internal fun events(m:Kalshi40Research.Market,end:Long):List<Event>{
        val out=ArrayList<Event>()
        for(yes in listOf(true,false)){
            var anchor30:Int?=null
            var anchor50:Int?=null
            var prior:Double?=null
            for(q in m.quotes.sortedByDescending{it.left}){
                if(q.left !in 1..14)continue
                val elapsed=15-q.left
                val score=if(yes)q.ask else 100-q.bid
                if(!score.isFinite()) {prior=null;anchor30=null;anchor50=null;continue}
                val prev=prior?:score
                val h=Instant.ofEpochSecond(end-(SLOTS-1-m.index)*900L-q.left*60L).atZone(zone).hour
                fun emit(pattern:Int,mode:Int,delay:Int){
                    out.add(Event(m.index,Key(h,elapsed,yes,pattern,mode,delay),m.yesWon==yes))
                }
                if(crosses(prev,score,40)){
                    emit(0,0,0)
                    // Require the direction into 40, with an earlier completed anchor.
                    for((pattern,anchor) in listOf(30 to anchor30,50 to anchor50)){
                        val d=anchor?.let{elapsed-it}?:continue
                        val directed=if(pattern==30)prev<40 && score>=40 else prev>40 && score<=40
                        if(d in 1..13 && directed){
                            emit(pattern,1,d)
                            for(max in d..13)emit(pattern,2,max)
                        }
                    }
                }
                if(crosses(prev,score,30))anchor30=elapsed
                if(crosses(prev,score,50))anchor50=elapsed
                prior=score
            }
        }
        return out
    }
    private const val HEADER="coin,hour_ET,minute_into_market,minutes_left,side,pattern,delay_type,delay_minutes,all_hits,all_wins,all_losses,all_win_pct,all_hits_per_day,train_hits,train_wins,train_losses,train_win_pct,train_hits_per_day,holdout_hits,holdout_wins,holdout_losses,holdout_win_pct,holdout_hits_per_day"
    private fun line(coin:String,k:Key,c:Counts)=listOf(coin,k.hour,k.elapsed,15-k.elapsed,if(k.yes)"YES" else "NO",
        if(k.pattern==0)"40 alone" else "${k.pattern}->40",when(k.mode){0->"NONE";1->"EXACT";else->"MAX"},k.delay,c.fields()).joinToString(",")
    internal fun reportCoin(coin:String,markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean):Pair<String,String>{
        val counts=HashMap<Key,Counts>()
        for(m in markets){
            if(cancel())error("BACKTEST_CANCELLED")
            for(e in events(m,end))counts.getOrPut(e.key){Counts()}.add(e)
        }
        val selected=counts.entries.filter{qualifies(it.value.n,it.value.w)}
            .sortedWith(compareByDescending<Map.Entry<Key,Counts>>{it.value.w.toDouble()/it.value.n}
                .thenByDescending{it.value.n})
        val shortlist=buildString{
            appendLine("=== $coin QUALIFYING FULL COMBINATIONS (${selected.size}) ===")
            appendLine(HEADER)
            for((k,c) in selected)appendLine(line(coin,k,c))
            // Exact union of qualifying events, not sums of nested duration alternatives.
            val keys=selected.map{it.key}.toHashSet()
            val union=Counts()
            val marketUnion=Counts()
            var conflicts=0
            appendLine("MATCHING EVENT LEDGER: coin,market_start_UTC,market_end_UTC,minute_into_market,side,proxy_won")
            for(m in markets){
                if(cancel())error("BACKTEST_CANCELLED")
                val hits=events(m,end).filter{it.key in keys}.distinctBy{it.key.elapsed to it.key.yes}
                for(e in hits){
                    union.add(e)
                    val close=end-(SLOTS-1-e.index)*900L
                    appendLine("$coin,${Instant.ofEpochSecond(close-900)},${Instant.ofEpochSecond(close)},${e.key.elapsed},${if(e.key.yes)"YES" else "NO"},${e.won}")
                }
                val first=hits.minOfOrNull{it.key.elapsed}
                val earliest=hits.filter{it.key.elapsed==first}
                if(earliest.size==1)marketUnion.add(earliest.single())
                else if(earliest.size>1)conflicts++
            }
            appendLine("UNIQUE ENTRY EVENTS: hits,wins,losses,win_pct,hits/day (all | train | holdout): ${union.fields()}")
            appendLine("FIRST ENTRY PER MARKET: ${marketUnion.fields()} | conflicting simultaneous sides=$conflicts")
        }
        val detail=buildString{
            appendLine("=== $coin ALL COMBINATIONS (including zero hits) ===")
            appendLine(HEADER)
            for(h in 0..23)for(elapsed in 1..14)for(yes in listOf(true,false)){
                if(cancel())error("BACKTEST_CANCELLED")
                fun row(pattern:Int,mode:Int,delay:Int){
                    val k=Key(h,elapsed,yes,pattern,mode,delay)
                    appendLine(line(coin,k,counts[k]?:Counts()))
                }
                row(0,0,0)
                for(p in listOf(30,50))for(d in 1..13){row(p,1,d);row(p,2,d)}
            }
        }
        return shortlist to detail
    }
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        val snapshot=File(cache,"kalshi-six-coin-100d-end-v1.txt")
        val end=runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0&&it%900==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{cache.mkdirs();snapshot.writeText(it.toString())}
        val summaries=StringBuilder();val details=StringBuilder();val audits=StringBuilder()
        var coverage=0
        val coins=KalshiMultiCoinResearch.coins
        for((i,coin) in coins.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            val status="Coin ${i+1}/${coins.size} $coin"
            val loaded=BinanceHourlyHistory.load(cache,coin,end,SLOTS,cancel){progress("$status • $it")}
            coverage+=loaded.markets.size;audits.appendLine(loaded.audit)
            progress("$status • calculating full timing combinations")
            val (summary,detail)=reportCoin(coin,loaded.markets,end,cancel)
            summaries.append(summary);details.append(detail)
        }
        return buildString{
            appendLine("BINANCE.US NINE-COIN 100-DAY FULL TIMING RESEARCH")
            appendLine("UTC ${Instant.ofEpochSecond(end-SLOTS*900L)} to ${Instant.ofEpochSecond(end)} | 100 days, 9600 scheduled 15-minute markets per coin; first 70 days training, last 30 holdout.")
            appendLine("Coverage=$coverage/${coins.size*SLOTS}; missing, invalid or tied markets excluded. Daily hits divided by elapsed days including missing days.")
            if(coverage<coins.size*SLOTS)appendLine("PARTIAL COVERAGE: see per-coin data audits.")
            appendLine("SOURCE: Binance.US USD spot 1-minute OHLC, not Kalshi quotes. Nine configured symbols: ${coins.joinToString()}. No Kalshi API requests. Same historical sample/cache as previous six-coin study where available.")
            appendLine("CANDLES: 15 one-minute candles per market; 60 pre-market warmup candles required (75 unique candles per market including target). Batched 60 markets = 900 market candles + 60 warmup = 960 candles per request; cached complete batches reused. No second-by-second sequence inferred.")
            appendLine("TARGET: midpoint=(high+low)/2 of candle immediately BEFORE market open (e.g. 12:14 candle for 12:15 market). Never the 15-minute close.")
            appendLine("PERCENTAGE: at each completed minute compute ACM60 = mean of (high-low)/open * 100 across latest 60 completed 1m candles including current. gapPct=abs((close-target)/target)*100. magnitude=clamp(50+40*gapPct/(ACM60*minutesLeft),50,90). YES score=magnitude above target, 100-magnitude below, 50 at equality. NO=100-YES. Custom score 10..90, NOT a measured win probability.")
            appendLine("ENTRY: elapsed minutes 1..14; minutes_left=15-elapsed. Hour ET is entry candle END time, DST-aware. A completed score equals a level or crosses it strictly from the previous completed score; departing an exact level does not count as a fresh touch. No unobserved first-minute path. 40 alone tests a touch/crossing. For 30->40 require upward crossing into 40; for 50->40 downward crossing; most recent earlier completed anchor touching/crossing 30 or 50. EXACT elapsed anchor-to-entry minutes 1..13 and nested MAX limits 1..13 reported separately; no same-candle anchor/entry. Side is YES or NO independently.")
            appendLine("SETTLEMENT PROXY: final (15th) one-minute close vs target; above=YES, below=NO, ties excluded. Actual Kalshi settlement/entry prices not verified. Every combination has wins, losses, win rate and hits/day; shortlist strictly >60% and >=30 hits/100 days. No extra holdout filter; chronological split shown descriptively. Selection on all 100 days is retrospective.")
            appendLine("OVERLAP: identical nested limits do not create new hits. Ledger deduplicates matching events per coin/market/entry minute/side; first-entry total separately deduplicates per coin/market. Later Kalshi comparison can match these timestamps and sides. No stop-loss or live trading changes.")
            append(summaries);append(details);appendLine("=== DATA AUDITS ===");append(audits)
        }
    }
}
