package app.kumo.desktop.link

import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import com.example.tuio.crypto.Noise
import com.example.tuio.crypto.Onion
import com.example.tuio.crypto.SecureChannel
import com.example.tuio.link.LinkProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

sealed interface PhoneState {
    data object Connecting : PhoneState
    /** [caps]: what the phone serves beyond the first protocol (LinkProtocol.CAPS; empty = older phone). */
    data class Connected(val phoneName: String, val caps: Set<String> = emptySet()) : PhoneState
    /** Not reachable right now (phone off, offline, Tor slow): retrying. */
    data class Unreachable(val reason: String?) : PhoneState
    /** The phone no longer accepts this computer (removed from its linked computers). */
    data object Removed : PhoneState
}

/**
 * Keeps this computer connected to the linked phone: dials its HIDDEN onion, authenticates with
 * the device key and stays connected (ping every minute), reconnecting when the link drops.
 */
class PhoneSession(private val tor: TorRuntime, private val store: LinkStore, private val phone: PhoneLink) {
    private val _state = MutableStateFlow<PhoneState>(PhoneState.Connecting)
    val state: StateFlow<PhoneState> = _state.asStateFlow()
    /** The phone's chats, mirrored while connected. */
    val chats = LinkedChats()
    /** HTTPS only through Tor: map previews of shared locations. */
    val http = app.kumo.desktop.net.TorHttp { tor.socksPort.takeIf { it > 0 } }
    /** Place names for the location picker (OpenStreetMap, through Tor). */
    val geocoder = app.kumo.desktop.net.Geocoder(http)
    private var job: Job? = null
    @Volatile private var channel: SecureChannel? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            var failures = 0
            var refusals = 0
            while (isActive) {
                tor.state.first { it == TorState.Online }
                _state.value = PhoneState.Connecting
                try {
                    runSession { failures = 0; refusals = 0 }
                    _state.value = PhoneState.Unreachable(null)
                } catch (e: EOFException) {
                    // Closed right after our first message: the phone did not recognize us.
                    if (++refusals >= 2) { _state.value = PhoneState.Removed; return@launch }
                    _state.value = PhoneState.Unreachable(e.message)
                } catch (e: Exception) {
                    _state.value = PhoneState.Unreachable(e.message)
                }
                failures++
                // A network change or resume from sleep cuts the wait short.
                withTimeoutOrNull((5_000L * failures).coerceAtMost(60_000)) { tor.networkChanges.first() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        channel?.close()
    }

    private suspend fun runSession(onConnected: () -> Unit) {
        val socket = Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", tor.socksPort)))
        try {
            socket.soTimeout = 90_000
            try {
                socket.connect(InetSocketAddress.createUnresolved(Onion.address(phone.onionKey), TorRuntime.VIRTUAL_PORT), 90_000)
            } catch (e: Exception) {
                tor.reportConnect(false)
                throw e
            }
            tor.reportConnect(true)
            val hello = LinkProtocol.encode(
                mapOf("t" to LinkProtocol.T_DEVICE, "name" to ThisComputer.name, "platform" to ThisComputer.platform)
            )
            val result = Noise.initiate(socket, store.deviceKey, phone.publicKey, hello, postQuantum = true)
            val reply = LinkProtocol.decode(result.remotePayload)
            if (reply["t"] != LinkProtocol.T_DEVICE_OK) throw IOException("Risposta non valida")
            val ch = result.channel
            channel = ch
            onConnected()
            val caps = reply["caps"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() && it.length <= 32 }.take(32).toSet()
            _state.value = PhoneState.Connected(reply["name"] ?: phone.name, caps)
            chats.sendFrame = { fields -> runCatching { ch.send(LinkProtocol.encode(fields)) }.isSuccess }
            chats.onConnected()
            // Keepalive: the phone ends the session after a while without news.
            val pinger = CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    delay(PING_EVERY)
                    runCatching { ch.send(LinkProtocol.encode(mapOf("t" to LinkProtocol.T_PING))) }
                }
            }
            try {
                socket.soTimeout = (PING_EVERY * 3).toInt()
                while (true) {
                    val f = LinkProtocol.decode(ch.receive())
                    if (f["t"] != LinkProtocol.T_PONG) chats.onFrame(f)
                }
            } finally {
                pinger.cancel()
                chats.sendFrame = null
                chats.onDisconnected()
            }
        } finally {
            channel = null
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val PING_EVERY = 60_000L
    }
}
