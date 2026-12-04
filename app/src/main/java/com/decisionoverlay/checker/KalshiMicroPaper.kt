package com.decisionoverlay.checker

/** Paper-only accounting. Price unit = $0.0001; wallet unit = microdollar. */
internal class KalshiMicroPaper(private val log:(String)->Unit) {
    companion object {
        const val START=1_000_000L
        const val STAKE=100_000L
        val levels=(10..200 step 10).toList()
        fun fee(p:Int,n:Int):Long=(7L*n*p*(10000-p)+99_999_999L)/100_000_000L*10000L
        fun cost(p:Int,n:Int)=p*n*100L+fee(p,n)
        fun quantity(p:Int,depth:Double,budget:Long):Int {
            var n=minOf((budget/(p*100L)).toInt(),depth.coerceIn(0.0,1000.0).toInt())
            while(n>0&&cost(p,n)>budget)n--
            return n
        }
    }
    data class Side(val bid:Int?,val ask:Int?,val bidSize:Double,val askSize:Double)
    data class Quote(val ticker:String,val close:Long,val received:Long,val exchange:Long,val yes:Side,val no:Side) {
        fun side(yesSide:Boolean)=if(yesSide)yes else no
    }
    data class Stat(var signals:Int=0,var missed:Int=0,var entries:Int=0,var touches:Int=0,var exits:Int=0,
        var expired:Int=0,var pnl:Long=0) {
        val paused get()=exits+expired>=10&&pnl<=0
    }
    private data class Pending(val yes:Boolean,val level:Int,val time:Long)
    private data class Position(val yes:Boolean,val level:Int,val quantity:Int,val paid:Long,val sellAt:Long,var touched:Boolean=false)
    private val pending=mutableMapOf<String,Pending>()
    private val positions=mutableMapOf<String,Position>()
    private val last=mutableMapOf<String,Quote>()
    private val stats=levels.associateWith{Stat()}
    var cash=START
        private set
    val finished get()=cash<STAKE&&positions.isEmpty()||stats.values.all{it.paused}
    fun observe(q:Quote) {
        val t=q.received
        if(q.close-t !in 1L..120000L||t-q.exchange !in -1000L..1000L)return
        val old=last[q.ticker]
        if(old!=null&&old.received>t)return
        last[q.ticker]=q
        val pos=positions[q.ticker]
        if(pos!=null) {
            val b=q.side(pos.yes);val s=stats.getValue(pos.level)
            val bid=b.bid?:return
            if(t>=pos.sellAt&&bid>=pos.level*2&&!pos.touched){
                pos.touched=true;s.touches++;log("TOUCH,${q.ticker},${pos.level},$t")
            }
            if(t>=pos.sellAt&&bid>pos.level*2&&b.bidSize>=pos.quantity){
                val revenue=pos.level*2*pos.quantity*100L-fee(pos.level*2,pos.quantity)
                cash+=revenue;s.exits++;s.pnl+=revenue-pos.paid;positions.remove(q.ticker)
                log("PAPER_EXIT,${q.ticker},${pos.level},$t,${pos.quantity},${revenue-pos.paid}")
            }
            return
        }
        val wait=pending[q.ticker]
        if(wait!=null){
            if(t<wait.time+250)return
            pending.remove(q.ticker)
            val b=q.side(wait.yes);val s=stats.getValue(wait.level)
            if(t-wait.time>1250||b.ask!=wait.level||s.paused||cash<STAKE){s.missed++;return}
            val n=quantity(wait.level,b.askSize,STAKE)
            if(n==0){s.missed++;return}
            val paid=cost(wait.level,n)
            cash-=paid;s.entries++
            positions[q.ticker]=Position(wait.yes,wait.level,n,paid,t+250)
            log("PAPER_ENTRY,${q.ticker},${wait.level},$t,$n,$paid,${wait.time},${if(wait.yes)"YES" else "NO"}")
            return
        }
        if(cash<STAKE)return
        val yes=q.yes.ask!=null&&(q.no.ask==null||q.yes.ask<=q.no.ask)
        val b=q.side(yes);val p=b.ask?:return
        val s=stats[p]?:return
        if(s.paused||b.askSize<1||old?.side(yes)?.ask==p)return
        s.signals++;pending[q.ticker]=Pending(yes,p,t)
        log("SIGNAL,${q.ticker},$p,$t,${q.close-t},${if(yes)"YES" else "NO"}")
    }
    fun expire(ticker:String,reason:String){
        pending.remove(ticker)?.let{stats.getValue(it.level).missed++}
        positions.remove(ticker)?.let{p->
            val s=stats.getValue(p.level);s.expired++;s.pnl-=p.paid
            log("PAPER_WORST_CASE,$ticker,${p.level},${System.currentTimeMillis()},${p.quantity},${-p.paid},$reason")
        }
        last.remove(ticker)
    }
    fun report():String=buildString{
        appendLine("PAPER ONLY | Cash: $"+java.math.BigDecimal(cash).movePointLeft(6).toPlainString())
        appendLine("Unclosed positions reserved: ${positions.size}. No real orders or actual fills.")
        appendLine("250ms entry + 250ms exit delay. Strict bid cross with sufficient depth is a proxy, not a fill. Unclosed positions written off; no settlement credit.")
        appendLine("entry_cents,target_cents,signals,missed,entries,touches,paper_exits,worst_case_losses,pnl_dollars,paused")
        for((p,s) in stats)appendLine("${p/100.0},${p/50.0},${s.signals},${s.missed},${s.entries},${s.touches},${s.exits},${s.expired},${java.math.BigDecimal(s.pnl).movePointLeft(6)},${s.paused}")
    }
}
