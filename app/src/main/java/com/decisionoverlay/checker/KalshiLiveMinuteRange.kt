package com.decisionoverlay.checker
import java.math.BigDecimal
import java.time.Instant

/** Summarize only observed executable quotes; never fabricate missing values. */
internal class KalshiLiveMinuteRange(val ticker:String,val minuteStart:Long){
    private class Range{
        var low:BigDecimal?=null
        var high:BigDecimal?=null
        fun add(v:BigDecimal){
            if(low==null||v<low!!)low=v
            if(high==null||v>high!!)high=v
        }
        fun format()=if(low==null)"NA" else "${low!!.toPlainString()}..${high!!.toPlainString()}"
    }
    private val yes=Range()
    private val no=Range()
    private val yesBid=Range()
    private val noBid=Range()
    private val blocked=linkedMapOf<String,Int>()
    var entryChecks=0
    var exitChecks=0
    var missing=0
    var matches=0
    private var quoteCount=0
    fun addAsks(y:BigDecimal,n:BigDecimal){yes.add(y);no.add(n);quoteCount++}
    fun addHeldBid(side:String,bid:BigDecimal){if(side=="YES")yesBid.add(bid) else noBid.add(bid);quoteCount++}
    fun block(reason:String){blocked[reason]=(blocked[reason]?:0)+1}
    fun summary():String="market=$ticker minute=${Instant.ofEpochMilli(minuteStart)} YES_ASK_LOW_HIGH=${yes.format()} NO_ASK_LOW_HIGH=${no.format()}"+
        (if(exitChecks>0)" YES_HELD_BID_LOW_HIGH=${yesBid.format()} NO_HELD_BID_LOW_HIGH=${noBid.format()}" else "")+
        " entryChecks=$entryChecks exitChecks=$exitChecks validQuotes=$quoteCount missing=$missing matches=$matches"+
        (if(blocked.isEmpty())"" else " blocked="+blocked.entries.joinToString(","){"${it.key}:${it.value}"})
}
