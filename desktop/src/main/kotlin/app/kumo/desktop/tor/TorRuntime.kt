package app.kumo.desktop.tor

import app.kumo.desktop.t

import com.example.tuio.crypto.Onion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.freehaven.tor.control.TorControlCommands
import net.freehaven.tor.control.TorControlConnection
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

sealed interface TorState {
    data object Off : TorState
    data class Starting(val progress: Int, val summary: String) : TorState
    data object Online : TorState
    data class Error(val message: String) : TorState
}

/**
 * Tor on the desktop: the tor of the Tor Expert Bundle shipped with the app ([NativeTools]) runs as
 * a child process with a private data directory, and is driven over its control port with jtorctl, like
 * TorService on the phone. Tor is told it is owned by this process (`__OwningControllerProcess` and
 * TAKEOWNERSHIP), so it exits with the app even if the app is killed.
 */
class TorRuntime(
    private val baseDir: File,
    private val bridges: () -> BridgePlan = { BridgePlan.Direct },
    private val proxy: () -> ProxyPlan = { ProxyPlan.None },
) {

    private val _state = MutableStateFlow<TorState>(TorState.Off)
    val state: StateFlow<TorState> = _state.asStateFlow()

    /** SOCKS port for outgoing connections (0 until Tor is running). */
    @Volatile var socksPort: Int = 0
        private set

    private val mutex = Mutex()
    private var process: Process? = null
    private var control: TorControlConnection? = null
    private val published = mutableSetOf<String>()
    private val log = ArrayDeque<String>()

    private val dataDir get() = File(baseDir, "tor")
    /** Where earlier versions extracted kmp-tor's tor 0.4.9.5: removed, it must never run again. */
    private val oldBinDir get() = File(baseDir, "tor-bin")

    /** Starts Tor (once) and waits for the first circuit. */
    suspend fun start() = mutex.withLock {
        if (_state.value == TorState.Online) return@withLock
        watchNetwork()
        _state.value = TorState.Starting(0, "Avvio di Tor")
        try {
            val c = control ?: withContext(Dispatchers.IO) {
                // Bridges or a proxy chosen but not usable now: Tor stays off (never silently
                // direct). Read here, off the UI thread: the system proxy may need a lookup.
                val plan = bridges()
                if (plan is BridgePlan.Blocked) throw IOException(plan.reason)
                val via = proxy()
                if (via is ProxyPlan.Blocked) throw IOException(via.reason)
                launch(plan, via)
            }.also { control = it }
            while (true) {
                val p = process
                if (p == null || !p.isAlive) throw IOException("Tor si è chiuso: ${lastLog()}")
                val established = runCatching { c.getInfo("status/circuit-established") }.getOrNull()
                if (established?.trim() == "1") break
                val phase = runCatching { c.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
                val progress = Regex("""PROGRESS=(\d+)""").find(phase)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val summary = Regex("""SUMMARY="([^"]*)""").find(phase)?.groupValues?.get(1) ?: t("Connessione alla rete Tor")
                _state.value = TorState.Starting(progress, summary)
                delay(500)
            }
            _state.value = TorState.Online
        } catch (e: Exception) {
            stopLocked()
            _state.value = TorState.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Publishes an onion service with our key: virtual port 80 is forwarded to [localPort] on
     * 127.0.0.1. Returns the .onion address.
     */
    suspend fun publish(seed: ByteArray, publicKey: ByteArray, localPort: Int): String = mutex.withLock {
        val address = Onion.address(publicKey)
        if (address in published) return@withLock address
        val c = requireNotNull(control) { "Tor non avviato" }
        val reply = withContext(Dispatchers.IO) {
            c.addOnion(Onion.torKeyBlob(seed), mapOf(VIRTUAL_PORT to "127.0.0.1:$localPort"))
        }
        val serviceId = reply[TorControlCommands.HS_ADDRESS]
        check(serviceId == null || "$serviceId.onion" == address) { "Indirizzo onion diverso da quello di Tor" }
        published += address
        address
    }

    /**
     * Republishes an onion service: same address, but Tor picks new introduction points and
     * uploads a new descriptor. For when nobody can reach us anymore, without restarting Tor.
     */
    suspend fun republish(seed: ByteArray, publicKey: ByteArray, localPort: Int): String {
        val address = Onion.address(publicKey)
        mutex.withLock {
            withContext(Dispatchers.IO) { runCatching { control?.delOnion(address.removeSuffix(".onion")) } }
            published -= address
        }
        return publish(seed, publicKey, localPort)
    }

    /**
     * Tor "new identity": fresh circuits for new connections and, above all, a cleared cache of
     * onion descriptors and failed introduction points (a contact who restarted has new ones).
     * Open connections are not touched. Tor itself limits it to once every 10 seconds.
     */
    fun newIdentity() {
        runCatching { control?.signal("NEWNYM") }
    }

    /** Network usable as far as we can tell: a routable interface, and Tor does not see it down. */
    internal var networkUsable: () -> Boolean = {
        LocalNetwork.hasNetwork() && getInfo("network-liveness")?.trim() != "down"
    }

    private val connectFailures = ConnectFailures()

    /** Outcome of a connection through Tor (the Tor part only, not the handshake that follows). */
    fun reportConnect(ok: Boolean) {
        if (connectFailures.report(ok, if (ok) true else networkUsable())) newIdentity()
    }

    /**
     * Still unreachable after republishing: at the next start Tor begins with a clean state (new
     * guards), as after a fresh install. Kumo's keys, contacts and messages are not affected.
     */
    fun requestStateReset() {
        runCatching { File(baseDir, STATE_RESET_FLAG).createNewFile() }
    }

    val stateResetPending: Boolean get() = File(baseDir, STATE_RESET_FLAG).exists()

    /** Deletes Tor's `state` (guards, path statistics) if a reset was requested; the network cache stays. */
    internal fun applyPendingStateReset(): Boolean {
        val flag = File(baseDir, STATE_RESET_FLAG)
        if (!flag.exists()) return false
        val state = File(dataDir, "state")
        val ok = !state.exists() || state.delete()
        if (ok) flag.delete()
        return ok
    }

    private val _networkChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** The computer changed network or woke from sleep: worth retrying connections now. */
    val networkChanges: SharedFlow<Unit> = _networkChanges

    private val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watcher: Job? = null

    /**
     * Watches the local interfaces (no traffic) and the wall clock: after a network change or a
     * resume from sleep, circuits are stale and backoffs may be long, so everyone retries now.
     */
    private fun watchNetwork() {
        if (watcher != null) return
        watcher = watchScope.launch {
            var last = LocalNetwork.fingerprint()
            var tick = System.currentTimeMillis()
            while (isActive) {
                delay(WATCH_EVERY)
                val now = System.currentTimeMillis()
                val fp = LocalNetwork.fingerprint()
                val resumed = now - tick > WATCH_EVERY + 45_000
                tick = now
                if (fp != last || resumed) {
                    last = fp
                    onNetworkEvent()
                }
            }
        }
    }

    internal fun onNetworkEvent() {
        connectFailures.reset()
        if (_state.value == TorState.Online) newIdentity()
        _networkChanges.tryEmit(Unit)
    }

    /** Removes an onion service published with [publish]. */
    suspend fun unpublish(address: String) = mutex.withLock {
        withContext(Dispatchers.IO) { runCatching { control?.delOnion(address.removeSuffix(".onion")) } }
        published -= address
    }

    /** Raw GETINFO, for diagnostics (null if Tor is not running or the key is unknown). */
    fun getInfo(key: String): String? = runCatching { control?.getInfo(key) }.getOrNull()

    fun stop() {
        synchronized(this) { stopLocked() }
        _state.value = TorState.Off
    }

    /** New bridge settings: Tor starts again with them (onion services are published again by their owners). */
    suspend fun restart() {
        stop()
        start()
    }

    /** Bridges in use by the running Tor (for the status bar). */
    @Volatile var usingBridges: Boolean = false
        private set

    /** The proxy the running Tor goes through (null = none), for the status bar and Settings. */
    @Volatile var usingProxy: ProxyServer? = null
        private set

    private var relay: ProxyRelay? = null

    private fun stopLocked() {
        runCatching { control?.shutdownTor("SHUTDOWN") }
        control = null
        process?.let { p -> if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly() }
        process = null
        relay?.close(); relay = null
        socksPort = 0
        published.clear()
    }

    private fun launch(plan: BridgePlan, via: ProxyPlan = ProxyPlan.None): TorControlConnection {
        dataDir.mkdirs()
        applyPendingStateReset()
        val portFile = File(dataDir, "control.port").apply { delete() }
        val cookieFile = File(dataDir, "control_auth_cookie")
        if (oldBinDir.exists()) oldBinDir.deleteRecursively()
        val torExe = NativeTools.tor() ?: throw IOException(t("Manca il programma Tor in questa installazione"))
        val geoip = NativeTools.geoip()
        val geoip6 = NativeTools.geoip6()
        val bridgeConf = mutableListOf<String>()
        var workDir = dataDir
        if (plan is BridgePlan.Use) {
            // Defense in depth: the lines already went through Bridges.parse (one line each,
            // printable ASCII), so none can add other options to Tor.
            val lines = plan.lines.filter { l -> l.isNotBlank() && l.all { it.code in 0x21..0x7E || it == ' ' } }
            if (lines.isEmpty()) throw IOException(t("Nessun bridge valido"))
            bridgeConf += "UseBridges 1"
            // Only the transports these bridges use: Tor holds every bridge back until all its
            // transport programs are up, and Snowflake refuses to run behind a proxy (it would be
            // restarted forever, keeping meek or obfs4 waiting too).
            val used = lines.mapNotNull { Bridges.transportOf(it) }.toSet()
            if ("snowflake" in used && via is ProxyPlan.Use) throw IOException(t("Snowflake non passa da un proxy: con un proxy scegli tra i bridge meek o WebTunnel."))
            if (used.isNotEmpty()) {
                val pt = Bridges.lyrebird() ?: throw IOException(t("Manca il programma per i bridge (lyrebird) in questa installazione"))
                if (!pt.canExecute()) pt.setExecutable(true, true)
                // Tor splits this option on spaces: lyrebird is started from its own folder
                // (Tor's working directory) with a relative path, so the install path may contain spaces.
                workDir = pt.parentFile
                val exec = if (pt.name.endsWith(".exe")) ".\\${pt.name}" else "./${pt.name}"
                val others = used - "snowflake"
                if (others.isNotEmpty()) bridgeConf += "ClientTransportPlugin ${others.sorted().joinToString(",")} exec $exec"
                if ("snowflake" in used) bridgeConf += "ClientTransportPlugin snowflake exec $exec"
            }
            lines.forEach { bridgeConf += "Bridge $it" }
        }
        usingBridges = plan is BridgePlan.Use
        // The proxy also goes over the control port only, never into the torrc. With a user name
        // and password Tor gets the local relay instead (see ProxyRelay): the real password
        // stays in this process.
        relay?.close(); relay = null
        val forTor = if (via is ProxyPlan.Use && via.user != null && via.server.type != ProxyType.SOCKS4) {
            val r = ProxyRelay(via.server, via.user, via.password.orEmpty()).also { relay = it }
            ProxyPlan.Use(r.local, r.localUser, r.localPassword)
        } else via
        bridgeConf += Proxies.torOptions(forTor, direct = plan !is BridgePlan.Use)
        usingProxy = (via as? ProxyPlan.Use)?.server
        val torrc = File(dataDir, "torrc").apply {
            writeText(
                listOf(
                    "DataDirectory ${dataDir.absolutePath.q()}",
                    "SocksPort 127.0.0.1:auto IsolateDestAddr IsolateDestPort",
                    "ControlPort 127.0.0.1:auto",
                    "ControlPortWriteToFile ${portFile.absolutePath.q()}",
                    "CookieAuthentication 1",
                    "CookieAuthFile ${cookieFile.absolutePath.q()}",
                    // GeoIP only helps Tor pick and show relays by country; without it Tor still works.
                    geoip?.let { "GeoIPFile ${it.absolutePath.q()}" },
                    geoip6?.let { "GeoIPv6File ${it.absolutePath.q()}" },
                    "__OwningControllerProcess ${ProcessHandle.current().pid()}",
                    "AvoidDiskWrites 1",
                    "ClientOnly 1",
                    // No traffic until the controller has set the bridges (or confirmed none):
                    // they are given over the control port, so they are never written in this file.
                    "DisableNetwork 1",
                ).filterNotNull().joinToString("\n", postfix = "\n")
            )
        }
        if (!torExe.canExecute()) torExe.setExecutable(true, true)
        // "--defaults-torrc" pointing nowhere: no torrc of the system (/etc/tor/torrc...) is read.
        val p = ProcessBuilder(torExe.absolutePath, "--defaults-torrc", File(dataDir, "torrc-defaults-none").absolutePath, "-f", torrc.absolutePath)
            .directory(workDir)
            .redirectErrorStream(true)
            .also { NativeTools.configure(it.environment(), torExe) }
            .start()
        process = p
        // Drains Tor's output (a full pipe would block it) keeping the last lines for errors.
        Thread({
            p.inputStream.bufferedReader().forEachLine { line ->
                synchronized(log) { log.addLast(line); while (log.size > 20) log.removeFirst() }
            }
        }, "tor-log").apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + 30_000
        while (!portFile.exists() || portFile.length() == 0L) {
            if (!p.isAlive) throw IOException("Tor non si è avviato: ${lastLog()}")
            if (System.currentTimeMillis() > deadline) throw IOException("Tor non risponde")
            Thread.sleep(100)
        }
        val (host, port) = Regex("""PORT=([\d.]+):(\d+)""").find(portFile.readText())
            ?.destructured ?: throw IOException("Porta di controllo non valida")
        val socket = Socket().apply { connect(InetSocketAddress(host, port.toInt()), 5_000) }
        val c = TorControlConnection(socket)
        c.launchThread(true)
        c.authenticate(cookieFile.readBytes())
        c.takeOwnership()
        c.resetConf(listOf("__OwningControllerProcess"))
        if (bridgeConf.isNotEmpty()) c.setConf(bridgeConf)
        c.setConf("DisableNetwork", "0")
        socksPort = Regex("""127\.0\.0\.1:(\d+)""").find(c.getInfo("net/listeners/socks").orEmpty())
            ?.groupValues?.get(1)?.toInt() ?: throw IOException("Porta SOCKS sconosciuta")
        return c
    }

    private fun lastLog(): String = synchronized(log) { log.lastOrNull().orEmpty() }

    /** Tor's last output lines (notice level: no addresses of contacts), for diagnostics and tests. */
    internal fun recentLog(): List<String> = synchronized(log) { log.toList() }

    private fun String.q() = "\"" + replace("\\", "\\\\") + "\""

    companion object {
        const val VIRTUAL_PORT = 80
        private const val STATE_RESET_FLAG = "tor_state_reset"
        private const val WATCH_EVERY = 20_000L
    }
}
