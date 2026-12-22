package com.decisionoverlay.checker

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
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
        private val ET = ZoneId.of("America/New_York")
        private val ZERO = BigDecimal.ZERO
        private val FIFTY = BigDecimal("0.50")
        private val SIXTY = BigDecimal("0.60")
        private val SEVENTY = BigDecimal("0.70")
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
    private var lastError: String = ""
    private var cachedMarket: KalshiPhoneApi.Market? = null
    private var cachedAt = 0L
    private var lastReconcile = 0L
    private var lastBalance = 0L
    private var rateLimitUntil = 0L
    private var lastInsideHours: Boolean? = null
    private var backingOff = false
    private var trackers = HashMap<String, KalshiObservedQuoteTrigger>()
    @Volatile private var stream:KalshiQuoteStream?=null
    private var streamRetryAt=0L
    private var streamBackoff=3000L
    private var streamReported=false
    private var streamMarketTicker:String?=null
    private data class ReadyOrder(val ticker:String,val count:Int,val budgetCents:Long,val permit:String,val expiresAt:Long)
    @Volatile private var readyOrder:ReadyOrder?=null
    private var lastFundingNotice:String?=null
    private val preparingOrder=AtomicBoolean(false)
    @Volatile private var nextPrepareAt=0L

    // Keep network preparation off the live quote-processing thread.
    private fun prepareAhead(market:KalshiPhoneApi.Market) {
        val now=System.currentTimeMillis()
        val existing=readyOrder
        if(existing!=null && existing.ticker==market.ticker && existing.expiresAt-now>15000L)return
        if(SystemClock.elapsedRealtime()<nextPrepareAt || !preparingOrder.compareAndSet(false,true))return
        Thread({
            try {
                if(stopped.get() || !ledger.status().active || !insideHours(Instant.now()) || ledger.hasMarket(market.ticker))return@Thread
                val p=api.prepare(market.ticker)
                if(stopped.get() || !ledger.status().active || !insideHours(Instant.now()) || !Instant.now().isBefore(market.closeTime) || ledger.hasMarket(market.ticker))return@Thread
                val wager=ledger.checkRisk(p.funds)
                val budget=if(wager==null) 0L else minOf(wager,p.funds.cashCents,p.exchangeCashCents,p.funds.equityCents*30L/100L,60000L)
                val count=minOf((budget/79L).toInt().coerceAtMost(1000),p.maxCount)
                readyOrder=if(count>0 && p.expiresAt>System.currentTimeMillis()+1000L)
                    ReadyOrder(p.ticker,count,budget,p.permit,p.expiresAt) else null
                if(readyOrder!=null){
                    lastFundingNotice=null
                    ledger.log("ORDER_PREPARED","market=${p.ticker} contracts=$count budget=${budget}c totalCash=${p.funds.cashCents}c exchange=${p.exchangeIndex} exchangeCash=${p.exchangeCashCents}c expiresAt=${p.expiresAt}")
                }else if(p.maxCount==0 && p.exchangeCashCents<79L){
                    val notice="market=${p.ticker} exchange=${p.exchangeIndex} exchangeCash=${p.exchangeCashCents}c totalCash=${p.funds.cashCents}c; fund the market exchange"
                    if(lastFundingNotice!=notice)ledger.log("EXCHANGE_FUNDS_UNAVAILABLE",notice)
                    lastFundingNotice=notice
                }
            } catch(ex:Exception) {
                readyOrder=null
                ledger.log("PREPARE_ERROR",ex.javaClass.simpleName+": "+ex.message.orEmpty().take(100))
            } finally {
                nextPrepareAt=SystemClock.elapsedRealtime()+if(lastFundingNotice!=null) 15000L else 3000L
                preparingOrder.set(false)
            }
        },"KalshiPrepareOrder").start()
    }
    private fun closeStream() {
        stream?.close()
        stream=null
        streamReported=false
        trackers.clear()
    }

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
                closeStream()
                readyOrder=null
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
                closeStream()
                readyOrder=null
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
                readyOrder=null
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
                        lastBalance=SystemClock.elapsedRealtime()
                        lastReconcile=lastBalance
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
                            if(ledger.hasUnresolvedPattern()||ledger.pending().isNotEmpty()||ledger.hasUncertainOrders()){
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
                        ledger.log("WORKER","Dead-zone BTC worker started; percent=${ledger.selectedPercent()}% per trade; ET daily cutoffs")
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
                        closeStream()
                        readyOrder=null
                        if(generation==runGeneration.get()){
                            if(this.cpuLock===cpuLock)this.cpuLock=null
                            workerThread=null
                            patternWorker=null
                            if(ledger.hasUnresolvedPattern())TradingNotifications.showPositionWarning(this,
                                "Worker ended with unresolved exposure. Check and manage it directly in Kalshi.")
                            // Every worker end (STOP, error, expiry) forgets
                            // custom/percent: next START asks fresh, 2%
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

    private fun allowed(now: Instant, close: Instant)=KalshiRangeSchedule.allowed(now,close)
    private fun insideHours(now: Instant)=KalshiRangeSchedule.selectedMarket(now)

    private fun current(now: Instant): KalshiPhoneApi.Market? {
        val time=SystemClock.elapsedRealtime()
        if (cachedAt==0L || (cachedMarket==null && time-cachedAt>25_000L) || cachedMarket?.closeTime?.let {!now.isBefore(it)}==true) {
            cachedMarket=api.currentMarket(now)
            cachedAt=time
        }
        return cachedMarket
    }

    private fun runLoop() {
        while (!stopped.get() && ledger.status().active) {
            val begun=SystemClock.elapsedRealtime()
            if(begun<rateLimitUntil || KalshiPhoneApi.inRateLimitCooldown()) {
                if(!backingOff) {
                    backingOff=true
                    closeStream()
                    ledger.log("RATE_LIMIT","API cooldown: requests paused")
                }
                try { Thread.sleep(3000L) }
                catch(_: InterruptedException) { break }
                continue
            }
            try {
                val now=Instant.now()
                if(backingOff) {
                    backingOff=false
                    ledger.log("RATE_LIMIT_RESUMED","Cooldown ended; resuming scheduled checks")
                }
                val inHours=insideHours(now)
                if(lastInsideHours!=inHours) {
                    lastInsideHours=inHours
                    ledger.log(if(inHours) "WATCH_ACTIVE" else "WAITING_FOR_WINDOW",
                        if(inHours) "Watching BTC YES/NO" else "Trading windows: 10am-1pm, 5pm-7pm ET")
                }
                // Finish outstanding settlement checks before preparing another order.
                // No account polling while idle outside the trading windows.
                if(ledger.pending().isNotEmpty() && begun-lastReconcile>20_000L) {
                    lastReconcile=begun
                    readyOrder=null
                    reconcile()
                }
                if(!ledger.status().active) {
                    TradingNotifications.showStopped(this,ledger.status().reason)
                    break
                }
                if(inHours) {
                    val market=current(now)
                    if(market!=null && !ledger.hasMarket(market.ticker) && ledger.pending().isEmpty()) {
                        val keys=market.ticker
                        if(streamMarketTicker!=keys) {
                            closeStream()
                            streamMarketTicker=keys
                            streamRetryAt=0L;streamBackoff=3000L
                            readyOrder=null;nextPrepareAt=0L
                        }
                        prepareAhead(market)
                        val existing=stream
                        if(existing?.closed==true) {
                            val failure=existing.failure ?: "STREAM_ENDED"
                            closeStream()
                            ledger.log("STREAM_RESET","market=$keys reason=$failure")
                            if("TRADING_SESSION_" in failure || "TRADING_PASSWORD_REQUIRED" in failure)
                                error(failure)
                            if("HTTP_429" in failure) {
                                rateLimitUntil=SystemClock.elapsedRealtime()+60_000L
                            }
                            streamRetryAt=SystemClock.elapsedRealtime()+streamBackoff
                            streamBackoff=(streamBackoff*2).coerceAtMost(60_000L)
                        }
                        if(stream==null && SystemClock.elapsedRealtime()>=streamRetryAt &&
                            SystemClock.elapsedRealtime()>=rateLimitUntil && !stopped.get()) {
                            stream=api.quoteStream(keys)
                            ledger.log("STREAM_CONNECT","market=$keys")
                        }
                        val live=stream
                        val sample=live?.next()
                        if(live!=null && sample!=null && !live.closed) {
                            if(SystemClock.elapsedRealtime()-sample.received !in 0L..2000L ||
                                System.currentTimeMillis()-sample.wall !in -2000L..5000L) {
                                closeStream()
                                streamRetryAt=SystemClock.elapsedRealtime()+3000L
                                ledger.log("STREAM_RESET","market=$keys stale quote")
                            } else {
                                if(!streamReported) {
                                    streamReported=true;streamBackoff=3000L
                                    ledger.log("STREAM_LIVE","market=$keys orderbook sequence=${sample.seq}")
                                }
                                for(outcome in listOf("YES","NO")) {
                                    if(stopped.get() || !ledger.status().active || live.closed)break
                                    val quote=sample.ask(outcome)
                                    val tracker=trackers.getOrPut("$keys:$outcome") { KalshiObservedQuoteTrigger() }
                                    val decision=tracker.read(quote,sample.wall,sample.wall)
                                    if(tracker.startedWatch)
                                        ledger.log("WATCH_50","market=$keys outcome=$outcome ask=$quote seq=${sample.seq} firstSeenUtc=${Instant.ofEpochMilli(tracker.firstSeenAt!!)}")
                                    val ms=tracker.anchor?.let {sample.wall-it}
                                    if(decision=="MISSED_70")
                                        ledger.log("MISSED_LIMIT","market=$keys outcome=$outcome ask=$quote elapsedMs=$ms")
                                    if(decision=="BUY" && allowed(Instant.now(),market.closeTime)) {
                                        if(!live.canSubmit(outcome,sample.received)) {
                                            ledger.log("MISSED_LIMIT","market=$keys quote changed or stale before order")
                                            continue
                                        }
                                        ledger.log("BUY_SIGNAL","market=$keys outcome=$outcome ask=$quote seq=${sample.seq} first50Utc=${Instant.ofEpochMilli(tracker.firstSeenAt!!)} elapsedMs=$ms maxFill=69c")
                                        buy(market,outcome,live,sample.received)
                                        break
                                    }
                                }
                            }
                        }
                    } else closeStream()
                } else { closeStream();readyOrder=null;cachedMarket=null;cachedAt=0L }
                lastError=""
            } catch (ex: Exception) {
                readyOrder=null
                closeStream()
                val error=ex.javaClass.simpleName+": "+ex.message.orEmpty().take(130)
                if("HTTP_429_KALSHI_RATE_LIMITED" in error ||
                    "HTTP_502_KALSHI_UPSTREAM_HTTP_429" in error) {
                    rateLimitUntil=SystemClock.elapsedRealtime()+60_000L
                    backingOff=true
                    ledger.log("RATE_LIMIT","Kalshi 429: pausing API polling for at least 60 seconds")
                }
                if("TRADING_SESSION_" in error || "TRADING_PASSWORD_REQUIRED" in error) {
                    ledger.forceStop("TRADING_SESSION_EXPIRED: press Start and enter password")
                    TradingNotifications.showStopped(this,"Trading session expired. Press Start again.")
                    stopped.set(true)
                    break
                }
                if(error!=lastError) ledger.log("WORKER_ERROR",error)
                lastError=error
            }
            val sleep=if(stream!=null) 0L else (3000L-(SystemClock.elapsedRealtime()-begun)).coerceAtLeast(500L)
            try { Thread.sleep(sleep) } catch(_: InterruptedException) { break }
        }
    }

    private fun buy(m: KalshiPhoneApi.Market, outcome: String, live:KalshiQuoteStream, signalAt:Long) {
        if(stopped.get() || !ledger.status().active ||
            !allowed(Instant.now(),m.closeTime) || ledger.hasMarket(m.ticker) || !live.canSubmit(outcome,signalAt)) return
        val prepared=readyOrder
        if(prepared==null || prepared.ticker!=m.ticker || prepared.expiresAt<=System.currentTimeMillis()+1000L || KalshiPhoneApi.inRateLimitCooldown()) {
            ledger.log("MISSED_PREPARATION","market=${m.ticker} no valid prepared order")
            return
        }
        val count=prepared.count
        val budgetCents=prepared.budgetCents
        val clientId=api.newClientId(m.ticker)
        if(!ledger.claim(m.ticker,outcome,count,clientId)) return
        ledger.log("ORDER_BUDGET","budget=${budgetCents}c contracts=$count maxEntry=69c feeReserve=10c worstCase=${count*79L}c")
        try {
            // An order with a network timeout is never resent automatically.
            if(stopped.get() || !ledger.status().active || !allowed(Instant.now(),m.closeTime) || !live.canSubmit(outcome,signalAt)) {
                // No request has left the device; this is a known no-fill.
                ledger.noFill(m.ticker)
                return
            }
            val sentAt=SystemClock.elapsedRealtime()
            readyOrder=null
            ledger.log("ORDER_TIMING","market=${m.ticker} quoteToHttpMs=${sentAt-signalAt} sentUtc=${Instant.now()}")
            val receipt=api.submit(m.ticker,outcome,count,clientId,prepared.permit)
            val responseAt=SystemClock.elapsedRealtime()
            ledger.log("ORDER_TIMING","market=${m.ticker} phoneRoundTripMs=${responseAt-sentAt} quoteToResponseMs=${responseAt-signalAt} bridgePrepMs=${receipt.timing?.optLong("bridgePrepMs",-1) ?: -1} exchangeRoundTripMs=${receipt.timing?.optLong("exchangeRoundTripMs",-1) ?: -1}")
            if(receipt.clientId != clientId || receipt.orderId.isNullOrBlank() ||
                receipt.fillCount==null || receipt.fillCount < BigDecimal.ZERO ||
                receipt.fillCount > BigDecimal(count) || receipt.remainingCount?.compareTo(BigDecimal.ZERO)!=0)
                error("Unknown order status from Kalshi")
            if(receipt.fillCount.compareTo(BigDecimal.ZERO)==0) {
                // IOC canceled without a fill; no order remains to reconcile.
                ledger.noFill(m.ticker)
                return
            }
            ledger.acknowledge(m.ticker,receipt.orderId)
        } catch(ex: Exception) {
            val confirmed=ex is IllegalStateException &&
                (Regex("^HTTP_4[0-9]{2}_KALSHI_ORDER_REJECTED_[0-9]{3}_[A-Z0-9_]{1,90}( (reason|detail)=[A-Za-z0-9_.:=-]{1,120}){0,2}$").matches(ex.message.orEmpty()) ||
                    ex.message.orEmpty() in setOf("HTTP_409_OUTSIDE_TRADE_WINDOW","HTTP_409_BELOW_100_MINIMUM",
                        "HTTP_409_BUDGET_EXCEEDED","HTTP_409_PREPARED_ORDER_INVALID","HTTP_400_INVALID_ORDER","HTTP_403_TRADING_PASSWORD_REQUIRED",
                        "HTTP_403_TRADING_SESSION_INVALID","HTTP_403_TRADING_SESSION_EXPIRED"))
            if(confirmed) {
                ledger.rejected(m.ticker,ex.message.orEmpty())
                if(ex.message=="HTTP_409_PREPARED_ORDER_INVALID")return
                ledger.stop(if(ex.message.orEmpty().contains("INSUFFICIENT_BALANCE")) "INSUFFICIENT_EXCHANGE_BALANCE: check Kalshi exchange funds" else "ORDER_REJECTED: review error before restarting")
                TradingNotifications.showStopped(this,"Order rejected. Check the Kalshi error code.")
                return
            }
            ledger.forceStop("ORDER_UNCERTAIN: review before restarting")
            val detail=if(ex is IllegalStateException) ex.message.orEmpty().takeIf {
                Regex("^(HTTP_[0-9]{3}_[A-Z0-9_]{1,120}( (reason|detail)=[A-Za-z0-9_.:=-]{1,120}){0,2}|SERVER_JSON_INVALID_[0-9]{3}|TRADING_PASSWORD_REQUIRED|Unknown order status from Kalshi|Stopped after durable order claim)$").matches(it)
            } else null
            ledger.log("ORDER_ERROR",ex.javaClass.simpleName + (detail?.let { ": $it" } ?: ""))
            TradingNotifications.showStopped(this,"Order uncertain. Check logs and Kalshi.")
        }
    }

    private fun cents(amount: BigDecimal): Long = amount.movePointRight(2)
        .setScale(0,RoundingMode.HALF_UP).longValueExact()

    private fun reconcile() {
        for ((ticker,outcome,orderId) in ledger.pending()) {
            val market=api.market(ticker)
            val state=market.optString("status").lowercase()
            val result=market.optString("result").lowercase()
            if(state !in setOf("settled","finalized") || result !in setOf("yes","no"))
                continue
            try {
                val fills=api.fills(orderId)
                if(fills.isEmpty()) {
                    // Unexpected absence at settlement: do not invent zero fills.
                    ledger.forceStop("MISSING_FILLS: manual review required")
                    return
                }
                var count=BigDecimal.ZERO
                var paid=BigDecimal.ZERO
                var fee=BigDecimal.ZERO
                for (f in fills) {
                    require(f.optString("outcome_side").equals(outcome,ignoreCase=true))
                    require(f.optString("action").equals("buy",ignoreCase=true))
                    val q=BigDecimal(f.getString("count_fp"))
                    val p=BigDecimal(f.getString(if(outcome=="YES")
                        "yes_price_dollars" else "no_price_dollars"))
                    val ffee=BigDecimal(f.getString("fee_cost"))
                    require(q>BigDecimal.ZERO && p>BigDecimal.ZERO && p<BigDecimal.ONE &&
                        ffee>=BigDecimal.ZERO)
                    ledger.log("FILL","market=$ticker fill=${f.optString("fill_id")} " +
                        "contracts=$q price=$p fee=$ffee executedAt=${f.optString("created_time","unknown")}")
                    count=count.add(q)
                    paid=paid.add(q.multiply(p))
                    fee=fee.add(ffee)
                }
                val returned=if(result==outcome.lowercase()) count else BigDecimal.ZERO
                ledger.settle(ticker,cents(paid),cents(fee),cents(returned))
                val closeMs=runCatching{Instant.parse(market.optString("close_time")).toEpochMilli()}
                    .getOrDefault(System.currentTimeMillis())
                TradingNotifications.showMarketNet(this,ledger,ticker,closeMs)
            } catch(ex: Exception) {
                if(ex.message.orEmpty().contains("HTTP_429_KALSHI_RATE_LIMITED")) throw ex
                ledger.forceStop("SETTLEMENT_REVIEW: incomplete P&L data")
                ledger.log("RECONCILIATION_ERROR",ex.javaClass.simpleName)
                TradingNotifications.showStopped(this,"Settlement needs manual review")
                return
            }
        }
    }

    override fun onDestroy() {
        stopped.set(true)
        runGeneration.incrementAndGet()
        patternWorker?.cancelManagedConnection()
        workerThread?.interrupt()
        closeStream()
        readyOrder=null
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
