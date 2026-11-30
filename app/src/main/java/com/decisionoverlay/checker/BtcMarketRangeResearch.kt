package com.decisionoverlay.checker

import java.time.ZoneId
import java.util.Locale

/** Read-only research over first signals, never a live entry rule. */
internal object BtcMarketRangeResearch {
    data class Range(val slot:Int,val high:Int,val low:Int) {
        init { require(slot in 0 until 96 && low in 1..14 && high in low..14) }
        val width get()=high-low+1
        fun keys()=(low..high).map{BtcDailyConsistency.Key(slot,it)}
        fun label()=String.format(Locale.US,"%02d:%02d ET | %d-%d mins left",slot/4,slot%4*15,high,low)
    }
    data class Count(val markets:Int,val hits:Int,val wins:Int) {
        fun qualifies(rate:Int,minimum:Int)=hits>=minimum&&hits>0&&wins*100>=hits*rate
        fun line()="markets=$markets | hits=$hits | wins=$wins | hit rate=${pct(hits,markets)} | win rate=${pct(wins,hits)}"
    }
    data class Row(val range:Range,val all:Count,val discovery:Count,val evaluation:Count)
    private fun pct(n:Int,d:Int)=if(d==0)"N/A" else String.format(Locale.US,"%.2f%%",100.0*n/d)
    private fun dec(n:Double)=String.format(Locale.US,"%.2f",n)
    private val zone=ZoneId.of("America/New_York")
    private fun completeCoverage(days:List<BtcDailyConsistency.Day>):IntArray {
        val result=IntArray(96)
        for(day in days.filter{it.complete}){
            var t=day.date.atStartOfDay(zone)
            val end=day.date.plusDays(1).atStartOfDay(zone).toInstant()
            while(t.toInstant().isBefore(end)){
                result[t.hour*4+t.minute/15]++
                t=t.plusMinutes(15)
            }
        }
        return result
    }
    private class Index(days:List<BtcDailyConsistency.Day>,private val coverage:IntArray){
        private val hits=Array(96){IntArray(15)}
        private val wins=Array(96){IntArray(15)}
        init {
            for(day in days) for(hit in day.hits){
                val k=hit.key
                if(k.slot !in 0 until 96||k.left !in 1..14)continue
                hits[k.slot][k.left]++
                if(hit.won)wins[k.slot][k.left]++
            }
            for(slot in 0 until 96)for(left in 1..14){
                hits[slot][left]+=hits[slot][left-1]
                wins[slot][left]+=wins[slot][left-1]
            }
        }
        fun count(r:Range)=Count(coverage[r.slot],hits[r.slot][r.high]-hits[r.slot][r.low-1],
            wins[r.slot][r.high]-wins[r.slot][r.low-1])
    }
    fun scan(days:List<BtcDailyConsistency.Day>,coverage:IntArray):List<Row>{
        require(coverage.size==96)
        val training=days.take(50)
        val testing=days.drop(50)
        val all=Index(days,coverage)
        val train=Index(training.filter{it.complete},completeCoverage(training))
        val test=Index(testing.filter{it.complete},completeCoverage(testing))
        return (0 until 96).flatMap{slot->
            (14 downTo 1).flatMap{high->
                (high downTo 1).map{low->
                    val r=Range(slot,high,low)
                    Row(r,all.count(r),train.count(r),test.count(r))
                }
            }
        }
    }
    fun choose(rows:List<Row>,rate:Int,minimum:Int,discovery:Boolean):List<Row>{
        fun count(row:Row)=if(discovery)row.discovery else row.all
        return rows.filter{it.range.width>=2&&count(it).qualifies(rate,minimum)}
            .groupBy{it.range.slot}.toSortedMap().values.map{options->
                options.sortedWith(compareByDescending<Row>{count(it).hits}
                    .thenByDescending{count(it).wins}
                    .thenByDescending{it.range.width}
                    .thenByDescending{it.range.high}
                    .thenBy{it.range.low}).first()
            }
    }
    private fun summary(days:List<BtcDailyConsistency.Day>,selected:List<Row>):BtcDailyConsistency.Summary {
        val keys=selected.flatMap{it.range.keys()}.toSet()
        return BtcDailyConsistency.summarize(days,keys)
    }
    fun report(days:List<BtcDailyConsistency.Day>,coverage:IntArray):String=buildString{
        val rows=scan(days,coverage)
        appendLine("CONTINUOUS MINUTE RANGE RESEARCH — each exact quarter-hour market independently (ET)")
        appendLine("All 105 inclusive ranges per market, 10,080 total; 91 multi-minute ranges and 14 single-minute reference rows per market.")
        appendLine("First observed signal per market only, existing 50-to-60 within two minutes rule unchanged. A first signal outside a range is excluded; later signals are not simulated. No expiry entry.")
        appendLine("Full sample includes all analyzed markets; hit rate denominator is the number analyzed for this exact start. Missing markets excluded. Repeated DST markets counted separately.")
        appendLine("Discovery = first 50 calendar days; evaluation = last 50; split and daily distributions use fully analyzed days only. This previously examined period is retrospective, not independent validation.")
        appendLine("SHORTLISTS — 80% and 85%, minimum 10 hits per multi-minute range. Highest hits first, then wins, then widest range; at most one range per exact market. All alternatives below, including low-count and nonqualifying ranges.")
        for(rate in listOf(80,85)){
            val chosen=choose(rows,rate,10,false)
            val h=chosen.sumOf{it.all.hits}
            val w=chosen.sumOf{it.all.wins}
            appendLine("\nFULL SAMPLE EXPLORATORY $rate% | qualifying markets=${chosen.size}/96 | signals=$h | wins=$w | win rate=${pct(w,h)} | observed signals/calendar day=${if(days.isEmpty())"N/A" else dec(h.toDouble()/days.size)}")
            appendLine("COMPLETE-DAY DISTRIBUTION "+BtcDailyConsistency.frequencyLine(summary(days,chosen)))
            for(row in chosen)appendLine(row.range.label()+" | "+row.all.line())
            val frozen=choose(rows,rate,10,true)
            val train=summary(days.take(50),frozen)
            val test=summary(days.drop(50),frozen)
            appendLine("\nFROZEN DISCOVERY $rate% | qualifying markets=${frozen.size}/96")
            appendLine("DISCOVERY "+BtcDailyConsistency.frequencyLine(train))
            appendLine("EVALUATION "+BtcDailyConsistency.frequencyLine(test))
            for(row in frozen)appendLine(row.range.label()+" | discovery: "+row.discovery.line()+" | evaluation: "+row.evaluation.line())
            appendLine("DAILY COUNTS (frozen; incomplete shown, not scored)")
            for(record in train.rows+test.rows)appendLine("${record.day.date} | ${if(record.day.complete)"complete" else "INCOMPLETE"} | signals=${record.hits.size} | wins=${record.hits.count{it.won}}")
        }
        appendLine("\nALL RANGE CANDIDATES — overlapping alternatives are NOT additive; select at most one per market for combined frequency.")
        for((slot,options) in rows.groupBy{it.range.slot}){
            appendLine("\n"+String.format(Locale.US,"%02d:%02d MARKET ET",slot/4,slot%4*15))
            for(row in options){
                val tag=when{
                    row.range.width==1->"SINGLE MINUTE REFERENCE"
                    row.all.hits<10->"LOW SAMPLE"
                    row.all.qualifies(85,10)->"85%+"
                    row.all.qualifies(80,10)->"80%+"
                    else->"BELOW 80%"
                }
                appendLine("${row.range.high}-${row.range.low} mins left | $tag | "+row.all.line()+" | discovery: "+row.discovery.line()+" | evaluation: "+row.evaluation.line())
            }
        }
    }
}
