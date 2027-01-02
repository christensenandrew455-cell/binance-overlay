package com.decisionoverlay.checker

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-phone Kalshi foreground trader, started after password START.
 * The Kalshi private key remains on the server, never imported to the APK.
 * No orders are submitted until account balance, risk and schedule checks pass.
 */
class KalshiPhoneTradingService : Service() {
    companion object {
        const val ACTION_START = "com.decisionoverlay.checker.TRADER_START"
        const val ACTION_STOP = "com.decisionoverlay.checker.TRADER_STOP"
        const val ACTION_CONNECT = "com.decisionoverlay.checker.TRADER_CONNECT"
        private const val FGS_ID = 4182
        private val workerAlive = AtomicBoolean(false)
        fun isWorkerRunning():Boolean=workerAlive.get()
        data class PositionQuote(val yesBid:BigDecimal,val noBid:BigDecimal,val observedAt:Long,val closeAt:Long)
        private val positionQuotes=HashMap<String,PositionQuote>()
        private var latestMarketCount:Int?=null
        @Synchronized fun recordMarketCount(count:Int){latestMarketCount=count}
        @Synchronized fun monitoredMarketCount():Int?=latestMarketCount
        @Synchronized fun recordPositionQuote(ticker:String,yesBid:BigDecimal,noBid:BigDecimal,observedAt:Long,closeAt:Long){
            positionQuotes.entries.removeAll{it.value.closeAt<=observedAt}
            positionQuotes[ticker]=PositionQuote(yesBid,noBid,observedAt,closeAt)
        }
        @Synchronized fun positionQuote(ticker:String):PositionQuote?=positionQuotes[ticker]
        private var runtimeStart:Long?=null
        private var lastRuntime:Long?=null
        @Synchronized private fun beginRuntime(){
            runtimeStart=SystemClock.elapsedRealtime()
            lastRuntime=null
            positionQuotes.clear()
            latestMarketCount=null
        }
        @Synchronized private fun endRuntime(){
            runtimeStart?.let { lastRuntime=(SystemClock.elapsedRealtime()-it).coerceAtLeast(0L) }
            runtimeStart=null
            positionQuotes.clear()
            latestMarketCount=null
        }
        @Synchronized fun runtimeMillis():Long? =
            runtimeStart?.let { (SystemClock.elapsedRealtime()-it).coerceAtLeast(0L) } ?: lastRuntime
    }

    private val stopped = AtomicBoolean(false)
    // Run generation: a winding-down worker must never tear down (session,
    // wake lock, foreground, service) a newer run that started after it.
    private val runGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var patternWorker:KalshiPatternLiveWorker?=null
    @Volatile private var workerThread:Thread?=null
    @Volatile private var cpuLock:PowerManager.WakeLock?=null
    private lateinit var ledger: KalshiPhoneLedger
    private lateinit var api: KalshiPhoneApi

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ledger = KalshiPhoneLedger(this)
        api = KalshiPhoneApi(this)
        // Arm the 7 PM ET daily summary; also catch up a missed summary
        // (e.g. app was force-stopped at 19:05) once per ET day.
        TradingNotifications.scheduleDailySummary(this)
        runCatching { TradingNotifications.maybeShowDailySummary(this,ledger) }
    }

    private fun preparingNotification(): Notification {
        // activeNotification creates notification channels; this is replaced
        // before displaying ACTIVE and is not a trading confirmation.
        TradingNotifications.activeNotification(this)
        return NotificationCompat.Builder(this, "kalshi_trading_running")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Kalshi connection check")
            .setContentText("Checking the signed account balance")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true).build()
    }

    private fun foreground(note: Notification) {
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(FGS_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(FGS_ID,note)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            null -> {
                // Never resume trading after OS/process restart without user pressing Start.
                stopped.set(true)
                runGeneration.incrementAndGet()
                patternWorker?.cancelManagedConnection()
                workerThread?.interrupt()
                if(::api.isInitialized)api.clearSession()
                cpuLock?.let{lock->if(lock.isHeld)lock.release()};cpuLock=null
                endRuntime()
                ledger.stop("RESTART_REQUIRES_START")
                ledger.resetSessionSelectionIfFlat()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                // STOP = complete stop immediately, no matter what: no new
                // orders, no retries/backoff, worker/stream/recorder/wake
                // lock/session/service all end. An open position is left
                // open to settle on Kalshi; its ledger record is kept.
                stopped.set(true)
                if(::api.isInitialized)api.disarmServerAsync() // tell autonomous server arms STOP, not wifi loss
                patternWorker?.cancelManagedConnection()
                ledger.stop()
                ledger.logStopLeftOpen()
                ledger.log("STOP_REQUESTED","Complete stop: worker, streams, recorder, wake lock and session ending now; no further orders or retries.")
                workerThread?.interrupt()
                api.clearSession()
                cpuLock?.let{lock->if(lock.isHeld)lock.release()};cpuLock=null
                endRuntime()
                stopForeground(STOP_FOREGROUND_REMOVE)
                // No "Stopped by you" notification: Andrew pressed STOP, he
                // knows. Only the critical left-open-position warning stays.
                if(ledger.hasUnresolvedPattern())TradingNotifications.showPositionWarning(this,
                    "Trader stopped completely with a position left open. It settles on Kalshi on its own; check it there.")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONNECT, ACTION_START -> {
                if (workerAlive.getAndSet(true)) {
                    // Already running (or still stopping): never spawn a
                    // second worker, but startForegroundService still
                    // requires foreground() promptly or Android kills us.
                    foreground(if(ledger.status().active)
                        TradingNotifications.activeNotification(this)
                        else preparingNotification())
                    ledger.log("START_IGNORED","worker already running or stopping; press START again once it has fully stopped")
                    return START_NOT_STICKY
                }
                stopped.set(false)
                val generation=runGeneration.incrementAndGet()
                foreground(preparingNotification())
                val command = intent?.action
                workerThread=Thread({
                    var connectionStage = "KALSHI_BALANCE"
                    var cpuLock:PowerManager.WakeLock?=null
                    try {
                        // Validate real Kalshi connectivity before activating trading.
                        // STOP during any of these calls ends startup at the
                        // next check: no further API calls, no status writes
                        // overwriting the user's stop.
                        val funds = api.balance()
                        if(stopped.get())return@Thread
                        ledger.connectionVerified(funds)
                        if(command==ACTION_CONNECT) return@Thread
                        if(command==ACTION_START) {
                            if(stopped.get())return@Thread
                            if(!api.hasSession()) {
                                ledger.connectionFailed("TRADING_PASSWORD_REQUIRED")
                                return@Thread
                            }
                            val liveEnabled=api.patternLiveEnabled()
                            if(stopped.get())return@Thread
                            if(!liveEnabled) {
                                ledger.connectionFailed("LIVE_PATTERN_EXECUTION_NOT_READY")
                                return@Thread
                            }
                            // A resumable same-market claim (STOP ->
                            // START, exchange-reviewed in the dashboard)
                            // restarts in the current market; anything
                            // else unresolved still reviews first.
                            if((ledger.hasUnresolvedPattern()&&!ledger.restartResumableOnly())||ledger.pending().isNotEmpty()||ledger.hasUncertainOrders()){
                                ledger.forceStop("UNRESOLVED_POSITION_REVIEW")
                                return@Thread
                            }
                            if(stopped.get())return@Thread
                            val started = ledger.activate(funds)
                            if(started!="ACTIVE") {
                                ledger.log("START_REJECTED",started)
                                return@Thread
                            }
                        }
                        if(ledger.hasUncertainOrders()) {
                            ledger.forceStop("UNKNOWN_ORDER: review Kalshi executions")
                            TradingNotifications.showStopped(this,
                                "Previous order status is uncertain. Review before restarting.")
                            return@Thread
                        }
                        if(!ledger.status().active) return@Thread
                        if(stopped.get())return@Thread
                        connectionStage="TRADING_WAKE_LOCK"
                        val power=getSystemService(POWER_SERVICE) as PowerManager
                        val lock=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"KalshiTrader:LiveMonitor")
                        lock.setReferenceCounted(false)
                        cpuLock=lock;this.cpuLock=lock
                        // Timeout is a leak backstop only (session is 8h);
                        // STOP/finally release it long before this.
                        lock.acquire(9L*3600_000L)
                        ledger.log("WAKE_LOCK","CPU monitoring lock acquired")
                        if(stopped.get())return@Thread
                        foreground(TradingNotifications.activeNotification(this))
                        ledger.log("WORKER","Filtered leave-10 BTC worker started; mode=${if(ledger.isCustomMode())"CUSTOM_TEST percent=${ledger.selectedPercent()}" else "FULL percent=${ledger.selectedPercent()}"} stakeCents=${ledger.dailyStake()}; $2000/day cutoff firstDay=${ledger.isFirstDay()}")
                        beginRuntime()
                        val liveWorker=KalshiPatternLiveWorker(api,ledger,{stopped.get()},
                            {reason->TradingNotifications.showPositionWarning(this,reason)},
                            {reason->TradingNotifications.showNoTrades(this,reason)},
                            {title,text->TradingNotifications.showAlert(this,title,text)}) { ticker,_,closeMs ->
                            // One notification per market at market end:
                            // aggregate net (all cycles/fees), zero = silent.
                            TradingNotifications.showMarketNet(this,ledger,ticker,closeMs)
                        }
                        patternWorker=liveWorker
                        if(!stopped.get())liveWorker.run()
                    } catch(ex: Exception) {
                        val message=ex.message.orEmpty().uppercase()
                        val reason=when {
                            "VERCEL_SERVER_UPDATE_PENDING" in message -> "VERCEL_SERVER_UPDATE_PENDING"
                            ex is java.net.UnknownHostException -> "PHONE_DNS_ERROR"
                            ex is javax.net.ssl.SSLException -> "PHONE_TLS_ERROR"
                            ex is java.net.SocketTimeoutException ||
                                ex is java.io.InterruptedIOException -> "PHONE_NETWORK_TIMEOUT"
                            "HTTP_503_KALSHI_PRIVATE_KEY_FORMAT_INVALID" in message ->
                                "KALSHI_PRIVATE_KEY_FORMAT_ERROR"
                            "HTTP_503_KALSHI_NOT_CONFIGURED" in message ->
                                "KALSHI_API_CREDENTIALS_MISSING"
                            "HTTP_502_KALSHI_UPSTREAM_HTTP_401" in message ->
                                "KALSHI_API_KEY_REJECTED"
                            "HTTP_502_KALSHI_UPSTREAM_HTTP_403" in message ->
                                "KALSHI_ACCOUNT_ACCESS_DENIED"
                            "RATE_LIMITED" in message ||
                                "UPSTREAM_HTTP_429" in message ->
                                "KALSHI_RATE_LIMITED"
                            "HTTP_503_KALSHI_BALANCE_RESPONSE_INVALID" in message ->
                                "KALSHI_BALANCE_RESPONSE_INVALID"
                            "HTTP_502" in message -> "KALSHI_API_SERVER_ERROR"
                            "HTTP_503" in message -> "VERCEL_SERVICE_UNAVAILABLE"
                            "HTTP_404" in message -> "VERCEL_API_NOT_FOUND"
                            "HTTP_401" in message -> "VERCEL_AUTH_REJECTED"
                            "HTTP_403" in message -> "VERCEL_ACCESS_DENIED"
                            "HTTP_500" in message -> "VERCEL_INTERNAL_ERROR"
                            "NON_JSON_RESPONSE" in message -> "VERCEL_NON_JSON_RESPONSE"
                            "SERVER_JSON_INVALID" in message -> "VERCEL_INVALID_RESPONSE"
                            else -> connectionStage+"_ERROR_"+ex.javaClass.simpleName.uppercase()
                                .take(40)
                        }
                        // A failure surfacing after STOP must not overwrite
                        // the user's stop status.
                        if(!stopped.get())ledger.connectionFailed(reason)
                        else ledger.log("WORKER_ERROR_AFTER_STOP",reason)
                    } finally {
                        cpuLock?.let { lock -> if(lock.isHeld)lock.release() }
                        // Own-run resources always end here; a newer run
                        // cannot exist yet because workerAlive only clears
                        // below. Shared-state teardown is generation-guarded
                        // so a superseded worker cannot clear a newer
                        // session/selection or remove its notification.
                        endRuntime()
                        if(generation==runGeneration.get()){
                            if(this.cpuLock===cpuLock)this.cpuLock=null
                            workerThread=null
                            patternWorker=null
                            if(ledger.hasUnresolvedPattern())TradingNotifications.showPositionWarning(this,
                                "Worker ended with unresolved exposure. Check and manage it directly in Kalshi.")
                            // Every worker end (STOP, error, expiry) forgets
                            // custom/percent: next START asks fresh, 5%
                            // pre-selected. Unresolved position record and
                            // its balance are kept by the reset itself.
                            if(command==ACTION_START||stopped.get()){
                                ledger.resetSessionSelectionIfFlat()
                                api.clearSession()
                            }
                            if (ledger.status().active) {
                                ledger.connectionFailed("TRADING_WORKER_STOPPED")
                            }
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        }
                        workerAlive.set(false)
                        // stopSelf(startId) is a no-op if a newer start
                        // command has superseded this run.
                        stopSelf(startId)
                    }
                },"KalshiForegroundTrader").also{it.start()}
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        stopped.set(true)
        runGeneration.incrementAndGet()
        patternWorker?.cancelManagedConnection()
        workerThread?.interrupt()
        if(::api.isInitialized)api.clearSession()
        cpuLock?.let{lock->if(lock.isHeld)lock.release()};cpuLock=null
        endRuntime()
        // If Android destroyed us mid-session, deactivate so an orphaned
        // worker thread cannot keep trading; a normal STOP already set
        // active=0 and its status reason is left untouched.
        if(::ledger.isInitialized&&ledger.status().active){
            ledger.stop("SERVICE_DESTROYED")
            ledger.resetSessionSelectionIfFlat()
        }
        super.onDestroy()
    }
}
