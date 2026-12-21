package app.kumo.desktop.account

import app.kumo.desktop.t

import app.kumo.desktop.tor.SelfCheckPolicy
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import app.kumo.desktop.tor.TorState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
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
 * the only way in is through Tor's onion service. Connections are then handled by [PeerNode].
 */
class AccountService(
    private val tor: TorRuntime,
    val identity: DesktopIdentity,
    val db: MessageDb,
    files: AttachmentStore,
    /** Microphone and speakers; tests pass a synthetic source instead. */
    callMedia: app.kumo.desktop.call.CallMedia = app.kumo.desktop.call.CallMedia.SYSTEM,
) {
    val store = app.kumo.desktop.peer.PeerStore(db, files.also { it.cleanPartials() })
    val node = app.kumo.desktop.peer.PeerNode(tor, identity, store)
    /** HTTPS only through Tor, for map tiles and place search (shared locations). */
    val http = app.kumo.desktop.net.TorHttp { tor.socksPort.takeIf { it > 0 } }
    val geocoder = app.kumo.desktop.net.Geocoder(http)

    /** The empty Kumo of the anti-coercion PIN is on screen (set by the window): calls don't ring. */
    @Volatile var silenced: () -> Boolean = { false }
    private val callScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    /** 1:1 voice calls, interoperable with the phones. */
    val calls = app.kumo.desktop.call.CallEngine(node.callTransport, object : app.kumo.desktop.call.CallHost {
        override fun canCall(contactId: Long) = store.contact(contactId)?.let { it.kind == "CONTACT" && !it.callsOff } == true
        override fun silenced() = silenced.invoke()
        override fun callNotice(contactId: Long, text: String, missed: Boolean) = store.addCallNotice(contactId, text, missed)
    }, callScope, callMedia).also { node.calls = it }

    private val _state = MutableStateFlow<AccountState>(AccountState.WaitingTor)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    private val _name = MutableStateFlow(identity.name)
    /** The name contacts see (Settings can change it). */
    val name: StateFlow<String> = _name.asStateFlow()

    /** New name, saved; it travels in the handshake, so contacts get it at the next connection. */
    fun rename(newName: String) {
        identity.rename(newName)
        _name.value = identity.name
    }

    private var server: ServerSocket? = null
    private var job: Job? = null
    private var address: String? = null

    fun start(scope: CoroutineScope) {
        if (job != null) return
        val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress()).also { server = it }
        node.start(scope, socket)
        job = scope.launch {
            // Tor restarted (bridges, network change): its onion services are gone, publish again.
            tor.state.collectLatest { t ->
                if (t != TorState.Online) {
                    _state.value = if (t is TorState.Error) AccountState.Error(t("Tor non disponibile")) else AccountState.WaitingTor
                    return@collectLatest
                }
                _state.value = AccountState.Publishing
                val onion = runCatching {
                    tor.publish(identity.onionSeed(), identity.onionPublicKey, socket.localPort)
                }.getOrElse {
                    _state.value = AccountState.Error(t("Pubblicazione dell'indirizzo non riuscita"))
                    return@collectLatest
                }
                address = onion
                _state.value = AccountState.Checking
                selfCheckLoop(onion, socket.localPort)
            }
        }
    }

    /**
     * Self-check, as on the phone: now and then we reach our own onion through Tor, as a contact
     * would. Two failures in a row: republish + NEWNYM; still failing after that: Tor's state is
     * reset at the next start. A contact who reached us recently is proof enough (no probe).
     */
    private suspend fun selfCheckLoop(onion: String, localPort: Int) {
        val policy = SelfCheckPolicy()
        var first = true
        while (true) {
            val recentInbound = System.currentTimeMillis() - node.lastInbound < SELF_CHECK_INTERVAL
            val ok: Boolean? = when {
                recentInbound -> true
                // Without a network the probe would fail for reasons that are not Tor's.
                !tor.networkUsable() -> null
                // The first descriptor needs a few minutes to propagate: keep trying for longer.
                else -> probe(onion, if (first) FIRST_PROBE_MS else PROBE_MS)
                    .takeIf { it || tor.networkUsable() } // network dropped during the probe: not counted
            }
            when (ok) {
                true -> { policy.onReachable(); _state.value = AccountState.Reachable }
                null -> if (first) _state.value = AccountState.Error(t("Nessuna rete: indirizzo non verificato"))
                false -> when (policy.onUnreachable()) {
                    // A new descriptor can take several minutes to reach the directories: after the
                    // first probe that is still "checking", not an error (it turned the dot red
                    // while everything was fine).
                    SelfCheckPolicy.Action.NONE ->
                        _state.value = if (first) AccountState.Checking
                        else AccountState.Error(t("Indirizzo non raggiungibile, nuova verifica a breve"))
                    SelfCheckPolicy.Action.REPUBLISH -> {
                        _state.value = AccountState.Publishing
                        runCatching {
                            tor.republish(identity.onionSeed(), identity.onionPublicKey, localPort)
                            tor.newIdentity()
                        }
                        _state.value = AccountState.Error(t("Indirizzo non raggiungibile: ripubblicato, nuova verifica a breve"))
                    }
                    SelfCheckPolicy.Action.RESET_STATE -> {
                        tor.requestStateReset()
                        _state.value = AccountState.Error(t("Indirizzo ancora non raggiungibile: riavvia Kumo (Tor ripartirà con uno stato pulito)"))
                    }
                }
            }
            first = false
            // A network change or a resume from sleep: check again soon, not in half an hour.
            val changed = withTimeoutOrNull(if (ok == true) SELF_CHECK_INTERVAL else SELF_CHECK_RETRY) {
                tor.networkChanges.first()
            } != null
            if (changed) delay(AFTER_NETWORK_CHANGE)
        }
    }

    /** Reaches our own onion through Tor, as a contact would (connection accepted = reachable). */
    private suspend fun probe(onion: String, timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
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
        runCatching { calls.shutdown() }
        callScope.cancel()
        node.stop()
        address?.let { runCatching { tor.unpublish(it) } }; address = null
        runCatching { server?.close() }; server = null
        runCatching { db.close() }
    }

    private companion object {
        const val FIRST_PROBE_MS = 180_000L
        const val PROBE_MS = 90_000L
        const val SELF_CHECK_INTERVAL = 30 * 60_000L
        const val SELF_CHECK_RETRY = 3 * 60_000L
        const val AFTER_NETWORK_CHANGE = 60_000L
    }
}
