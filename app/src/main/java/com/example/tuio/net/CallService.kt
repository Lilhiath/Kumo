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
 * Foreground service for the call (type "microphone"): while there is an outgoing or ongoing call,
 * the voice keeps going even with Kumo in the background or the screen off. Shows the persistent
 * call notification (name, duration, Hang up button) and stops by itself when the call ends.
 *
 * Android allows starting it only with Kumo in the foreground: [CallManager] starts it when you
 * call or answer (always from an open Kumo, even when answering from the notification: Kumo opens).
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
                // Without the service the call still works, but only with Kumo open.
                Log.w(TAG, "Servizio chiamata non avviato: ${ok.exceptionOrNull()?.javaClass?.simpleName}")
                stopSelf()
                return START_NOT_STICKY
            }
            foreground = true
        }
        // The notification follows the call ("Call in progress…" → duration); it closes when the call ends.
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
         * Start (only with Kumo in the foreground and the microphone permission: otherwise Android
         * would refuse the service). startService and not startForegroundService: if something goes
         * wrong there is no 5-second obligation that would crash the app.
         */
        fun start(context: Context) {
            if (!AppVisibility.foreground) return
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            runCatching { context.startService(Intent(context, CallService::class.java)) }
                .onFailure { Log.w(TAG, "Avvio non riuscito: ${it.javaClass.simpleName}") }
        }
    }
}

/** Buttons in call notifications: Decline (incoming) and Hang up (ongoing). */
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
