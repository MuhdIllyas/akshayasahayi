package com.akshayasahayi.companion.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.akshayasahayi.companion.services.GatewayService
import com.akshayasahayi.companion.storage.PreferencesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

/**
 * Starts the gateway service after the phone restarts (power cut, update) and
 * after this app is updated. Before, nothing was sent after a restart until
 * someone opened the app. Only for a paired phone.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" // some Xiaomi / HTC phones
        ) return

        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Locked boot: the saved login can't be read until the phone is unlocked;
                // BOOT_COMPLETED follows and tries again.
                val token = try {
                    PreferencesManager(app).jwtTokenFlow.firstOrNull()
                } catch (e: Exception) {
                    null
                }
                if (token != null) {
                    Log.d("BootReceiver", "$action: starting the gateway service")
                    ContextCompat.startForegroundService(app, Intent(app, GatewayService::class.java))
                }
            } catch (e: Exception) {
                Log.e("BootReceiver", "Could not start the gateway service", e)
            } finally {
                pending.finish()
            }
        }
    }
}
