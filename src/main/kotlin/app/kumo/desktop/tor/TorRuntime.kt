package app.kumo.desktop.tor

import com.example.tuio.crypto.Onion
import io.matthewnelson.kmp.tor.common.api.ResourceLoader
import io.matthewnelson.kmp.tor.resource.exec.tor.ResourceLoaderTorExec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 * Tor on the desktop: the tor executable bundled by kmp-tor (Windows, Linux, macOS) runs as a child
 * process with a private data directory, and is driven over its control port with jtorctl, like
 * TorService on the phone. Tor is told it is owned by this process (`__OwningControllerProcess` and
 * TAKEOWNERSHIP), so it exits with the app even if the app is killed.
 */
class TorRuntime(private val baseDir: File) {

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
    private val binDir get() = File(baseDir, "tor-bin")

    /** Starts Tor (once) and waits for the first circuit. */
    suspend fun start() = mutex.withLock {
        if (_state.value == TorState.Online) return@withLock
        _state.value = TorState.Starting(0, "Avvio di Tor")
        try {
            val c = control ?: withContext(Dispatchers.IO) { launch() }.also { control = it }
            while (true) {
                val p = process
                if (p == null || !p.isAlive) throw IOException("Tor si è chiuso: ${lastLog()}")
                val established = runCatching { c.getInfo("status/circuit-established") }.getOrNull()
                if (established?.trim() == "1") break
                val phase = runCatching { c.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
                val progress = Regex("""PROGRESS=(\d+)""").find(phase)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val summary = Regex("""SUMMARY="([^"]*)"""").find(phase)?.groupValues?.get(1) ?: "Connessione alla rete Tor"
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

    private fun stopLocked() {
        runCatching { control?.shutdownTor("SHUTDOWN") }
        control = null
        process?.let { p -> if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly() }
        process = null
        socksPort = 0
        published.clear()
    }

    private fun launch(): TorControlConnection {
        dataDir.mkdirs()
        val portFile = File(dataDir, "control.port").apply { delete() }
        val cookieFile = File(dataDir, "control_auth_cookie")
        val loader = ResourceLoaderTorExec.getOrCreate(binDir) as ResourceLoader.Tor.Exec
        val geoip = loader.extract()
        val torrc = File(dataDir, "torrc").apply {
            writeText(
                listOf(
                    "DataDirectory ${dataDir.absolutePath.q()}",
                    "SocksPort 127.0.0.1:auto IsolateDestAddr IsolateDestPort",
                    "ControlPort 127.0.0.1:auto",
                    "ControlPortWriteToFile ${portFile.absolutePath.q()}",
                    "CookieAuthentication 1",
                    "CookieAuthFile ${cookieFile.absolutePath.q()}",
                    "GeoIPFile ${geoip.geoip.absolutePath.q()}",
                    "GeoIPv6File ${geoip.geoip6.absolutePath.q()}",
                    "__OwningControllerProcess ${ProcessHandle.current().pid()}",
                    "AvoidDiskWrites 1",
                    "ClientOnly 1",
                ).joinToString("\n", postfix = "\n")
            )
        }
        val p = loader.process(Binder) { tor, configureEnv ->
            ProcessBuilder(tor.absolutePath, "-f", torrc.absolutePath)
                .directory(dataDir)
                .redirectErrorStream(true)
                .also { configureEnv(it.environment()) }
                .start()
        }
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
        socksPort = Regex("""127\.0\.0\.1:(\d+)""").find(c.getInfo("net/listeners/socks").orEmpty())
            ?.groupValues?.get(1)?.toInt() ?: throw IOException("Porta SOCKS sconosciuta")
        return c
    }

    private fun lastLog(): String = synchronized(log) { log.lastOrNull().orEmpty() }

    private fun String.q() = "\"" + replace("\\", "\\\\") + "\""

    /** kmp-tor wants a binder from its runtime; a marker is enough to run the executable directly. */
    private object Binder : ResourceLoader.RuntimeBinder

    companion object {
        const val VIRTUAL_PORT = 80
    }
}
