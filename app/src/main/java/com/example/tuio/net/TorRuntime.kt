package com.example.tuio.net

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.example.tuio.crypto.Onion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.freehaven.tor.control.TorControlCommands
import org.torproject.jni.TorService

/** Tor network state, shown in the UI. */
sealed interface TorState {
    data object Off : TorState
    data class Starting(val progress: Int, val summary: String) : TorState
    data object Online : TorState
    data class Error(val message: String) : TorState
}

/**
 * Tor built into the app (no external app such as Orbot required).
 * - Publishes our onion services: whoever knows our key can reach us anywhere, even behind NAT
 *   or a mobile network, without any server and without knowing our IP.
 * - Exposes a local SOCKS proxy to connect to the contacts' onion services.
 */
class TorRuntime(private val context: Context) {

    private val _state = MutableStateFlow<TorState>(TorState.Off)
    val state: StateFlow<TorState> = _state.asStateFlow()

    @Volatile private var service: TorService? = null
    private val published = mutableSetOf<String>()
    private val mutex = Mutex()
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as TorService.LocalBinder).service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            _state.value = TorState.Error("Tor si è fermato")
        }
    }

    val socksPort: Int? get() = service?.socksPort?.takeIf { it > 0 && _state.value == TorState.Online }

    /** Starts Tor (once per process) and waits for the first circuit. */
    suspend fun start() = mutex.withLock {
        if (_state.value == TorState.Online) return@withLock
        _state.value = TorState.Starting(0, "Avvio di Tor")
        if (!bound) {
            applyPendingStateReset()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { writeTorrc(bridgeConfig()) }
            bound = context.bindService(Intent(context, TorService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
        while (true) {
            val s = service
            val control = s?.torControlConnection
            if (control != null && s.socksPort > 0) {
                val established = runCatching { control.getInfo("status/circuit-established") }.getOrNull()
                if (established?.trim() == "1") break
                val phase = runCatching { control.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
                val progress = Regex("""PROGRESS=(\d+)""").find(phase)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val summary = Regex("""SUMMARY="([^"]*)"""").find(phase)?.groupValues?.get(1) ?: "Connessione alla rete Tor"
                _state.value = TorState.Starting(progress, summary)
            }
            delay(1_000)
        }
        _state.value = TorState.Online
    }

    /**
     * Publishes an onion service with our key: virtual port 80 is forwarded to [localPort] on
     * 127.0.0.1. Returns the .onion address.
     */
    suspend fun publish(seed: ByteArray, publicKey: ByteArray, localPort: Int): String = mutex.withLock {
        val address = Onion.address(publicKey)
        if (address in published) return@withLock address
        val control = requireNotNull(service?.torControlConnection) { "Tor non avviato" }
        val reply = control.addOnion(Onion.torKeyBlob(seed), mapOf(VIRTUAL_PORT to "127.0.0.1:$localPort"))
        val serviceId = reply[TorControlCommands.HS_ADDRESS]
        if (serviceId != null && "$serviceId.onion" != address) {
            // Never the addresses themselves in the log (they identify the account).
            Log.e(TAG, "Indirizzo onion calcolato diverso da quello di Tor")
        }
        published += address
        address
    }

    /**
     * Republishes an onion service: same address, but Tor picks new introduction points and
     * uploads a new descriptor. Needed when nobody can reach us anymore (introduction points
     * down, stale descriptor) without restarting the app.
     */
    suspend fun republish(seed: ByteArray, publicKey: ByteArray, localPort: Int): String {
        val address = Onion.address(publicKey)
        mutex.withLock {
            val control = service?.torControlConnection ?: return address
            runCatching { control.delOnion(address.removeSuffix(".onion")) }
                .onFailure { Log.w(TAG, "DEL_ONION non riuscito: ${it.message}") }
            published -= address
        }
        return publish(seed, publicKey, localPort)
    }

    /**
     * Tor "new identity": fresh circuits for the next connections and, above all, clears the cache
     * of the contacts' onion descriptors and of failed introduction points. If a contact restarted
     * their phone, the old cached descriptor points to introduction points that no longer exist and
     * Tor would keep trying them for hours. Tor itself limits it to once every 10 seconds.
     */
    fun newIdentity() {
        runCatching { service?.torControlConnection?.signal("NEWNYM") }
            .onFailure { Log.w(TAG, "NEWNYM non riuscito: ${it.message}") }
    }

    /**
     * The phone stays unreachable even after republishing the onions: at the next start Tor begins
     * with a clean state (new guards), as after a reinstall. Tor's state survives app updates and
     * may contain faulty or offline guards. Keys, contacts and messages are not affected: they
     * belong to Kumo, not to Tor.
     */
    fun requestStateReset() {
        runCatching { resetFlag().createNewFile() }
    }

    private fun resetFlag() = java.io.File(context.filesDir, "tor_state_reset")

    private fun applyPendingStateReset() {
        val flag = resetFlag()
        if (!flag.exists()) return
        // app_TorService/data/state: chosen guards, circuit statistics. The network cache
        // (consensus, descriptors) stays: it is re-downloaded on its own when it expires anyway.
        val state = java.io.File(java.io.File(context.getDir("TorService", Context.MODE_PRIVATE), "data"), "state")
        val ok = !state.exists() || state.delete()
        Log.i(TAG, "Stato di Tor azzerato: ${if (ok) "guardie nuove" else "non riuscito"}")
        flag.delete()
    }

    /** Does Tor still answer commands? (false = the Tor process stopped or is stuck). */
    fun isAlive(): Boolean {
        val control = service?.torControlConnection ?: return false
        return runCatching { control.getInfo("version") != null }.getOrDefault(false)
    }

    /** Tor's internal state (for diagnostic logs). */
    fun diagnostics(): String {
        val control = service?.torControlConnection ?: return "no control"
        fun info(key: String) = runCatching { control.getInfo(key)?.trim() }.getOrElse { "err:${it.message}" }
        return "state=${_state.value} circuit=${info("status/circuit-established")} liveness=${info("network-liveness")} " +
            "dormant=${info("dormant")} onions=${info("onions/current")?.lines()?.size}"
    }

    /**
     * Hardened Tor configuration (overrides tor-android's defaults):
     * - SOCKS on a random, local-only port, with a separate circuit per destination: connections
     *   to different contacts share no circuits and cannot be correlated.
     * - No HTTP proxy: not needed and it would be one more open port on the phone.
     * - Fewer disk writes.
     * - Guards (first hop of circuits) that make too many circuits fail are dropped: Tor keeps
     *   them for months and, since they survive app updates, a faulty guard can make the phone
     *   unreachable until it changes.
     */
    private fun writeTorrc(bridges: String) = runCatching {
        TorService.getTorrc(context).writeText(
            """
            SocksPort 127.0.0.1:auto IsolateDestAddr IsolateDestPort
            HTTPTunnelPort 0
            AvoidDiskWrites 1
            SafeLogging 1
            """.trimIndent() + "\n" + bridges +
                // Debug builds only: Tor log in logcat (tag "Tor") for diagnosis.
                (if (com.example.tuio.BuildConfig.DEBUG) "Log notice syslog\n" else "")
        )
    }.onFailure { Log.e(TAG, "Impossibile scrivere torrc", it) }

    /** Bridge transports (obfs4, Snowflake...) in the same process: only one per app. */
    private val transports by lazy {
        IPtProxy.Controller(
            java.io.File(context.filesDir, "pt").apply { mkdirs() }.path, false, false, "",
            object : IPtProxy.OnTransportEvents {
                override fun connected(name: String?) { Log.i(TAG, "Bridge: $name collegato") }
                override fun error(name: String?, error: java.lang.Exception?) { Log.w(TAG, "Bridge: $name errore ${error?.javaClass?.simpleName}") }
                // Called on every closed session (Tor opens and closes them): the transport keeps listening.
                override fun stopped(name: String?, error: java.lang.Exception?) { if (error != null) Log.w(TAG, "Bridge: $name sessione chiusa con errore") }
            },
        ).apply {
            snowflakeBrokerUrl = Bridges.SNOWFLAKE_URL
            snowflakeFrontDomains = Bridges.SNOWFLAKE_FRONTS
            snowflakeIceServers = Bridges.SNOWFLAKE_ICE
        }
    }

    /** Active bridges (Settings): starts the needed transports and returns the lines for torrc. */
    private fun bridgeConfig(): String = runCatching {
        val lines = Bridges.activeLines(context)
        if (lines.isEmpty()) return@runCatching ""
        val plugins = lines.mapNotNull(Bridges::transportOf).toSet().mapNotNull { name ->
            runCatching {
                transports.start(name, "")
                val port = transports.port(name)
                if (port > 0) "ClientTransportPlugin $name socks5 127.0.0.1:$port" else null
            }.onFailure { Log.w(TAG, "Trasporto $name non avviato: ${it.message}") }.getOrNull()
        }
        // Even if no transport starts, NEVER silently fall back to direct Tor: whoever chose bridges
        // may be somewhere using Tor openly is risky. Better not to connect.
        val usable = lines.filter { l -> Bridges.transportOf(l).let { t -> t == null || plugins.any { it.startsWith("ClientTransportPlugin $t ") } } }
            .ifEmpty { lines }
        Log.i(TAG, "Bridge attivi: ${usable.size} (${Bridges.mode(context)})")
        (listOf("UseBridges 1") + plugins + usable.map { "Bridge $it" }).joinToString("\n", postfix = "\n")
    }.onFailure { Log.e(TAG, "Configurazione bridge non riuscita", it) }
        .getOrElse { if (Bridges.mode(context) == BridgeMode.OFF) "" else "UseBridges 1\n" } // fails closed

    companion object {
        const val VIRTUAL_PORT = 80
        private const val TAG = "TorRuntime"
    }
}
