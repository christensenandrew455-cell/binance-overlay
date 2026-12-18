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
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** User-initiated read-only history scan, independent of the dashboard lifecycle. */
class KalshiOvernightBacktestService:Service(){
    companion object {
        private const val CHANNEL="kalshi_overnight_backtest"
        private const val NOTIFICATION=4191
        private const val PREFS="overnight_backtest"
        private const val REPORT="kalshi-four-coin-100-day-validation-v1-summary.txt"
        private const val EXPORT="kalshi-four-coin-100-day-validation-v1.csv"
        private val lock=Any()
        @Volatile private var active:AtomicBoolean?=null
        @Volatile private var recentMode=false
        @Volatile private var flowMode=false
        @Volatile private var tickMode=false
        fun runningTicks()=running()&&tickMode
        fun tickFile(context:Context):File?=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("tick_file",null)?.let{File(context.filesDir,it)}?.takeIf{it.isFile}
        fun brtiFile(context:Context):File? {
            val prefs=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
            val name=prefs.getString("second_directory",null)?:return null
            val first=prefs.getLong("brti_first",0L)
            val last=prefs.getLong("brti_last",0L)
            if(name!="kalshi-brti-20261126-20261205"||last-first!=KalshiIndexVolumeHistory.BTC_DAYS*KalshiIndexVolumeHistory.DAY_SECONDS)return null
            return KalshiIndexVolumeHistory.btcCombinedFile(File(context.filesDir,name),first,last)
                .takeIf{it.isFile&&it.length()>KalshiIndexVolumeHistory.BTC_SECOND_HEADER.length+1L}
        }
        fun secondFiles(context:Context):List<File> {
            val prefs=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
            val name=prefs.getString("second_directory",null)?:return emptyList()
            return if(name=="kalshi-brti-20261126-20261205")listOfNotNull(brtiFile(context))
                else KalshiTickHistory.secondFiles(File(context.filesDir,name))
        }
        fun brtiRangeLabel(context:Context):String {
            val prefs=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
            val first=prefs.getLong("brti_first",0L);val last=prefs.getLong("brti_last",0L)
            return if(last-first==KalshiIndexVolumeHistory.BTC_DAYS*KalshiIndexVolumeHistory.DAY_SECONDS)
                KalshiIndexVolumeHistory.btcDateRange(first,last)
            else "Most recent 100 complete UTC days"
        }
        fun tickProgress(context:Context)=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("tick_progress","Ready to collect raw executed trades").orEmpty()
        fun runningFlow()=running()&&flowMode
        fun running()=active!=null
        fun runningRecent()=running()&&recentMode
        fun cancel()=synchronized(lock){active?.set(true)}
        fun launch(context:Context,series:String?,first:Long,last:Long,research:Boolean=false){
            synchronized(lock){
                if(active!=null)return
                check(!KalshiPhoneTradingService.isWorkerRunning()){"Live trader is still stopping. Try again after it stops."}
                active=AtomicBoolean(false)
                tickMode=KalshiTickHistory.isSelector(series)
                setProgress(context,"Starting backtest service…")
                recentMode=series==KalshiRecentBacktest.SELECTOR
                flowMode=series==KalshiIndexVolumeHistory.SELECTOR
                try {
                    val intent=Intent(context,KalshiOvernightBacktestService::class.java)
                        .putExtra("series",series).putExtra("first",first).putExtra("last",last).putExtra("research",research)
                    ContextCompat.startForegroundService(context,intent)
                } catch(e:Exception){active=null;setProgress(context,"Backtest could not start: "+e.javaClass.simpleName);throw e}
            }
        }
        fun progress(context:Context):String =
            context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("progress","Ready").orEmpty()
        private fun slot(context:Context,recent:Boolean=false,flow:Boolean=false)=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString(if(flow)"flow_slot" else if(recent)"recent_slot" else "slot",null)
        private fun csv(context:Context,slot:String?)=File(context.filesDir,slot?.let{"history-$it.csv"}?:EXPORT)
        private fun summary(context:Context,slot:String?)=File(context.filesDir,slot?.let{"history-$it.txt"}?:REPORT)
        private fun results(context:Context,slot:String?)=File(context.filesDir,slot?.let{"history-results-$it.csv"}?:"history-results.csv")
        fun exportFile(context:Context,recent:Boolean=false,flow:Boolean=false):File? = if((recent||flow)&&slot(context,recent,flow)==null)null else csv(context,slot(context,recent,flow)).takeIf{it.isFile}
        fun resultsFile(context:Context):File?=results(context,slot(context)).takeIf{it.isFile}
        fun result(context:Context,recent:Boolean=false,flow:Boolean=false):String? = if(exportFile(context,recent,flow)==null)null else
            runCatching{summary(context,slot(context,recent,flow)).takeIf{it.exists()}?.readText(Charsets.UTF_8)}.getOrNull() ?: "Raw Kalshi CSV saved. Tap DOWNLOAD."
        private fun setProgress(context:Context,text:String){
            context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString("progress",text).apply {
                if(tickMode)putString("tick_progress",text)
            }.apply()
        }
    }
    private var worker:AtomicBoolean?=null
    private var wake:PowerManager.WakeLock?=null
    private val manager by lazy {getSystemService(NotificationManager::class.java)}
    override fun onBind(intent:Intent?):IBinder?=null
    private fun note(text:String,ongoing:Boolean):Notification{
        val open=PendingIntent.getActivity(this,4191,
            Intent(this,KalshiTradingDashboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this,CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Kalshi historical export")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setOnlyAlertOnce(true)
            .setOngoing(ongoing).setAutoCancel(!ongoing)
            .setProgress(0,0,ongoing).build()
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        val cancelled=active
        if(intent==null || cancelled==null){stopSelf(startId);return START_NOT_STICKY}
        if(worker===cancelled)return START_NOT_STICKY
        worker=cancelled
        val series=intent.getStringExtra("series")
        val first=intent.getLongExtra("first",0)
        val last=intent.getLongExtra("last",0)
        val research=intent.getBooleanExtra("research",false)
        if(Build.VERSION.SDK_INT>=26)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"Kalshi historical backtest",NotificationManager.IMPORTANCE_LOW))
        val initial=note("Preparing historical data…",true)
        if(Build.VERSION.SDK_INT>=34)startForeground(NOTIFICATION,initial,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION,initial)
        setProgress(this,"Preparing historical data…")

        val ledger=KalshiPhoneLedger(this)
        try{
            wake=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Kalshi:OvernightBacktest")
                .apply{setReferenceCounted(false);acquire(12*60*60*1000L)} // bounded: never hold forever if the worker wedges
        }catch(_:Exception){wake=null}
        Thread({
            var phase="initialization"
            var finalStatus="Backtest did not complete during $phase"
            val recent=series==KalshiRecentBacktest.SELECTOR
            val flow=series==KalshiIndexVolumeHistory.SELECTOR
            val ticks=KalshiTickHistory.isSelector(series)
            val fastTicks=series==KalshiTickHistory.FAST_SELECTOR
            val previous=slot(this,recent,flow)
            val prefix=if(ticks)"ticks-unused-" else if(flow)"flow-" else if(recent)"recent-" else ""
            val next=prefix+if(previous==prefix+"a")"b" else "a"
            val exportTmp=csv(this,next)
            val reportTmp=summary(this,next)
            val resultsTmp=results(this,next)
            resultsTmp.delete()
            var published=false
            try{
                if(ledger.status().active||KalshiPhoneTradingService.isWorkerRunning())error("Live trader is active")
                if(cancelled.get())error("BACKTEST_CANCELLED")
                if(series==KalshiIndexVolumeHistory.BTC_SECOND_SELECTOR){
                    // Reuse the existing BRTI cache directory (legacy internal name)
                    // so the previous ten-day export is not downloaded again.
                    val name="kalshi-brti-20261126-20261205"
                    val directory=File(filesDir,name)
                    check(directory.isDirectory||directory.mkdirs()){"Cannot create index directory"}
                    check(getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString("second_directory",name)
                        .putLong("brti_first",first).putLong("brti_last",last).commit()){"Cannot save index directory"}
                    phase="BRTI hourly index download"
                    finalStatus=KalshiIndexVolumeHistory.exportBtcSeconds(first,last,directory,{cancelled.get()||KalshiPhoneTradingService.isWorkerRunning()||ledger.status().active}){text->
                        setProgress(this,text)
                        runCatching{manager.notify(NOTIFICATION,note(text,true))}
                    }
                    published=true
                    return@Thread
                }
                if(series==KalshiStrategy92Audit.SELECTOR){
                    val name="kalshi-btc-6m-audit-"+first+"-"+last
                    val directory=File(filesDir,name)
                    check(directory.isDirectory||directory.mkdirs()){"Cannot create audit directory"}
                    check(getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString("second_directory",name).commit()){"Cannot save audit directory"}
                    phase="Strategy #92 final-six-minute trade audit"
                    finalStatus=KalshiTickHistory.exportStrategy92(first,last,directory,{cancelled.get()||KalshiPhoneTradingService.isWorkerRunning()||ledger.status().active}){text->
                        setProgress(this,text)
                        runCatching{manager.notify(NOTIFICATION,note(text.lineSequence().take(3).joinToString("\n"),true))}
                    }
                    published=true
                    return@Thread
                }
                if(series==KalshiTickHistory.SECOND_SELECTOR || series==KalshiTickHistory.BTC_100_DAY_SECOND_SELECTOR){
                    val btcOnly=series==KalshiTickHistory.BTC_100_DAY_SECOND_SELECTOR
                    val name=(if(btcOnly)"kalshi-btc-100day-seconds-" else "kalshi-seconds-")+first+"-"+last
                    val directory=File(filesDir,name)
                    check(directory.isDirectory||directory.mkdirs()){"Cannot create export directory"}
                    check(getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString("second_directory",name).commit()){"Cannot save export directory"}
                    phase="one-second trade download"
                    finalStatus=KalshiTickHistory.exportSeconds(first,last,directory,{cancelled.get()||KalshiPhoneTradingService.isWorkerRunning()},btcOnly=btcOnly){text->
                        if(ledger.status().active)cancelled.set(true)
                        setProgress(this,text)
                        runCatching{manager.notify(NOTIFICATION,note(text,true))}
                    }
                    published=true
                    return@Thread
                }
                if(ticks){
                    val prefs=getSharedPreferences(PREFS,Context.MODE_PRIVATE)
                    val key=if(fastTicks)"fast_tick_file" else "raw_tick_file"
                    val legacy=prefs.getString("tick_file",null)?.takeIf{!fastTicks&&it.startsWith("kalshi-ticks-")&&!it.startsWith("kalshi-ticks-fast-")}
                    val previousName=prefs.getString(key,null)?:legacy
                    val oldFile=previousName?.let{File(filesDir,it)}?.takeIf{it.isFile}
                    val oldRangeMatches=if(prefs.contains(key+"_first"))prefs.getLong(key+"_first",0)==first&&prefs.getLong(key+"_last",0)==last else runCatching{
                        val timestamp=oldFile?.nameWithoutExtension?.substringAfterLast("-")?.toLongOrNull()?:error("No prior date")
                        val old=BtcRawHistory.closes(java.time.Instant.ofEpochMilli(timestamp))
                        old.first==first&&old.last==last
                    }.getOrDefault(false)
                    val file=oldFile?.takeIf{oldRangeMatches}?:File(filesDir,(if(fastTicks)"kalshi-ticks-fast-" else "kalshi-ticks-")+System.currentTimeMillis()+".csv")
                    val edit=prefs.edit()
                    if(legacy!=null&&!prefs.contains("raw_tick_file"))edit.putString("raw_tick_file",legacy)
                    edit.putString(key,file.name).putLong(key+"_first",first).putLong(key+"_last",last).putString("tick_file",file.name).commit()
                    phase="tick trade download"
                    finalStatus=KalshiTickHistory.export(first,last,file,{cancelled.get()||KalshiPhoneTradingService.isWorkerRunning()},fast=fastTicks){text->
                        if(ledger.status().active)cancelled.set(true)
                        setProgress(this,text)
                        runCatching{manager.notify(NOTIFICATION,note(text,true))}
                    }
                    published=true
                    return@Thread
                }
                val startingFunds=if(research)KalshiPhoneApi(this).balance() else null
                phase="history authorization"
                setProgress(this,"Authorizing historical data…")
                KalshiHistoryAuth.authorize()
                phase="historical download"
                val rawReport=KalshiRawHistoryExport().export(series,first,last,exportTmp,{cancelled.get()||ledger.status().active||KalshiPhoneTradingService.isWorkerRunning()},research){text->
                    phase=text.take(160).replace("\n"," / ")
                    setProgress(this,text)
                    runCatching{manager.notify(NOTIFICATION,note(text,true))}
                }
                val report=if(research){
                    val funds=checkNotNull(startingFunds)
                    setProgress(this,"Simulating four candidate strategies…")
                    KalshiCandidateBacktest.report(exportTmp,resultsTmp,first,last,funds.equityCents,funds.cashCents){
                        cancelled.get()||ledger.status().active
                    }+"\n\nHistory coverage\n"+rawReport
                }else rawReport
                synchronized(lock){
                    phase="saving export"
                    if(cancelled.get()||ledger.status().active||KalshiPhoneTradingService.isWorkerRunning())error("BACKTEST_CANCELLED")
                    reportTmp.writeText(report,Charsets.UTF_8)
                    if(!getSharedPreferences(PREFS,MODE_PRIVATE).edit().putString(if(flow)"flow_slot" else if(recent)"recent_slot" else "slot",next).commit())
                        error("Could not save export")
                    published=true
                    if((!recent&&!flow)||previous!=null){
                        csv(this,previous).delete()
                        summary(this,previous).delete()
                        results(this,previous).delete()
                    }
                    finalStatus="CSV saved. Open BACKTEST to download."
                }
             }catch(e:Exception){
                finalStatus="Backtest stopped: "+e.javaClass.simpleName+" — "+(e.message?.take(160)?:"no detail")+"\nStage: "+phase
            }catch(e:LinkageError){
                finalStatus="Backtest failed: "+e.javaClass.simpleName+" — "+(e.message?.take(160)?:"runtime incompatibility")+"\nStage: "+phase
            }catch(e:OutOfMemoryError){
                finalStatus="Backtest failed: Android memory exhausted\nStage: "+phase
            }finally{
                KalshiHistoryAuth.clear()
                if(flow||series==KalshiIndexVolumeHistory.BTC_SECOND_SELECTOR)KalshiIndexVolumeHistory.clear()
                synchronized(lock){
                    if(!published){
                        exportTmp.delete()
                        reportTmp.delete()
                        resultsTmp.delete()
                        if(cancelled.get())finalStatus=if(ticks)"History export stopped. Saved CSVs preserved." else "Backtest cancelled. Partial export discarded.\nStage: "+phase
                        else if(ticks)finalStatus+="\nPartial CSV preserved if available."
                    }
                    setProgress(this,finalStatus)
                    runCatching{ledger.close()}
                    runCatching{wake?.let{if(it.isHeld)it.release()}}
                    wake=null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    if(!cancelled.get())runCatching{manager.notify(NOTIFICATION,note(finalStatus,false))}
                    stopSelf(startId)
                    active=null
                }
            }
        },"KalshiOvernightHistory").start()
        return START_NOT_STICKY
    }
    override fun onDestroy(){
        worker?.set(true)
        runCatching{wake?.let{if(it.isHeld)it.release()}}
        super.onDestroy()
    }
}
