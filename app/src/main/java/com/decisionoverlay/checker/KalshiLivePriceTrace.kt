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
        const val HEADER="type,time_ms,ticker,close_ms,connection,seq,exchange_ms,phone_receive_ms,yes_ask_c,no_ask_c,yes_bid_c,no_bid_c,side,anchor_ask_c,stake_c,required_c,decision,detail,btc_usd,btc_source_ms,btc_phone_receive_ms,btc_state"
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
        /** SNAPSHOT callers disagree on units: REST asks are dollars
         * (0.40) while stream quotes are cents (40). A pair both <=1 can
         * only be dollars (asks sum to >=100c), so scale it; writing 0.4
         * into yes_ask_c and 99.6 into yes_bid_c corrupted those rows. */
        internal fun asksCents(yes:BigDecimal?,no:BigDecimal?):Pair<BigDecimal?,BigDecimal?>{
            val dollars=(yes!=null||no!=null)&&(yes==null||yes<=BigDecimal.ONE)&&(no==null||no<=BigDecimal.ONE)
            return if(dollars)yes?.movePointRight(2) to no?.movePointRight(2) else yes to no
        }
        /** Every SLOWBULK_* event must land in the CSV, including ones
         * added later (SLOWBULK_FLAT was silently dropped by the old
         * enumerated list). */
        internal fun eventWhitelisted(name:String):Boolean=name.startsWith("SLOWBULK_")||name.startsWith("PHONE_WATCH_")||name.startsWith("MARKET_AUDIT")||name in setOf(
            "PATTERN_SIGNAL","PATTERN_CLAIM","PATTERN_ENTRY_RECEIPT","PATTERN_ORDER_BUDGET",
            "PATTERN_NO_FILL","MISSED_ENTRY_SETTLEMENT","PATTERN_OPEN","PATTERN_EXIT_SENT","PATTERN_EXIT_RECEIPT","PATTERN_EXIT_FILL",
            "PATTERN_EXIT_RETRY","PATTERN_EXIT_TRIGGER","PATTERN_EXIT_REMAINING","PATTERN_SETTLED","PATTERN_STREAM_START","PATTERN_STREAM_END",
            "PATTERN_MINUTE_RANGE","PATTERN_LIVE","STOP_STREAM_CLOSED","STOP_POSITION_LEFT_OPEN","SETTLEMENT_QTY_MISMATCH_FLAT",
            "SESSION_REAUTH_REQUIRED","SESSION_REFRESHED","SESSION_REFRESH_FAILED","STAKE_TOO_SMALL","SERVER_CLOCK_SYNC","STREAM_TIMESTAMP_DIAGNOSTIC","FAST_STREAM_VERIFY","FAST_STREAM_VERIFY_WAIT","FAST_STREAM_RESUMED","FAST_ARM_RETRY","BRTI_TIMESTAMP_REJECTED","BRTI_CONNECTED","BRTI_GAP","RECORDER_START","DAILY_LOSS_CUTOFF","DAILY_PROFIT_CUTOFF","DAILY_RESET","SETTLEMENT_RESULT","SETTLEMENT_VERIFIED","PATTERN_HEARTBEAT","PATTERN_AUDIT","PATTERN_WORKER_ERROR","PATTERN_WATCH","PATTERN_PREFETCH","PATTERN_LIVE_SCAN","POSITION_WARNING","PATTERN_SKIP","PATTERN_BUDGET_BLOCK","PATTERN_FILL_READ","FORCE_STOP","STOP","LIVE_BALANCE")
    }
    // at = server-clock row time, used for BTC freshness so a queued row is
    // judged as of the event, not as of whenever the writer drains it.
    private data class Row(val line:String,val frame:KalshiPatternStream.Frame?=null,val close:Long=0L,val expectedTicker:String?=null,val btc:Brti?=null,val at:Long=0L)
    private val file=File(directory,"Kalshi-live-"+System.currentTimeMillis()+"-"+UUID.randomUUID().toString().take(8)+".csv")
    private val queue=ArrayBlockingQueue<Row>(32768)
    private val dropped=AtomicLong(0)
    @Volatile private var running=true
    @Volatile private var failed=false
    private val thread=Thread({writeLoop()},"KalshiPriceTraceWriter").apply{isDaemon=true}
    private data class MarketState(val ticker:String?,val close:Long?)
    private data class Policy(val stake:Long,val reason:String)
    private data class Brti(val price:BigDecimal,val source:Long,val received:Long)
    @Volatile private var currentMarket=MarketState(null,null)
    @Volatile private var policy=Policy(0,"STARTING")
    @Volatile private var lastQuote:KalshiPatternStream.Frame?=null
    @Volatile private var lastBrti:Brti?=null
    private val minuteLock=Any()
    private val minutes=linkedMapOf<Pair<String,Long>,Minute>()
    init {thread.start()}
    fun market(ticker:String?,close:Long?){currentMarket=MarketState(ticker,close)}
    fun policy(stake:Long,reason:String){policy=Policy(stake,reason)}
    fun contractDisconnected(){lastQuote=null}
    fun brtiDisconnected(){lastBrti=null}
    fun brti(price:BigDecimal,source:Long,received:Long){
        lastBrti=Brti(price,source,received)
        // time_ms is server-clock on every row (phone is ~55s behind, which
        // put BRTI/EVENT rows 55s before the SAMPLE rows around them);
        // source and phone-receive timestamps keep their own columns.
        offer(Row(csv("BRTI",KalshiServerClock.nowMs(),null,null,null,null,null,null,null,null,null,null,null,null,null,null,"INDEX_UPDATE",null),btc=lastBrti))
    }
    private fun btcColumns(value:Brti?,now:Long):String = if(value==null)csv(null,null,null,"MISSING") else
        csv(value.price.toPlainString(),value.source,value.received,if(now-value.source in -2000L..3000L)"FRESH" else "STALE")
    private fun second(now:Long,type:String="SECOND"):String{
        val m=currentMarket;val p=policy;val frame=lastQuote?.takeIf{it.ticker==m.ticker}
        val q=frame?.sample?.quote
        val left=m.close?.minus(now)
        val age=frame?.let{now-it.at}
        // Dead-zone era: no 85c match / 87c required price any more.
        val status=when{m.ticker==null->"NO_MARKET";q==null->"NO_QUOTE";age==null||age !in 0L..6000L->"STALE_QUOTE";left==null||left !in 1L..900_000L->"OUTSIDE_ENTRY_WINDOW";else->"QUOTE_OK"}
        return csv(type,now,m.ticker,m.close,frame?.connection,frame?.seq,frame?.exchangeAt,frame?.receivedAt,
            price(q?.ask("YES")),price(q?.ask("NO")),price(q?.bid("YES")),price(q?.bid("NO")),null,null,p.stake,null,status,p.reason)+","+btcColumns(lastBrti,now)
    }
    private fun offer(row:Row){
        if(!running||failed)return
        // Capture BTC as of the row: EVENT/DECISION/SNAPSHOT rows used to
        // always read btc_state=MISSING even with a fresh index.
        val stamped=row.copy(btc=row.btc?:lastBrti,at=if(row.at!=0L)row.at else KalshiServerClock.nowMs())
        if(!queue.offer(stamped))dropped.incrementAndGet()
    }
    fun snapshot(ticker:String,close:Long,yes:BigDecimal?,no:BigDecimal?,reason:String,observed:Long?=null){
        val (yesC,noC)=asksCents(yes,no)
        offer(Row(csv("SNAPSHOT",KalshiServerClock.nowMs(),ticker,close,null,null,observed,null,
            price(yesC),price(noC),price(noC?.let{BigDecimal(100)-it}),price(yesC?.let{BigDecimal(100)-it}),
            null,null,null,null,reason,null)))
    }
    fun window(ticker:String,close:Long){
        offer(Row(csv("WINDOW",KalshiServerClock.nowMs(),ticker,close,null,null,null,null,null,null,null,null,null,null,null,null,"SUBSCRIBE",null),close=close,expectedTicker=ticker))
    }
    fun quote(frame:KalshiPatternStream.Frame,close:Long){
        // No raw QUOTE row per orderbook update: that was ~945 rows/sec,
        // 743MB in an hour. The 250ms SAMPLE_250MS + 1s SECOND rows (from
        // lastQuote) and EVENT/BRTI/WINDOW rows are the audit trail; the
        // final-minute price-path summary is aggregated in memory here.
        // A delayed frame from a replaced stream must not overwrite a
        // newer quote (rotation race); a new market always replaces.
        val previous=lastQuote
        if(previous==null||previous.ticker!=frame.ticker||frame.at>=previous.at)lastQuote=frame
        // Frames arriving >3s after close would recreate a finished
        // minute summary as a duplicate fragment; aggregation is over.
        if(frame.at in close-60_000L until close&&KalshiServerClock.nowMs()<=close+3000L){
            val start=close-60_000L
            synchronized(minuteLock){minutes.getOrPut(frame.ticker to start){Minute(frame.ticker,close,start)}.add(frame)}
        }
    }
    fun decision(frame:KalshiPatternStream.Frame,side:String?,anchor:BigDecimal?,stake:Long?,cost:Long?,reason:String){
        offer(Row(csv("DECISION",KalshiServerClock.nowMs(),frame.ticker,null,frame.connection,frame.seq,null,null,
            null,null,null,null,side,anchor,stake,cost,reason,null)))
    }
    fun event(at:Long,name:String,detail:String){
        // Only whitelisted trading events; avoid generic network messages.
        if(!eventWhitelisted(name))return
        val ticker=Regex("markets?=([A-Za-z0-9-]+)").find(detail)?.groupValues?.get(1)
        // at is the phone-clock ledger time; row time_ms is server-clock
        // (falls back to at before any sync, when nowMs() is phone time).
        offer(Row(csv("EVENT",KalshiServerClock.nowMs(),ticker,null,null,null,null,null,null,null,null,null,null,null,null,null,name,detail)))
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
        fun finishMinutes(now:Long,all:Boolean=false){
            val done=synchronized(minuteLock){
                val ready=minutes.entries.filter{all||now>=it.value.start+60_000L+3000L}
                ready.forEach{minutes.remove(it.key)};ready.map{it.value}
            }
            done.forEach{notice("PATTERN_PRICE_PATH",it.summary())}
        }
        try{
            directoryCheck()
            file.bufferedWriter(Charsets.UTF_8).use{writer->
                synchronized(fileLock){writer.appendLine(HEADER);writer.flush()}
                var lastSecond=-1L
                var lastSlot=-1L
                var lastSlotTicker:String?=null
                while(running||queue.isNotEmpty()){
                    // Wake on each quarter-second boundary even when no quote changes.
                    val before=KalshiServerClock.nowMs()
                    val first=queue.poll(250L-Math.floorMod(before,250L),TimeUnit.MILLISECONDS)
                    val batch=ArrayList<Row>(512)
                    if(first!=null){batch.add(first);queue.drainTo(batch,511)}
                    val lost=dropped.getAndSet(0)
                    synchronized(fileLock){
                        if(lost>0)writer.appendLine(csv("GAP",KalshiServerClock.nowMs(),null,null,null,null,null,null,null,null,null,null,null,null,null,null,"TRACE_QUEUE_OVERFLOW","dropped=$lost")+","+btcColumns(lastBrti,KalshiServerClock.nowMs()))
                        for(row in batch)writer.appendLine(row.line+","+btcColumns(row.btc,if(row.at!=0L)row.at else KalshiServerClock.nowMs()))
                        val now=KalshiServerClock.nowMs()
                        if(running&&now/1000L!=lastSecond){lastSecond=now/1000L;writer.appendLine(second(now))}
                        val m=currentMarket
                        val slot=now/250L
                        if(running&&slot!=lastSlot){
                            val left=m.close?.minus(now)
                            if(m.ticker!=null&&left!=null&&left in 1L..900_000L){
                                if(lastSlot>=0L&&lastSlotTicker==m.ticker&&slot>lastSlot+1L){
                                    writer.appendLine(csv("GAP",now,m.ticker,m.close,null,null,null,null,null,null,null,null,null,null,null,null,"SAMPLE_250MS_GAP","missedSlots=${slot-lastSlot-1L}")+","+btcColumns(lastBrti,now))
                                }
                                // Timestamp the real sample, not an invented historical tick.
                                writer.appendLine(second(now,"SAMPLE_250MS"))
                                lastSlotTicker=m.ticker
                            }else lastSlotTicker=null
                            lastSlot=slot
                        }
                        writer.flush()
                    }
                    if(lost>0)notice("PATTERN_TRACE_GAP","Recorder queue overflow; $lost rows lost")
                    for(row in batch){
                        row.expectedTicker?.let{ticker->
                            val start=row.close-60_000L
                            synchronized(minuteLock){minutes.getOrPut(ticker to start){Minute(ticker,row.close,start)}}
                        }
                    }
                    finishMinutes(KalshiServerClock.nowMs())
                }
                finishMinutes(KalshiServerClock.nowMs(),true)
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
