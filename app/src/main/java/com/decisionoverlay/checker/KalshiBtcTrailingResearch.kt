package com.decisionoverlay.checker

import java.io.File
import java.time.Instant
import java.util.Locale
import kotlin.math.roundToInt

/** Read-only one-day BTC exit parameter grid. Prices are hundredths of a cent. */
internal object KalshiBtcTrailingResearch {
    const val SLOTS=96
    val entryLevels=listOf(10,20,30,40)
    private const val MAX_PRICE=10000
    private fun units(c:Double)=(c*100).roundToInt()
    private fun f(x:Double)=String.format(Locale.US,"%.2f",x)
    private fun usd(c:Long)=f(c/100.0)
    private fun rate(n:Int,d:Int)=if(d==0)"NA" else f(100.0*n/d)
    private fun ceilDiv(n:Long,d:Long)=(n+d-1)/d
    private fun principal(n:Int,p:Int)=ceilDiv(n.toLong()*p,100)
    private fun sale(n:Int,p:Int)=n.toLong()*p/100
    internal fun fee(n:Int,p:Int)=ceilDiv(7L*n*p*(MAX_PRICE-p),100000000L)
    data class Bid(val at:Long,val price:Int)
    data class Trade(val index:Int,val yes:Boolean,val entryAt:Long,val close:Long,val settle:Long,
        val officialSettle:Boolean,val entry:Int,val won:Boolean,val later:List<Bid>)
    data class Entries(val trades:List<Trade>,val ambiguous:Int,val noEntry:Int)
    data class Config(val entry:Int,val trail:Int,val take:Int){
        init { require(entry in entryLevels && trail in 0..99 && (take==0||take in entry+1..99)) }
        val type get()=when {trail==0&&take==0->"HOLD";trail==0->"TP";take==0->"TRAIL";else->"BOTH"}
    }
    data class Exit(val at:Long,val price:Int,val reason:String)
    internal fun entries(markets:List<Kalshi40Research.Market>,end:Long,level:Int,slots:Int=SLOTS,allowed:(Long,Int)->Boolean={_,_->true}):Entries{
        val trades=mutableListOf<Trade>();var ambiguous=0;var noEntry=0
        for(m in markets.sortedBy{it.index}){
            require(m.index in 0 until slots)
            val close=end-(slots-1-m.index)*900L
            val q=m.quotes.filter{it.left in 1..14}.sortedByDescending{it.left}
            var found=false
            for((i,c) in q.withIndex()){
                if(!allowed(close-c.left*60L,c.left))continue
                val yp=c.ask;val np=100-c.bid
                fun qualifies(p:Double)=p.isFinite()&&p>0&&p<=level
                val y=qualifies(yp);val n=qualifies(np)
                if(!y&&!n)continue
                found=true
                if(y&&n){ambiguous++;break}
                val entry=units(if(y)yp else np)
                if(entry<=0){noEntry++;break}
                val later=q.drop(i+1).mapNotNull{b->
                    val p=if(y)b.bid else 100-b.ask
                    if(!p.isFinite()||p<0||p>100)null else Bid(close-b.left*60L,units(p))
                }
                trades.add(Trade(m.index,y,close-c.left*60L,close,maxOf(close,m.settlementEpoch?:close+900),
                    m.settlementEpoch!=null,entry,m.yesWon==y,later))
                break
            }
            if(!found)noEntry++
        }
        return Entries(trades,ambiguous,noEntry)
    }
    /** Trail starts entry minus gap, ratchets using observed executable-side bids, never decreases.
     * A new high raises the stop; a later observed bid can trigger it. No same-minute exits. */
    internal fun exit(t:Trade,c:Config):Exit{
        var peak=t.entry
        var stop=if(c.trail>0)(peak-c.trail*100).coerceAtLeast(0) else -1
        for(b in t.later){
            if(b.price>0){
                if(c.take>0&&b.price>=c.take*100)return Exit(b.at,b.price,"TAKE")
                if(c.trail>0&&b.price<=stop)return Exit(b.at,b.price,"STOP")
                peak=maxOf(peak,b.price)
                if(c.trail>0)stop=maxOf(stop,peak-c.trail*100)
            }
            // A zero bid cannot provide an executable sale.
        }
        return Exit(t.settle,if(t.won)MAX_PRICE else 0,"SETTLE")
    }
    data class Result(val end:Long,val trades:Int,val profits:Int,val losses:Int,val flat:Int,
        val stops:Int,val takes:Int,val settled:Int,val fees:Long,val maxDD:Double,val skipped:Int,
        val peakExposure:Double,val oneContractNet:Long,val oneContractTrades:Int,val zeroPayout:Int=0)
    private data class Open(val release:Long,val payout:Long,val principal:Long,val cost:Long)
    internal fun simulate(trades:List<Trade>,c:Config,onClosed:(Long,Long)->Unit={_,_->}):Result{
        var cash=10000L;var peak=10000L;var dd=0.0;var exposure=0.0
        var n=0;var profits=0;var losses=0;var flat=0;var stops=0;var takes=0;var settled=0;var skipped=0
        var fees=0L;var fixed=0L;var fixedN=0;var zeroPayout=0
        val pending=mutableListOf<Open>()
        fun equity()=cash+pending.sumOf{it.principal}
        fun track(){val e=equity();peak=maxOf(peak,e);dd=maxOf(dd,100.0*(peak-e)/peak)}
        fun release(at:Long){
            for(group in pending.filter{it.release<=at}.sortedBy{it.release}.groupBy{it.release}.values){
                for(p in group){cash+=p.payout;pending.remove(p);onClosed(p.release,p.payout-p.cost)}
                track()
            }
        }
        for(t in trades){
            val x=exit(t,c)
            val unitFee=fee(1,t.entry)+(if(x.reason=="SETTLE")0 else fee(1,x.price))
            fixed+=sale(1,x.price)-principal(1,t.entry)-unitFee;fixedN++
            release(t.entryAt)
            val eq=equity();val committed=pending.sumOf{it.cost}
            val budget=minOf(5000L,cash,(eq/10-committed).coerceAtLeast(0))
            var count=(budget*100/t.entry).toInt()
            while(count>0){
                val ef=fee(count,t.entry);val cost=principal(count,t.entry)+ef
                if(cost<=budget&&(committed+cost)*10<=eq-ef)break
                count--
            }
            if(count<=0){skipped++;continue}
            val p=principal(count,t.entry);val ef=fee(count,t.entry);val cost=p+ef
            val xf=if(x.reason=="SETTLE")0 else fee(count,x.price)
            val payout=sale(count,x.price)-xf
            val net=payout-cost
            cash-=cost;fees+=ef+xf;n++
            if(payout==0L)zeroPayout++
            if(net>0)profits++ else if(net<0)losses++ else flat++
            when(x.reason){"STOP"->stops++;"TAKE"->takes++;else->settled++}
            pending.add(Open(x.at,payout,p,cost))
            check(pending.sumOf{it.cost}*10<=equity())
            exposure=maxOf(exposure,100.0*pending.sumOf{it.cost}/equity())
            track()
        }
        release(Long.MAX_VALUE)
        return Result(cash,n,profits,losses,flat,stops,takes,settled,fees,dd,skipped,exposure,fixed,fixedN,zeroPayout)
    }
    private data class Row(val c:Config,val r:Result){
        fun csv()=listOf(c.entry,c.type,c.trail,c.take,r.oneContractTrades,r.trades,r.profits,r.losses,r.flat,
            rate(r.profits,r.trades),r.stops,r.takes,r.settled,usd(r.end),usd(r.end-10000),usd(r.fees),
            f(r.maxDD),r.skipped,f(r.peakExposure),usd(r.oneContractNet)).joinToString(",")
    }
    fun report(markets:List<Kalshi40Research.Market>,end:Long,cancel:()->Boolean,progress:(String)->Unit):String{
        val entries=entryLevels.associateWith{entries(markets,end,it)}
        val rows=ArrayList<Row>(30000)
        for(level in entryLevels){
            val ts=entries.getValue(level).trades
            for(trail in 0..99){
                if(cancel())error("BACKTEST_CANCELLED")
                for(take in listOf(0)+(level+1..99)){
                    val c=Config(level,trail,take)
                    rows.add(Row(c,simulate(ts,c)))
                }
                if(trail%10==0)progress("BTC entry ${level}c • trail grid $trail/99 • ${rows.size} configurations")
            }
        }
        val header="entry_limit_c,mode,trail_gap_c_zero_off,take_price_c_zero_off,opportunities,trades,profitable,losses,flat,profit_rate_pct,stop_exits,take_exits,settled,ending_USD,net_USD,fees_USD,max_book_drawdown_pct,skipped,peak_entry_exposure_pct,one_contract_net_USD"
        return buildString{
            appendLine("KALSHI BTC ONLY — ONE DAY TRAILING STOP / TAKE PROFIT GRID")
            appendLine("UTC ${Instant.ofEpochSecond(end-SLOTS*900L)} to ${Instant.ofEpochSecond(end)} | 96 consecutive 15-minute slots | all hours")
            appendLine("Coverage=${markets.size}/$SLOTS; configurations=${rows.size}")
            if(markets.size!=SLOTS)appendLine("PARTIAL COVERAGE: incomplete markets excluded, not counted as losses.")
            appendLine("Kalshi only. First observed positive closing ask at or below 10/20/30/40c, buy at recorded ask, not assumed threshold. Each entry tier independent. One purchase per market, both sides checked; tied earliest side omitted. All minutes 14..1 left. No old hour or 30→40 filters.")
            appendLine("Trail gaps 1..99 cents, or OFF. Initial stop=max(0,entry-gap); highest later closing bid ratchets stop upward by gap. Stop never falls. Take profit absolute bid level from entry LIMIT+1 through 99c, or OFF. All Cartesian combinations, including hold to official settlement. A rising bid can raise stop; later quote must trigger sale. No same-minute exits or hypothetical OHLC touches. Zero bid cannot sell.")
            appendLine("Actual later closing BID used for sale, not assumed stop or take price. No depth, slippage or intraminute sequencing verified. YES sells at YES bid; NO sells at 100-YES ask. If neither exit triggers, settle at official 0/100c. Missing settlement time uses close+15 min. Exit proceeds available at modeled sell minute, settlement only at release.")
            appendLine("Each configuration independently starts $100, compounds, total open all-in exposure <=10% at entry, $50 max per order incl fees, whole contracts, standard rounded taker fees on entry and sale, no settlement fee modeled. No bankroll drawdown lock. One-contract net uses independent fixed single-contract trades including rounded fees, not compounding.")
            appendLine("Rankings descriptive only: one day is in-sample and cannot establish future profitability.")
            appendLine("=== ENTRY COVERAGE ===")
            for((level,e) in entries)appendLine("entry_limit=${level}c opportunities=${e.trades.size} settlement_wins=${e.trades.count{it.won}} settlement_win_pct=${rate(e.trades.count{it.won},e.trades.size)} ambiguous=${e.ambiguous} no_entry=${e.noEntry} missing_settlement=${e.trades.count{!it.officialSettle}}")
            appendLine("=== TOP 10 BY ENDING BANKROLL PER ENTRY AND EXIT TYPE (in sample) ===")
            appendLine(header)
            for(level in entryLevels)for(mode in listOf("HOLD","TRAIL","TP","BOTH")){
                rows.filter{it.c.entry==level&&it.c.type==mode}.sortedWith(compareByDescending<Row>{it.r.end}.thenBy{it.r.maxDD}.thenBy{it.c.trail}.thenBy{it.c.take}).take(10).forEach{appendLine(it.csv())}
            }
            appendLine("=== EVERY CONFIGURATION ===");appendLine(header)
            for(row in rows)appendLine(row.csv())
        }
    }
    fun run(cache:File,cancel:()->Boolean,progress:(String)->Unit):String{
        val end=(Instant.now().epochSecond/900)*900-900
        var markets=emptyList<Kalshi40Research.Market>()
        val audit=KalshiStopLossBacktest(cache,"KXBTC15M",true,true).runSeries(end,cancel,progress,SLOTS){markets=it}
        if(cancel())error("BACKTEST_CANCELLED")
        return report(markets,end,cancel,progress)+"\n=== DATA AUDIT ===\n"+audit
    }
}
