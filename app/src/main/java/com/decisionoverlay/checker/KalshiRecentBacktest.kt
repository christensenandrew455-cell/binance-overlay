package com.decisionoverlay.checker

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Read-only candle envelope for the live reversal, not a fabricated tick replay. */
internal object KalshiRecentBacktest {
    const val SELECTOR="FOUR_COIN_RECENT_180_MINUTES"
    const val TITLE="180-minute live strategy backtest"
    val SERIES=listOf("KXBTC15M","KXETH15M","KXSOL15M","KXXRP15M")
    fun closes(now:Instant):LongRange {
        val last=now.epochSecond/900L*900L
        return (last-11*900L)..last
    }
    enum class Match { NO_MATCH, ORDERED_CANDIDATE, AMBIGUOUS_CANDIDATE, INCOMPLETE }
    data class Ohlc(val open:Double,val low:Double,val high:Double,val close:Double){
        fun valid()=listOf(open,low,high,close).all{it.isFinite()&&it in 0.0..100.0}&&low<=minOf(open,close)&&high>=maxOf(open,close)&&low<=high
        // Boundary ask 100 means unavailable. A candle reaching it has incomplete
        // executable extrema, so never treat that boundary as an observed trigger.
        fun executable()=valid()&&low>0&&high<100
    }
    fun classify(prior:Ohlc?,last:Ohlc?):Match {
        if(prior==null||last==null||!prior.executable()||!last.executable())return Match.INCOMPLETE
        if(last.high<20||minOf(prior.low,last.low)>10)return Match.NO_MATCH
        return if(prior.low<=10||last.open<=10||last.close>=20)Match.ORDERED_CANDIDATE else Match.AMBIGUOUS_CANDIDATE
    }
    data class Result(val series:String,val close:Long,val yes:Match,val no:Match)
    fun evaluate(series:String,close:Long,candles:JSONArray,archived:Boolean,
                 quote:(JSONObject,String,String,Boolean)->Double?):Result {
        fun candle(end:Long):JSONObject? {
            val matches=(0 until candles.length()).map{candles.getJSONObject(it)}.filter{it.optLong("end_period_ts",-1)==end}
            return matches.singleOrNull()
        }
        fun ask(c:JSONObject?,yes:Boolean):Ohlc? {
            c?:return null
            val field=if(yes)"yes_ask" else "yes_bid"
            fun p(key:String)=quote(c,field,key,archived)
            val o=p("open")?:return null
            val l=p("low")?:return null
            val h=p("high")?:return null
            val end=p("close")?:return null
            return if(yes)Ohlc(o,l,h,end)else Ohlc(100-o,100-h,100-l,100-end)
        }
        val prior=candle(close-60);val last=candle(close)
        return Result(series,close,classify(ask(prior,true),ask(last,true)),classify(ask(prior,false),ask(last,false)))
    }
    fun report(first:Long,last:Long,rows:List<Result>):String {
        val fmt=DateTimeFormatter.ofPattern("MMM d HH:mm:ss z").withZone(ZoneId.of("America/New_York"))
        fun time(t:Long)=fmt.format(Instant.ofEpochSecond(t))
        val byKey=rows.associateBy{it.series to it.close}
        require(byKey.size==rows.size){"DUPLICATE_REPLAY_MARKET"}
        val all=(first..last step 900L).flatMap{close->SERIES.map{series->byKey[series to close]?:Result(series,close,Match.INCOMPLETE,Match.INCOMPLETE)}}
        fun ordered(r:Result)=listOf(r.yes,r.no).contains(Match.ORDERED_CANDIDATE)
        fun ambiguous(r:Result)=!ordered(r)&&listOf(r.yes,r.no).contains(Match.AMBIGUOUS_CANDIDATE)
        fun incomplete(r:Result)=listOf(r.yes,r.no).contains(Match.INCOMPLETE)
        return buildString {
            appendLine(TITLE)
            appendLine("Window: ${time(first-900)} – ${time(last)}")
            appendLine("Markets: ${all.size} across four coins")
            appendLine("Ordered candle candidates: ${all.count(::ordered)}")
            appendLine("Additional ambiguous candidates: ${all.count(::ambiguous)}")
            appendLine("Markets with incomplete side data: ${all.count(::incomplete)}")
            appendLine("Threshold: same-side executable ask <=10c then >=20c, observe final 120s, entry final 60s.")
            appendLine("One candidate per market. Candle extrema cannot establish half-second observation, exact entry time, actual fills, budget, stop, or overlapping position availability. Counts are not verified live trades; missing data may hide signals.")
            for(series in SERIES){
                val r=all.filter{it.series==series}
                appendLine("${series.removePrefix("KX").removeSuffix("15M")}: ${r.count(::ordered)} ordered, ${r.count(::ambiguous)} ambiguous, ${r.count(::incomplete)} incomplete / ${r.size}")
            }
            appendLine("By market close (Eastern Time):")
            for(r in all)appendLine("${time(r.close)} ${r.series} YES=${r.yes} NO=${r.no}")
        }
    }
}
