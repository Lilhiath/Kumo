package com.example.tuio.net

import android.Manifest
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.tuio.TuIoApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Servizio in primo piano della chiamata (tipo "microfono"): finché c'è una chiamata in uscita o
 * in corso, la voce continua anche con Kumo in background o lo schermo spento. Mostra la notifica
 * fissa della chiamata (nome, durata, pulsante Riaggancia) e si ferma da solo a chiamata finita.
 *
 * Android permette di avviarlo solo con Kumo in primo piano: lo avvia [CallManager] quando chiami
 * o rispondi (sempre da Kumo aperta, anche rispondendo dalla notifica: si apre Kumo).
 */
class CallService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val calls = (application as TuIoApp).container.connections.calls
        val notifier = (application as TuIoApp).container.notifier
        val state = calls?.state?.value
        val contactId = state?.contactIdOrNull()
        if (calls == null || contactId == null || state is CallState.Ended) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!foreground) {
            val ok = runCatching {
                val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                ServiceCompat.startForeground(this, Notifier.CALL_ONGOING_ID, notifier.ongoingCall(state, calls.peer), type)
            }
            if (ok.isFailure) {
                // Senza servizio la chiamata funziona lo stesso, ma solo con Kumo aperta.
                Log.w(TAG, "Servizio chiamata non avviato: ${ok.exceptionOrNull()?.javaClass?.simpleName}")
                stopSelf()
                return START_NOT_STICKY
            }
            foreground = true
        }
        // La notifica segue la chiamata ("Chiamata in corso…" → durata); a chiamata finita si chiude.
        watcher?.cancel()
        watcher = scope.launch {
            calls.state.collect { s ->
                when (s) {
                    is CallState.Outgoing, is CallState.Active -> notifier.updateOngoingCall(s, calls.peer)
                    else -> stopEverything()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopEverything() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CallService"

        /**
         * Avvio (solo con Kumo in primo piano e il permesso del microfono: altrimenti Android
         * rifiuterebbe il servizio). startService e non startForegroundService: se qualcosa va
         * storto non c'è l'obbligo dei 5 secondi che farebbe chiudere l'app.
         */
        fun start(context: Context) {
            if (!AppVisibility.foreground) return
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            runCatching { context.startService(Intent(context, CallService::class.java)) }
                .onFailure { Log.w(TAG, "Avvio non riuscito: ${it.javaClass.simpleName}") }
        }
    }
}

/** Pulsanti nelle notifiche di chiamata: Rifiuta (in arrivo) e Riaggancia (in corso). */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val calls = (context.applicationContext as TuIoApp).container.connections.calls ?: return
        when (intent.action) {
            ACTION_DECLINE -> calls.decline()
            ACTION_HANG_UP -> calls.hangUp()
        }
    }

    companion object {
        const val ACTION_DECLINE = "app.kumo.messenger.call.DECLINE"
        const val ACTION_HANG_UP = "app.kumo.messenger.call.HANG_UP"
    }
}

fun CallState.contactIdOrNull(): Long? = when (this) {
    is CallState.Outgoing -> contactId
    is CallState.Incoming -> contactId
    is CallState.Active -> contactId
    is CallState.Ended -> contactId
    CallState.Idle -> null
}
