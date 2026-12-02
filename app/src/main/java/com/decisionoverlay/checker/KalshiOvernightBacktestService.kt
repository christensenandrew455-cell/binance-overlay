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
        private const val REPORT="kalshi-six-coin-matched-settlement-100-days-v2.txt"
        private val busy=AtomicBoolean(false)
        fun running()=busy.get()
        fun progress(context:Context):String =
            context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("progress","Ready").orEmpty()
        fun result(context:Context):String? =
            runCatching{File(context.filesDir,REPORT).takeIf{it.exists()}?.readText(Charsets.UTF_8)}.getOrNull()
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
            .setContentTitle("Kalshi six-coin research")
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
        val ledger=KalshiPhoneLedger(this)
        try{
            wake=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Kalshi:OvernightBacktest")
                .apply{setReferenceCounted(false);acquire(6*60*60*1000L)}
        }catch(_:Exception){wake=null}
        Thread({
            var finalStatus="Backtest interrupted; open the app to run again."
            try{
                check(KalshiHistoryAuth.hasSession()){"HISTORY_AUTH_REQUIRED"}
                val report=if(ledger.status().active) "PARTIAL COVERAGE: Backtest stopped: live trader is active."
                    else KalshiSixCoinResearch.run(File(filesDir,"kalshi-six-coin-history-v1"),{cancelled.get()||ledger.status().active}){text->
                        setProgress(this,text)
                        runCatching{manager.notify(NOTIFICATION,note(text,true))}
                    }
                if(!cancelled.get()){
                    val tmp=File(filesDir,REPORT+".tmp")
                    tmp.writeText(report,Charsets.UTF_8)
                    if(!tmp.renameTo(File(filesDir,REPORT)))error("Could not save report")
                    finalStatus=if(report.contains("PARTIAL COVERAGE")) "Partial report saved; some historical data is missing." else "100-day matched Kalshi settlement report saved. Open the app and tap BACKTEST, then DOWNLOAD."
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
