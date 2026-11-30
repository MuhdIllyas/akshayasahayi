package com.akshayasahayi.companion.utils

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.akshayasahayi.companion.services.UpiNotificationListener

/**
 * Keeps the UPI notification reader (UpiNotificationListener) working.
 *
 * After a restart Android sometimes leaves the reader disconnected, or
 * connected but no longer receiving anything, and payments stop arriving.
 * The gateway service calls ensureConnected() every minute:
 *  - access on but the reader is disconnected → ask Android to reconnect it;
 *  - an SMS arrived (the Messages app always shows a notification for it) but
 *    the reader saw no notification at all for 2 minutes → it is stuck:
 *    switch the reader off and on, which makes Android reconnect it.
 * The off/on is done at most once every 5 minutes.
 */
object NotificationReader {
    private const val TAG = "NotificationReader"
    private const val STUCK_AFTER_MS = 2 * 60 * 1000L
    private const val RESTART_EVERY_MS = 5 * 60 * 1000L

    private const val SETTLE_MS = 90 * 1000L

    // When the app starts, Android needs a moment to connect the reader.
    private val startedAt = System.currentTimeMillis()
    @Volatile private var lastSmsAt = 0L
    @Volatile private var lastRestartAt = 0L

    fun hasAccess(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    /** Called by SmsReceiver for every SMS. */
    fun smsSeen() {
        lastSmsAt = System.currentTimeMillis()
    }

    fun ensureConnected(context: Context) {
        if (!hasAccess(context)) return
        val now = System.currentTimeMillis()
        if (now - startedAt < SETTLE_MS) return
        val component = ComponentName(context, UpiNotificationListener::class.java)

        if (!UpiNotificationListener.connected.value) {
            Log.w(TAG, "Reader not connected, asking Android to reconnect")
            try {
                NotificationListenerService.requestRebind(component)
            } catch (e: Exception) {
                Log.w(TAG, "requestRebind failed", e)
            }
            restart(context, component, now)
            return
        }

        val sms = lastSmsAt
        val stuck = sms > 0 &&
            now - sms > STUCK_AFTER_MS &&
            UpiNotificationListener.lastAnyAt < sms
        if (stuck) {
            Log.w(TAG, "SMS came but no notification was seen: reader is stuck, restarting it")
            restart(context, component, now)
        }
    }

    private fun restart(context: Context, component: ComponentName, now: Long) {
        if (now - lastRestartAt < RESTART_EVERY_MS) return
        lastRestartAt = now
        try {
            val pm = context.packageManager
            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            NotificationListenerService.requestRebind(component)
        } catch (e: Exception) {
            Log.w(TAG, "Restarting the reader failed", e)
        }
    }

    fun appVersion(context: Context): String =
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
}
