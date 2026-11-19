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
 * Servizio in primo piano: tiene in vita Tor e le porte in ascolto, così i contatti possono
 * raggiungerti senza alcun server. La notifica fissa è obbligatoria per Android ed è anche
 * un'indicazione onesta per l'utente.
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
        // Nessun aggiornamento della notifica con lo stato della rete: resta statica e silenziosa.
        // Lo stato della connessione si vede solo dentro l'app.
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

/** Riavvia il servizio dopo l'accensione del telefono, solo se l'identità è già stata creata. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val container = (context.applicationContext as TuIoApp).container
        if (runCatching { container.identity.hasIdentity }.getOrDefault(false)) TuIoService.start(context)
    }
}
