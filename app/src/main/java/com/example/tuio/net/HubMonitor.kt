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
 * The phone can act as a \"hub\" for its groups: it is charging AND on an unmetered network
 * (Wi-Fi or cable), and the user has not disabled it. As a hub it spreads messages to all members
 * and keeps connections open longer: it costs battery and data that don't matter at that moment.
 */
class HubMonitor(context: Context, enabled: StateFlow<Boolean>, scope: CoroutineScope) {
    private val charging = MutableStateFlow(false)
    private val unmetered = MutableStateFlow(false)

    /** true = right now I act as a hub for my groups. */
    val isHub: StateFlow<Boolean> = combine(enabled, charging, unmetered) { on, power, wifi -> on && power && wifi }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        val app = context.applicationContext
        // Charging state: the \"sticky\" broadcast gives the current state right away, then the changes.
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
        // Network: \"unmetered\" = Wi-Fi or cable (and not a phone hotspot, which is metered).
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
