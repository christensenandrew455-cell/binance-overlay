package com.decisionoverlay.checker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import okhttp3.Call
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** User-started, read-only foreground experiment. No trading credentials or order methods. */
class KalshiMicroExperimentService:Service(){
    companion object {
        private const val CHANNEL="kalshi_micro_research"
        private const val ID=4192
        private const val PREFS="micro_research"
        private val guard=Any()
        private class Run {
            val stop=AtomicBoolean(false)
            val calls=ConcurrentHashMap.newKeySet<Call>()
            fun cancel(){stop.set(true);calls.forEach{it.cancel()}}
        }
        @Volatile private var active:Run?=null
        fun running()=active!=null
        fun cancel(){active?.cancel()}
        fun launch(context:Context)=synchronized(guard){
            if(active!=null||KalshiOvernightBacktestService.running()||KalshiPhoneTradingService.isWorkerRunning())return@synchronized
            val run=Run();active=run
            try{ContextCompat.startForegroundService(context,Intent(context,KalshiMicroExperimentService::class.java))}
            catch(e:Exception){active=null;throw e}
        }
        fun progress(context:Context)=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("progress","Ready").orEmpty()
        fun rawFile(context:Context)=File(context.filesDir,"micro-paper-events.ndjson").takeIf{it.isFile}
        fun reportFile(context:Context)=File(context.filesDir,"micro-paper-report.txt").takeIf{it.isFile}
    }
    private val manager by lazy{getSystemService(NotificationManager::class.java)}
    private var owned:Run?=null
    private var wake:PowerManager.WakeLock?=null
    private val http=OkHttpClient.Builder().connectTimeout(8,TimeUnit.SECONDS).readTimeout(20,TimeUnit.SECONDS)
        .callTimeout(150,TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false).build()
    override fun onBind(intent:Intent?):IBinder?=null
    private fun note(text:String,ongoing:Boolean):Notification{
        val open=PendingIntent.getActivity(this,ID,Intent(this,KalshiTradingDashboardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Kalshi paper experiment").setContentText(text).setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(open)
            .setOngoing(ongoing).setAutoCancel(!ongoing).build()
    }
    private fun status(s:String,ongoing:Boolean=true){
        getSharedPreferences(PREFS,MODE_PRIVATE).edit().putString("progress",s).apply()
        runCatching{manager.notify(ID,note(s,ongoing))}
    }
    private data class Market(val ticker:String,val close:Long)
    private fun find(coin:String,close:Long,run:Run):Market? {
        val path="/markets?series_ticker=KX${coin}15M&limit=100&min_close_ts=${close/1000-1}&max_close_ts=${close/1000+1}"
        val call=http.newCall(KalshiHistoryAuth.request(path))
        run.calls.add(call)
        try{
            if(run.stop.get())call.cancel()
            return call.execute().use{r->
                if(!r.isSuccessful)error("DISCOVERY_HTTP_"+r.code)
                val a=JSONObject(r.body?.string().orEmpty()).getJSONArray("markets")
                (0 until a.length()).map{a.getJSONObject(it)}.mapNotNull{m->
                    val ticker=m.optString("ticker")
                    val c=runCatching{Instant.parse(m.getString("close_time")).toEpochMilli()}.getOrNull()
                    if(c==close&&KalshiPatternCatalog.coinFor(ticker)==coin&&m.optString("status") in setOf("active","open"))
                        Market(ticker,close) else null
                }.singleOrNull()
            }
        }finally{run.calls.remove(call)}
    }
    private fun pause(ms:Long,run:Run,deadline:Long){
        val until=minOf(SystemClock.elapsedRealtime()+ms,deadline)
        while(!run.stop.get()&&SystemClock.elapsedRealtime()<until)Thread.sleep(minOf(250L,(until-SystemClock.elapsedRealtime()).coerceAtLeast(1L)))
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        val run=active
        if(run==null||intent==null){stopSelf(startId);return START_NOT_STICKY}
        if(owned===run)return START_NOT_STICKY
        owned=run
        if(Build.VERSION.SDK_INT>=26)manager.createNotificationChannel(NotificationChannel(CHANNEL,"Paper experiment",NotificationManager.IMPORTANCE_LOW))
        val first=note("Preparing read-only streams…",true)
        if(Build.VERSION.SDK_INT>=34)startForeground(ID,first,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)else startForeground(ID,first)
        wake=runCatching{getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Kalshi:MicroPaper")
            .apply{setReferenceCounted(false);acquire(8*60*60*1000L+60000)}}.getOrNull()
        Thread({execute(run,startId)},"KalshiMicroPaper").start()
        return START_NOT_STICKY
    }
    private fun execute(run:Run,startId:Int){
        val pool=Executors.newFixedThreadPool(9)
        val lock=Any()
        val latest=mutableMapOf<String,JSONObject>()
        val deadline=SystemClock.elapsedRealtime()+8*60*60*1000L
        val raw=File(filesDir,"micro-paper-events.ndjson")
        val report=File(filesDir,"micro-paper-report.txt")
        var writer:java.io.BufferedWriter?=null
        var bytes=0L
        var observations=0L
        var windows=0
        var interrupted=0
        var missing=0
        var reason="8-hour limit reached"
        var engine:KalshiMicroPaper?=null
        val ledger=KalshiPhoneLedger(this)
        fun write(row:JSONObject){
            val line=row.toString()+"\n"
            val n=line.toByteArray(Charsets.UTF_8).size
            // Retain partial output and stop before filling storage.
            if(bytes+n>512L*1024*1024||filesDir.usableSpace<64L*1024*1024){run.stop.set(true);return}
            writer?.write(line);bytes+=n
        }
        fun save(){
            writer?.flush()
            val temp=File(filesDir,"micro-paper-report.tmp")
            temp.writeText("Streams ended: $windows | Interrupted: $interrupted | Missing discoveries: $missing | Book updates: $observations\n"+(engine?.report()?:"No observations")+"\n")
            if(!temp.renameTo(report))error("REPORT_SAVE_FAILED")
        }
        try{
            if(ledger.status().active||KalshiPhoneTradingService.isWorkerRunning()||KalshiOvernightBacktestService.running())error("Stop other modes first")
            KalshiHistoryAuth.authorize()
            writer=raw.bufferedWriter()
            report.delete()
            val model=KalshiMicroPaper{line->write(JSONObject().put("type","paper_event").put("event",line))}
            engine=model
            synchronized(lock){write(JSONObject().put("type","start").put("at",System.currentTimeMillis()).put("mode","PAPER_ONLY"));save()}
            while(!run.stop.get()&&SystemClock.elapsedRealtime()<deadline){
                if(ledger.status().active||KalshiPhoneTradingService.isWorkerRunning()){reason="Other mode active";break}
                if(synchronized(lock){model.finished}){reason="Paper budget exhausted or all price levels paused";break}
                val now=System.currentTimeMillis()
                val close=(now/900000+1)*900000
                val until=close-180000-now
                if(until>0){status("PAPER ONLY · waiting for final two minutes · $windows streams · $observations updates");pause(until,run,deadline)}
                if(run.stop.get()||SystemClock.elapsedRealtime()>=deadline)break
                if(System.currentTimeMillis()>=close-3000){pause((close+1000-System.currentTimeMillis()).coerceAtLeast(1),run,deadline);continue}
                val group=mutableListOf<Market>()
                for(coin in KalshiPatternCatalog.monitoredCoins.sorted()){
                    if(run.stop.get())break
                    try{val found=find(coin,close,run);if(found==null)missing++ else group.add(found)}
                    catch(e:Exception){missing++;synchronized(lock){write(JSONObject().put("type","discovery_failure").put("coin",coin).put("at",System.currentTimeMillis()))}}
                    pause(200,run,deadline)
                }
                if(run.stop.get())break
                pause((close-122000-System.currentTimeMillis()).coerceAtLeast(0),run,deadline)
                if(run.stop.get()||SystemClock.elapsedRealtime()>=deadline)break
                val futures=group.map{m->pool.submit{
                    var call:Call?=null
                    var ending="market_close"
                    try{
                        val c=http.newCall(KalshiHistoryAuth.microStream(m.ticker));call=c;run.calls.add(c)
                        if(run.stop.get())c.cancel()
                        c.execute().use{r->
                            if(!r.isSuccessful)error("STREAM_HTTP_"+r.code)
                            val source=r.body?.source()?:error("EMPTY_STREAM")
                            var seq:Long?=null
                            while(!run.stop.get()&&System.currentTimeMillis()<m.close&&!source.exhausted()){
                                val row=JSONObject(source.readUtf8LineStrict(8192))
                                val received=System.currentTimeMillis()
                                if(row.optString("type")=="heartbeat")continue
                                require(row.optString("type")=="depth"&&row.optString("ticker")==m.ticker){"BAD_STREAM"}
                                val next=row.getLong("seq");require(seq?.let{next==it+1}?:true){"STREAM_GAP"};seq=next
                                val exchange=row.getLong("exchangeAt")
                                fun side(name:String):KalshiMicroPaper.Side{
                                    val s=row.getJSONObject(name)
                                    fun price(k:String)=if(s.isNull(k))null else s.getInt(k).also{require(it in 1..9999)}
                                    val bid=price("bid");val ask=price("ask")
                                    val bs=s.getDouble("bidSize");val az=s.getDouble("askSize")
                                    require(bs.isFinite()&&az.isFinite()&&bs>=0&&az>=0)
                                    return KalshiMicroPaper.Side(bid,ask,bs,az)
                                }
                                val y=side("yes");val n=side("no")
                                require(y.bid==null||n.bid==null||y.bid+n.bid<10000){"CROSSED_BOOK"}
                                synchronized(lock){
                                    if(run.stop.get())return@synchronized
                                    row.put("receivedAt",received).put("closeAt",m.close)
                                    write(row);observations++;latest[m.ticker]=row
                                    model.observe(KalshiMicroPaper.Quote(m.ticker,m.close,received,exchange,y,n))
                                }
                            }
                            if(System.currentTimeMillis()<m.close&&!run.stop.get())ending="early_disconnect"
                        }
                    }catch(e:Exception){ending="stream_interrupted"}
                    finally{
                        call?.let{run.calls.remove(it);it.cancel()}
                        synchronized(lock){latest.remove(m.ticker);model.expire(m.ticker,ending);windows++;if(ending!="market_close"&&System.currentTimeMillis()<m.close)interrupted++
                            write(JSONObject().put("type","stream_end").put("ticker",m.ticker).put("reason",ending).put("at",System.currentTimeMillis()))}
                    }
                }}
                var lastSave=0L
                while(!run.stop.get()&&SystemClock.elapsedRealtime()<deadline&&System.currentTimeMillis()<close&&futures.any{!it.isDone}){
                    val at=System.currentTimeMillis()
                    synchronized(lock){
                        for((ticker,q) in latest)write(JSONObject().put("type","sample_500ms").put("ticker",ticker).put("at",at)
                            .put("ageMs",at-q.getLong("receivedAt")).put("quote",q))
                        if(at-lastSave>=5000){save();lastSave=at}
                    }
                    pause(500,run,deadline)
                }
                run.calls.forEach{it.cancel()}
                futures.forEach{runCatching{it.get(25,TimeUnit.SECONDS)}}
                synchronized(lock){save()}
                status("PAPER ONLY · $windows streams · $observations updates")
                pause((close+1000-System.currentTimeMillis()).coerceAtLeast(1),run,deadline)
            }
            if(run.stop.get())reason="Stopped by user or storage limit"
        }catch(e:Exception){reason="Experiment stopped: "+(e.message?.take(100)?:e.javaClass.simpleName)}
        finally{
            run.cancel();pool.shutdownNow()
            runCatching{pool.awaitTermination(25,TimeUnit.SECONDS)}
            synchronized(lock){if(writer!=null){runCatching{save()};runCatching{writer?.close()}}}
            KalshiHistoryAuth.clear();runCatching{ledger.close()}
            runCatching{wake?.let{if(it.isHeld)it.release()}};wake=null
            status(reason,false);stopForeground(STOP_FOREGROUND_REMOVE);stopSelf(startId)
            synchronized(guard){if(active===run)active=null}
        }
    }
    override fun onDestroy(){owned?.cancel();runCatching{wake?.let{if(it.isHeld)it.release()}};super.onDestroy()}
}
