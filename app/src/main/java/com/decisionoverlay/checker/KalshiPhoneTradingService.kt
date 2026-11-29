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
        private val ET = ZoneId.of("America/New_York")
        private val LEFT = setOf(12,10,9,8,7,5)
        private val ZERO = BigDecimal.ZERO
        private val FIFTY = BigDecimal("0.50")
        private val SIXTY = BigDecimal("0.60")
        private val SEVENTY = BigDecimal("0.70")
    }

    private val workerAlive = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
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
    private var trackers = HashMap<String, QuoteTrigger>()

    private class QuoteTrigger {
        var anchor: Long? = null
        var firstSeenAt: Long? = null
        var fired = false
        var startedWatch = false
            private set
        private var previousAsk: BigDecimal? = null
        private var previousAt: Long? = null

        fun read(ask: BigDecimal?, now: Long): String? {
            startedWatch = false
            if (fired) return null
            if (ask == null || ask <= ZERO || ask >= BigDecimal.ONE) {
                anchor = null
                firstSeenAt = null
                previousAsk = null
                previousAt = null
                return null
            }
            if (anchor != null && now-anchor!! > 120_000L) {
                anchor = null
                firstSeenAt = null
            }
            val prior = previousAsk
            val priorAt = previousAt
            val freshPrior = prior != null && priorAt != null && now-priorAt <= 120_000L
            val atFifty = ask.compareTo(FIFTY) == 0
            val hitFifty = (atFifty && (prior == null || prior.compareTo(FIFTY) != 0)) ||
                (freshPrior && prior != null &&
                    ((prior < FIFTY && ask > FIFTY) || (prior > FIFTY && ask < FIFTY)))
            previousAsk = ask
            previousAt = now

            // A new watch requires a distinct 50c touch or crossing, not
            // repeated observations of a price that stays below 50c.
            if (anchor == null && hitFifty) {
                anchor = now
                firstSeenAt = System.currentTimeMillis()
                startedWatch = true
            }
            if (anchor != null && ask >= SIXTY) {
                fired = true
                return if (ask < SEVENTY) "BUY" else "MISSED_70"
            }
            return if (startedWatch) "WATCH_50" else null
        }
    }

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

    private fun allowed(now: Instant, close: Instant): Boolean {
        val local = now.atZone(ET)
        val hourAllowed = local.hour in 10..12 || local.hour in 17..18
        val remaining = Duration.between(now,close).seconds
        return hourAllowed && remaining > 0 && (remaining/60).toInt() in LEFT
    }
    private fun insideHours(now: Instant): Boolean {
        val h=now.atZone(ET).hour
        return h in 10..12 || h in 17..18
    }

    private fun current(now: Instant): KalshiPhoneApi.Market? {
        val time=SystemClock.elapsedRealtime()
        if (time-cachedAt>25_000L || cachedMarket?.closeTime?.isBefore(now)==true) {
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
                    trackers.clear()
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
                // Orders still verify current cash and equity on the server.
                if(begun-lastBalance>60_000L) {
                    val funds=api.balance()
                    lastBalance=begun
                    ledger.checkRisk(funds)
                    if (!ledger.status().active) {
                        TradingNotifications.showStopped(this, ledger.status().reason)
                        break
                    }
                }
                if(begun-lastReconcile>20_000L) {
                    lastReconcile=begun
                    reconcile()
                }
                if(inHours) {
                    val market=current(now)
                    if(market!=null && !ledger.hasMarket(market.ticker)) {
                        val keys=market.ticker
                        if(trackers.keys.any { !it.startsWith("$keys:") }) trackers.clear()
                        // Observe both contract ask series, including a few minutes
                        // before the allowed trigger minute, to detect 50 -> 60.
                        val quotes=api.asks(keys)
                        val sampledAt=SystemClock.elapsedRealtime()
                        for (outcome in listOf("YES","NO")) {
                            if(stopped.get() || !ledger.status().active) break
                            val quote=if(outcome=="YES") quotes.yes else quotes.no
                            val tracker=trackers.getOrPut("$keys:$outcome") { QuoteTrigger() }
                            val triggerTime=sampledAt
                            val decision=tracker.read(quote,triggerTime)
                            if(tracker.startedWatch)
                                ledger.log("WATCH_50","market=$keys outcome=$outcome ask=$quote firstSeenUtc=${Instant.ofEpochMilli(tracker.firstSeenAt!!)}")
                            val seconds=tracker.anchor?.let {(triggerTime-it)/1000}
                            if(decision=="MISSED_70")
                                ledger.log("MISSED_LIMIT","market=$keys outcome=$outcome ask=$quote elapsedSec=$seconds (at/above 70c)")
                            if(decision=="BUY" && allowed(Instant.now(),market.closeTime)) {
                                ledger.log("BUY_SIGNAL","market=$keys outcome=$outcome ask=$quote first50Utc=${Instant.ofEpochMilli(tracker.firstSeenAt!!)} elapsedSec=$seconds maxFill=69c")
                                buy(market,outcome)
                                break
                            }
                        }
                    }
                } else trackers.clear()
                lastError=""
            } catch (ex: Exception) {
                trackers.clear()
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
            val sleep=(3000L-(SystemClock.elapsedRealtime()-begun)).coerceAtLeast(500L)
            try { Thread.sleep(sleep) } catch(_: InterruptedException) { break }
        }
    }

    private fun buy(m: KalshiPhoneApi.Market, outcome: String) {
        if(stopped.get() || !ledger.status().active ||
            !allowed(Instant.now(),m.closeTime) || ledger.hasMarket(m.ticker)) return
        // Fresh equity + cash check, not just the balance when Start was tapped.
        val funds=api.balance()
        val wager=ledger.checkRisk(funds) ?: return
        if(stopped.get()) return
        // The exchange enforces the 69c maximum. No second quote request.
        if(!allowed(Instant.now(),m.closeTime) || stopped.get()) return
        // 69c maximum execution plus up to 10c/contract reserved for fees.
        val budgetCents=minOf(wager,funds.cashCents,funds.equityCents*30L/100L,60000L)
        val count=(budgetCents/79L).toInt().coerceAtMost(1000)
        if(count<=0) return
        val clientId=api.newClientId()
        if(!ledger.claim(m.ticker,outcome,count,clientId)) return
        ledger.log("ORDER_BUDGET","budget=${budgetCents}c contracts=$count maxEntry=69c feeReserve=10c worstCase=${count*79L}c")
        try {
            // An order with a network timeout is never resent automatically.
            if(stopped.get() || !ledger.status().active)
                throw IllegalStateException("Stopped after durable order claim")
            val receipt=api.submit(m.ticker,outcome,count,clientId)
            if(receipt.fillCount==BigDecimal.ZERO) {
                // IOC canceled without a fill; no order remains to reconcile.
                ledger.noFill(m.ticker)
                return
            }
            if(receipt.orderId.isNullOrBlank() || receipt.fillCount==null)
                error("Unknown order status from Kalshi")
            ledger.acknowledge(m.ticker,receipt.orderId)
        } catch(ex: Exception) {
            ledger.forceStop("ORDER_UNCERTAIN: review before restarting")
            val detail=if(ex is IllegalStateException) ex.message.orEmpty().takeIf {
                Regex("^(HTTP_[0-9]{3}_[A-Z0-9_]{1,80}|SERVER_JSON_INVALID_[0-9]{3}|TRADING_PASSWORD_REQUIRED|Unknown order status from Kalshi|Stopped after durable order claim)$").matches(it)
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
                        "contracts=$q price=$p fee=$ffee")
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
