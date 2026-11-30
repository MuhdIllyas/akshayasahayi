package com.akshayasahayi.companion.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import android.util.Log
import com.akshayasahayi.companion.api.ApiClient
import com.akshayasahayi.companion.api.SocketHandler
import com.akshayasahayi.companion.models.HeartbeatRequest
import com.akshayasahayi.companion.storage.PreferencesManager
import com.akshayasahayi.companion.utils.HardwareUtils
import com.akshayasahayi.companion.utils.NotificationReader
import com.akshayasahayi.companion.utils.Outbox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class GatewayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()

        // This is the persistent notification that keeps the app alive
        val notification = NotificationCompat.Builder(this, "GATEWAY_CHANNEL")
            .setContentTitle("Akshaya Gateway Active")
            .setContentText("Forwarding OTPs and UPI payments to Sahayi.")
            .setSmallIcon(android.R.drawable.ic_dialog_info) // Replace with your app's icon later
            .setOngoing(true)
            .build()

        // Tell Android this is a foreground service. On Android 14+ it is a
        // "remote messaging" service (forwarding messages to another device),
        // which may run all day. "Data sync" is limited to 6 hours a day on
        // Android 15+, after which Android stopped this service and nothing was
        // sent until someone opened the app.
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                    startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(1, notification)
            }
        } catch (e: Exception) {
            // Android refused (e.g. started from the background on a strict phone).
            // The next app open or reboot starts it again.
            Log.e("GatewayService", "Could not start as a foreground service", e)
            stopSelf()
            return START_NOT_STICKY
        }

        Outbox.init(this)

        // Every minute, from the service (not only while the dashboard screen is
        // open): keep the server connection, resend anything waiting, keep the
        // UPI notification reader connected, and tell the server how we are.
        if (loop?.isActive != true) {
            loop = scope.launch {
                val prefs = PreferencesManager(applicationContext)
                while (isActive) {
                    val token = prefs.jwtTokenFlow.firstOrNull()
                    if (token != null) {
                        SocketHandler.establishConnection(token)
                        // Reconnect if the connection dropped and stopped retrying
                        SocketHandler.ensureConnected()
                        Outbox.flush()
                        NotificationReader.ensureConnected(applicationContext)
                        // Send any payment still in the notification bar that was missed
                        UpiNotificationListener.scanActive()
                        sendHeartbeat(token)
                    }
                    delay(60_000)
                }
            }
        }

        // START_STICKY tells Android to restart this service immediately if it ever crashes
        return START_STICKY
    }

    private suspend fun sendHeartbeat(token: String) {
        try {
            val ctx = applicationContext
            ApiClient.apiService.sendHeartbeat(
                "Bearer $token",
                HeartbeatRequest(
                    batteryLevel = HardwareUtils.getBatteryPercentage(ctx),
                    networkStatus = "Connected",
                    appVersion = NotificationReader.appVersion(ctx),
                    notificationAccess = NotificationReader.hasAccess(ctx),
                    readerConnected = UpiNotificationListener.connected.value,
                    lastPaymentNotificationAt = UpiNotificationListener.lastPaymentAt.takeIf { it > 0 },
                    lastAnyNotificationAt = UpiNotificationListener.lastAnyAt.takeIf { it > 0 },
                    socketConnected = SocketHandler.isConnected.value,
                    outboxPending = Outbox.pending.value,
                    recoveredPayments = UpiNotificationListener.recoveredCount,
                    batteryUnrestricted = HardwareUtils.isBatteryUnrestricted(ctx),
                )
            )
        } catch (e: Exception) {
            Log.w("GatewayService", "Heartbeat failed: ${e.message}")
        }
    }

    // Android 15+ calls this when a foreground service runs past its time limit.
    // It must stop at once or the app crashes. (Remote messaging has no limit;
    // this is only a safety net.) The next reboot or app open starts it again.
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w("GatewayService", "Android ended the background service (time limit)")
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null // We don't need to bind to this service
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "GATEWAY_CHANNEL",
                "Gateway Background Service",
                NotificationManager.IMPORTANCE_LOW // Low importance so it doesn't beep/vibrate constantly
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }
}
