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
    private val budgetBlockedYes=Range()
    private val budgetBlockedNo=Range()
    private val rejectedStake=Range()
    private val rejectedCost=Range()
    private var affordableMatches=0
    fun affordableMatch(){affordableMatches++}
    fun budgetBlock(side:String,ask:BigDecimal,stake:Long,cost:Long):Boolean{
        val first=budgetBlockedYes.low==null&&budgetBlockedNo.low==null
        if(side=="YES")budgetBlockedYes.add(ask) else budgetBlockedNo.add(ask)
        rejectedStake.add(BigDecimal(stake))
        rejectedCost.add(BigDecimal(cost))
        block("BUDGET_BELOW_ORDER_COST")
        return first
    }
    private val rejected=linkedMapOf<String,Int>()
    private var oneSided=0
    var entryChecks=0
    var exitChecks=0
    var missing=0
    var matches=0
    private var quoteCount=0
    fun addAsks(y:BigDecimal,n:BigDecimal){
        val hasYes=y>BigDecimal.ZERO&&y<BigDecimal(100)
        val hasNo=n>BigDecimal.ZERO&&n<BigDecimal(100)
        if(!hasYes&&!hasNo){reject("NO_EXECUTABLE_ASK");return}
        if(hasYes)yes.add(y)
        if(hasNo)no.add(n)
        if(hasYes!=hasNo)oneSided++
        quoteCount++
    }
    fun reject(reason:String){missing++;rejected[reason]=(rejected[reason]?:0)+1}
    fun addHeldBid(side:String,bid:BigDecimal){if(side=="YES")yesBid.add(bid) else noBid.add(bid);quoteCount++}
    fun block(reason:String){blocked[reason]=(blocked[reason]?:0)+1}
    fun summary():String="market=$ticker minute=${Instant.ofEpochMilli(minuteStart)} YES_ASK_LOW_HIGH=${yes.format()} NO_ASK_LOW_HIGH=${no.format()}"+
        (if(exitChecks>0)" YES_HELD_BID_LOW_HIGH=${yesBid.format()} NO_HELD_BID_LOW_HIGH=${noBid.format()}" else "")+
        " entryChecks=$entryChecks exitChecks=$exitChecks validQuotes=$quoteCount missing=$missing matches=$matches"+
        " oneSided=$oneSided"+
        (if(rejected.isEmpty())"" else " missingReasons="+rejected.entries.joinToString(","){"${it.key}:${it.value}"})+
        (if(blocked.isEmpty())"" else " blocked="+blocked.entries.joinToString(","){"${it.key}:${it.value}"})+
        " affordableMatches=$affordableMatches"+
        (if(rejectedStake.low==null)"" else " budgetBlockedYES=${budgetBlockedYes.format()} budgetBlockedNO=${budgetBlockedNo.format()} stakeCents=${rejectedStake.format()} requiredCents=${rejectedCost.format()}")
}
