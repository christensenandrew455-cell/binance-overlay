package com.decisionoverlay.checker

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-phone Kalshi foreground trader, started after phone fingerprint unlock.
 * The Kalshi private key remains on the server, never imported to the APK.
 * No orders are submitted until account balance, risk and schedule checks pass.
 */
class KalshiPhoneTradingService : Service() {
    companion object {
        const val ACTION_START = "com.decisionoverlay.checker.TRADER_START"
        const val ACTION_STOP = "com.decisionoverlay.checker.TRADER_STOP"
        const val ACTION_CONNECT = "com.decisionoverlay.checker.TRADER_CONNECT"
        private const val FGS_ID = 4182

    }

    private val workerAlive = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private lateinit var ledger: KalshiPhoneLedger
    private lateinit var api: KalshiPhoneApi
    private var lastError: String = ""
    private var lastReconcile=0L
    private var lastBalance=0L
    private var rateLimitUntil=0L
    private var backingOff=false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ledger = KalshiPhoneLedger(this)
        api = KalshiPhoneApi(this)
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
                ledger.stop("RESTART_REQUIRES_START")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopped.set(true)
                api.clearSession()
                ledger.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                TradingNotifications.showStopped(this,"Stopped by you")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONNECT, ACTION_START -> {
                if (workerAlive.getAndSet(true)) return START_NOT_STICKY
                stopped.set(false)
                foreground(preparingNotification())
                val command = intent?.action
                Thread({
                    var connectionStage = "KALSHI_BALANCE"
                    try {
                        // Validate real Kalshi connectivity before activating trading.
                        val funds = api.balance()
                        lastBalance=SystemClock.elapsedRealtime()
                        lastReconcile=lastBalance
                        ledger.connectionVerified(funds)
                        if(command==ACTION_CONNECT) return@Thread
                        if(command==ACTION_START) {
                            if(!api.hasSession()) {
                                ledger.connectionFailed("TRADING_PASSWORD_REQUIRED")
                                return@Thread
                            }
                            if(!api.tradingEnabled()) {
                                ledger.connectionFailed("PASSWORD_NOT_CONFIGURED")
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
                        foreground(TradingNotifications.activeNotification(this))
                        ledger.log("WORKER","Foreground trading loop started")
                        runLoop()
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
                            "HTTP_429_KALSHI_RATE_LIMITED" in message ||
                                "HTTP_502_KALSHI_UPSTREAM_HTTP_429" in message ->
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
                        ledger.connectionFailed(reason)
                    } finally {
                        api.clearSession()
                        if (ledger.status().active) {
                            ledger.connectionFailed("TRADING_WORKER_STOPPED")
                        }
                        workerAlive.set(false)
                        // A fully active user session is sticky while worker runs;
                        // on normal termination remove the status notification.
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                },"KalshiForegroundTrader").start()
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun runLoop() {
        // Binance minute-close observations, not Kalshi quote movement, reproduce
        // the research signal. All eligible coins are read concurrently once per minute.
        val pool=java.util.concurrent.Executors.newFixedThreadPool(7)
        var lastEnd=-1L
        ledger.log("WATCH_ACTIVE","30->40 Binance candle proxy; frozen Eastern coin hours; max 40c; 10% equity capped at $50 including fee reserve")
        try {
            while(!stopped.get() && ledger.status().active){
                val begun=SystemClock.elapsedRealtime()
                if(begun<rateLimitUntil || KalshiPhoneApi.inRateLimitCooldown()){
                    if(!backingOff){backingOff=true;ledger.log("RATE_LIMIT","API cooldown: requests paused")}
                    SystemClock.sleep(1000)
                    continue
                }
                try {
                    if(backingOff){backingOff=false;ledger.log("RATE_LIMIT_RESUMED","Cooldown ended")}
                    val now=System.currentTimeMillis()
                    val candleEnd=now/60_000L*60_000L
                    val age=now-candleEnd
                    val start=candleEnd/900_000L*900_000L
                    val elapsed=(candleEnd-start)/60_000L
                    if(candleEnd!=lastEnd && age in 2000L..KalshiHourlyLiveStrategy.MAX_SIGNAL_AGE_MS){
                        lastEnd=candleEnd
                        if(elapsed in 2L..14L){
                            val coins=KalshiHourlyLiveStrategy.coinsAt(candleEnd)
                            val jobs=coins.map{coin->
                                coin to pool.submit<List<KalshiHourlyLiveStrategy.Signal>>{
                                    if(stopped.get())emptyList()
                                    else {
                                        val candles=KalshiOvernightBacktest(null,coin+"USD").loadLive(start-60*60_000L,candleEnd)
                                        KalshiHourlyLiveStrategy.signals(coin,candles,candleEnd)
                                    }
                                }
                            }
                            for((coin,job) in jobs){
                                if(stopped.get()||!ledger.status().active)break
                                val signals=try{job.get(11,java.util.concurrent.TimeUnit.SECONDS)}
                                catch(e:Exception){
                                    job.cancel(true)
                                    val reason=e.cause?.message?:e.message.orEmpty()
                                    ledger.log("BINANCE_DATA_SKIPPED","$coin "+reason.take(100))
                                    if("BINANCE_LIVE_HTTP_429" in reason)rateLimitUntil=SystemClock.elapsedRealtime()+60_000L
                                    continue
                                }
                                if(rateLimitUntil>SystemClock.elapsedRealtime() || KalshiPhoneApi.inRateLimitCooldown())break
                                if(signals.size!=1)continue
                                val signal=signals.single()
                                if(System.currentTimeMillis()-signal.signalEnd !in 0L..KalshiHourlyLiveStrategy.MAX_SIGNAL_AGE_MS)continue
                                val market=api.currentMarket(Instant.now(),coin)?:continue
                                if(market.closeTime.toEpochMilli()!=start+900_000L || ledger.hasMarket(market.ticker))continue
                                if(!KalshiHourlyLiveStrategy.validSignal(signal.signalEnd,System.currentTimeMillis(),market.closeTime.toEpochMilli()))continue
                                ledger.log("BUY_SIGNAL","market=${market.ticker} outcome=${signal.outcome} proxy=${signal.score} candleEnd=${Instant.ofEpochMilli(signal.signalEnd)} maxFill=40c")
                                buy(market,signal)
                            }
                            jobs.forEach{(_,job)->if(!job.isDone)job.cancel(true)}
                        }
                    }
                    // Reconcile all previously accepted markets, including different
                    // coins; never reuse proceeds before the real account reports them.
                    val later=SystemClock.elapsedRealtime()
                    if(ledger.pending().isNotEmpty() && later-lastReconcile>20_000L &&
                        System.currentTimeMillis()%60_000L>=30_000L){
                        lastReconcile=later
                        reconcile()
                    }
                    if(later-lastBalance>90_000L && System.currentTimeMillis()%60_000L>=40_000L &&
                        ledger.status().active){
                        lastBalance=later
                        ledger.checkRisk(api.balance())
                    }
                    if(!ledger.status().active){
                        TradingNotifications.showStopped(this,ledger.status().reason)
                        break
                    }
                    lastError=""
                } catch(ex:Exception){
                    val error=ex.javaClass.simpleName+": "+ex.message.orEmpty().take(130)
                    if("HTTP_429" in error){
                        rateLimitUntil=SystemClock.elapsedRealtime()+60_000L
                        backingOff=true
                        ledger.log("RATE_LIMIT","API 429: pause at least 60 seconds")
                    }
                    if("TRADING_SESSION_" in error||"TRADING_PASSWORD_REQUIRED" in error){
                        ledger.forceStop("TRADING_SESSION_EXPIRED: press Start and enter password")
                        TradingNotifications.showStopped(this,"Trading session expired. Press Start again.")
                        stopped.set(true)
                        break
                    }
                    if(error!=lastError)ledger.log("WORKER_ERROR",error)
                    lastError=error
                }
                SystemClock.sleep(500L)
            }
        } finally {pool.shutdownNow()}
    }

    private fun buy(m:KalshiPhoneApi.Market,signal:KalshiHourlyLiveStrategy.Signal) {
        fun fresh()=KalshiHourlyLiveStrategy.validSignal(signal.signalEnd,System.currentTimeMillis(),m.closeTime.toEpochMilli())
        if(stopped.get()||!ledger.status().active||!fresh()||ledger.hasMarket(m.ticker))return
        val prepared=try{api.prepareHourly(m.ticker,signal.signalEnd,signal.outcome)}
        catch(ex:IllegalStateException){
            if(ex.message in setOf("HTTP_409_OUTSIDE_TRADE_WINDOW","HTTP_409_PREPARED_ORDER_INVALID"))return
            throw ex
        }
        if(stopped.get()||!ledger.status().active||!fresh()||prepared.expiresAt<=System.currentTimeMillis()+1000L)return
        val wager=ledger.checkRisk(prepared.funds)?:return
        val budget=minOf(wager,prepared.exchangeCashCents)
        val count=minOf(KalshiHourlyLiveStrategy.count(budget),prepared.maxCount)
        if(count<=0){ledger.log("SKIP_FUNDS","market=${m.ticker} budget=${budget}c");return}
        val clientId=api.newClientId(m.ticker)
        if(!ledger.claim(m.ticker,signal.outcome,count,clientId))return
        ledger.log("ORDER_BUDGET","budget=${budget}c contracts=$count maxEntry=40c feeReserve=2c worstCase=${count*42L}c")
        try {
            if(stopped.get()||!ledger.status().active||!fresh()||prepared.expiresAt<=System.currentTimeMillis()){
                ledger.noFill(m.ticker)
                return
            }
            val receipt=api.submitHourly(m.ticker,signal.outcome,count,prepared.permit)
            if(receipt.clientId!=clientId||receipt.orderId.isNullOrBlank()||
                receipt.fillCount==null||receipt.fillCount<BigDecimal.ZERO||
                receipt.fillCount>BigDecimal(count)||receipt.remainingCount?.compareTo(BigDecimal.ZERO)!=0)
                error("Unknown order status from Kalshi")
            if(receipt.fillCount.compareTo(BigDecimal.ZERO)==0){
                ledger.noFill(m.ticker)
                return
            }
            ledger.acknowledge(m.ticker,receipt.orderId)
        } catch(ex:Exception){
            val msg=ex.message.orEmpty()
            val confirmed=ex is IllegalStateException &&
                (Regex("^HTTP_4[0-9]{2}_KALSHI_ORDER_REJECTED_[0-9]{3}_[A-Z0-9_]{1,90}$").matches(msg) ||
                 msg in setOf("HTTP_409_OUTSIDE_TRADE_WINDOW","HTTP_409_BUDGET_EXCEEDED","HTTP_409_PREPARED_ORDER_INVALID",
                    "HTTP_400_INVALID_ORDER","HTTP_403_TRADING_PASSWORD_REQUIRED","HTTP_403_TRADING_SESSION_INVALID","HTTP_403_TRADING_SESSION_EXPIRED"))
            if(confirmed){
                ledger.rejected(m.ticker,msg)
                if(msg in setOf("HTTP_409_OUTSIDE_TRADE_WINDOW","HTTP_409_PREPARED_ORDER_INVALID"))return
                ledger.stop("ORDER_REJECTED: review error before restarting")
                TradingNotifications.showStopped(this,"Order rejected. Check logs.")
                return
            }
            ledger.forceStop("ORDER_UNCERTAIN: review before restarting")
            ledger.log("ORDER_ERROR",ex.javaClass.simpleName+": "+msg.take(130))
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
                val pnl=ledger.settle(ticker,cents(paid),cents(fee),cents(returned))
                val abs=BigDecimal(kotlin.math.abs(pnl)).movePointLeft(2)
                    .setScale(2,RoundingMode.UNNECESSARY).toPlainString()
                TradingNotifications.showSettlement(this,(if(pnl>=0) "+" else "-")+abs,
                    ticker.hashCode())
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
        super.onDestroy()
    }
}
