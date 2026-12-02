package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.sqrt

/** Read-only signed reversal timing research using Kalshi quotes and official settlement. */
internal object KalshiSixCoinResearch {
    val coins = listOf("SOL", "HYPE", "DOGE", "BNB", "ZEC", "NEAR")
    const val SLOTS = 9600
    const val TRAIN = 6720
    const val MIN_TRAIN = 50
    const val MIN_HOLDOUT = 20
    private val zone = ZoneId.of("America/New_York")
    private fun fmt(x: Double) = String.format(Locale.US, "%.2f", x)
    private fun pct(w: Int, n: Int) = if (n == 0) "NA" else fmt(100.0*w/n)
    private fun hour(end: Long, index: Int, left: Int) =
        Instant.ofEpochSecond(end - (SLOTS-1-index)*900L - left*60L).atZone(zone).hour
    internal fun lower(w: Int, n: Int): Double {
        if (n == 0) return 0.0
        val z = 1.96
        val p = w.toDouble()/n
        return (p + z*z/(2*n) - z*sqrt(p*(1-p)/n + z*z/(4.0*n*n)))/(1+z*z/n)
    }
    internal fun qualifies(w: Int, n: Int, minimum: Int) =
        n >= minimum && 100L*w > 60L*n

    private data class Hit(val index:Int,val hour:Int,val left:Int,val day:String,val yesWon:Boolean)
    private data class Timing(val hour:Int?,val left:Int?)
    private data class Counts(val n:Int,val up:Int,val days:Int) {
        val down get()=n-up
    }
    private data class Row(val pattern:String,val limit:Int?,val sign:String,val timing:Timing,
        val train:Counts,val hold:Counts,val all:Counts,val reversalYes:Boolean) {
        fun wins(c:Counts)=if(reversalYes)c.up else c.down
        fun fields(c:Counts,days:Int)=listOf(c.n,c.up,c.down,wins(c),pct(wins(c),c.n),fmt(c.n.toDouble()/days),c.days,
            if(c.n==0)"NA" else fmt(100*lower(wins(c),c.n))).joinToString(",")
        fun line()=listOf(pattern,limit?.toString()?:"ANY",sign,if(reversalYes)"YES" else "NO",
            timing.hour?.toString()?:"ALL",timing.left?.toString()?:"ALL",
            fields(train,70),fields(hold,30),fields(all,100)).joinToString(",")
    }
    private fun touches(q:Kalshi40Research.Quote,yes:Boolean,level:Int):Boolean {
        val prices=if(yes)listOf(q.askOpen,q.askHigh,q.askLow,q.ask)
            else listOf(q.bidOpen,q.bidHigh,q.bidLow,q.bid).map{it?.let{v->100-v}}
        return prices.any{it!=null && kotlin.math.abs(it-level)<1e-6}
    }
    private fun hits(m:Kalshi40Research.Market,end:Long,pattern:KalshiPathResearch.Pattern,
        limit:Int?,reversalYes:Boolean):List<Hit>{
        val out=mutableListOf<Hit>()
        var anchor:Int?=null
        val level=pattern.anchor
        for(q in m.quotes.sortedByDescending{it.left}){
            if(q.left !in 1..14)continue
            val prev=anchor
            if(touches(q,reversalYes,40) && (level==null ||
                (prev!=null && prev>q.left && (limit==null || prev-q.left<=limit)))){
                val timestamp=Instant.ofEpochSecond(end-(SLOTS-1-m.index)*900L-q.left*60L).atZone(zone)
                out.add(Hit(m.index,timestamp.hour,q.left,timestamp.toLocalDate().toString(),m.yesWon))
            }
            // Only an earlier completed candle can establish the anchor.
            if(level!=null && touches(q,reversalYes,level))anchor=q.left
        }
        return out
    }
    private fun counts(hits:List<Hit>):Counts {
        // At most one hit per market within a particular timing bucket.
        val unique=hits.distinctBy{it.index}
        return Counts(unique.size,unique.count{it.yesWon},unique.map{it.day}.distinct().size)
    }
    private fun row(p:KalshiPathResearch.Pattern,limit:Int?,yes:Boolean,t:Timing,h:List<Hit>)=
        Row(p.name,limit,if(yes)"-40" else "+40",t,counts(h.filter{it.index<TRAIN}),
            counts(h.filter{it.index>=TRAIN}),counts(h),yes)
    internal fun reportCoin(coin:String,markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean,progress:(String)->Unit):String {
        val ordered=markets.sortedBy{it.index}
        val rows=ArrayList<Row>()
        val variants=KalshiPathResearch.Pattern.values().flatMap{p->
            (if(p==KalshiPathResearch.Pattern.ANY)listOf<Int?>(null) else listOf<Int?>(null)+(1..13).map{it}).map{p to it}
        }
        for((p,limit) in variants)for(yes in listOf(true,false)){
            if(cancel())error("BACKTEST_CANCELLED")
            progress("$coin • ${p.label}, max delay ${limit ?: "ANY"}, ${if(yes) "-40" else "+40"}")
            val all=ordered.flatMap{m->if(cancel())error("BACKTEST_CANCELLED");hits(m,end,p,limit,yes)}
            val byHour=all.groupBy{it.hour}
            val byMinute=all.groupBy{it.left}
            val byBoth=all.groupBy{it.hour to it.left}
            rows.add(row(p,limit,yes,Timing(null,null),all))
            for(h in 0..23)rows.add(row(p,limit,yes,Timing(h,null),byHour[h].orEmpty()))
            for(m in 14 downTo 1)rows.add(row(p,limit,yes,Timing(null,m),byMinute[m].orEmpty()))
            for(h in 0..23)for(m in 14 downTo 1)
                rows.add(row(p,limit,yes,Timing(h,m),byBoth[h to m].orEmpty()))
        }
        val ranked=rows.filter{it.timing.hour!=null && it.timing.left!=null &&
            qualifies(it.wins(it.train),it.train.n,MIN_TRAIN)}
            .sortedWith(compareByDescending<Row>{lower(it.wins(it.train),it.train.n)}
                .thenByDescending{it.train.n})
        val heading="pattern,max_delay_min,signed_proxy,reversal_settlement,entry_hour_ET,minutes_left,"+
            listOf("train","holdout","all").flatMap{prefix->
                listOf("hits","above","below","reversal_wins","reversal_win_pct","hits_per_day","distinct_ET_days","Wilson95_lower_pct").map{"${prefix}_$it"}
            }.joinToString(",")
        return buildString{
            appendLine("\n=== $coin ===")
            appendLine("complete=${ordered.size}/$SLOTS train_complete=${ordered.count{it.index<TRAIN}} holdout_complete=${ordered.count{it.index>=TRAIN}}")
            appendLine("UNFILTERED BASELINES (one per market per signed side and pattern; overlapping alternatives)")
            appendLine(heading)
            rows.filter{it.limit==null && it.timing.hour==null && it.timing.left==null}.forEach{appendLine(it.line())}
            appendLine("TRAINING SHORTLIST: individual hour x minute, sorted by training Wilson lower bound; holdout is descriptive, not used to select.")
            appendLine("training_qualified=${ranked.size} holdout_meets_minimums=${ranked.count{qualifies(it.wins(it.hold),it.hold.n,MIN_HOLDOUT)}}")
            if(ranked.isEmpty())appendLine("NO QUALIFYING TIMING RULE: insufficient training hits or win rate not above 60%.")
            else if(ranked.none{qualifies(it.wins(it.hold),it.hold.n,MIN_HOLDOUT)})
                appendLine("NO VALIDATED TIMING RULE: all training candidates failed holdout minimums.")
            appendLine("holdout_status,$heading")
            ranked.forEach{r->appendLine("${if(qualifies(r.wins(r.hold),r.hold.n,MIN_HOLDOUT)) "MEETS_MINIMUMS" else "FAILED_OR_INSUFFICIENT"},${r.line()}")}
            appendLine("EVERY TIMING COMBINATION (including zero hits; do not sum overlapping rows)")
            appendLine(heading)
            for(r in rows){if(cancel())error("BACKTEST_CANCELLED");appendLine(r.line())}
        }
    }
    fun run(cache: File, cancel: ()->Boolean, progress: (String)->Unit): String {
        val snapshot=File(cache,"kalshi-six-coin-100d-end-v1.txt")
        val end=runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0&&it%900==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{cache.mkdirs();snapshot.writeText(it.toString())}
        var coverage=0
        val details=StringBuilder()
        val audits=StringBuilder()
        for((i,coin) in coins.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            val status="Coin ${i+1}/${coins.size} $coin"
            var rows=emptyList<Kalshi40Research.Market>()
            val audit=KalshiStopLossBacktest(cache,"KX${coin}15M",authenticated=true).runSeries(end,cancel,{progress("$status • $it")},SLOTS){rows=it}
            coverage+=rows.size
            details.append(reportCoin(coin,rows,end,cancel){progress("$status • $it")})
            audits.appendLine(audit)
            val proxy=BinanceHourlyHistory.load(cache,coin,end,SLOTS,cancel){progress("$status • original indicator: $it")}
            audits.appendLine(proxy.audit)
            details.append(KalshiPairedResearch.report(coin,proxy.markets,rows,end,cancel){progress("$status • $it")})
        }
        return buildString{
            appendLine("KALSHI SIX-COIN 100-DAY REVERSAL TIMING AND MATCHED INDICATOR RESEARCH")
            appendLine("UTC ${Instant.ofEpochSecond(end-SLOTS*900L)} to ${Instant.ofEpochSecond(end)} | 70 days training / 30 days untouched selection holdout.")
            appendLine("Coverage=$coverage/${coins.size*SLOTS} scheduled markets; missing markets excluded; daily hits use elapsed days.")
            if(coverage<coins.size*SLOTS)appendLine("PARTIAL COVERAGE: missing Kalshi candles/markets; see audit.")
            appendLine("Primary reversal timing: Kalshi one-minute exact observed ask OHLC levels and official YES/NO settlement. Separate matched indicator section uses Binance only for signal generation, with Kalshi official outcomes. No stop-loss simulation.")
            appendLine("Signed quote proxy: -40 means YES ask 40c (test above/YES settlement); +40 means NO ask 40c (test below/NO settlement). Actual underlying price at signal is not in quote candles; sign is market-implied, not proof of spot position. Both final settlement counts are printed.")
            appendLine("Patterns: ANY=plain 40c touch; UP=30c then 40c; DOWN=50c then 40c. Anchors must occur in earlier completed candles. Paths are independent ordered touches, not necessarily monotonic. Limits ANY and 1..13 minutes for anchored paths.")
            appendLine("All 24 Eastern entry hours x individual completed minutes 14..1, plus hour-only, minute-only and all-time totals. Earliest qualifying touch within each bucket per market and signed side; a market may qualify in several different buckets or signs. Do not sum overlapping rows.")
            appendLine("Settlement rate = official reversal-side wins / distinct qualifying markets in that bucket. Counts, daily frequency and distinct Eastern dates are shown for all rows, including zero and low samples. YES/NO follows official market settlement rules, including any equality rule.")
            appendLine("Shortlist uses training only (>60% and at least $MIN_TRAIN hits); holdout minimum >60% and $MIN_HOLDOUT hits. Many comparisons and correlated markets; no guarantee or executable fill claim. No live trading changes.")
            append(details);appendLine("\n=== DATA AUDITS ===");append(audits)
        }
    }
}
