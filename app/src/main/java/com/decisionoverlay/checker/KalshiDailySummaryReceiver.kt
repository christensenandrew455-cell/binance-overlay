package com.decisionoverlay.checker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 7 PM ET daily summary trigger. Fires via AlarmManager even when the
 * trading service/app UI is not running, and re-arms for the next day.
 * Also handles boot (alarms do not survive reboot) by re-arming and
 * catching up yesterday's summary if it never fired. Sending itself is
 * deduped per ET day in the ledger, so extra triggers are harmless.
 */
class KalshiDailySummaryReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_DAILY_SUMMARY = "com.decisionoverlay.checker.DAILY_SUMMARY"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val ledger = KalshiPhoneLedger(context)
        try {
            TradingNotifications.maybeShowDailySummary(context, ledger)
        } catch (ex: Exception) {
            runCatching { ledger.log("DAILY_SUMMARY_ERROR", ex.javaClass.simpleName) }
        } finally {
            TradingNotifications.scheduleDailySummary(context)
        }
    }
}
