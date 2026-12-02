package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/** Actual Kalshi historical asks and official outcome; fill and fee simulation only. */
internal object KalshiHourlyQuoteResearch {
    const val SLOTS=960
    private val zone=ZoneId.of("America/New_York")
    private fun fmt(x:Double)=String.format(Locale.US,"%.2f",x)
    private fun money(c:Long)=fmt(c/100.0)
    data class Signal(val coin:String,val index:Int,val at:Long,val close:Long,val settle:Long?,
        val yes:Boolean,val won:Boolean,val ask:Double)
    data class Scan(val all:List<Signal>,val first:List<Signal>,val conflicts:Int)
    private fun crosses(a:Double,b:Double,level:Double)=b==level||(a<level&&b>level)||(a>level&&b<level)
    internal fun scan(coin:String,markets:List<Kalshi40Research.Market>,end:Long):Scan{
        val all=mutableListOf<Signal>();val first=mutableListOf<Signal>();var conflicts=0
        val hours=BinanceFullTimingResearch.hourlySchedule[coin].orEmpty()
        for(m in markets){
            val close=end-(SLOTS-1-m.index)*900L
            val entries=mutableListOf<Signal>()
            for(yes in listOf(true,false)){
                var prev:Double?=null;var anchor:Int?=null
                for(q in m.quotes.sortedByDescending{it.left}){
                    if(q.left !in 1..14)continue
                    val i=15-q.left
                    val p=if(yes)q.ask else 100-q.bid
                    if(!p.isFinite()||p <= 0.0 || p >= 100.0){prev=null;anchor=null;continue}
                    val prior=prev?:p
                    val at=close-q.left*60L
                    if(prior<40.0 && p>=40.0 && anchor?.let{i-it in 1..13}==true &&
                        Instant.ofEpochSecond(at).atZone(zone).hour in hours)
                        entries.add(Signal(coin,m.index,at,close,m.settlementEpoch,yes,m.yesWon==yes,p))
                    if(crosses(prior,p,30.0))anchor=i
                    prev=p
                }
            }
            all.addAll(entries)
            val earliest=entries.minOfOrNull{it.at}
            val tied=entries.filter{it.at==earliest}
            if(tied.size==1)first.add(tied.single()) else if(tied.size>1)conflicts++
        }
        return Scan(all,first,conflicts)
    }
    internal fun priceUnits(s:Signal)=(s.ask*100.0).roundToInt()
    internal fun atLimit(s:Signal)=s.ask.isFinite() && priceUnits(s) in 4000..4899
    // All values are integer cents except priceUnits (hundredths of a cent).
    private fun ceilDiv(n:Long,d:Long)=(n+d-1)/d
    internal fun principal(count:Int,p:Int)=ceilDiv(count.toLong()*p,100L)
    internal fun cost(count:Int,p:Int)=principal(count,p)+fee(count,p)
    internal fun contracts(stake:Long,p:Int):Int{
        require(p in 4000..4899)
        var n=(stake.coerceIn(0,5000)*100/p).toInt()
        while(n>0&&cost(n,p)>stake)n--
        return n
    }
    internal fun firstEligible(signals:List<Signal>):List<Signal> =
        signals.filter(::atLimit).groupBy{it.coin to it.index}.values.mapNotNull{group->
            val at=group.minOf{it.at}
            group.filter{it.at==at}.singleOrNull()
        }
    internal fun budget(equity:Long,cash:Long)=minOf(5000L,equity.coerceAtLeast(0)/10,cash.coerceAtLeast(0))
    internal fun fee(count:Int,p:Int=4000):Long=ceilDiv(7L*count*p*(10000L-p),100000000L)
    data class Result(val balance:Long,val trades:Int,val wins:Int,val skipped:Int,val fees:Long,
        val maxDrawdown:Double,val peakOpen:Int,val missingSettlement:Int,val locked:Boolean,val rows:List<String>,
        val duplicateSkipped:Int,val exposureSkipped:Int,val peakExposurePct:Double)
    private data class Position(val signal:Signal,val count:Int,val cost:Long,val settled:Long,val principal:Long)
    /** Book equity = cash plus unreleased position principal; fees expensed at entry. No unsettled profits are spent.
     * Missing settlement timestamps use explicit sensitivity assumption, not fabricated official times.
     */
    internal fun simulate(signals:List<Signal>,fallbackDelay:Long=900L,applyDrawdownLock:Boolean=false):Result{
        var cash=10000L;var anchor=10000L;var peak=10000L;var dd=0.0
        var trades=0;var wins=0;var skipped=0;var fees=0L;var peakOpen=0;var missing=0;var locked=false
        val rows=mutableListOf<String>()
        val positions=mutableListOf<Position>()
        val purchased=hashSetOf<Pair<String,Int>>()
        var duplicateSkipped=0;var exposureSkipped=0;var peakExposurePct=0.0
        fun equity()=cash+positions.sumOf{it.principal}
        fun track(){
            val e=equity()
            peak=maxOf(peak,e);dd=maxOf(dd,100.0*(peak-e)/peak)
            while(anchor<=Long.MAX_VALUE/2&&e>=anchor*2)anchor*=2
            if(applyDrawdownLock&&e<=anchor/2)locked=true
        }
        fun release(at:Long){
            val due=positions.filter{it.settled<=at}.sortedBy{it.settled}
            for(group in due.groupBy{it.settled}.values){
                for(p in group){
                    cash+=if(p.signal.won)p.count*100L else 0L
                    positions.remove(p)
                }
                track()
            }
        }
        // Deterministic alphabetical ordering of simultaneous signals, no future outcomes used.
        for(s in signals.sortedWith(compareBy<Signal>{it.at}.thenBy{it.coin}.thenBy{it.yes})){
            release(s.at);track()
            if(locked||!atLimit(s)){skipped++;continue}
            val key=s.coin to s.index
            if(key in purchased){skipped++;duplicateSkipped++;continue}
            val currentEquity=equity()
            val openCost=positions.sumOf{it.cost}
            val stake=minOf(5000L,cash,(currentEquity/10-openCost).coerceAtLeast(0L))
            val p=priceUnits(s)
            var n=contracts(stake,p)
            // Include existing commitments and the new fee's effect on equity.
            while(n>0&&(openCost+cost(n,p))*10>currentEquity-fee(n,p))n--
            if(n<=0){skipped++;exposureSkipped++;continue}
            val principal=principal(n,p)
            val f=fee(n,p);val cost=principal+f
            check(cost<=stake && (openCost+cost)*10<=currentEquity-f)
            check(purchased.add(key))
            val before=cash
            cash-=cost;fees+=f
            trades++;if(s.won)wins++
            if(s.settle==null)missing++
            val settled=s.settle?:s.close+fallbackDelay
            positions.add(Position(s,n,cost,settled,principal))
            peakOpen=maxOf(peakOpen,positions.size)
            val exposureAfter=positions.sumOf{it.cost}
            val equityAfter=equity()
            check(exposureAfter*10<=equityAfter)
            peakExposurePct=maxOf(peakExposurePct,100.0*exposureAfter/equityAfter)
            track()
            rows.add(listOf(s.coin,Instant.ofEpochSecond(s.at),Instant.ofEpochSecond(s.close),
                Instant.ofEpochSecond(settled),s.settle!=null,if(s.yes)"YES" else "NO",
                fmt(p/100.0),n,money(stake),money(before),money(cost),money(f),money(currentEquity),money(openCost),money(exposureAfter),money(equityAfter),s.won,money(if(s.won)n*100L-cost else -cost)).joinToString(","))
        }
        release(Long.MAX_VALUE)
        return Result(cash,trades,wins,skipped,fees,dd,peakOpen,missing,locked,rows,duplicateSkipped,exposureSkipped,peakExposurePct)
    }
    private fun stats(s:List<Signal>)="hits=${s.size} wins=${s.count{it.won}} losses=${s.count{!it.won}} win_rate="+
        (if(s.isEmpty())"NA" else fmt(100.0*s.count{it.won}/s.size)+"%")+" hits/day="+fmt(s.size/10.0)
    private fun Result.summary()="ending=$"+money(balance)+" net=$"+money(balance-10000)+" trades=$trades wins=$wins losses=${trades-wins} win_rate="+
        (if(trades==0)"NA" else fmt(100.0*wins/trades)+"%")+" trades/day="+fmt(trades/10.0)+" fees=$"+money(fees)+" max_book_drawdown="+fmt(maxDrawdown)+"% peak_open=$peakOpen skipped=$skipped duplicate_skipped=$duplicateSkipped exposure_or_cash_skipped=$exposureSkipped peak_entry_exposure_pct=${fmt(peakExposurePct)} missing_settlement_ts=$missingSettlement drawdown_locked=$locked"
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        val snapshot=File(cache,"kalshi-ten-day-end-v1.txt")
        val end=runCatching{snapshot.readText().trim().toLong()}.getOrNull()?.takeIf{it>0&&it%900==0L}
            ?:((Instant.now().epochSecond/900)*900-900).also{cache.mkdirs();snapshot.writeText(it.toString())}
        val coins=BinanceFullTimingResearch.hourlySchedule.filterValues{it.isNotEmpty()}.keys
        val pairings=mutableListOf<KalshiTenDayPairing.Pairing>();val scans=linkedMapOf<String,Scan>();val coverage=linkedMapOf<String,Int>();val audits=StringBuilder()
        for((i,coin) in coins.withIndex()){
            if(cancel())error("BACKTEST_CANCELLED")
            var rows=emptyList<Kalshi40Research.Market>()
            val prefix="Coin ${i+1}/${coins.size} $coin"
            progress(prefix)
            audits.appendLine(KalshiStopLossBacktest(cache,"KX${coin}15M",true,true)
                .runSeries(end,cancel,{progress("$prefix • $it")},SLOTS){rows=it})
            coverage[coin]=rows.size
            scans[coin]=scan(coin,rows,end)
            progress("$prefix • matching Binance history")
            val loaded=BinanceHourlyHistory.load(File(cache,"paired-binance"),coin,end,SLOTS,cancel){progress("$prefix • Binance • $it")}
            audits.appendLine(loaded.audit)
            pairings.add(KalshiTenDayPairing.pair(coin,loaded.markets,rows,end))
        }
        val all=scans.values.flatMap{it.all}
        val first=scans.values.flatMap{it.first}
        val fill=all.filter(::atLimit)
        val firstFill=firstEligible(all)
        val result=simulate(fill)
        val firstResult=simulate(firstFill)
        val lockedResult=simulate(fill,applyDrawdownLock=true)
        val fast=simulate(fill,0)
        return buildString{
            appendLine("BINANCE / KALSHI — 10-DAY PAIRED 30->40 BACKTEST")
            appendLine("UTC ${Instant.ofEpochSecond(end-SLOTS*900L)} to ${Instant.ofEpochSecond(end)} | 960 scheduled markets per coin; 7 coins; frozen 131 Eastern coin-hours, no minute exclusions beyond earlier-anchor rule.")
            appendLine("Coverage=${coverage.values.sum()}/${coins.size*SLOTS}; missing markets excluded; daily frequency divided by 10 calendar-day equivalents.")
            if(coverage.values.any{it!=SLOTS})appendLine("PARTIAL COVERAGE: see data audits; no invented quotes.")
            appendLine("KALSHI-ONLY SECTION: YES ask close and NO ask = 100 minus YES bid close; official YES/NO outcomes. Paired Binance comparison below uses separate Binance.US spot candles and the original chart score.")
            appendLine("ENTRY: earlier completed minute touches/crosses 30c; upward crossing into 40c within 1..13 elapsed minutes. Use completed-minute samples only, no same-candle anchor/entry. Every qualifying upward crossing is counted for signal statistics only. At most one simulated purchase per coin-market across both sides. Accept observed close ask from 40c to strictly below 49c at its actual recorded price; 49c and higher are skipped. Later qualifying entries can be accepted only if no purchase has yet occurred in that market. No unobserved 40c fill inferred from candle range; no actual execution or depth verified.")
            appendLine("BANKROLL: one shared $100 starting cash; Total open all-in cost after each purchase cannot exceed 10% of current book equity (cash plus open position principal, fees expensed immediately). New order budget subtracts outstanding all-in costs, respects cash and is capped $50 incl. fees per order. Whole contracts sized to actual observed ask plus standard taker fee 0.07*C*P*(1-P), rounded up to a cent per order; principal rounded up to a cent per order. Hold to settlement, no trade stop. Main replay continues all ten days while affordable; separate scenario preserves existing 50% drawdown lock with doubling anchor. No repeated purchases of the same coin-market; no simultaneous order can bypass the aggregate entry cap. Settlement-driven equity declines can temporarily increase the ratio; no forced sale is modeled.")
            appendLine("Use reported settlement_ts when available, otherwise assume close +15 minutes; second scenario assumes immediate expiry settlement for missing timestamps only. Cash not reused before release. No mark-to-market, shard allocation, order depth or network delay modeled. All balances hypothetical.")
            appendLine("=== KALSHI-ONLY BASELINE (unchanged execution rules) ===")
            appendLine("ALL SIGNALS: "+stats(all))
            appendLine("FIRST ATTEMPTS: "+stats(first)+" conflicting_first=${scans.values.sumOf{it.conflicts}}")
            appendLine("AT 40c TO BELOW 49c: "+stats(fill)+" above_limit_missed=${all.size-fill.size}")
            appendLine("FIRST ELIGIBLE PER MARKET: "+stats(firstFill))
            appendLine("SHARED BANKROLL ONE PURCHASE PER MARKET, TOTAL 10% EXPOSURE, NO DRAWDOWN LOCK: "+result.summary())
            appendLine("SHARED BANKROLL FIRST SIGNAL ONLY (NO LATER RETRY): "+firstResult.summary())
            appendLine("SHARED BANKROLL WITH EXISTING DRAWDOWN LOCK: "+lockedResult.summary())
            appendLine("=== ENTRY PRICE BREAKDOWN ===")
            for(p in 40..48)appendLine("$p to below ${p+1}c "+stats(fill.filter{priceUnits(it)/100==p}))
            appendLine("MISSING TIMESTAMP ZERO-DELAY SENSITIVITY: "+fast.summary())
            appendLine(KalshiTenDayPairing.report(pairings))
            appendLine("=== KALSHI-ONLY PER COIN ===")
            for((coin,s) in scans){
                appendLine("$coin complete=${coverage[coin]}/$SLOTS hours=${BinanceFullTimingResearch.hourlySchedule[coin].orEmpty().sorted()}")
                appendLine("  ALL "+stats(s.all))
                appendLine("  FIRST "+stats(s.first)+" conflicts=${s.conflicts}")
                appendLine("  AT LIMIT ALL "+stats(s.all.filter(::atLimit)))
                appendLine("  AT LIMIT FIRST ELIGIBLE "+stats(firstEligible(s.all)))
            }
            appendLine("=== DAILY SIGNALS (24h windows from sample start, UTC) ===")
            for(day in 0..9){
                val from=end-SLOTS*900L+day*86400L
                val group=fill.filter{it.at>=from&&it.at<from+86400L}
                appendLine("${Instant.ofEpochSecond(from)} hits=${group.size} wins=${group.count{it.won}} losses=${group.count{!it.won}}")
            }
            appendLine("=== SIMULATED ORDER LEDGER ===")
            appendLine("coin,entry_utc,close_utc,release_utc,official_settlement_timestamp,side,entry_cents,contracts,budget_USD,cash_before_USD,cost_USD,fee_USD,equity_before_USD,open_cost_before_USD,open_cost_after_USD,equity_after_USD,won,net_USD")
            result.rows.forEach{appendLine(it)}
            appendLine("=== DATA AUDITS ===");append(audits)
        }
    }
}
