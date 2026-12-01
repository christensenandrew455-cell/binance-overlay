package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import java.util.Locale

/** Pure, read-only replay. All prices are dollars per contract. */
internal object KalshiStopLossMath {
    val thresholds=listOf(0)+(5..95 step 5).toList()
    data class Quote(val time:Long,val yesBid:BigDecimal,val yesAsk:BigDecimal){
        fun ask(yes:Boolean)=if(yes)yesAsk else BigDecimal.ONE-yesBid
        fun bid(yes:Boolean)=if(yes)yesBid else BigDecimal.ONE-yesAsk
    }
    data class Trade(val entry:BigDecimal,val won:Boolean,val laterBids:List<BigDecimal>,val time:Long)
    data class Exit(val price:BigDecimal,val stopped:Boolean)
    fun trade(close:Long,quotes:List<Quote>,yesWon:Boolean):Trade? {
        val yes=KalshiObservedQuoteTrigger()
        val no=KalshiObservedQuoteTrigger()
        for((i,q) in quotes.withIndex()){
            val yd=yes.read(q.ask(true),q.time*1000,q.time*1000)
            val nd=no.read(q.ask(false),q.time*1000,q.time*1000)
            if(!KalshiRangeSchedule.allowed(Instant.ofEpochSecond(q.time),Instant.ofEpochSecond(close)))continue
            // Same YES-first order as live worker, first qualifying entry only.
            val side=when {yd=="BUY"->true;nd=="BUY"->false;else->continue}
            return Trade(q.ask(side),yesWon==side,quotes.drop(i+1).map{it.bid(side)},q.time)
        }
        return null
    }
    fun exit(trade:Trade,percent:Int):Exit{
        require(percent==0||percent in 1..99)
        if(percent!=0){
            val threshold=trade.entry*BigDecimal.valueOf((100-percent).toLong()).movePointLeft(2)
            // No fictitious fill at the threshold: use first observed positive bid.
            // Zero bid is not an executable exit.
            trade.laterBids.firstOrNull{it>BigDecimal.ZERO&&it<=threshold}?.let{return Exit(it,true)}
        }
        return Exit(if(trade.won)BigDecimal.ONE else BigDecimal.ZERO,false)
    }
    class Stats(val percent:Int){
        var trades=0;var stops=0;var winnersStopped=0;var losersStopped=0;var profitable=0
        var gross=0.0;var net=0.0;var peak=0.0;var drawdown=0.0
        var risk=0.0
        fun add(t:Trade){
            val e=exit(t,percent)
            // 100 contracts; 2c/contract/transaction illustrative fee stress, not actual fee schedule.
            val g=(e.price-t.entry).toDouble()*100
            val n=g-2.0-(if(e.stopped)2.0 else 0.0)
            trades++;risk+=t.entry.toDouble()*100;gross+=g;net+=n
            if(e.stopped){stops++;if(t.won)winnersStopped++ else losersStopped++}
            if(n>0)profitable++
            peak=maxOf(peak,net);drawdown=maxOf(drawdown,peak-net)
        }
        fun line():String=String.format(Locale.US,"%s | trades=%d | stop exits=%d | stopped eventual winners=%d | stopped eventual losers=%d | profitable after fee stress=%d | gross USD=%.2f | stressed net USD=%.2f | stressed max drawdown USD=%.2f | stressed ROI=%.2f%%",
            if(percent==0)"NO STOP" else "$percent%",trades,stops,winnersStopped,losersStopped,profitable,gross,net,drawdown,if(risk>0)100*net/risk else 0.0)
    }
}
