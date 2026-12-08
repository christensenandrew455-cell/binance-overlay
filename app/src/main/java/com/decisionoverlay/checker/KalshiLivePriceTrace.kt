package com.decisionoverlay.checker

import java.io.File
import java.io.OutputStream
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Read-only audit trail of the exact decoded live frames, separate from order processing.
 * Never store proof tokens, credentials, HTTP headers or raw upstream messages.
 * A bounded nonblocking queue keeps disk IO off the entry/exit path.
 */
internal class KalshiLivePriceTrace(directory:File,private val notice:(String,String)->Unit):AutoCloseable{
    companion object{
        private val fileLock=Any()
        const val HEADER="type,time_ms,ticker,close_ms,connection,seq,exchange_ms,phone_receive_ms,yes_ask_c,no_ask_c,yes_bid_c,no_bid_c,side,anchor_ask_c,stake_c,required_c,decision,detail"
        fun csv(vararg values:Any?)=values.joinToString(","){v->
            val s=v?.toString().orEmpty()
            if(s.any{it==','||it=='"'||it=='\n'||it=='\r'})"\""+s.replace("\"","\"\"")+"\"" else s
        }
        fun latest(dir:File):File?=dir.listFiles()?.filter{it.isFile&&it.name.startsWith("Kalshi-live-")&&it.extension=="csv"}?.maxByOrNull{it.name}
        // The writer only appends under fileLock, and flushes complete lines.
        // Capture a fixed complete prefix, then copy without holding the writer lock.
        fun copySnapshot(source:File,out:OutputStream){
            val size=synchronized(fileLock){source.length()}
            source.inputStream().use{input->
                val buffer=ByteArray(65536)
                var remaining=size
                while(remaining>0){
                    val n=input.read(buffer,0,minOf(buffer.size.toLong(),remaining).toInt())
                    if(n<0)error("TRACE_TRUNCATED")
                    out.write(buffer,0,n);remaining-=n
                }
            }
        }
        internal fun price(v:BigDecimal?)=v?.takeIf{it>BigDecimal.ZERO&&it<BigDecimal(100)}?.stripTrailingZeros()?.toPlainString()
    }
    private data class Row(val line:String,val frame:KalshiPatternStream.Frame?=null,val close:Long=0L,val expectedTicker:String?=null)
    private val file=File(directory,"Kalshi-live-"+System.currentTimeMillis()+"-"+UUID.randomUUID().toString().take(8)+".csv")
    private val queue=ArrayBlockingQueue<Row>(32768)
    private val dropped=AtomicLong(0)
    @Volatile private var running=true
    @Volatile private var failed=false
    private val thread=Thread({writeLoop()},"KalshiPriceTraceWriter").apply{isDaemon=true;start()}
    private fun offer(row:Row){
        if(!running||failed)return
        if(!queue.offer(row))dropped.incrementAndGet()
    }
    fun snapshot(ticker:String,close:Long,yes:BigDecimal?,no:BigDecimal?,reason:String,observed:Long?=null){
        offer(Row(csv("SNAPSHOT",System.currentTimeMillis(),ticker,close,null,null,observed,null,
            price(yes),price(no),price(no?.let{BigDecimal(100)-it}),price(yes?.let{BigDecimal(100)-it}),
            null,null,null,null,reason,null)))
    }
    fun window(ticker:String,close:Long){
        offer(Row(csv("WINDOW",System.currentTimeMillis(),ticker,close,null,null,null,null,null,null,null,null,null,null,null,null,"SUBSCRIBE",null),close=close,expectedTicker=ticker))
    }
    fun quote(frame:KalshiPatternStream.Frame,close:Long){
        val q=frame.sample?.quote
        offer(Row(csv("QUOTE",frame.at,frame.ticker,close,frame.connection,frame.seq,frame.exchangeAt,frame.receivedAt,
            price(q?.ask("YES")),price(q?.ask("NO")),price(q?.yesBid),
            price(q?.yesAsk?.let{BigDecimal(100).subtract(it)}),null,null,null,null,
            if(q==null)"UNAVAILABLE" else if(frame.entryEnabled)"RECEIVED" else "ENTRY_PAUSED",null),frame,close))
    }
    fun decision(frame:KalshiPatternStream.Frame,side:String?,anchor:BigDecimal?,stake:Long?,cost:Long?,reason:String){
        offer(Row(csv("DECISION",System.currentTimeMillis(),frame.ticker,null,frame.connection,frame.seq,null,null,
            null,null,null,null,side,anchor,stake,cost,reason,null)))
    }
    fun event(at:Long,name:String,detail:String){
        // Only whitelisted trading events; avoid generic network messages.
        if(name !in setOf("PATTERN_SIGNAL","PATTERN_CLAIM","PATTERN_ENTRY_RECEIPT","PATTERN_ORDER_BUDGET",
                "PATTERN_NO_FILL","PATTERN_OPEN","PATTERN_EXIT_SENT","PATTERN_EXIT_RECEIPT","PATTERN_EXIT_FILL",
                "PATTERN_EXIT_RETRY","PATTERN_EXIT_TRIGGER","PATTERN_SETTLED","PATTERN_STREAM_START","PATTERN_STREAM_END",
                "PATTERN_HEARTBEAT","PATTERN_AUDIT","PATTERN_WORKER_ERROR","PATTERN_WATCH","PATTERN_PREFETCH","PATTERN_LIVE_SCAN","POSITION_WARNING","PATTERN_SKIP","PATTERN_BUDGET_BLOCK","PATTERN_FILL_READ","FORCE_STOP","STOP","LIVE_BALANCE"))return
        val ticker=Regex("market=([A-Za-z0-9-]+)").find(detail)?.groupValues?.get(1)
        offer(Row(csv("EVENT",at,ticker,null,null,null,null,null,null,null,null,null,null,null,null,null,name,detail)))
    }
    private class Path{
        private val tail=ArrayDeque<String>()
        private var previous:String?=null
        private var seen=false
        var changes=0;private set
        fun add(value:String?){
            val v=value?:"NA"
            if(seen&&v==previous)return
            seen=true;previous=v;changes++
            if(tail.size>=10)tail.removeFirst()
            tail.addLast(v)
        }
        fun preview()=(if(changes>tail.size)"... " else "")+tail.joinToString(" ").ifEmpty{"NA"}
    }
    private class Minute(val ticker:String,val close:Long,val start:Long){
        val yes=Path();var frames=0;var unavailable=0
        fun add(f:KalshiPatternStream.Frame){
            frames++
            val q=f.sample?.quote
            if(q==null)unavailable++
            yes.add(price(q?.ask("YES")))
        }
        fun summary()="${ticker.substringBefore('-').removePrefix("KX").removeSuffix("15M")} YES ${yes.preview()} ($frames updates${if(unavailable>0)", $unavailable missing" else ""}${if(frames==0)", NO DATA" else ""})"
    }
    private fun writeLoop(){
        val minutes=linkedMapOf<Pair<String,Long>,Minute>()
        fun finishMinutes(now:Long,all:Boolean=false){
            for((key,m) in minutes.toMap())if(all||now>=m.start+60_000L+3000L){
                notice("PATTERN_PRICE_PATH",m.summary());minutes.remove(key)
            }
        }
        try{
            directoryCheck()
            file.bufferedWriter(Charsets.UTF_8).use{writer->
                synchronized(fileLock){writer.appendLine(HEADER);writer.flush()}
                while(running||queue.isNotEmpty()){
                    val first=queue.poll(250,TimeUnit.MILLISECONDS)
                    val batch=ArrayList<Row>(512)
                    if(first!=null){batch.add(first);queue.drainTo(batch,511)}
                    val lost=dropped.getAndSet(0)
                    synchronized(fileLock){
                        if(lost>0)writer.appendLine(csv("GAP",System.currentTimeMillis(),null,null,null,null,null,null,null,null,null,null,null,null,null,null,"TRACE_QUEUE_OVERFLOW","dropped=$lost"))
                        for(row in batch)writer.appendLine(row.line)
                        writer.flush()
                    }
                    if(lost>0)notice("PATTERN_TRACE_GAP","Recorder queue overflow; $lost rows lost")
                    for(row in batch){
                        row.expectedTicker?.let{ticker->
                            val start=row.close-60_000L
                            minutes.getOrPut(ticker to start){Minute(ticker,row.close,start)}
                        }
                        val f=row.frame?:continue
                        // Compact dashboard previews are final-minute only; CSV includes both minutes.
                        if(f.at<row.close-60_000L||f.at>=row.close)continue
                        val start=row.close-60_000L
                        minutes.getOrPut(f.ticker to start){Minute(f.ticker,row.close,start)}.add(f)
                    }
                    if(queue.isEmpty())finishMinutes(System.currentTimeMillis())
                }
                finishMinutes(System.currentTimeMillis(),true)
            }
        }catch(e:Exception){
            failed=true
            runCatching{notice("PATTERN_TRACE_ERROR",e.javaClass.simpleName)}
        }
    }
    private fun directoryCheck(){require(file.parentFile?.let{it.isDirectory||it.mkdirs()}==true)}
    override fun close(){
        running=false
        runCatching{thread.join(3000)}
        if(thread.isAlive)runCatching{notice("PATTERN_TRACE_GAP","Trace writer still draining; export may be incomplete")}
    }
}
