package com.decisionoverlay.checker

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Andrew's notification spec (2026-12-17), complete list:
 *  1. ONE notification per market at market end: net for that market only
 *     (all cycles, all fees), e.g. +$1.50 / -$0.30. Zero = no notification.
 *     Never per-buy/per-sell, never a mid-market loss notice.
 *  2. Daily summary at 7 PM ET (fired 19:05 so the 19:00 market is in):
 *     made / lost / total for the ET day. No trades/no P&L = nothing.
 *  3. Pre-existing critical warnings only: force-stop/error (showStopped)
 *     and position-needs-attention (showPositionWarning).
 *  4. Silent foreground-service notification (Android requires one).
 * Only call these from authenticated trading state updates; a pending
 * order is NOT a win or loss, profit notices require settlement.
 */
internal object TradingNotifications {
    private const val STATUS_CHANNEL = "kalshi_trading_running"
    private const val PNL_CHANNEL = "kalshi_trading_settlements"
    private const val STATUS_ID = 4181
    private const val DAILY_SUMMARY_ID = 4184

    private fun manager(context: Context): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun setup(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager(context).createNotificationChannel(
                NotificationChannel(STATUS_CHANNEL, "Trading status", NotificationManager.IMPORTANCE_LOW)
            )
            manager(context).createNotificationChannel(
                NotificationChannel(PNL_CHANNEL, "Trading results", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun openApp(context: Context): PendingIntent {
        val intent = Intent(context, KalshiTradingDashboardActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Foreground-service notification (required by Android): silent,
     *  low-importance, never alerts. Only after ACTIVE is confirmed. */
    fun activeNotification(context: Context): Notification {
        setup(context)
        return NotificationCompat.Builder(context, STATUS_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Trading active")
            .setContentText("Kalshi BTC 15-minute trading is running")
            .setContentIntent(openApp(context))
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    /** Critical only: force-stop / error stops. NOT for a user-pressed STOP. */
    fun showStopped(context: Context, reason: String) {
        setup(context)
        manager(context).cancel(STATUS_ID)
        manager(context).notify(STATUS_ID + 1,
            NotificationCompat.Builder(context, PNL_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Trading stopped")
                .setContentText(reason.take(120))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
        )
    }

    /** Andrew 2026-12-18: no fills for 1 hour while trading active. */
    fun showNoTrades(context: Context, reason: String) {
        setup(context)
        manager(context).notify(STATUS_ID + 3,
            NotificationCompat.Builder(context, PNL_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle("No trades in 1 hour")
                .setContentText(reason)
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build())
    }

    fun showAlert(context: Context, title: String, text: String) {
        setup(context)
        manager(context).notify((title + text).hashCode() and 0x3fffffff,
            NotificationCompat.Builder(context, PNL_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title.take(80))
                .setContentText(text.take(160))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build())
    }

    /** Critical only: unresolved/open exposure needing Andrew's attention. */
    fun showPositionWarning(context: Context, reason: String) {
        setup(context)
        manager(context).notify(STATUS_ID + 2,
            NotificationCompat.Builder(context, PNL_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Kalshi position needs attention")
                .setContentText(reason.take(120))
                .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build())
    }

    private val marketTimeFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("h:mm a", Locale.US)
            .withZone(KalshiMarketNetNotification.ET)

    /**
     * The one per-market-end notification. Call only after settlement
     * accounting has finalized the market's aggregate ledger row.
     * Net is read back from that row (returned - paid - fees, all cycles),
     * claimed once in the ledger so retries/recovery cannot double-notify,
     * and suppressed entirely when it rounds to $0.00.
     * [recovered] = finalized late (e.g. position left open at STOP,
     * reconciled at next START): still notified once, labeled as such.
     */
    internal fun showMarketNet(
        context: Context,
        ledger: KalshiPhoneLedger,
        ticker: String,
        closeMs: Long,
        recovered: Boolean = false
    ) {
        val netMicros = ledger.marketNetMicros(ticker)
        if (netMicros == null) {
            ledger.log("MARKET_NET_MISSING", "market=$ticker no settled aggregate row; no notification")
            return
        }
        if (!ledger.claimMarketNetNotification(ticker, netMicros, closeMs)) {
            ledger.log("MARKET_NET_DUPLICATE", "market=$ticker already claimed; not notifying again")
            return
        }
        val amount = KalshiMarketNetNotification.displayAmount(netMicros)
        if (amount == null) {
            ledger.log("MARKET_NET_SUPPRESSED", "market=$ticker netMicros=$netMicros rounds to \$0.00; no notification")
            return
        }
        setup(context)
        val ended = marketTimeFormat.format(Instant.ofEpochMilli(closeMs))
        manager(context).notify(
            KalshiMarketNetNotification.notificationId(ticker),
            NotificationCompat.Builder(context, PNL_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(amount)
                .setContentText(
                    if (recovered) "Kalshi market net · ended $ended ET (recovered)"
                    else "Kalshi market net · ended $ended ET"
                )
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
        )
        ledger.log("MARKET_NET_NOTIFIED", "market=$ticker amount=$amount recovered=$recovered")
    }

    /**
     * Send the due day's summary once (today after 19:05 ET, otherwise
     * yesterday as next-start catch-up). Suppressed when that day had no
     * trades or no P&L. Safe to call from the alarm receiver, dashboard
     * open, and service start: the ledger claim dedupes per ET day.
     */
    internal fun maybeShowDailySummary(context: Context, ledger: KalshiPhoneLedger, nowMs: Long = System.currentTimeMillis()) {
        // Backfill claims for settled markets that never got one (process
        // death in the settle->notify window, or pre-feature settlements)
        // so their money still lands in a daily total. No per-market
        // notification is sent for backfilled markets.
        for (m in ledger.unclaimedSettledMarkets()) {
            if (ledger.claimMarketNetNotification(m.ticker, m.netMicros, m.closeMs))
                ledger.log("MARKET_NET_BACKFILLED", "market=${m.ticker} netMicros=${m.netMicros} closeMs=${m.closeMs}; daily summary only")
        }
        val today = Instant.ofEpochMilli(nowMs).atZone(KalshiMarketNetNotification.ET).toLocalDate()
        val day = KalshiMarketNetNotification.summaryDayDue(nowMs)
        val summary = KalshiMarketNetNotification.summarize(ledger.claimedMarketNets(), day)
        val text = summary.display(today)
        if (!ledger.claimDailySummary(day.toString(),
                "markets=${summary.marketCount} madeCents=${summary.madeCents} " +
                    "lostCents=${summary.lostCents} totalCents=${summary.totalCents} shown=${text != null}")) {
            return // already sent/decided for this day
        }
        if (text == null) {
            ledger.log("DAILY_SUMMARY_SUPPRESSED", "day=$day markets=${summary.marketCount}; no trades/no P&L, no notification")
            return
        }
        setup(context)
        manager(context).notify(DAILY_SUMMARY_ID,
            NotificationCompat.Builder(context, PNL_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(text)
                .setContentText("Kalshi daily summary · ${summary.marketCount} markets")
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
        )
        ledger.log("DAILY_SUMMARY_NOTIFIED", "day=$day $text")
    }

    /**
     * (Re)arm the daily 19:05 ET summary alarm. Inexact allow-while-idle:
     * fires even if the app/service is not running (unless the user
     * force-stopped the app, in which case the next START/open catches up
     * via maybeShowDailySummary). No exact-alarm permission needed; Doze
     * may delay it somewhat past 19:05.
     */
    fun scheduleDailySummary(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, KalshiDailySummaryReceiver::class.java)
            .setAction(KalshiDailySummaryReceiver.ACTION_DAILY_SUMMARY)
        val pending = PendingIntent.getBroadcast(
            context, DAILY_SUMMARY_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarm.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            KalshiMarketNetNotification.nextSummaryAlarmMs(nowMs),
            pending
        )
    }
}
