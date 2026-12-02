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

    // Frozen retrospective schedule from the 2026-12-02 100-day export.
    internal val hourlySchedule:Map<String,Set<Int>> = mapOf(
        "BTC" to setOf(0,1,2,3,4,5,6,7,9,13,14,15,18,19,20,21,22,23),
        "ETH" to setOf(0,1,2,3,4,5,6,7,8,9,10,11,12,13,15,17,18,19,21,23),
        "SOL" to ((0..23).toSet()-10),
        "XRP" to ((0..23).toSet()-10),
        "DOGE" to setOf(0,4,5,6,7,8,9,10,11,12,13,14,16,18,19,20,21,22,23),
        "BNB" to setOf(9,10,11,21),
        "HYPE" to (0..23).toSet(),
        "NEAR" to emptySet<Int>(), "ZEC" to emptySet<Int>()
    )
    // Research-only proxy. Fixed 23 contracts, $9.59 maximum initial outlay at 40c.
    // Conservatively round the standard taker fee up to a whole cent per order.
    internal fun feeCents(contracts:Int,price:Int):Long =
        (7L*contracts*price*(100-price)+9999L)/10000L
    internal data class Exit(val proceeds:Int,val stopped:Boolean)
    internal fun stopExit(m:Kalshi40Research.Market,e:Event,threshold:Int):Exit {
        if(threshold>0){
            for(q in m.quotes.sortedByDescending{it.left}){
                if(q.left !in 1..14 || 15-q.left<=e.key.elapsed)continue
                val score=if(e.key.yes)q.ask else 100-q.bid
                if(score.isFinite() && score<=threshold){
                    return Exit(kotlin.math.floor(score).toInt().coerceIn(0,99),true)
                }
            }
        }
        return Exit(if(e.won)100 else 0,false)
    }
    private class StopStats {
        var n=0;var wins=0;var profitable=0;var stopped=0;var stoppedWinners=0
        var stoppedLosers=0;var net=0L;var fees=0L
        fun add(e:Event,exit:Exit){
            val entryFee=feeCents(23,40)
            val exitFee=if(exit.stopped)feeCents(23,exit.proceeds) else 0L
            val pnl=23L*(exit.proceeds-40)-entryFee-exitFee
            n++;if(e.won)wins++;if(pnl>0)profitable++
            if(exit.stopped){stopped++;if(e.won)stoppedWinners++ else stoppedLosers++}
            net+=pnl;fees+=entryFee+exitFee
        }
        fun fields(days:Int)=listOf(n,wins,n-wins,if(n==0)"NA" else fmt(100.0*wins/n),
            fmt(n.toDouble()/days),profitable,if(n==0)"NA" else fmt(100.0*profitable/n),
            stopped,stoppedWinners,stoppedLosers,fmt(net/100.0),fmt(fees/100.0),
            if(n==0)"NA" else fmt(net.toDouble()/100/n)).joinToString(",")
    }
    private class StopStudy {
        // 0=no stop; 1..39 are absolute proxy score thresholds, not percentage losses.
        private val stats=HashMap<Triple<String,Int,Int>,StopStats>()
        fun add(coin:String,scope:Int,m:Kalshi40Research.Market,e:Event){
            for(stop in 0..39){
                val exit=stopExit(m,e,stop)
                for(symbol in listOf(coin,"ALL")){
                    for(period in listOf(0,if(e.index<TRAIN)1 else 2)){
                        // Scope/period encoded separately to preserve all event and first-market counts.
                        stats.getOrPut(Triple(symbol,scope*3+period,stop)){StopStats()}.add(e,exit)
                    }
                }
            }
        }
        fun report():String=buildString{
            appendLine("=== FROZEN HOURLY 30->40 STOP-LOSS RESEARCH ===")
            appendLine("Schedule frozen from prior report: 131 coin-hour buckets, 10940 entry events, 7563 settlement wins (69.13%) on that sample.")
            appendLine("All entry minutes retained; YES/NO combined; 30->40 MAX 13 only. Hour ET is completed entry candle end.")
            appendLine("Fixed hypothetical 40c entry and 23 contracts per event, not actual Kalshi prices. Standard taker fees at entry and early exit, rounded conservatively up to cents. No settlement fee modeled.")
            appendLine("Stop levels 1..39: first later completed minute with side score <= threshold; use that observed score rounded down, not the threshold. No same-minute exit or intra-candle fill assumed. Stops below chart minimum 10 cannot trigger.")
            appendLine("Scores are NOT Kalshi bids. No actual executable prices, liquidity, settlement delay or live orders. Fixed-size P&L is an additive comparison, not a bankroll simulation; overlapping markets may exceed a 10% exposure limit.")
            appendLine("All-event and first-entry-per-market reports are separate; simultaneous opposite first entries excluded from first-entry scope. Selection used all 100 days: split is descriptive, not independent validation.")
            appendLine("=== HOURLY SCHEDULE ET ===")
            for((coin,hours) in hourlySchedule)appendLine("$coin: ${hours.sorted().joinToString(",")}")
            appendLine("=== STOP COMPARISON ===")
            appendLine("coin,scope,period,stop_score,hits,settlement_wins,settlement_losses,settlement_win_pct,hits_per_day,profitable_trades,profitable_pct,stops,stopped_settlement_winners,stopped_settlement_losers,net_USD,fees_USD,net_USD_per_entry")
            for(coin in listOf("ALL")+hourlySchedule.keys)for(scope in 0..1)for(period in 0..2)for(stop in 0..39){
                val c=stats[Triple(coin,scope*3+period,stop)]?:StopStats()
                appendLine(listOf(coin,if(scope==0)"ALL_EVENTS" else "FIRST_PER_MARKET",
                    listOf("ALL_100","FIRST_70","LAST_30")[period],
                    if(stop==0)"NONE" else stop.toString(),c.fields(listOf(100,70,30)[period])).joinToString(","))
            }
        }
    }
    private fun collectStopStudy(coin:String,markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean,study:StopStudy){
        val hours=hourlySchedule[coin].orEmpty()
        for(m in markets){
            if(cancel())error("BACKTEST_CANCELLED")
            val hits=events(m,end).filter{it.key.pattern==30 && it.key.mode==2 && it.key.delay==13 && it.key.hour in hours}
                .distinctBy{it.key.elapsed to it.key.yes}
            for(e in hits)study.add(coin,0,m,e)
            val first=hits.minOfOrNull{it.key.elapsed}
            val earliest=hits.filter{it.key.elapsed==first}
            if(earliest.size==1)study.add(coin,1,m,earliest.single())
        }
    }
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        val snapshot=File(cache,"kalshi-six-coin-100d-end-v1.txt")
        val end=runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0&&it%900==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{cache.mkdirs();snapshot.writeText(it.toString())}
        val study=StopStudy();val audits=StringBuilder()
        var coverage=0
        val coins=KalshiMultiCoinResearch.coins
        for((i,coin) in coins.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            val status="Coin ${i+1}/${coins.size} $coin"
            val loaded=BinanceHourlyHistory.load(cache,coin,end,SLOTS,cancel){progress("$status • $it")}
            coverage+=loaded.markets.size;audits.appendLine(loaded.audit)
            progress("$status • testing frozen hourly stop-loss schedule")
            collectStopStudy(coin,loaded.markets,end,cancel,study)
        }
        return buildString{
            appendLine("BINANCE.US NINE-COIN 100-DAY HOURLY STOP-LOSS RESEARCH")
            appendLine("UTC ${Instant.ofEpochSecond(end-SLOTS*900L)} to ${Instant.ofEpochSecond(end)} | 100 days, 9600 scheduled 15-minute markets per coin; first 70 days training, last 30 holdout.")
            appendLine("Coverage=$coverage/${coins.size*SLOTS}; missing, invalid or tied markets excluded. Daily hits divided by elapsed days including missing days.")
            if(coverage<coins.size*SLOTS)appendLine("PARTIAL COVERAGE: see per-coin data audits.")
            appendLine("SOURCE: Binance.US USD spot 1-minute OHLC, not Kalshi quotes. Nine configured symbols: ${coins.joinToString()}. No Kalshi API requests. Same historical sample/cache as previous six-coin study where available.")
            appendLine("CANDLES: 15 one-minute candles per market; 60 pre-market warmup candles required (75 unique candles per market including target). Batched 60 markets = 900 market candles + 60 warmup = 960 candles per request; cached complete batches reused. No second-by-second sequence inferred.")
            appendLine("TARGET: midpoint=(high+low)/2 of candle immediately BEFORE market open (e.g. 12:14 candle for 12:15 market). Never the 15-minute close.")
            appendLine("PERCENTAGE: at each completed minute compute ACM60 = mean of (high-low)/open * 100 across latest 60 completed 1m candles including current. gapPct=abs((close-target)/target)*100. magnitude=clamp(50+40*gapPct/(ACM60*minutesLeft),50,90). YES score=magnitude above target, 100-magnitude below, 50 at equality. NO=100-YES. Custom score 10..90, NOT a measured win probability.")
            appendLine("ENTRY: elapsed minutes 1..14; minutes_left=15-elapsed. Hour ET is entry candle END time, DST-aware. A completed score equals a level or crosses it strictly from the previous completed score; departing an exact level does not count as a fresh touch. No unobserved first-minute path. 40 alone tests a touch/crossing. For 30->40 require upward crossing into 40; for 50->40 downward crossing; most recent earlier completed anchor touching/crossing 30 or 50. EXACT elapsed anchor-to-entry minutes 1..13 and nested MAX limits 1..13 reported separately; no same-candle anchor/entry. Side is YES or NO independently.")
            appendLine("SETTLEMENT PROXY: final one-minute close versus target; ties excluded. Actual Kalshi settlement and fills not verified.")
            append(study.report());appendLine("=== DATA AUDITS ===");append(audits)
        }
    }
}
