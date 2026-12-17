package app.kumo.desktop.account

import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

sealed interface AccountState {
    data object WaitingTor : AccountState
    data object Publishing : AccountState
    /** Published, checking that the address answers through Tor. */
    data object Checking : AccountState
    data object Reachable : AccountState
    data class Error(val message: String) : AccountState
}

/**
 * The running desktop account: its onion service and (from step 4c) the peer connections.
 *
 * The listener is bound to the loopback address only, so nothing on the LAN can connect to it:
 * the only way in is through Tor's onion service. Until the peer protocol exists (4c) every
 * incoming connection is closed at once, without reading a byte.
 */
class AccountService(
    private val tor: TorRuntime,
    val identity: DesktopIdentity,
    val db: MessageDb,
) {
    private val _state = MutableStateFlow<AccountState>(AccountState.WaitingTor)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    private var server: ServerSocket? = null
    private var job: Job? = null
    private var address: String? = null

    fun start(scope: CoroutineScope) {
        if (job != null) return
        val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress()).also { server = it }
        thread(isDaemon = true, name = "account-listener") {
            // Step 4c replaces this with the Noise handshake; nothing is read or answered now.
            runCatching { while (!socket.isClosed) socket.accept().close() }
        }
        job = scope.launch {
            // Tor restarted (bridges, network change): its onion services are gone, publish again.
            tor.state.collectLatest { t ->
                if (t != TorState.Online) {
                    _state.value = if (t is TorState.Error) AccountState.Error("Tor non disponibile") else AccountState.WaitingTor
                    return@collectLatest
                }
                _state.value = AccountState.Publishing
                val onion = runCatching {
                    tor.publish(identity.onionSeed(), identity.onionPublicKey, socket.localPort)
                }.getOrElse {
                    _state.value = AccountState.Error("Pubblicazione dell'indirizzo non riuscita")
                    return@collectLatest
                }
                address = onion
                _state.value = AccountState.Checking
                _state.value = if (probe(onion)) AccountState.Reachable
                else AccountState.Error("Indirizzo pubblicato ma non ancora raggiungibile")
            }
        }
    }

    /** Reaches our own onion through Tor, as a contact would (connection accepted = reachable). */
    private suspend fun probe(onion: String, timeoutMs: Long = 180_000): Boolean = withContext(Dispatchers.IO) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            val ok = runCatching {
                Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", tor.socksPort))).use { s ->
                    s.connect(InetSocketAddress.createUnresolved(onion, TorRuntime.VIRTUAL_PORT), 60_000)
                }
            }.isSuccess
            if (ok) return@withContext true
            delay(5_000)
        }
        false
    }

    suspend fun stop() {
        job?.cancel(); job = null
        address?.let { runCatching { tor.unpublish(it) } }; address = null
        runCatching { server?.close() }; server = null
        runCatching { db.close() }
    }
}
