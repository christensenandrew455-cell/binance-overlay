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
    private fun pct(n:Int,d:Int)=if(d==0)"N/A" else String.format(Locale.US,"%.2f%%",100.0*n/d)
    fun line(s:Summary):String{
        val unknown=s.rows.size-s.complete.size
        return "days with signal=${s.active}/${s.complete.size} (${pct(s.active,s.complete.size)}) | zero days=${s.complete.size-s.active} | incomplete days=$unknown | median/day=${s.median} | longest known zero streak=${s.longestGap} | all wins=${s.wins}/${s.signals} (${pct(s.wins,s.signals)}) | first daily wins=${s.firstWins}/${s.active} (${pct(s.firstWins,s.active)}) | strict pass=${s.passes}"
    }
    fun report(days:List<Day>):String=buildString{
        val train=days.take(50)
        val test=days.drop(50)
        appendLine("DAILY CONSISTENCY RESEARCH — at least one signal every calendar day, both first-daily and all-signal win rates strictly above 80%")
        appendLine("Discovery: ${train.first().date} to ${train.last().date}; chronological evaluation: ${test.first().date} to ${test.last().date}. This date split is retrospective, not a new independent dataset.")
        appendLine("Timing keys qualify at >=80% discovery win rate. Candidate minimum discovery signals: 1, 5, 10. Candidate pools: full day, individual hours, fixed 4-hour blocks. First signal per market unchanged. Only fully observed days scored; missing days prevent strict pass. First daily signal chosen chronologically, without seeing its outcome.")
        val ranked=candidates(train)
        if(ranked.isEmpty()){
            appendLine("No discovery candidates. No daily consistency claim.")
            return@buildString
        }
        appendLine("DISCOVERY CANDIDATES (ranked using discovery only)")
        for(c in ranked)appendLine("${c.name} | keys=${c.keys.size} | "+line(c.training))
        val chosen=ranked.first()
        val evaluated=summarize(test,chosen.keys)
        appendLine("\nFROZEN CANDIDATE: ${chosen.name} | keys=${chosen.keys.size}")
        appendLine("DISCOVERY "+line(chosen.training))
        appendLine("EVALUATION "+line(evaluated))
        appendLine("STRICT RESULT: "+if(evaluated.passes)"PASS on this evaluation sample only" else "NOT VERIFIED — daily coverage, completeness or win rate failed")
        appendLine("FROZEN TIMING KEYS ET")
        for(k in chosen.keys.sortedWith(compareBy<Key>{it.slot}.thenByDescending{it.left})){
            appendLine(String.format(Locale.US,"%02d:%02d | %d mins left",k.slot/4,k.slot%4*15,k.left))
        }
        appendLine("DAILY RESULTS (frozen candidate; incomplete rows shown but not scored)")
        for(r in chosen.training.rows+evaluated.rows){
            val first=r.hits.firstOrNull()
            appendLine("${r.day.date} | ${if(r.day.complete)"complete" else "INCOMPLETE"} | signals=${r.hits.size} | wins=${r.hits.count{it.won}} | first=${first?.let{if(it.won)"WIN" else "LOSS"}?:"NONE"}")
        }
    }
}
