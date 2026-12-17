package app.kumo.desktop.peer

import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.tor.TorRuntime
import com.example.tuio.crypto.Noise
import com.example.tuio.crypto.Onion
import com.example.tuio.crypto.SecureChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Peer connections of the desktop account, speaking the phones' protocol: Noise IK (hybrid
 * post-quantum when the other side supports it) over Tor, then 1:1 text frames.
 *
 * Every connection, in and out, goes through Tor: incoming ones arrive from the local Tor process
 * on a loopback-only socket; outgoing ones go through Tor's SOCKS port to the contact's onion.
 * Unknown keys without a valid one-time invite token are refused before anything is answered.
 */
class PeerNode(
    private val tor: TorRuntime,
    private val identity: DesktopIdentity,
    val store: PeerStore,
) {
    private val links = ConcurrentHashMap<Long, Link>()
    private val nextAttempt = ConcurrentHashMap<Long, Long>()
    private val failures = ConcurrentHashMap<Long, Int>()
    private val incomingSlots = Semaphore(MAX_INCOMING)
    private val outgoingSlots = Semaphore(MAX_OUTGOING)
    private val connecting = ConcurrentHashMap.newKeySet<Long>()
    private val work = Channel<Unit>(Channel.CONFLATED)
    private var jobs = mutableListOf<Job>()

    private val _connected = MutableStateFlow<Set<Long>>(emptySet())
    /** Contacts with an open session right now. */
    val connected: StateFlow<Set<Long>> = _connected.asStateFlow()

    private val _incoming = MutableSharedFlow<Long>(extraBufferCapacity = 16)
    /** A new message arrived in this chat (for the notification: name only, never the text). */
    val incoming: SharedFlow<Long> = _incoming

    fun start(scope: CoroutineScope, server: ServerSocket) {
        jobs += scope.launch(Dispatchers.IO) { acceptLoop(server) }
        jobs += scope.launch(Dispatchers.IO) { connectLoop(this) }
        jobs += scope.launch(Dispatchers.IO) {
            while (isActive) { runCatching { store.purgeExpired() }; delay(30_000) }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }; jobs.clear()
        links.values.forEach { it.close() }
    }

    /** Something to send (or a new contact): try now instead of at the next round. */
    fun wake(contactId: Long? = null) {
        if (contactId != null) { nextAttempt.remove(contactId); failures.remove(contactId); links[contactId]?.wake() }
        work.trySend(Unit)
    }

    // ------------------------------------------------------------------ Outgoing

    private suspend fun connectLoop(scope: CoroutineScope) {
        while (scope.isActive) {
            if (tor.socksPort > 0) {
                val now = System.currentTimeMillis()
                for (c in runCatching { store.contactsToReach() }.getOrDefault(emptyList())) {
                    if (links[c.id]?.isOpen == true || c.id in connecting || (nextAttempt[c.id] ?: 0) > now) continue
                    if (!outgoingSlots.tryAcquire()) break
                    connecting += c.id
                    scope.launch(Dispatchers.IO) {
                        // The slot limits concurrent handshakes, not open sessions.
                        val opened = try {
                            runCatching { connectTo(c) }.onFailure { scheduleRetry(c.id) }.getOrNull()
                        } finally {
                            connecting -= c.id
                            outgoingSlots.release()
                        }
                        opened?.let { (socket, channel) -> session(c.id, socket, channel) }
                    }
                }
            }
            withTimeoutOrNull(ROUND_MS) { work.receive() }
        }
    }

    private fun connectTo(c: Contact): Pair<Socket, SecureChannel> {
        val socket = Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", tor.socksPort)))
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT
            socket.connect(InetSocketAddress.createUnresolved(Onion.address(c.onionKey), TorRuntime.VIRTUAL_PORT), CONNECT_TIMEOUT)
            val hello = Hello(identity.name, identity.onionPublicKey, c.inviteToken, postQuantum = true)
            val result = Noise.initiate(socket, identity.noise, c.noiseKey, hello.encode(), postQuantum = c.pq)
            val remote = Hello.decode(result.remotePayload)
            store.onHandshake(c.id, result.postQuantum || remote.postQuantum)
            failures.remove(c.id); nextAttempt.remove(c.id)
            return socket to result.channel
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    private fun scheduleRetry(id: Long) {
        val n = (failures[id] ?: 0) + 1
        failures[id] = n
        nextAttempt[id] = System.currentTimeMillis() + when {
            n <= 1 -> 30_000L
            n == 2 -> 60_000L
            n == 3 -> 2 * 60_000L
            n <= 5 -> 5 * 60_000L
            else -> 15 * 60_000L
        }
    }

    // ------------------------------------------------------------------ Incoming

    private suspend fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrElse { if (server.isClosed) return; delay(1_000); continue }
            // Bounded: nobody can exhaust resources by opening connections and never finishing.
            if (!incomingSlots.tryAcquire()) { runCatching { socket.close() }; continue }
            Thread.startVirtualThread {
                try {
                    runCatching { handleIncoming(socket) }.onFailure { runCatching { socket.close() } }
                } finally {
                    incomingSlots.release()
                }
            }
        }
    }

    private fun handleIncoming(socket: Socket) = runBlocking {
        socket.soTimeout = HANDSHAKE_TIMEOUT
        var contactId: Long? = null
        val result = Noise.respond(socket, identity.noise) { remoteStatic, payload ->
            val hello = Hello.decode(payload)
            contactId = store.authorizePeer(remoteStatic, hello)
            if (contactId == null) null else Hello(identity.name, null, null, postQuantum = true).encode()
        }
        val id = contactId
        if (result == null || id == null) { socket.close(); return@runBlocking }
        store.onHandshake(id, result.postQuantum || Hello.decode(result.remotePayload).postQuantum)
        failures.remove(id); nextAttempt.remove(id)
        session(id, socket, result.channel)
    }

    // ------------------------------------------------------------------ Session

    /** Runs until the connection closes. Two sessions with the same contact (both dialed at once) are harmless. */
    private fun session(contactId: Long, socket: Socket, channel: SecureChannel) {
        val link = Link(contactId, socket, channel)
        links[contactId] = link
        _connected.value = links.filterValues { it.isOpen }.keys
        try {
            link.run()
        } finally {
            link.close()
            links.remove(contactId, link)
            _connected.value = links.filterValues { it.isOpen }.keys
            runCatching { store.requeueUnconfirmed(contactId) }
            work.trySend(Unit)
        }
    }

    private inner class Link(val contactId: Long, private val socket: Socket, private val ch: SecureChannel) {
        @Volatile var isOpen = true
            private set
        private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
        @Volatile private var lastActivity = System.currentTimeMillis()
        @Volatile private var lastPong = 0L

        fun wake() { wakeSignal.trySend(Unit) }

        fun close() {
            isOpen = false
            ch.close()
        }

        fun run() {
            socket.soTimeout = 0
            runCatching { socket.tcpNoDelay = true }
            val writer = Thread.startVirtualThread {
                try {
                    while (isOpen) {
                        if (sendQueued()) lastActivity = System.currentTimeMillis()
                        runBlocking { withTimeoutOrNull(5_000) { wakeSignal.receive() } }
                        if (System.currentTimeMillis() - lastActivity > IDLE_TIMEOUT) {
                            runCatching { ch.send(PeerWire.frame(PeerWire.BYE)) }
                            close()
                        }
                    }
                } catch (_: Exception) {
                    close()
                }
            }
            try {
                readLoop()
            } catch (_: Exception) {
                // closed, tampered or protocol violation: the session ends
            } finally {
                close()
                writer.interrupt()
            }
        }

        private fun sendQueued(): Boolean {
            var any = false
            for (m in store.queued(contactId)) {
                if (!isOpen) break
                ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", m.uuid).put("body", m.body)))
                store.setState(m.id, "SENT")
                any = true
            }
            return any
        }

        private fun readLoop() {
            while (isOpen) {
                val frame = ch.receive()
                val now = System.currentTimeMillis()
                lastActivity = now
                if (frame.isEmpty()) {
                    // Keep-alive from the phone: answer, at most every 20 s.
                    if (now - lastPong > 20_000) { lastPong = now; ch.send(ByteArray(0)) }
                    continue
                }
                when (frame[0]) {
                    PeerWire.TEXT -> onText(PeerWire.json(frame))
                    PeerWire.ACK -> PeerWire.json(frame).let { j ->
                        // p=1: only a file announcement arrived (groups); g: group traffic, not handled here.
                        if (j.optInt("p", 0) != 1 && !j.has("g")) store.onAck(contactId, remoteId(j))
                    }
                    PeerWire.READ -> PeerWire.json(frame).takeIf { !it.has("g") }?.let { store.onRead(contactId, PeerWire.ids(it)) }
                    PeerWire.FILE_OFFER -> PeerWire.json(frame).takeIf { !it.has("g") }?.let { j ->
                        val uuid = remoteId(j)
                        if (store.incomingFileOffer(contactId, uuid)) _incoming.tryEmit(contactId)
                        ack(uuid)
                    }
                    PeerWire.EDIT -> PeerWire.json(frame).takeIf { !it.has("g") }?.let { j ->
                        val body = j.getString("body")
                        if (body.length > PeerWire.MAX_TEXT_CHARS) throw IOException("edit too long")
                        store.incomingEdit(contactId, remoteId(j), body)
                    }
                    PeerWire.DELETE -> PeerWire.json(frame).takeIf { !it.has("g") }?.let { store.incomingDelete(contactId, remoteId(it)) }
                    PeerWire.BYE -> return
                    // Everything else (groups, calls, profile photos, reactions...) is not supported
                    // on the desktop account yet and is ignored, as older phone versions do.
                    else -> Unit
                }
            }
        }

        private fun onText(j: JSONObject) {
            if (j.has("g")) return // group message: the desktop account has no groups
            val uuid = remoteId(j)
            val body = j.getString("body")
            if (body.length > PeerWire.MAX_TEXT_CHARS) throw IOException("text too long")
            val expire = j.optLong("x", 0).takeIf { it > 0 }
            if (store.incomingText(contactId, uuid, body, expire, viewOnce = j.optInt("v", 0) == 1)) _incoming.tryEmit(contactId)
            ack(uuid)
        }

        private fun ack(uuid: String) = ch.send(PeerWire.frame(PeerWire.ACK, JSONObject().put("id", uuid)))

        /** Remote ids must be canonical UUIDs: anything else is a malicious peer, the session closes. */
        private fun remoteId(j: JSONObject): String = j.getString("id").takeIf(PeerWire::isValidId) ?: throw IOException("bad id")
    }

    companion object {
        private const val MAX_INCOMING = 16
        private const val MAX_OUTGOING = 4
        private const val HANDSHAKE_TIMEOUT = 120_000
        private const val CONNECT_TIMEOUT = 120_000
        private const val IDLE_TIMEOUT = 2 * 60_000L
        private const val ROUND_MS = 15_000L
    }
}
