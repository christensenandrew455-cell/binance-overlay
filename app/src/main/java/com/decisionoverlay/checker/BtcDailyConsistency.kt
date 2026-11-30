package com.decisionoverlay.checker

import java.time.LocalDate
import java.util.Locale

/** Historical chart research only. Never used to authorize live trades. */
internal object BtcDailyConsistency {
    data class Key(val slot:Int,val left:Int)
    data class Hit(val key:Key,val won:Boolean,val at:Long)
    data class Day(val date:LocalDate,val complete:Boolean,val hits:List<Hit>)
    data class Record(val day:Day,val hits:List<Hit>)
    data class Summary(val rows:List<Record>){
        val complete get()=rows.filter{it.day.complete}
        val active get()=complete.count{it.hits.isNotEmpty()}
        val wins get()=complete.sumOf{r->r.hits.count{it.won}}
        val signals get()=complete.sumOf{it.hits.size}
        val firstWins get()=complete.count{it.hits.firstOrNull()?.won==true}
        val firstRate get()=if(active==0)0.0 else firstWins.toDouble()/active
        val allRate get()=if(signals==0)0.0 else wins.toDouble()/signals
        fun daysAtLeast(n:Int)=complete.count{it.hits.size>=n}
        fun daysBetween(low:Int,high:Int)=complete.count{it.hits.size in low..high}
        val mean get()=if(complete.isEmpty())0.0 else signals.toDouble()/complete.size
        fun daysAbove80AtLeast(n:Int)=complete.count{it.hits.size>=n&&it.hits.count{h->h.won}*5>it.hits.size*4}
        fun reaches(target:Int)=complete.isNotEmpty()&&median>=target&&allRate>0.8
        val median get():Double {
            val n=complete.map{it.hits.size}.sorted()
            return if(n.isEmpty())0.0 else (n[(n.size-1)/2]+n[n.size/2])/2.0
        }
        val longestGap get():Int {
            var longest=0;var run=0
            for(r in rows){
                // Missing days break known consecutive streaks.
                run=if(r.day.complete&&r.hits.isEmpty())run+1 else 0
                longest=maxOf(longest,run)
            }
            return longest
        }
        val passes get()=rows.isNotEmpty()&&complete.size==rows.size&&active==rows.size&&firstRate>0.8&&allRate>0.8
    }
    data class Candidate(val name:String,val keys:Set<Key>,val training:Summary)
    fun summarize(days:List<Day>,keys:Set<Key>)=Summary(days.map{d->
        Record(d,d.hits.filter{it.key in keys}.sortedBy{it.at})
    })
    fun select(days:List<Day>,minimum:Int):Set<Key>{
        return days.filter{it.complete}.flatMap{it.hits}.groupBy{it.key}
            .filterValues{h->h.size>=minimum&&h.count{it.won}*5>=h.size*4}.keys
    }
    fun candidates(training:List<Day>):List<Candidate>{
        val out=mutableListOf<Candidate>()
        for(min in listOf(1,5,10)){
            val keys=select(training,min)
            val ranges=listOf("24h" to (0 until 96))+
                (0 until 24).map{h->"hour %02d".format(Locale.US,h) to (h*4 until h*4+4)}+
                (0 until 6).map{h->"block %02d-%02d".format(Locale.US,h*4,(h+1)*4) to (h*16 until (h+1)*16)}
            for((label,range) in ranges){
                val subset=keys.filter{it.slot in range}.toSet()
                if(subset.isNotEmpty())out.add(Candidate("$label min=$min",subset,summarize(training,subset)))
            }
        }
        // Freeze selection using discovery data only. Prefer both rates above 80%,
        // then coverage, then fewer rules, then first-signal accuracy.
        return out.sortedWith(compareByDescending<Candidate>{it.training.firstRate>0.8&&it.training.allRate>0.8}
            .thenByDescending{it.training.active}
            .thenBy{it.keys.size}
            .thenByDescending{it.training.firstRate}
            .thenBy{it.name})
    }
    private val universe=(0 until 96).flatMap{slot->(1..14).map{Key(slot,it)}}.toSet()
    private data class Group(val time:Int,val minute:Int)
    // Pool adjacent opportunities to reduce one-win timing buckets.
    // All thresholds and grouping schemes are fixed before evaluation.
    fun frequencyCandidates(training:List<Day>):List<Candidate>{
        val hits=training.filter{it.complete}.flatMap{it.hits}
        val out=mutableListOf<Candidate>()
        val families=listOf(
            Triple("exact slot/minute",1,1),
            Triple("hour/minute",4,1),
            Triple("4-hour/minute",16,1),
            Triple("all-day/minute",96,1),
            Triple("quarter/all minutes",1,14),
            Triple("hour/3-minute band",4,3),
            Triple("4-hour/3-minute band",16,3),
            Triple("all-day/3-minute band",96,3))
        for((label,slotWidth,minuteWidth) in families){
            fun group(k:Key)=Group(k.slot/slotWidth,(k.left-1)/minuteWidth)
            val grouped=hits.groupBy{group(it.key)}
            for(min in listOf(1,2,3,5,10,20,30)){
                // Small buckets are explicitly exploratory; larger buckets are also tested.
                for(rate in listOf(80,85,90)){
                    val allowed=grouped.filterValues{h->h.size>=min&&h.count{it.won}*100>=h.size*rate}.keys
                    val keys=universe.filter{group(it) in allowed}.toSet()
                    if(keys.isNotEmpty())out.add(Candidate("$label min=$min rate=$rate",keys,summarize(training,keys)))
                }
            }
        }
        return out
    }
    fun chooseFrequency(candidates:List<Candidate>,target:Int):Candidate?{
        // Select only from discovery. Prefer achieving >80% on discovery, then
        // daily coverage, then pooled accuracy and fewer timing keys.
        return candidates.sortedWith(compareByDescending<Candidate>{it.training.allRate>0.8}
            .thenByDescending{it.training.daysAtLeast(target)}
            .thenByDescending{it.training.allRate}
            .thenBy{it.keys.size}
            .thenBy{it.name}).firstOrNull()
    }
    private fun pct(n:Int,d:Int)=if(d==0)"N/A" else String.format(Locale.US,"%.2f%%",100.0*n/d)
    private fun decimal(n:Double)=String.format(Locale.US,"%.2f",n)
    fun frequencyLine(s:Summary):String{
        val n=s.complete.size
        return "complete=$n/${s.rows.size} | signals=${s.signals} | wins=${s.wins}/${s.signals} (${pct(s.wins,s.signals)}) | mean/day=${decimal(s.mean)} | median/day=${decimal(s.median)} | zero days=${n-s.active} | >=16 days=${s.daysAtLeast(16)}/$n (${pct(s.daysAtLeast(16),n)}) | >=32 days=${s.daysAtLeast(32)}/$n (${pct(s.daysAtLeast(32),n)}) | 16-32 days=${s.daysBetween(16,32)}/$n | >=16 and daily win rate >80%=${s.daysAbove80AtLeast(16)}/$n | >=32 and daily win rate >80%=${s.daysAbove80AtLeast(32)}/$n"
    }
    fun report(days:List<Day>):String=buildString{
        val train=days.take(50)
        val test=days.drop(50)
        appendLine("DAILY FREQUENCY RESEARCH — 16 signals/day minimum target, 32 ideal, overall win rate strictly above 80%")
        appendLine("Discovery: ${train.first().date} to ${train.last().date}; chronological evaluation: ${test.first().date} to ${test.last().date}. This previously examined 100-day period is not a new independent dataset.")
        appendLine("Full 24h. First signal per market unchanged. Fixed families: exact slot/minute, hour/minute, 4-hour/minute, all-day/minute, quarter/all minutes and pooled 3-minute bands. Discovery group thresholds: 80/85/90% and minimum 1/2/3/5/10/20/30 observations. Pooled keys may have no individual discovery hits. Minimum 1 is exploratory, not evidence of reliability.")
        appendLine("Complete days only in denominators; incomplete days separately reported. Typical-day criterion = median >= target AND pooled win rate >80%; daily target percentages shown explicitly, no guarantee of daily signals. First daily signal rate no longer a gate.")
        appendLine("UNFILTERED BASELINE DISCOVERY "+frequencyLine(summarize(train,universe)))
        appendLine("UNFILTERED BASELINE EVALUATION "+frequencyLine(summarize(test,universe)))
        val pool=frequencyCandidates(train)
        appendLine("Discovery configurations: ${pool.size}; distinct timing sets: ${pool.distinctBy{it.keys}.size}")
        if(pool.isEmpty()){
            appendLine("No discovery candidates. No frequency claim.")
            return@buildString
        }
        appendLine("DISCOVERY CANDIDATES (not evaluation-ranked); separate exploratory and pooled min-10 tracks evaluated, no post-evaluation winner selection.")
        for(c in pool.sortedBy{it.name})appendLine("${c.name} | keys=${c.keys.size} | "+frequencyLine(c.training))
        val evidenceTracks=listOf(
            "exploratory" to pool,
            "pooled min 10" to pool.filter{!it.name.startsWith("exact ")&&(it.name.contains("min=10 ")||it.name.contains("min=20 ")||it.name.contains("min=30 "))}
        )
        // Both evidence tracks are fixed in advance, not selected on evaluation.
        val frozen=evidenceTracks.flatMap{(track,options)->listOf(16,32).mapNotNull{target->
            chooseFrequency(options,target)?.let{Triple(track,target,it)}
        }}
        for((track,target,c) in frozen){
            val evaluated=summarize(test,c.keys)
            appendLine("\nFROZEN TARGET $target ($track): ${c.name} | keys=${c.keys.size}")
            appendLine("DISCOVERY "+frequencyLine(c.training))
            appendLine("EVALUATION "+frequencyLine(evaluated))
            appendLine("TYPICAL-DAY RESULT: "+if(evaluated.reaches(target))"MET on complete evaluation days only" else "NOT MET")
            if(evaluated.complete.size!=evaluated.rows.size)appendLine("INCOMPLETE COVERAGE — cannot establish target across every calendar day.")
            appendLine("FROZEN TIMING KEYS ET")
            for(k in c.keys.sortedWith(compareBy<Key>{it.slot}.thenByDescending{it.left})){
                appendLine(String.format(Locale.US,"%02d:%02d | %d mins left",k.slot/4,k.slot%4*15,k.left))
            }
            appendLine("DAILY RESULTS (incomplete rows shown but not scored)")
            for(r in c.training.rows+evaluated.rows){
                val hits=r.hits.size
                val wins=r.hits.count{it.won}
                appendLine("${r.day.date} | ${if(r.day.complete)"complete" else "INCOMPLETE"} | signals=$hits | wins=$wins | win rate=${pct(wins,hits)}")
            }
        }
    }
}
