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
        private val busy=AtomicBoolean(false)
        fun running()=busy.get()
        fun progress(context:Context):String =
            context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("progress","Ready").orEmpty()
        fun exportFile(context:Context):File? = File(context.filesDir,EXPORT).takeIf{it.isFile}
        fun result(context:Context):String? = if(exportFile(context)==null)null else
            runCatching{File(context.filesDir,REPORT).takeIf{it.exists()}?.readText(Charsets.UTF_8)}.getOrNull() ?: "Raw Kalshi CSV saved. Tap DOWNLOAD."
        private fun setProgress(context:Context,text:String){
            context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString("progress",text).apply()
        }
    }
    private val cancelled=AtomicBoolean(false)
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
            .setContentTitle("Kalshi 100-day validation")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setOnlyAlertOnce(true)
            .setOngoing(ongoing).setAutoCancel(!ongoing)
            .setProgress(0,0,ongoing).build()
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        if(!busy.compareAndSet(false,true))return START_NOT_STICKY
        cancelled.set(false)
        if(Build.VERSION.SDK_INT>=26)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"Kalshi historical backtest",NotificationManager.IMPORTANCE_LOW))
        val initial=note("Preparing historical data…",true)
        if(Build.VERSION.SDK_INT>=34)startForeground(NOTIFICATION,initial,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION,initial)
        setProgress(this,"Preparing historical data…")
        File(filesDir,REPORT).delete()
        File(filesDir,EXPORT).delete()
        val ledger=KalshiPhoneLedger(this)
        try{
            wake=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Kalshi:OvernightBacktest")
                .apply{setReferenceCounted(false);acquire(6*60*60*1000L)}
        }catch(_:Exception){wake=null}
        Thread({
            var finalStatus="Backtest interrupted; open the app to run again."
            try{
                if(ledger.status().active)error("Live trader is active")
                val exportTmp=File(filesDir,EXPORT+".tmp")
                val report=KalshiRawHistoryExport.runValidation(File(filesDir,"kalshi-ten-day-quote-history-v1"),exportTmp,{cancelled.get()||ledger.status().active}){text->
                        setProgress(this,text)
                        runCatching{manager.notify(NOTIFICATION,note(text,true))}
                    }
                if(!cancelled.get()){
                    val tmp=File(filesDir,REPORT+".tmp")
                    tmp.writeText(report,Charsets.UTF_8)
                    if(!tmp.renameTo(File(filesDir,REPORT)))error("Could not save summary")
                    if(!exportTmp.renameTo(File(filesDir,EXPORT)))error("Could not save CSV")
                    finalStatus=if(report.contains("PARTIAL COVERAGE")) "Partial CSV saved; tap BACKTEST, then DOWNLOAD." else "Kalshi 100-day validation report saved. Open the app and tap BACKTEST, then DOWNLOAD."
                }
            }catch(e:Exception){
                finalStatus="Backtest stopped: "+(e.message?.take(120)?:e.javaClass.simpleName)
            }finally{
                KalshiHistoryAuth.clear()
                setProgress(this,finalStatus)
                runCatching{ledger.close()}
                runCatching{wake?.let{if(it.isHeld)it.release()}}
                wake=null
                busy.set(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                if(!cancelled.get())runCatching{manager.notify(NOTIFICATION,note(finalStatus,false))}
                stopSelf(startId)
            }
        },"KalshiOvernightHistory").start()
        return START_NOT_STICKY
    }
    override fun onDestroy(){
        cancelled.set(true)
        runCatching{wake?.let{if(it.isHeld)it.release()}}
        super.onDestroy()
    }
}
