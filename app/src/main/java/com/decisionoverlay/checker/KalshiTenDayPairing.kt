package com.decisionoverlay.checker

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/** Compare identical market slots and completed minute ends. Research only. */
internal object KalshiTenDayPairing {
    private val zone=ZoneId.of("America/New_York")
    private fun f(x:Double)=if(x.isFinite())String.format(Locale.US,"%.2f",x) else "NA"
    private fun rate(n:Int,d:Int)=if(d==0)"NA" else f(100.0*n/d)+"%"
    data class Key(val coin:String,val index:Int,val at:Long,val yes:Boolean)
    data class Minute(val coin:String,val at:Long,val left:Int,val score:Double,val bid:Double,val ask:Double)
    data class Entry(val key:Key,val score:Double,val ask:Double,val mid:Double,val proxyWon:Boolean,
        val officialWon:Boolean,val binance:Boolean,val kalshi:Boolean,val close:Long,val settle:Long?)
    data class Pairing(val coin:String,val bCount:Int,val kCount:Int,val matched:Int,val agree:Int,
        val minutes:List<Minute>,val entries:List<Entry>)
    private fun key(s:KalshiHourlyQuoteResearch.Signal)=Key(s.coin,s.index,s.at,s.yes)
    internal fun pair(coin:String,binance:List<Kalshi40Research.Market>,kalshi:List<Kalshi40Research.Market>,end:Long):Pairing {
        val b=binance.associateBy{it.index};val k=kalshi.associateBy{it.index}
        val common=(b.keys intersect k.keys).sorted()
        val bs=KalshiHourlyQuoteResearch.scan(coin,common.map{b.getValue(it)},end).all.associateBy(::key)
        val ks=KalshiHourlyQuoteResearch.scan(coin,common.map{k.getValue(it)},end).all.associateBy(::key)
        val minutes=mutableListOf<Minute>();val entries=mutableListOf<Entry>()
        for(i in common){
            val bm=b.getValue(i);val km=k.getValue(i)
            val close=end-(KalshiHourlyQuoteResearch.SLOTS-1-i)*900L
            val quotes=km.quotes.associateBy{it.left}
            for(bq in bm.quotes){
                val kq=quotes[bq.left]?:continue
                if(bq.left !in 1..14 || !bq.ask.isFinite() || !kq.bid.isFinite() || !kq.ask.isFinite() ||
                    kq.bid !in 0.0..100.0 || kq.ask !in 0.0..100.0 || kq.bid>kq.ask)continue
                val at=close-bq.left*60L
                minutes.add(Minute(coin,at,bq.left,bq.ask,kq.bid,kq.ask))
                for(yes in listOf(true,false)){
                    val key=Key(coin,i,at,yes)
                    if(key !in bs&&key !in ks)continue
                    val mid=(kq.bid+kq.ask)/2
                    entries.add(Entry(key,if(yes)bq.ask else 100-bq.bid,if(yes)kq.ask else 100-kq.bid,
                        if(yes)mid else 100-mid,bm.yesWon==yes,km.yesWon==yes,key in bs,key in ks,close,km.settlementEpoch))
                }
            }
        }
        return Pairing(coin,b.size,k.size,common.size,common.count{b.getValue(it).yesWon==k.getValue(it).yesWon},minutes,entries)
    }
    private fun deviations(m:List<Minute>):String {
        val d=m.map{(it.bid+it.ask)/2-it.score}
        val a=m.flatMap{listOf(it.ask-it.score,it.score-it.bid)}
        return "minute_pairs=${m.size} mid_bias_pp=${f(d.average())} mid_mae_pp=${f(d.map{abs(it)}.average())} "+
            "ask_mae_pp=${f(a.map{abs(it)}.average())} mid_within_1pp=${rate(d.count{abs(it)<=1},d.size)} "+
            "mid_within_5pp=${rate(d.count{abs(it)<=5},d.size)} mid_within_10pp=${rate(d.count{abs(it)<=10},d.size)} "+
            "proxy_inside_bid_ask=${rate(m.count{it.score in it.bid..it.ask},m.size)} mean_spread_c=${f(m.map{it.ask-it.bid}.average())}"
    }
    private fun stats(e:List<Entry>)="hits=${e.size} hits/day=${f(e.size/10.0)} proxy_wins=${e.count{it.proxyWon}} "+
        "proxy_win_rate=${rate(e.count{it.proxyWon},e.size)} official_wins=${e.count{it.officialWon}} "+
        "official_win_rate=${rate(e.count{it.officialWon},e.size)} outcome_agreement=${rate(e.count{it.proxyWon==it.officialWon},e.size)}"
    private fun signal(e:Entry)=KalshiHourlyQuoteResearch.Signal(e.key.coin,e.key.index,e.key.at,e.close,e.settle,e.key.yes,e.officialWon,e.ask)
    private fun eligible(e:Entry)=KalshiHourlyQuoteResearch.atLimit(signal(e))
    private fun summary(e:List<Entry>):String=buildString{
        val b=e.filter{it.binance};val k=e.filter{it.kalshi};val both=e.filter{it.binance&&it.kalshi}
        appendLine("BINANCE SIGNALS: "+stats(b))
        appendLine("KALSHI SIGNALS: "+stats(k))
        appendLine("BOTH EXACT MINUTE AND SIDE: "+stats(both))
        appendLine("BINANCE ONLY: "+stats(e.filter{it.binance&&!it.kalshi}))
        appendLine("KALSHI ONLY: "+stats(e.filter{it.kalshi&&!it.binance}))
        appendLine("exact_overlap_of_binance=${rate(both.size,b.size)} exact_overlap_of_kalshi=${rate(both.size,k.size)}")
        appendLine("BINANCE at Kalshi ask 40–below 49c: "+stats(b.filter(::eligible)))
        appendLine("BINANCE at Kalshi ask below 40c (not purchased under current rule): "+stats(b.filter{it.ask<40}))
        appendLine("BINANCE at Kalshi ask 49c or higher: "+stats(b.filter{it.ask>=49}))
        appendLine("BINANCE at exactly 40c ask: "+stats(b.filter{abs(it.ask-40)<1e-7}))
        for(t in listOf(1,5,10))appendLine("BINANCE at ask within ${t}c of 40: "+stats(b.filter{abs(it.ask-40)<=t}))
        appendLine("BINANCE at actual ask: mean_c=${f(b.map{it.ask}.average())} mean_abs_score_ask_gap_pp=${f(b.map{abs(it.score-it.ask)}.average())}")
    }
    private fun replay(e:List<Entry>,locked:Boolean=false)=KalshiHourlyQuoteResearch.simulate(e.filter(::eligible).map(::signal),applyDrawdownLock=locked)
    private fun result(r:KalshiHourlyQuoteResearch.Result)="ending_USD=${f(r.balance/100.0)} net_USD=${f((r.balance-10000)/100.0)} "+
        "trades=${r.trades} wins=${r.wins} losses=${r.trades-r.wins} win_rate=${rate(r.wins,r.trades)} "+
        "fees_USD=${f(r.fees/100.0)} drawdown_pct=${f(r.maxDrawdown)} peak_entry_exposure_pct=${f(r.peakExposurePct)} "+
        "duplicate_skipped=${r.duplicateSkipped} exposure_skipped=${r.exposureSkipped} locked=${r.locked}"
    fun report(pairs:List<Pairing>):String=buildString{
        val m=pairs.flatMap{it.minutes};val e=pairs.flatMap{it.entries}
        val b=e.filter{it.binance};val k=e.filter{it.kalshi};val matched=pairs.sumOf{it.matched}
        val allowed=m.filter{Instant.ofEpochSecond(it.at).atZone(zone).hour in BinanceFullTimingResearch.hourlySchedule[it.coin].orEmpty()}
        appendLine("=== BINANCE / KALSHI PAIRED COMPARISON — SAME 10-DAY WINDOW ===")
        appendLine("Join by coin, scheduled market close, completed minute END, and YES/NO side. Both sources must have complete market data.")
        appendLine("Binance unchanged ACM60 scale; Kalshi midpoint=(YES bid+YES ask)/2, YES ask, NO ask=100-YES bid. Midpoint is not an executable ask.")
        appendLine("Identical 30→40 maximum 13-minute signal detection and frozen 131 ET coin-hours; no retuning.")
        appendLine("Matched markets=$matched/${pairs.size*KalshiHourlyQuoteResearch.SLOTS}; Binance complete=${pairs.sumOf{it.bCount}} Kalshi complete=${pairs.sumOf{it.kCount}}")
        if(matched<pairs.size*KalshiHourlyQuoteResearch.SLOTS)appendLine("PARTIAL COVERAGE: only matched complete markets included.")
        appendLine("SETTLEMENT AGREEMENT: ${pairs.sumOf{it.agree}}/$matched (${rate(pairs.sumOf{it.agree},matched)})")
        appendLine("ALL MINUTES: "+deviations(m));appendLine("ALLOWED HOURS ONLY: "+deviations(allowed))
        append(summary(e))
        appendLine("=== SAME WINDOW / SAME OFFICIAL OUTCOME / SAME ACTUAL ASK BANKROLL ===")
        appendLine("Starting $100; total 10% exposure; $50 maximum per order incl fees; one purchase per coin-market; actual 40–below 49c ask; official settlement; no stop. Missing timestamp fallback +15 minutes. Historical asks not confirmed fills.")
        appendLine("BINANCE SIGNAL + KALSHI ASK/OUTCOME: "+result(replay(b)))
        appendLine("KALSHI SIGNAL + KALSHI ASK/OUTCOME: "+result(replay(k)))
        appendLine("BINANCE WITH DRAWDOWN LOCK: "+result(replay(b,true)))
        appendLine("KALSHI WITH DRAWDOWN LOCK: "+result(replay(k,true)))
        appendLine("=== PER COIN ===")
        for(p in pairs){
            appendLine("${p.coin} matched=${p.matched} Binance=${p.bCount} Kalshi=${p.kCount} settlement_agreement=${rate(p.agree,p.matched)}")
            appendLine(deviations(p.minutes));append(summary(p.entries))
        }
        appendLine("=== PER MINUTE REMAINING (ALLOWED HOURS) ===")
        for(left in 14 downTo 1)appendLine("minutes_left=$left "+deviations(allowed.filter{it.left==left}))
        appendLine("=== BINANCE SIGNAL ACTUAL ASK DISTRIBUTION ===")
        for(price in 0..100){
            val rows=b.filter{it.ask.toInt()==price}
            if(rows.isNotEmpty())appendLine("ask_c=$price "+stats(rows))
        }
        appendLine("=== PAIRED SIGNAL LEDGER ===")
        appendLine("coin,market_close_utc,minute_end_utc,side,binance_score,kalshi_ask,kalshi_mid,proxy_won,official_won,binance_signal,kalshi_signal")
        for(x in e.sortedWith(compareBy<Entry>{it.key.at}.thenBy{it.key.coin}.thenBy{it.key.yes})){
            appendLine(listOf(x.key.coin,Instant.ofEpochSecond(x.close),Instant.ofEpochSecond(x.key.at),if(x.key.yes)"YES" else "NO",
                f(x.score),f(x.ask),f(x.mid),x.proxyWon,x.officialWon,x.binance,x.kalshi).joinToString(","))
        }
    }
}
