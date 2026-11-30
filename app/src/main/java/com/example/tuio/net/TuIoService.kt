package com.example.tuio.net

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.tuio.TuIoApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Foreground service: keeps Tor and the listening ports alive, so contacts can reach you without
 * any server. The persistent notification is mandatory on Android and is also an honest signal
 * to the user.
 */
class TuIoService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        val container = (application as TuIoApp).container
        val notifier = container.notifier
        ServiceCompat.startForeground(
            this,
            Notifier.SERVICE_ID,
            notifier.serviceNotification(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        // No notification updates with the network state: it stays static and silent.
        // The connection state is visible only inside the app.
        container.connections.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, TuIoService::class.java)) }
        }
    }
}

/** Restarts the service after the phone boots, only if the identity has already been created. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val container = (context.applicationContext as TuIoApp).container
        if (runCatching { container.identity.hasIdentity }.getOrDefault(false)) TuIoService.start(context)
    }
}
