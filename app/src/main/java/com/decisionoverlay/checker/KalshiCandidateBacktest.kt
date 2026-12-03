package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.*

/** Historical research only; never calls an order endpoint or the live rule catalog. */
internal object KalshiCandidateBacktest {
    private val et=ZoneId.of("America/New_York")
    data class Rule(val coin:String,val from:Int,val to:Int,val duration:Int,val left:Int,
                    val yes:Boolean,val tp:Int,val sl:Int,val trail:Int)
    val rules=listOf(
        Rule("NEAR",80,80,1,11,false,0,20,0),
        Rule("DOGE",70,70,2,10,false,0,30,0),
        Rule("ETH",20,10,1,4,true,30,20,20),
        Rule("XRP",20,10,3,7,true,0,15,0)
    )
    fun closes(now:Instant):LongRange {
        val end=now.atZone(et).toLocalDate()
        val start=end.minusDays(100)
        return (start.atStartOfDay(et).toEpochSecond()+900)..end.atStartOfDay(et).toEpochSecond()
    }
    data class Quote(val bid:Double,val ask:Double){
        fun usable()=bid>0&&ask<100&&bid<ask
        fun band()=(floor(((bid+ask)/2+5)/10)*10).toInt()
        fun buy(yes:Boolean)=if(yes)ask else 100-bid
        fun sell(yes:Boolean)=if(yes)bid else 100-ask
    }
    data class Market(val coin:String,val close:Long,val settlement:Long?,val yesWon:Boolean,val quotes:Map<Int,Quote>)
    data class Signal(val market:Market,val rule:Rule){
        val at=market.close-rule.left*60L
        val day:LocalDate=Instant.ofEpochSecond(at).atZone(et).toLocalDate()
    }
    data class Trade(val signal:Signal,val count:Int,val budget:Long,val entry:Double,val exit:Double,
                     val feeCents:Long,val pnlCents:Long,val exitAt:Long,val reason:String)
    fun signal(m:Market):Signal?{
        val r=rules.singleOrNull{it.coin==m.coin}?:return null
        val old=m.quotes[r.left+r.duration]?:return null
        val now=m.quotes[r.left]?:return null
        if(!old.usable()||!now.usable()||old.band()!=r.from||now.band()!=r.to)return null
        return Signal(m,r)
    }
    fun fee(price:Double,count:Int):Long {
        val p=price/100.0
        return ceil(7.0*count*p*(1-p)-1e-9).toLong().coerceAtLeast(0)
    }
    private fun buyLimit(p:Double)=max(p,floor(min(99.0,p+3)+1e-9))
    private fun sellLimit(p:Double)=min(p,ceil(max(1.0,p-3)-1e-9))
    fun trade(s:Signal,budget:Long):Trade?{
        val r=s.rule;val m=s.market
        val entry=buyLimit(m.quotes.getValue(r.left).buy(r.yes))
        val qty=min(1000,floor(budget/(entry+10)).toInt())
        if(qty<1)return null
        var peak=entry
        var reason="settlement"
        var exit=if(m.yesWon==r.yes)100.0 else 0.0
        // Use reported settlement time; missing timestamps use close + 60s as a stated approximation.
        var exitAt=max(m.close,m.settlement?:m.close+60)
        for(left in r.left-1 downTo 1){
            val bid=m.quotes[left]?.sell(r.yes)?:continue
            if(bid<=0||bid>=100)continue
            peak=max(peak,bid)
            val hit=when{
                r.tp>0&&bid>=entry+r.tp->"take_profit"
                r.sl>0&&bid<=entry-r.sl->"stop_loss"
                r.trail>0&&bid<=peak-r.trail->"trailing_stop"
                else->null
            }
            if(hit!=null){reason=hit;exit=sellLimit(bid);exitAt=m.close-left*60L;break}
        }
        val fees=fee(entry,qty)+(if(reason=="settlement")0L else fee(exit,qty))
        val pnl=(qty*(exit-entry)).roundToLong()-fees
        return Trade(s,qty,budget,entry,exit,fees,pnl,exitAt,reason)
    }
    data class Day(val day:LocalDate,val start:Long,var end:Long=start,var signals:Int=0,
                   var blocked:Int=0,var risk:Int=0,var wins:Int=0,var losses:Int=0,
                   var flat:Int=0,var fees:Long=0,var complete:Int=0)
    data class Simulation(val days:List<Day>,val trades:List<Pair<Trade,Long>>,val finalBalance:Long)
    /** Fresh simulation anchor, 30% ceiling, $600 cap, one position, drawdown and
     * doubling policy. Daily diagnostic intentionally omits the live $100 floor. */
    fun simulate(signals:List<Signal>,dates:List<LocalDate>,starting:Long,resetDaily:Boolean,
                 liveMinimum:Boolean):Simulation{
        require(starting>=0)
        var balance=starting;var anchor=starting;var busyUntil=Long.MIN_VALUE;var locked=false
        val byDay=signals.sortedWith(compareBy<Signal>{it.at}.thenBy{it.rule.coin}).groupBy{it.day}
        val days=mutableListOf<Day>();val trades=mutableListOf<Pair<Trade,Long>>()
        for(date in dates){
            if(resetDaily){balance=starting;anchor=starting;busyUntil=Long.MIN_VALUE;locked=false}
            val day=Day(date,balance)
            for(s in byDay[date].orEmpty()){
                day.signals++
                if(s.at<=busyUntil){day.blocked++;continue}
                if(anchor<=0||balance<=anchor/2)locked=true
                if(locked||(liveMinimum&&balance<10000)){day.risk++;continue}
                while(anchor>0&&anchor<=Long.MAX_VALUE/2&&balance>=anchor*2)anchor*=2
                val budget=minOf(balance*30/100,anchor*30/100,balance,60000L)
                // The live minimum also requires cash for the fixed anchor wager.
                if(liveMinimum&&balance<minOf(anchor*30/100,60000L)){day.risk++;continue}
                val t=trade(s,budget)
                if(t==null){day.risk++;continue}
                balance+=t.pnlCents
                check(balance>=0){"SIMULATED_CASH_NEGATIVE"}
                busyUntil=t.exitAt
                if(balance<=anchor/2)locked=true
                if(t.pnlCents>0)day.wins++ else if(t.pnlCents<0)day.losses++ else day.flat++
                day.fees+=t.feeCents
                trades+=t to balance
            }
            day.end=balance;days+=day
        }
        return Simulation(days,trades,balance)
    }
    private fun usd(cents:Long)=String.format(Locale.US,"%.2f",cents/100.0)
    private fun dateForClose(close:Long)=Instant.ofEpochSecond(close-1).atZone(et).toLocalDate()

    fun report(raw:File,results:File,first:Long,last:Long,equity:Long,cash:Long,
               cancel:()->Boolean):String{
        require(cash in 0..equity&&first<=last)
        val dates=generateSequence(dateForClose(first)){it.plusDays(1)}
            .takeWhile{it<=dateForClose(last)}.toList()
        val coverage=HashMap<Pair<LocalDate,String>,Int>()
        val signals=mutableListOf<Signal>()
        val seen=hashSetOf<Pair<String,Long>>()
        var missingSettlement=0
        raw.useLines{lines->
            val iterator=lines.iterator()
            require(iterator.hasNext()&&iterator.next().startsWith("series,market_close_epoch,settlement_epoch,official_result,status,"))
            while(iterator.hasNext()){
                if(cancel())error("BACKTEST_CANCELLED")
                val p=iterator.next().split(",")
                require(p.size==33){"INVALID_HISTORY_ROW"}
                val coin=p[0].removePrefix("KX").removeSuffix("15M")
                val close=p[1].toLongOrNull()?:error("INVALID_HISTORY_CLOSE")
                if(close !in first..last||close%900!=0L)continue
                require(seen.add(coin to close)){"DUPLICATE_HISTORY_MARKET"}
                if(p[4]!="COMPLETE"||p[3] !in setOf("yes","no"))continue
                val quotes=(14 downTo 1).associateWith{left->
                    val i=5+(14-left)*2
                    val bid=p[i].toDouble();val ask=p[i+1].toDouble()
                    require(bid.isFinite()&&ask.isFinite()&&bid in 0.0..100.0&&ask in bid..100.0)
                    Quote(bid,ask)
                }
                val day=dateForClose(close)
                val key=day to coin
                coverage[key]=(coverage[key]?:0)+1
                val m=Market(coin,close,p[2].toLongOrNull()?.takeIf{it>=close},p[3]=="yes",quotes)
                signal(m)?.let{s->signals+=s;if(m.settlement==null)missingSettlement++}
            }
        }
        val continuous=simulate(signals,dates,cash,false,true)
        val daily=simulate(signals,dates,cash,true,false)
        val modes=listOf("continuous_live_like" to continuous,"daily_reset_research" to daily)
        results.bufferedWriter().use{out->
            out.appendLine("row_type,mode,date_et,coin,entry_utc,close_utc,exit_utc,side,quantity,budget_usd,entry_c,exit_c,exit_reason,fees_usd,pnl_usd,start_usd,end_usd,signals,blocked,risk_skips,wins,losses,flat,complete_markets")
            for((mode,sim) in modes){
                for(d in sim.days){
                    val complete=rules.sumOf{coverage[d.day to it.coin]?:0}
                    out.appendLine((listOf("DAY",mode,d.day)+List(10){""}+listOf(usd(d.fees),usd(d.end-d.start),usd(d.start),usd(d.end),d.signals,d.blocked,d.risk,d.wins,d.losses,d.flat,complete)).joinToString(","))
                }
                for((t,end) in sim.trades){
                    val s=t.signal
                    out.appendLine((listOf("TRADE",mode,s.day,s.rule.coin,Instant.ofEpochSecond(s.at),Instant.ofEpochSecond(s.market.close),
                        Instant.ofEpochSecond(t.exitAt),if(s.rule.yes)"UP" else "DOWN",t.count,usd(t.budget),t.entry,t.exit,t.reason,
                        usd(t.feeCents),usd(t.pnlCents),usd(end-t.pnlCents),usd(end))+List(7){""}).joinToString(","))
                }
            }
            for(date in dates)for(coin in KalshiPatternCatalog.monitoredCoins.sorted()){
                out.appendLine((listOf("COVERAGE","",date,coin)+List(19){""}+listOf(coverage[date to coin]?:0)).joinToString(","))
            }
        }
        return buildString{
            appendLine("100-day candidate validation • Eastern Time")
            appendLine("Account equity \$"+usd(equity)+" | starting cash \$"+usd(cash))
            appendLine("NEAR DOWN 80→80 / 1m / 11 left / SL20")
            appendLine("DOGE DOWN 70→70 / 2m / 10 left / SL30")
            appendLine("ETH UP 20→10 / 1m / 4 left / TP30 SL20 trail20")
            appendLine("XRP UP 20→10 / 3m / 7 left / SL15")
            appendLine("Continuous: \$"+usd(continuous.finalBalance)+" | "+continuous.trades.size+" trades")
            appendLine("Daily reset research: total P/L \$"+usd(daily.days.sumOf{it.end-it.start})+" | "+daily.trades.size+" trades")
            appendLine("One position, fresh starting anchor, current equity/anchor 30% cap, 50% drawdown, \$600 cap.")
            appendLine("Continuous includes \$100 minimum; daily reset omits it for research. Starting cash is verified once; no real orders.")
            appendLine("3c adverse limit execution + general taker fees; minute candles only; full simulated fills, no depth or intraminute prices. Missing/incomplete markets excluded. Missing settlement times on "+missingSettlement+" signals estimated at close+60s.")
            appendLine("Daily P/L attributed to entry day, not actual midnight equity; Nov 21–Dec 1 overlaps prior selection data.")
            appendLine("Date | continuous P/L → balance | reset P/L | W/L reset | complete candidate markets")
            for(i in dates.indices){
                val c=continuous.days[i];val d=daily.days[i]
                val count=rules.sumOf{coverage[d.day to it.coin]?:0}
                appendLine("${dates[i]} | ${usd(c.end-c.start)} → ${usd(c.end)} | ${usd(d.end-d.start)} | ${d.wins}/${d.losses} | $count")
            }
            appendLine("Download results for every trade, skipped signal counts and daily coin coverage.")
        }
    }
}
