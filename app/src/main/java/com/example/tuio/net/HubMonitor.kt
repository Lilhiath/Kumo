package com.example.tuio.net

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * Il telefono può fare da \"nodo\" per i propri gruppi: è in carica E su una rete non a consumo
 * (Wi-Fi o cavo), e l'utente non l'ha disattivato. Da nodo diffonde i messaggi a tutti i membri e
 * tiene i collegamenti aperti più a lungo: costa batteria e dati che in quel momento non pesano.
 */
class HubMonitor(context: Context, enabled: StateFlow<Boolean>, scope: CoroutineScope) {
    private val charging = MutableStateFlow(false)
    private val unmetered = MutableStateFlow(false)

    /** true = in questo momento faccio da nodo per i miei gruppi. */
    val isHub: StateFlow<Boolean> = combine(enabled, charging, unmetered) { on, power, wifi -> on && power && wifi }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        val app = context.applicationContext
        // Stato della carica: il broadcast \"sticky\" dà subito lo stato attuale, poi i cambiamenti.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                charging.value = when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> true
                    Intent.ACTION_POWER_DISCONNECTED -> false
                    else -> intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                ?.let { receiver.onReceive(app, it) }
        }
        // Rete: \"non a consumo\" = Wi-Fi o cavo (e non un hotspot del telefono, che è a consumo).
        runCatching {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        unmetered.value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    }

                    override fun onLost(network: Network) {
                        unmetered.value = false
                    }
                }
            )
        }
    }
}
