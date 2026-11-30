package com.akshayasahayi.companion.services

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.akshayasahayi.companion.utils.Outbox
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * Reads "payment received" notifications from UPI apps (GPay, Paytm, PhonePe,
 * BHIM SBI Pay / YONO) so payments to their QR codes can be shown in Sahayi.
 *
 * Only the apps in UPI_PACKAGES are read; every other app's notifications
 * (WhatsApp, messages…) are ignored here and never leave the phone.
 * The server decides which notifications are payments.
 *
 * Android does not replay notifications: one that arrives while this reader is
 * disconnected or stuck is never delivered to it. So the reader also looks at
 * what is still in the notification bar (scanActive) when it connects and every
 * minute, and sends any payment it hasn't sent yet. Each notification has a
 * fixed clientRef, so the server saves it only once however often it is seen.
 *
 * Needs "Notification access" turned on for Akshaya Companion
 * (the dashboard card opens that setting). NotificationReader reconnects
 * this reader when Android drops it.
 */
class UpiNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "UpiListener"

        // Keep in step with UPI_APP_PACKAGES in server/utils/upiCredit.js
        val UPI_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.merchant", // Google Pay for Business
            "com.google.android.apps.nbu.paisa.user",     // Google Pay
            "com.paytm.business",                         // Paytm for Business
            "net.one97.paytm",                            // Paytm
            "com.phonepe.app",                            // PhonePe
            "com.phonepe.app.business",                   // PhonePe Business
            "com.sbi.upi",                                // BHIM SBI Pay
            "com.sbi.lotusintouch",                       // YONO SBI
        )

        // Remember what was handed to the Outbox for this long, so the
        // every-minute scan of the notification bar doesn't queue it again.
        private const val SENT_MEMORY_MS = 12 * 60 * 60 * 1000L

        // A payment notification that just arrived but is older than this is an
        // old one shown again (after a restart Android hands over what is still
        // in the notification bar, yesterday's payments included): not sent.
        private const val TOO_OLD_MS = 30 * 60 * 1000L

        // Notifications found in the bar by the scan may be older: one missed
        // while the reader was down is still worth sending. The server drops
        // anything from an earlier day and anything it already has.
        private const val CATCH_UP_MS = 6 * 60 * 60 * 1000L

        private val MONEY = Regex("(₹|rs\\.?|inr)\\s*[0-9]", RegexOption.IGNORE_CASE)

        private val _connected = MutableStateFlow(false)
        /** Android is delivering notifications to this reader. */
        val connected: StateFlow<Boolean> = _connected

        /** Last time any app's notification reached the reader (0 = none yet). */
        @Volatile var lastAnyAt = 0L
            private set

        /** Last time a UPI payment notification was sent to the server (0 = none yet). */
        @Volatile var lastPaymentAt = 0L
            private set

        /** Payments found in the notification bar that the reader had missed (since app start). */
        @Volatile var recoveredCount = 0
            private set

        private var instance: WeakReference<UpiNotificationListener>? = null

        // clientRefs already handed to the Outbox, with when (shared by live and scan)
        private val sent = LinkedHashMap<String, Long>()

        /**
         * Look through the notification bar for payments not sent yet. Called by
         * the gateway service every minute; does nothing while disconnected.
         */
        fun scanActive() {
            instance?.get()?.scanBar()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = WeakReference(this)
        _connected.value = true
        Log.d(TAG, "Notification reader connected")
        // Anything that came in while the reader was down is still in the bar
        scanBar()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _connected.value = false
        Log.w(TAG, "Notification reader disconnected, asking to reconnect")
        try {
            NotificationListenerService.requestRebind(android.content.ComponentName(this, UpiNotificationListener::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "requestRebind failed", e)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Any notification (an SMS, WhatsApp…) shows the reader is alive.
        lastAnyAt = System.currentTimeMillis()
        _connected.value = true
        if (sbn != null) handle(sbn, fromScan = false)
    }

    private fun scanBar() {
        val active = try {
            activeNotifications
        } catch (e: Exception) {
            // Thrown when Android has just disconnected the reader
            Log.w(TAG, "Could not read the notification bar", e)
            null
        } ?: return
        var found = 0
        for (sbn in active) {
            if (sbn.packageName in UPI_PACKAGES) found += handle(sbn, fromScan = true)
        }
        if (found > 0) {
            recoveredCount += found
            Log.w(TAG, "Found $found payment(s) in the notification bar that had not been sent")
        }
    }

    /** Send one notification's payments that were not sent yet. Returns how many were sent. */
    private fun handle(sbn: StatusBarNotification, fromScan: Boolean): Int {
        if (sbn.packageName !in UPI_PACKAGES) return 0
        val n = sbn.notification ?: return 0

        // Group summaries ("3 new payments") and ongoing ones are not payments.
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return 0
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return 0

        val extras = n.extras ?: return 0
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()

        val eventTime = if (n.`when` > 0) n.`when` else sbn.postTime
        val now = System.currentTimeMillis()
        if (now - eventTime > (if (fromScan) CATCH_UP_MS else TOO_OLD_MS)) {
            if (!fromScan) Log.d(TAG, "Skipping old notification from ${sbn.packageName}: $title")
            return 0
        }

        // Some apps put several payments in one notification, one per line
        // ("₹50 received from A", "₹20 received from B"). Each line is a payment.
        // Such a notification grows as payments come in (its time changes), so a
        // line is known by the notification and its own text only.
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.map { it.toString() }
            ?.filter { MONEY.containsMatchIn(it) }
            .orEmpty()
        if (lines.size > 1) {
            return lines.count { line ->
                send(sbn, title, line, eventTime, now, Outbox.refFor("notif-line", sbn.packageName, sbn.key, title, line))
            }
        }

        if (title.isBlank() && text.isBlank()) return 0
        // Cheap filter: only notifications that mention money go to the server.
        if (!MONEY.containsMatchIn("$title $text")) return 0
        // Two ₹1 payments from the same person have the same text, so text alone
        // can't tell them apart. An update of one notification keeps its key and
        // its "when" time; a new payment gets a new one.
        val ref = Outbox.refFor("notif", sbn.packageName, sbn.key, eventTime, title, text)
        return if (send(sbn, title, text, eventTime, now, ref)) 1 else 0
    }

    private fun send(sbn: StatusBarNotification, title: String, text: String, eventTime: Long, now: Long, ref: String): Boolean {
        synchronized(sent) {
            sent.entries.removeAll { now - it.value > SENT_MEMORY_MS }
            if (sent.containsKey(ref)) return false
            sent[ref] = now
        }

        Log.d(TAG, "💰 ${sbn.packageName}: $title — $text")

        val payload = JSONObject().apply {
            put("package", sbn.packageName)
            put("title", title)
            put("text", text)
            put("postedAt", eventTime)
            put("clientRef", ref)
        }
        Outbox.enqueue(applicationContext, "incoming_notification", payload)
        lastPaymentAt = now
        return true
    }
}
