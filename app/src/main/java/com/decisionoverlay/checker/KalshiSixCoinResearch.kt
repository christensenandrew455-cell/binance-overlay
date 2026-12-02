package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.sqrt

/** Read-only Kalshi contract-quote research, not a live trading strategy. */
internal object KalshiSixCoinResearch {
    val coins = listOf("SOL", "HYPE", "DOGE", "BNB", "ZEC", "NEAR")
    const val SLOTS = 9600
    const val TRAIN = 6720
    const val MIN_TRAIN = 50
    const val MIN_HOLDOUT = 20
    private const val CONTRACTS = 100L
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
    private data class Window(val first: Int, val last: Int) {
        fun includes(value: Int) = value in first..last
        override fun toString() = "$first-$last"
    }
    private val hours = listOf(Window(0,23)) +
        listOf(6,3,1).flatMap { width -> (0..23 step width).map { Window(it,it+width-1) } }
    private val minutes = listOf(Window(1,14), Window(1,4), Window(5,9), Window(10,14)) +
        (1..14).map { Window(it,it) }
    private val delays = listOf<Int?>(1,2,3,4,5,6,7,8,9,10,11,12,13,null)
    private data class Rule(val delay: Int?, val hours: Window, val minutes: Window) {
        override fun toString() = "delay_max_min=${delay ?: "ANY"} entry_hour_ET=$hours minute_left=$minutes"
    }
    private data class Metrics(val n: Int, val wins: Int, val profitable: Int, val stops: Int,
        val stoppedWinners: Int, val unresolved: Int, val fees: Long, val net: Long, val conservative: Long) {
        fun line(days: Int, covered: Int) = "hits=$n hits_per_day=${fmt(n.toDouble()/days)} " +
            "hits_pct_of_complete_hour_eligible_markets=${if(covered==0) "NA" else fmt(100.0*n/covered)} " +
            "settlement_wins=$wins settlement_win_pct=${pct(wins,n)} Wilson95_lower_pct=${fmt(100*lower(wins,n))} " +
            "profitable_trades=$profitable profitable_pct=${pct(profitable,n)} stops=$stops stopped_winners=$stoppedWinners unresolved=$unresolved " +
            "fees_USD=${fmt(fees/100.0)} net_USD=${fmt(net/100.0)} conservative_net_USD=${fmt(conservative/100.0)}"
    }
    private data class Outcome(val won: Boolean, val stopped: Boolean, val unresolved: Boolean, val fee: Long, val net: Long, val conservative: Long)
    private fun outcome(t: KalshiPathResearch.Trade, stop: Int): Outcome {
        val e = KalshiPathResearch.exit(t,stop)
        val fee = KalshiPathResearch.fee(CONTRACTS,40) + if(e.stopped) KalshiPathResearch.fee(CONTRACTS,e.price) else 0L
        val net = CONTRACTS*(e.price-40)-fee
        // A low without a confirmed executable later close is not proof of a fill.
        // Stress test unresolved paths at zero recovery, never at an invented stop price.
        val conservative = if(e.unresolved) minOf(net,-40L*CONTRACTS-fee) else net
        return Outcome(t.won,e.stopped,e.unresolved,fee,net,conservative)
    }
    private fun metrics(trades: List<KalshiPathResearch.Trade>, stop: Int): Metrics {
        var wins=0; var profitable=0; var stops=0; var stoppedWinners=0; var unresolved=0
        var fees=0L; var net=0L; var conservative=0L
        for(t in trades){
            val o=outcome(t,stop)
            if(o.won) wins++
            if(o.net>0) profitable++
            if(o.stopped){stops++; if(o.won) stoppedWinners++}
            if(o.unresolved) unresolved++
            fees+=o.fee;net+=o.net;conservative+=o.conservative
        }
        return Metrics(trades.size,wins,profitable,stops,stoppedWinners,unresolved,fees,net,conservative)
    }
    private fun bestStop(train: List<KalshiPathResearch.Trade>, cancel: ()->Boolean): Pair<Int,Metrics> {
        var best=0; var result=metrics(train,0)
        for(stop in 1..99){
            if(cancel())error("BACKTEST_CANCELLED")
            val m=metrics(train,stop)
            if(m.conservative>result.conservative || (m.conservative==result.conservative && m.net>result.net)){
                best=stop;result=m
            }
        }
        return best to result
    }
    private data class Candidate(val rule: Rule, val stop: Int, val train: Metrics, val trades: List<KalshiPathResearch.Trade>)
    private fun stopLabel(stop: Int) = if(stop==0) "NONE" else "$stop% (trigger at ${fmt(40.0*(100-stop)/100)}c bid)"
    internal fun reportCoin(coin: String, markets: List<Kalshi40Research.Market>, end: Long, cancel: ()->Boolean, progress: (String)->Unit): String {
        val ordered=markets.sortedBy{it.index}
        val trainCovered=ordered.count{it.index<TRAIN}
        val holdCovered=ordered.size-trainCovered
        val baseline=KalshiMultiCoinResearch.signals(coin,ordered,KalshiMultiCoinResearch.Variant(KalshiPathResearch.Pattern.UP,null,true)).map{it.trade}
        val baseTrain=baseline.filter{it.index<TRAIN}
        val baseHold=baseline.filter{it.index>=TRAIN}
        val (baseStop,baseMetrics)=bestStop(baseTrain,cancel)
        var best:Candidate?=null
        var tested=0
        var qualified=0
        val detail=StringBuilder()
        for(delay in delays){
            if(cancel())error("BACKTEST_CANCELLED")
            progress("$coin • testing delay ${delay ?: "ANY"} minutes")
            val entries=if(delay==null) baseline else KalshiMultiCoinResearch.signals(coin,ordered,KalshiMultiCoinResearch.Variant(KalshiPathResearch.Pattern.UP,delay,true)).map{it.trade}
            val entryHours=entries.associateWith{hour(end,it.index,it.left)}
            for(h in hours){
                val inHour=entries.filter{h.includes(entryHours.getValue(it))}
                for(m in minutes){
                    if(cancel())error("BACKTEST_CANCELLED")
                    val trades=inHour.filter{m.includes(it.left)}
                    val train=trades.filter{it.index<TRAIN}
                    val wins=train.count{it.won}
                    tested++
                    if(!qualifies(wins,train.size,MIN_TRAIN))continue
                    qualified++
                    val (stop,score)=bestStop(train,cancel)
                    val rule=Rule(delay,h,m)
                    detail.appendLine("$rule | stop=${stopLabel(stop)} | TRAIN hits=${score.n} wins=${score.wins} win_pct=${pct(score.wins,score.n)} hits_per_day=${fmt(score.n/70.0)} conservative_net_USD=${fmt(score.conservative/100.0)}")
                    val current=best
                    // Frozen selection: rank solely by older-sample conservative total net.
                    if(current==null || score.conservative>current.train.conservative ||
                        (score.conservative==current.train.conservative && score.n>current.train.n)){
                        best=Candidate(rule,stop,score,trades)
                    }
                }
            }
        }
        return buildString{
            appendLine("\n=== $coin ===")
            appendLine("complete=${ordered.size}/$SLOTS train_complete=$trainCovered holdout_complete=$holdCovered")
            appendLine("UNFILTERED 30c -> 40c BASELINE (any elapsed, all hours and entry minutes)")
            appendLine("NO STOP TRAIN ${metrics(baseTrain,0).line(70,trainCovered)}")
            appendLine("NO STOP HOLDOUT ${metrics(baseHold,0).line(30,holdCovered)}")
            appendLine("NO STOP ALL ${metrics(baseline,0).line(100,ordered.size)}")
            appendLine("BASELINE TRAIN-BEST STOP ${stopLabel(baseStop)} (not an approved rule)")
            appendLine("TRAIN ${baseMetrics.line(70,trainCovered)}")
            appendLine("HOLDOUT ${metrics(baseHold,baseStop).line(30,holdCovered)}")
            appendLine("ALL ${metrics(baseline,baseStop).line(100,ordered.size)}")
            appendLine("tested_windows=$tested training_qualified_windows=$qualified")
            val candidate=best
            if(candidate==null){
                appendLine("NO QUALIFYING TIMING RULE: insufficient training hits or win rate not above 60%.")
            }else{
                val rule=candidate.rule
                val train=candidate.trades.filter{it.index<TRAIN}
                val hold=candidate.trades.filter{it.index>=TRAIN}
                val holdMetrics=metrics(hold,candidate.stop)
                val eligible=ordered.filter{ market -> (rule.minutes.first..rule.minutes.last).any{rule.hours.includes(hour(end,market.index,it))} }
                val et=eligible.count{it.index<TRAIN};val eh=eligible.size-et
                val passes=qualifies(holdMetrics.wins,holdMetrics.n,MIN_HOLDOUT) &&
                    candidate.train.conservative>0 && holdMetrics.conservative>0
                appendLine("TRAINING CANDIDATE ONLY $rule | experimental stop=${stopLabel(candidate.stop)} (not a recommendation)")
                appendLine("HOLDOUT STATUS=${if(passes) "MEETS MINIMUMS (research only)" else "FAILED OR INSUFFICIENT; NO VALIDATED STOP OR TIMING RULE"}")
                appendLine("TRAIN ${candidate.train.line(70,et)}")
                appendLine("HOLDOUT ${holdMetrics.line(30,eh)}")
                appendLine("ALL ${metrics(candidate.trades,candidate.stop).line(100,eligible.size)}")
                appendLine("NO STOP HOLDOUT ${metrics(hold,0).line(30,eh)}")
                appendLine("EVERY STOP ON FROZEN RULE (holdout comparisons descriptive, not selection)")
                for(stop in 0..99){
                    if(cancel())error("BACKTEST_CANCELLED")
                    appendLine("stop=${stopLabel(stop)} TRAIN ${metrics(train,stop).line(70,et)} | HOLDOUT ${metrics(hold,stop).line(30,eh)}")
                }
            }
            appendLine("ALL TRAINING-QUALIFYING WINDOWS (overlap; do not sum)")
            append(detail)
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
            val proxy=BinanceHourlyHistory.load(cache,coin,end,SLOTS,cancel){progress("$status • original indicator: $it")}
            audits.appendLine(proxy.audit)
            details.append(KalshiPairedResearch.report(coin,proxy.markets,rows,end,cancel){progress("$status • $it")})
            audits.appendLine(audit)
        }
        return buildString{
            appendLine("KALSHI SIX-COIN 100-DAY MATCHED SIGNAL AND OFFICIAL SETTLEMENT RESEARCH")
            appendLine("UTC ${Instant.ofEpochSecond(end-SLOTS*900L)} to ${Instant.ofEpochSecond(end)} | 70 days training / 30 days untouched selection holdout.")
            appendLine("Coverage=$coverage/${coins.size*SLOTS} scheduled markets; missing markets excluded; daily hits use elapsed days.")
            if(coverage<coins.size*SLOTS)appendLine("PARTIAL COVERAGE: missing Kalshi candles/markets; see audit.")
            appendLine("Legacy control: actual Kalshi API one-minute bid/ask OHLC and official settlement, not Binance proxy. Exact observed 30c then 40c ask in distinct candles; first qualifying entry per delay model, either side, ties omitted. Does not establish executable fill at 40c.")
            appendLine("Test 1..13 minute maximum delay or unrestricted; Eastern entry hours all day, 6h, 3h, 1h; entry minutes all, 1-4, 5-9, 10-14, and individual 1..14. Hit-rate denominator counts complete markets with at least one eligible entry minute.")
            appendLine("Training requires strictly >60% settlement wins, at least $MIN_TRAIN hits. Frozen rule requires >60% on holdout, at least $MIN_HOLDOUT hits and positive conservative net in both periods. Wilson lower bound reported, not a guarantee; many windows tested.")
            appendLine("Legacy control tests every stop 1..99% and no stop on training candidates; rank on conservative net, then observed net. Failed candidates are not validated stops. Separate matched indicator and price-only control sections below. Stop uses later positive bid close, unresolved intraminute lows stressed at zero recovery. Entry/exit depth and actual fills unknown.")
            appendLine("Fee model: standard taker multiplier 1, whole-cent rounding, fixed $CONTRACTS contracts per signal (not a bankroll simulation). Settlement and profitable trade rates separate. No live trading changes.")
            append(details);appendLine("\n=== DATA AUDITS ===");append(audits)
        }
    }
}
