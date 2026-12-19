package com.example.tuio.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.example.tuio.crypto.IdentityManager
import com.example.tuio.crypto.Noise
import com.example.tuio.crypto.Onion
import com.example.tuio.crypto.SecureChannel
import com.example.tuio.data.AttachmentStore
import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.Contact
import com.example.tuio.data.ContactStatus
import com.example.tuio.data.GroupManager
import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.Sanitize
import com.example.tuio.data.storageKey
import kotlinx.coroutines.sync.Semaphore
import com.example.tuio.data.TuIoRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages all P2P connections. No server: every phone is at the same time client and "server"
 * for its own contacts.
 *
 * Listening:
 * - one Tor onion service per identity (Fast and Invisible)
 * - a direct port (Fast identity only) for contacts on the same network or via IPv6
 *
 * Outgoing, for each contact with queued messages:
 * - Fast: their direct addresses first (if known), then Tor
 * - Invisible: Tor ONLY. Never a fallback to the direct connection.
 *
 * Every connection starts with a Noise IK handshake: the static keys authenticate both sides
 * and fresh ephemeral keys protect the single session (forward secrecy).
 */
class ConnectionManager(
    private val context: Context,
    private val repo: TuIoRepository,
    private val identity: IdentityManager,
    private val store: AttachmentStore,
    private val tor: TorRuntime,
    private val notifier: Notifier,
    private val scope: CoroutineScope,
    /** Auto-download for this MIME type? (image/video settings) */
    private val autoDownload: (String?) -> Boolean,
    /** Charging and on Wi-Fi: I act as a hub for my groups. */
    private val hub: HubMonitor,
) {
    private val _connected = MutableStateFlow<Set<Long>>(emptySet())
    val connected: StateFlow<Set<Long>> = _connected.asStateFlow()
    val torState: StateFlow<TorState> get() = tor.state

    private val links = ConcurrentHashMap<Long, PeerLink>()

    /** Voice calls (set by the AppContainer). */
    @Volatile var calls: CallManager? = null

    /** Computers linked to this phone (set by the AppContainer): they connect to the HIDDEN onion. */
    @Volatile var devices: DeviceLinks? = null

    /** Calls use the connection already open with the contact (same encrypted channel). */
    val callTransport = object : CallTransport {
        override fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean =
            links[contactId]?.takeIf { it.isOpen }?.sendNow(frame) == true
        override fun isLinked(contactId: Long): Boolean = links[contactId]?.isOpen == true
        override fun isDirect(contactId: Long): Boolean = links[contactId]?.direct == true
        override fun warmUp(contactId: Long, urgent: Boolean) = this@ConnectionManager.warmUp(contactId, urgent)
    }
    /** All open sessions (there can be two with the same contact, if both connected at once). */
    private val allLinks: MutableSet<PeerLink> = ConcurrentHashMap.newKeySet()
    private val connecting: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val inFlight: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    /** Group deliveries in progress ("message:member"): the same message goes to several members at once. */
    private val inFlightGroup: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val groups get() = repo.groups
    /**
     * Group members to connect to even with nothing to send, to recover missed messages
     * (at startup, when the network comes back, when opening a group chat).
     */
    private val syncWanted: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val nextAttempt = ConcurrentHashMap<Long, Long>()
    private val failures = ConcurrentHashMap<Long, Int>()
    private val refusals = ConcurrentHashMap<Long, Int>()
    /**
     * If the two phones connect at the same moment there are two active sessions: each file must
     * be requested on only ONE ([requestedOn]: file id → session) and received by only one
     * ([receivingNow]: message id). Otherwise two transfers write the same file and, on closing,
     * the second session deleted the file that had just arrived (it went back to "to download").
     */
    private val requestedOn = ConcurrentHashMap<String, PeerLink>()
    private val receivingNow: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    @Volatile private var directPort = 0
    private val incomingSlots = Semaphore(MAX_INCOMING)
    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            // Process just started: no session is open, so everything left "sent but not
            // confirmed" (process killed by an update or by Android before the session ended)
            // goes back to the queue. The receiver drops duplicates.
            runCatching { repo.requeueUnconfirmed(null) }.onFailure { Log.w(TAG, "requeue", it) }
            runCatching { groups.requeueUnconfirmed(null) }.onFailure { Log.w(TAG, "requeue gruppi", it) }
            val torServers = ConnectionMode.entries.associateWith {
                ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            }
            torServers.forEach { (mode, server) -> acceptLoop(server, mode, direct = false) }
            runCatching { openDirectServer() }.onSuccess { server ->
                directPort = server.localPort
                acceptLoop(server, ConnectionMode.FAST, direct = true)
            }
            registerNetworkCallback()
            groups.iAmHub = { hub.isHub.value }
            groups.connectedPeers = { links.keys.toSet() }
            // I changed my profile photo: send it right away to contacts already connected (to the
            // others at the next connection: the repository marks them to be reached).
            launch {
                repo.myProfileRevision.drop(1).collect { links.values.forEach { it.profileChanged() } }
            }
            // As a hub: I connect to all members of my groups (and repeat it now and then), so I
            // collect and spread messages for whoever fell behind. When I stop, I tell the connected ones.
            launch {
                hub.isHub.collectLatest { on ->
                    if (on) {
                        // collectLatest interrupts the loop (at the delay) as soon as we are no longer a hub.
                        while (true) {
                            requestGroupSync(null, perGroup = com.example.tuio.data.MAX_GROUP_MEMBERS)
                            delay(HUB_SYNC_INTERVAL)
                        }
                    } else {
                        links.values.forEach { it.resync() }
                    }
                }
            }

            // Periodic recovery in groups: where I have not compared with any member for a while, I
            // connect to one (rotating) and we exchange missing messages both ways.
            // So whoever was away gets them from the other active members even if the author is offline.
            launch {
                delay(GROUP_RESYNC_FIRST)
                while (true) {
                    if (tor.state.value == TorState.Online && networkUsable()) {
                        runCatching {
                            val peers = groups.stalePeersForSync(GROUP_RESYNC_INTERVAL)
                            for (id in peers) links[id]?.resync() ?: syncWanted.add(id)
                            if (peers.isNotEmpty()) repo.requestWork()
                        }.onFailure { Log.w(TAG, "Recupero gruppi: ${it.message}") }
                    }
                    delay(GROUP_RESYNC_CHECK)
                }
            }

            launch {
                runCatching {
                    tor.start()
                    for ((mode, server) in torServers) {
                        tor.publish(identity.onionSeed(mode), identity.onionPublicKey(mode), server.localPort)
                        Log.i(TAG, "Onion service $mode pubblicato")
                    }
                    resetBackoff()
                    repo.requestWork()
                    requestGroupSync(null) // back online: recover group messages
                    selfCheckLoop(torServers)
                }.onFailure { Log.e(TAG, "Tor non disponibile", it) }
            }

            // Timed messages: deleted as soon as they expire (check every 30 s). Meanwhile also
            // check that Tor is alive.
            launch {
                var torDead = 0
                while (true) {
                    runCatching { repo.purgeExpired() }.onFailure { Log.e(TAG, "purgeExpired", it) }
                    if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Tor: ${tor.diagnostics()} links=${links.keys} connecting=$connecting")
                    torDead = if (tor.state.value == TorState.Online && !tor.isAlive()) torDead + 1 else 0
                    if (torDead >= TOR_DEAD_CHECKS && !AppVisibility.foreground) {
                        // Tor has not answered for minutes and cannot be restarted in the same process:
                        // Kumo exits, Android restarts the service by itself (START_STICKY) with a fresh
                        // Tor. Only with the app closed, so as not to vanish before the user's eyes.
                        Log.e(TAG, "Tor non risponde: riavvio del servizio")
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }
                    delay(30_000)
                }
            }

            // Scheduled messages: released at their time (woken earlier when one is added or moved;
            // at most a minute between checks, so a changed phone clock is noticed too).
            launch {
                while (true) {
                    runCatching { repo.releaseDueScheduled() }.onFailure { Log.e(TAG, "releaseDueScheduled", it) }
                    val next = runCatching { repo.nextScheduledAt() }.getOrNull()
                    // In Doze the loop may sleep for long: the system alarm wakes Kumo near the time.
                    ScheduleAlarm.arm(context, next)
                    val wait = next?.let { (it - System.currentTimeMillis()).coerceIn(500, 60_000) } ?: 60_000
                    withTimeoutOrNull(wait) { repo.scheduleSignal.receive() }
                }
            }

            // Main loop: on request (new message, network changed) or every 30 s.
            while (isActive) {
                runCatching { processPending() }.onFailure { Log.e(TAG, "processPending", it) }
                withTimeoutOrNull(30_000) { repo.workSignal.receive() }
            }
        }
    }

    /**
     * The user opened the chat with this contact: connect right away, so when they press send the
     * connection (slow to build over Tor) is often already ready. If already connected, keep it
     * open. [urgent] = chat just opened (ignores the wait between attempts); later periodic calls
     * respect the wait instead, so as not to insist if the contact is not there.
     */
    fun warmUp(contactId: Long, urgent: Boolean) {
        links[contactId]?.let { it.keepAlive(); return }
        if (urgent) nextAttempt.remove(contactId)
        syncWanted.add(contactId)
        repo.requestWork()
    }

    /**
     * Immediately closes the active connection with a contact (e.g. just blocked): no more
     * incoming messages and no new connections while blocked.
     */
    fun disconnect(contactId: Long) {
        links[contactId]?.close()
        nextAttempt.remove(contactId)
        failures.remove(contactId)
        refusals.remove(contactId)
    }

    /**
     * Port for direct connections (Fast mode): ALWAYS the same for this identity.
     * With a random port at every start, after an update or a reboot both phones had the other's
     * old port saved: the direct connection failed even on the same Wi-Fi and everything depended
     * on Tor until a connection managed to update it. The port is derived from the key (different
     * for every user) and is shared only with Fast contacts.
     * If it is taken by another app, fall back to a random port.
     */
    private fun openDirectServer(): ServerSocket {
        val key = identity.identity(ConnectionMode.FAST).publicKey
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key + "kumo-direct-port".toByteArray())
        val n = ((digest[0].toInt() and 0xFF) shl 8) or (digest[1].toInt() and 0xFF)
        val preferred = DIRECT_PORT_BASE + n % DIRECT_PORT_RANGE
        return runCatching {
            ServerSocket().apply {
                reuseAddress = true // app restart: the port reopens right away
                bind(java.net.InetSocketAddress(preferred))
            }
        }.getOrElse {
            Log.w(TAG, "Porta diretta fissa occupata: uso una porta casuale")
            ServerSocket(0)
        }
    }

    /**
     * Self-check: now and then Kumo tries to reach its own onion services through Tor, as a contact
     * would. If it fails twice in a row, nobody can reach us (introduction points down, stale
     * descriptor, faulty guard): the onion service is republished and Tor's cache cleared, without
     * waiting for the user to restart the app.
     */
    private suspend fun selfCheckLoop(torServers: Map<ConnectionMode, ServerSocket>) {
        val fails = mutableMapOf<ConnectionMode, Int>()
        val republished = mutableSetOf<ConnectionMode>()
        delay(SELF_CHECK_FIRST) // the first descriptor needs a few minutes to propagate
        while (true) {
            var allOk = true
            for ((mode, server) in torServers) {
                // A contact just reached us via Tor: the onion works, no test (battery).
                if (System.currentTimeMillis() - (lastTorInbound[mode] ?: 0L) < SELF_CHECK_INTERVAL) {
                    fails.remove(mode)
                    republished.remove(mode)
                    continue
                }
                // Without a network (airplane mode, no signal) the test would necessarily fail: it is
                // not Tor's fault and must not count, otherwise guards would be changed for no reason.
                if (!networkUsable()) {
                    allOk = false
                    continue
                }
                val ok = probeSelf(mode) ?: continue // Tor not ready: retry next round
                if (!ok && !networkUsable()) continue // the network dropped during the test
                if (ok) {
                    if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Auto-verifica $mode: onion raggiungibile")
                    fails.remove(mode)
                    republished.remove(mode)
                    continue
                }
                allOk = false
                val n = fails.merge(mode, 1, Int::plus)!!
                Log.w(TAG, "Auto-verifica $mode: onion non raggiungibile ($n)")
                if (n >= 2 && mode in republished) {
                    // Already republished and still unreachable: the problem is Tor's state
                    // (guards). At the next start it begins clean, as after a reinstall.
                    fails.remove(mode)
                    tor.requestStateReset()
                    Log.w(TAG, "Auto-verifica $mode: ancora irraggiungibile, stato di Tor da azzerare al prossimo avvio")
                } else if (n >= 2) {
                    fails.remove(mode)
                    republished += mode
                    runCatching {
                        tor.republish(identity.onionSeed(mode), identity.onionPublicKey(mode), server.localPort)
                        tor.newIdentity()
                        Log.i(TAG, "Onion service $mode ripubblicato")
                    }.onFailure { Log.w(TAG, "Ripubblicazione $mode fallita: ${it.message}") }
                }
            }
            delay(if (allOk) SELF_CHECK_INTERVAL else SELF_CHECK_RETRY)
        }
    }

    /** true = our onion answers, false = unreachable, null = Tor not ready. */
    private fun probeSelf(mode: ConnectionMode): Boolean? {
        val socks = tor.socksPort ?: return null
        return runCatching {
            socksConnect(socks, Onion.address(identity.onionPublicKey(mode)), TorRuntime.VIRTUAL_PORT, TOR_TIMEOUT).close()
        }.isSuccess
    }

    /** Last successful incoming connection via Tor, per mode: proof that our onion works. */
    private val lastTorInbound = ConcurrentHashMap<ConnectionMode, Long>()

    /** Is there a network that really reaches the Internet (not just Wi-Fi connected without access)? */
    private fun networkUsable(): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    /** Consecutive failed Tor connections (to any contact): after a few the cache is cleared. */
    private val torFailures = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var lastNewIdentity = 0L

    private fun onConnectFailed() {
        if (!networkUsable()) return // without a network failures say nothing about Tor
        if (torFailures.incrementAndGet() < NEWNYM_AFTER_FAILURES) return
        val now = System.currentTimeMillis()
        if (now - lastNewIdentity < NEWNYM_MIN_INTERVAL) return
        torFailures.set(0)
        lastNewIdentity = now
        tor.newIdentity()
        Log.i(TAG, "Collegamenti falliti di fila: cache di Tor svuotata")
    }

    // ================================================================== Outgoing

    /**
     * Group message recovery: I connect to the most recently seen members (one online is enough to
     * get everything I am missing). [groupId] null = all groups; [now] = right away, ignoring the
     * wait between attempts (the user just opened the chat).
     */
    fun requestGroupSync(groupId: Long?, now: Boolean = false, perGroup: Int? = null) {
        scope.launch(Dispatchers.IO) {
            val count = perGroup ?: if (groupId == null) SYNC_PEERS_BACKGROUND else SYNC_PEERS_CHAT
            val peers = runCatching { groups.syncPeers(groupId, count) }.getOrDefault(emptyList())
            for (id in peers) {
                val link = links[id]
                if (link != null) {
                    link.resync()
                } else {
                    syncWanted.add(id)
                    if (now) nextAttempt.remove(id)
                }
            }
            if (peers.isNotEmpty()) repo.requestWork()
        }
    }

    @Volatile private var lastGroupMaintenance = 0L

    /**
     * Spreading in groups (at most every [GROUP_MAINTENANCE_INTERVAL]):
     * - leaders (hubs, tree branches) waiting between attempts or silent after sending: the
     *   safety net starts right away for the members entrusted to them;
     * - members I have not reached for a while: delivery is also entrusted to active members.
     */
    private suspend fun groupMaintenance(now: Long) {
        if (now - lastGroupMaintenance < GROUP_MAINTENANCE_INTERVAL) return
        lastGroupMaintenance = now
        val waiting = nextAttempt.filterValues { it > now }.keys
        val released = runCatching { groups.onPeerUnreachable(waiting) + groups.promoteStalledFallbacks() }.getOrDefault(0)
        val delegated = runCatching { groups.delegateStalled() }.getOrDefault(0)
        if (com.example.tuio.BuildConfig.DEBUG && (released > 0 || delegated > 0)) {
            Log.d(TAG, "Gruppi: $released consegne anticipate, $delegated affidate ad altri membri")
        }
        if (released > 0 || delegated > 0) repo.requestWork()
    }

    private suspend fun processPending() {
        // The user just did something (message, download, acceptance): retry right away,
        // without waiting for the growing backoff of failed attempts.
        repo.takeUrgent().forEach { nextAttempt.remove(it) }
        val now = System.currentTimeMillis()
        groupMaintenance(now)
        val needed = repo.contactsNeedingConnection()
        val sync = syncWanted.filter { id -> needed.none { it.id == id } }.mapNotNull { id ->
            repo.getContact(id)?.takeIf { !it.blocked } ?: run { syncWanted.remove(id); null }
        }
        for (contact in needed + sync) {
            val link = links[contact.id]
            if (link != null) {
                link.wake()
                continue
            }
            if ((nextAttempt[contact.id] ?: 0) > now) continue
            if (!connecting.add(contact.id)) continue
            scope.launch(Dispatchers.IO) {
                try {
                    connectTo(contact)
                } catch (e: Exception) {
                    // The message can hold the contact's IP address (direct connection): debug only.
                    Log.w(TAG, "Connessione a ${contact.id} fallita: ${e.javaClass.simpleName}" +
                        if (com.example.tuio.BuildConfig.DEBUG) ": ${e.message}" else "")
                    onConnectFailed()
                    scheduleRetry(contact.id)
                    // Was it a leader (hub or branch) for my group messages? Then the other members
                    // get them from me right away, without waiting for the safety net.
                    if (runCatching { groups.onPeerUnreachable(listOf(contact.id)) }.getOrDefault(0) > 0) repo.requestWork()
                    // Just one recovery attempt: no insisting (battery). The next event takes care of it.
                    syncWanted.remove(contact.id)
                } finally {
                    connecting.remove(contact.id)
                }
            }
        }
    }

    private suspend fun connectTo(contact: Contact) {
        if (com.example.tuio.BuildConfig.DEBUG) {
            Log.d(TAG, "Collegamento a ${contact.id} (${contact.mode})... ${Onion.address(contact.onionKey).take(12)} direct=${contact.directEndpoints}")
        }
        // Fast: direct connection first (same network). If the saved address is stale (other
        // network, app restarted) or another device answers, switch to Tor right away in the same
        // attempt instead of waiting for the next one.
        if (contact.mode == ConnectionMode.FAST) {
            val direct = openDirect(contact)
            if (direct != null) {
                val result = runCatching { handshake(contact, direct, viaTor = false) }
                    .onFailure { runCatching { direct.close() } }
                    .getOrNull()
                if (result != null) {
                    finishConnect(contact, direct, result)
                    return
                }
                if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Diretto verso ${contact.id} non riuscito: provo via Tor")
            }
        }
        val socks = tor.socksPort ?: run { Log.w(TAG, "Tor non pronto: collegamento a ${contact.id} rimandato"); scheduleRetry(contact.id); return }
        val socket = socksConnect(socks, Onion.address(contact.onionKey), TorRuntime.VIRTUAL_PORT, TOR_TIMEOUT)
        val result = try {
            handshake(contact, socket, viaTor = true)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
        finishConnect(contact, socket, result)
    }

    /** Noise handshake on the already open socket (direct: short timeout, the answer is immediate). */
    private suspend fun handshake(contact: Contact, socket: Socket, viaTor: Boolean): Noise.Result {
        socket.soTimeout = if (viaTor) HANDSHAKE_TIMEOUT else DIRECT_HANDSHAKE_TIMEOUT
        val payload = HandshakePayload(
            name = identity.displayName,
            onionKey = identity.onionPublicKey(contact.mode),
            token = contact.inviteToken,
            directEndpoints = ownEndpoints(contact.mode),
        )
        return try {
            // Hybrid post-quantum handshake with every contact whose Kumo is known to support it
            // (it said so in an earlier handshake or in its invite); the others: classic, until
            // they update.
            Noise.initiate(socket, identity.identity(contact.mode), contact.publicKey, payload.encode(), postQuantum = contact.postQuantum)
        } catch (e: java.io.EOFException) {
            // Via Tor we reach exactly their onion: if it closes right away without answering, it no
            // longer recognizes us (they deleted us). After 2 refusals in a row we tell the user.
            // Not on a direct address: it could be another device with that IP.
            if (viaTor && refusals.merge(contact.id, 1, Int::plus)!! >= 2) repo.markRefused(contact.id)
            throw e
        }
    }

    /** Handshake succeeded: contact updated and session started (lasts while it stays open). */
    private suspend fun finishConnect(contact: Contact, socket: Socket, result: Noise.Result) {
        try {
            refusals.remove(contact.id)
            torFailures.set(0)
            val remote = HandshakePayload.decode(result.remotePayload)
            repo.onHandshake(contact.id, remote.directEndpoints.takeIf { contact.mode == ConnectionMode.FAST }, postQuantum = result.postQuantum || remote.postQuantum)
            failures.remove(contact.id)
            nextAttempt.remove(contact.id)
            runLink(contact.id, socket, result.channel)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /** Direct connection to one of the contact's known addresses (Fast mode only). */
    private fun openDirect(contact: Contact): Socket? {
        for (endpoint in contact.directEndpoints.mapNotNull(Sanitize::directEndpoint)) {
            runCatching { return directConnect(endpoint, DIRECT_TIMEOUT) }
        }
        return null
    }

    private fun ownEndpoints(mode: ConnectionMode): List<String>? =
        if (mode == ConnectionMode.FAST && directPort > 0) localEndpoints(directPort) else null

    private fun scheduleRetry(contactId: Long) {
        val n = (failures[contactId] ?: 0) + 1
        failures[contactId] = n
        nextAttempt[contactId] = System.currentTimeMillis() + retryDelay(n)
    }

    private fun resetBackoff() {
        nextAttempt.clear()
        failures.clear()
    }

    // ================================================================== Incoming

    private fun CoroutineScope.acceptLoop(server: ServerSocket, mode: ConnectionMode, direct: Boolean) = launch {
        while (isActive) {
            val socket = runCatching { server.accept() }.getOrElse { delay(1_000); continue }
            if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Connessione in arrivo ($mode${if (direct) ", diretta" else ""})")
            // Limit on concurrent incoming connections: protects against someone opening many
            // connections without completing the handshake to exhaust resources.
            if (!incomingSlots.tryAcquire()) {
                runCatching { socket.close() }
                continue
            }
            launch(Dispatchers.IO) {
                try {
                    runCatching { handleIncoming(socket, mode, direct) }
                        .onFailure { Log.w(TAG, "Connessione in arrivo chiusa: ${it.javaClass.simpleName}"); runCatching { socket.close() } }
                } finally {
                    incomingSlots.release()
                }
            }
        }
    }

    private suspend fun handleIncoming(socket: Socket, mode: ConnectionMode, direct: Boolean) {
        // The direct port is reachable by anyone on the same network: short time to complete the
        // handshake, so nobody can hold the incoming-connection slots for long.
        socket.soTimeout = if (direct) DIRECT_HANDSHAKE_TIMEOUT else HANDSHAKE_TIMEOUT
        var contactId: Long? = null
        var remote: HandshakePayload? = null
        var device: com.example.tuio.data.LinkedDevice? = null
        val result = Noise.respond(socket, identity.identity(mode)) { remoteStatic, payloadBytes ->
            // A computer linked to this phone (only through the HIDDEN onion, never directly).
            val linked = if (mode == ConnectionMode.HIDDEN && !direct) devices?.takeIf { it.isLinked(remoteStatic) } else null
            if (linked != null) {
                val (d, reply) = linked.authorize(remoteStatic, payloadBytes) ?: return@respond null
                device = d
                return@respond reply
            }
            val p = HandshakePayload.decode(payloadBytes)
            remote = p
            contactId = repo.authorizePeer(mode, remoteStatic, p.name, p.onionKey, p.token)
            if (contactId == null) null
            else HandshakePayload(identity.displayName, null, null, ownEndpoints(mode)).encode()
        }
        device?.let { d ->
            if (result == null) { socket.close(); return }
            lastTorInbound[mode] = System.currentTimeMillis()
            devices?.serve(d, socket, result.channel)
            return
        }
        val id = contactId
        if (result == null || id == null) {
            Log.w(TAG, "Connessione ${if (direct) "diretta" else "Tor"} rifiutata: chiave sconosciuta")
            socket.close()
            return
        }
        repo.onHandshake(id, remote?.directEndpoints.takeIf { mode == ConnectionMode.FAST }, postQuantum = result.postQuantum || remote?.postQuantum == true)
        failures.remove(id)
        nextAttempt.remove(id)
        if (!direct) lastTorInbound[mode] = System.currentTimeMillis()
        runLink(id, socket, result.channel)
    }

    // ================================================================== Session

    private suspend fun runLink(contactId: Long, socket: Socket, channel: SecureChannel) {
        val link = PeerLink(contactId, socket, channel)
        if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Collegato con $contactId")
        // If both connect at the same moment two sessions stay active: harmless (inFlight avoids
        // double sends and the recipient drops duplicates) and they close on their own.
        links[contactId] = link
        allLinks += link
        _connected.value = links.keys.toSet()
        syncWanted.remove(contactId)
        try {
            link.run()
        } catch (e: Exception) {
            if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Collegamento con $contactId interrotto: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        } finally {
            if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Collegamento con $contactId chiuso")
            link.close()
            allLinks -= link
            // There was a second session with the same contact still open: it stays, the contact
            // stays "connected" and no third one is opened.
            if (links.remove(contactId, link)) {
                allLinks.firstOrNull { it.contactId == contactId && it.isOpen }?.let { links.putIfAbsent(contactId, it) }
            }
            _connected.value = links.keys.toSet()
            // No connection left with them: any ongoing call has dropped.
            if (!links.containsKey(contactId)) calls?.onLinkClosed(contactId)
            // Messages written on this session but never confirmed (session dropped before the
            // confirmation): back to the queue, sent at the next one. The receiver drops duplicates.
            runCatching { repo.requeueUnconfirmed(contactId) }
            runCatching { groups.requeueUnconfirmed(contactId) }
            repo.requestWork() // any remaining messages will be retried
        }
    }

    private inner class PeerLink(val contactId: Long, private val socket: Socket, private val ch: SecureChannel) {
        private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
        /** Files the contact asked us to send (id, group), served by the writer. */
        private val uploadRequests = Channel<Pair<String, ByteArray?>>(Channel.UNLIMITED)
        /** Downloads already requested on this connection (so the request is not repeated).
         *  The writer adds and the reader removes, on different threads: concurrent set. */
        private val requestedHere: MutableSet<String> = ConcurrentHashMap.newKeySet()
        @Volatile private var lastActivity = System.currentTimeMillis()
        /** Last frame received (even empty): if silent too long the connection is dead. */
        @Volatile private var lastReceived = System.currentTimeMillis()
        /** Keep the connection ready until this time (chat open on this contact). */
        @Volatile private var keepUntil = 0L
        @Volatile private var lastPing = 0L
        /** Group messages to relay to this member (signed by the author). */
        private val relayQueue = Channel<Long>(Channel.UNLIMITED)
        /** Chain control frames to send (HAVE/WANT), already built. */
        private val controlQueue = Channel<ByteArray>(Channel.UNLIMITED)
        @Volatile private var haveSent = false
        /** Profile photo: versions already compared on this connection / my changed photo to send. */
        @Volatile private var profileHelloSent = false
        @Volatile private var profileDirty = false
        /** Sync requests received on this connection (anti-abuse limit). */
        private var syncRequests = 0
        /** Last group message exchanged: in a lively conversation the connection stays open longer. */
        @Volatile private var lastGroupActivity = 0L

        fun wake() {
            wakeSignal.trySend(Unit)
        }

        /** The chat with this contact is open: the connection must not be closed for inactivity. */
        fun keepAlive() {
            val now = System.currentTimeMillis()
            lastActivity = now
            keepUntil = now + KEEP_WINDOW
        }

        /** Relay this group message to the member (if they already have it, they will drop it). */
        fun relay(messageId: Long) {
            relayQueue.trySend(messageId)
            wake()
        }

        /** Compare the shared groups' messages again (e.g. the user opened the chat). */
        fun resync() {
            haveSent = false
            wake()
        }

        fun control(frame: ByteArray) {
            controlQueue.trySend(frame)
            wake()
        }

        /** I changed my photo (or the choice to share it): send it right away to this contact. */
        fun profileChanged() {
            profileDirty = true
            wake()
        }

        @Volatile var isOpen = true
            private set

        /** Direct connection (not via Tor: Tor always arrives from 127.0.0.1). */
        val direct: Boolean = runCatching { !socket.inetAddress.isLoopbackAddress }.getOrDefault(false)

        /** Immediate send (audio and call signals), bypassing the message queue. */
        fun sendNow(frame: ByteArray): Boolean = runCatching {
            ch.send(frame)
            lastActivity = System.currentTimeMillis()
            true
        }.getOrDefault(false)

        fun close() {
            isOpen = false
            ch.close()
        }

        suspend fun run() = coroutineScope {
            socket.soTimeout = 0
            // No Nagle algorithm: small packets (voice every 40 ms, acks, "typing") go out right
            // away instead of waiting for the previous one to be acknowledged. With Nagle the voice
            // arrived in waves and playback ran dry (gaps in the audio).
            runCatching { socket.tcpNoDelay = true }
            val writer = launch(Dispatchers.IO) {
                try {
                    while (isActive) {
                        val sent = sendQueued()
                        if (sent) lastActivity = System.currentTimeMillis()
                        withTimeoutOrNull(5_000) { wakeSignal.receive() }
                        // Group in full conversation: the connection stays open a few more minutes,
                        // so the next messages arrive right away (reopening a Tor circuit costs more).
                        val now = System.currentTimeMillis()
                        val idleLimit = when {
                            hub.isHub.value -> HUB_IDLE_TIMEOUT // as a hub (charging and Wi-Fi) we stay reachable
                            // App open: the conversation is probably ongoing, the connection stays
                            // ready (an idle connection costs almost nothing). In the background
                            // it goes back to short timeouts right away.
                            AppVisibility.foreground -> FOREGROUND_IDLE_TIMEOUT
                            now - lastGroupActivity < GROUP_ACTIVE_WINDOW -> GROUP_IDLE_TIMEOUT
                            else -> IDLE_TIMEOUT
                        }
                        if (now - lastActivity > idleLimit) {
                            runCatching { ch.send(PeerProtocol.frame(PeerProtocol.BYE)) }
                            ch.close()
                            break
                        }
                        // Chat open (or lively group, or hub): an empty signal now and then keeps the
                        // connection awake on the other side too (which would otherwise close it after
                        // 60 s, forcing the Tor path to be rebuilt) and reveals a dead connection: if
                        // nothing arrives from the other side anymore, it is closed and unconfirmed
                        // messages go back to the queue. Older versions ignore empty frames.
                        val wanted = now < keepUntil || hub.isHub.value || now - lastGroupActivity < GROUP_ACTIVE_WINDOW
                        if (wanted && now - lastPing > PING_INTERVAL) {
                            lastPing = now
                            ch.send(ByteArray(0))
                        }
                        if (wanted && lastPing > 0 && now - lastReceived > LIVENESS_TIMEOUT) {
                            if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Collegamento con $contactId muto: chiuso")
                            ch.close()
                            break
                        }
                    }
                } catch (_: IOException) {
                    ch.close()
                }
            }
            try {
                readLoop()
            } finally {
                writer.cancel()
                ch.close()
            }
        }

        // ------------------------------------------------ Sending

        private suspend fun sendQueued(): Boolean {
            var any = false
            // Group control messages first (invites, rosters, "yes" to contact requests: so it
            // arrives before the private messages that follow it).
            var outboxSent = false
            for (o in groups.outbox(contactId)) {
                ch.send(byteArrayOf(o.type) + o.payload.toByteArray())
                groups.outboxSent(o.id)
                outboxSent = true
                any = true
            }
            if (outboxSent) groups.cleanup()
            // Profile photo (real contacts only): we tell each other which version of the other's we have.
            if (!profileHelloSent || profileDirty) {
                val peer = repo.getContact(contactId)?.takeIf { it.status == ContactStatus.ACTIVE && !it.blocked }
                if (peer != null) {
                    if (!profileHelloSent) {
                        ch.send(PeerProtocol.frame(PeerProtocol.PROFILE, JSONObject().put("h", peer.peerPhotoTs)))
                        repo.profilePushDone(contactId)
                    }
                    if (profileDirty) sendMyPhoto()
                }
                profileHelloSent = true
                profileDirty = false
            }
            // Group chain: when the connection opens we tell each other which messages we have.
            if (!haveSent) {
                haveSent = true
                repo.getContact(contactId)?.let { me2peer ->
                    groups.haveFrames(me2peer).forEach { ch.send(PeerProtocol.frame(PeerProtocol.GROUP_HAVE, it)) }
                }
            }
            while (true) {
                val f = controlQueue.tryReceive().getOrNull() ?: break
                ch.send(f)
                any = true
            }
            var peerContact: Contact? = null
            // Others' messages I must pass to this member (I am a tree branch or a hub).
            for (id in groups.queuedRelays(contactId)) {
                val peer = peerContact ?: repo.getContact(contactId)?.also { peerContact = it } ?: break
                // They cannot see it (joined later) or it is not relayable: drop it, no retry.
                val (type, j) = groups.frameFor(id, peer) ?: run { groups.dropRelay(id, contactId); null } ?: continue
                ch.send(PeerProtocol.frame(type, j))
                groups.markRelaySent(id, contactId)
                lastGroupActivity = System.currentTimeMillis()
                any = true
            }
            while (true) {
                val id = relayQueue.tryReceive().getOrNull() ?: break
                val peer = peerContact ?: repo.getContact(contactId)?.also { peerContact = it } ?: break
                // Only what the member can see (no history from before they joined).
                val (type, j) = groups.frameFor(id, peer) ?: continue
                ch.send(PeerProtocol.frame(type, j))
                lastGroupActivity = System.currentTimeMillis()
                any = true
            }
            for (m in repo.queuedMessages(contactId)) {
                if (!inFlight.add(m.id)) continue
                try {
                    when (m.kind) {
                        MessageKind.TEXT -> ch.send(
                            PeerProtocol.frame(PeerProtocol.TEXT, JSONObject().put("id", m.uuid).put("body", m.body).withReply(m).withExtras(m))
                        )
                        // Only the announcement: the content is sent when the recipient requests it.
                        MessageKind.FILE -> sendOffer(m)
                        MessageKind.EVENT -> Unit // local notices: never queued (just in case)
                    }
                    repo.markSent(m.id)
                    any = true
                } finally {
                    inFlight.remove(m.id)
                }
            }
            // Group messages for this member (texts and file announcements, with the group id).
            for (d in groups.queuedDeliveries(contactId)) {
                val key = "${d.message.id}:$contactId"
                if (!inFlightGroup.add(key)) continue
                try {
                    // The message as I signed it (chain): the same for all members.
                    val (type, j0) = groups.frameFor(d.message.id) ?: run {
                        val g = GroupManager.b64(d.gid)
                        when (d.message.kind) {
                            MessageKind.TEXT -> PeerProtocol.TEXT to JSONObject().put("id", d.message.uuid).put("body", d.message.body).put("g", g).withReply(d.message)
                            MessageKind.FILE -> PeerProtocol.FILE_OFFER to fileMeta(d.message).put("g", g)
                            MessageKind.EVENT -> null
                        }
                    } ?: continue
                    // Tree branch: it will pass it to its members (unsigned field, just a hint).
                    val j = if (d.tree) j0.put("tr", GroupManager.TREE_K) else j0
                    ch.send(PeerProtocol.frame(type, j))
                    lastGroupActivity = System.currentTimeMillis()
                    groups.markDeliverySent(d.message.id, contactId)
                    any = true
                } finally {
                    inFlightGroup.remove(key)
                }
            }
            // Downloads the user (or auto-download) requested from this contact.
            for (req in repo.downloadRequests(contactId) + groups.downloadRequests(contactId)) {
                if (req.uuid in requestedHere) continue
                // Already requested on another session still open with the same contact.
                val owner = requestedOn[req.uuid]
                if (owner != null && owner !== this && owner.isOpen) continue
                // Phone almost full: no download (and no traffic) until the user frees space and
                // taps "Retry".
                if (!store.hasRoomFor(req.size)) {
                    repo.markNoSpace(req.messageId)
                    continue
                }
                requestedHere.add(req.uuid)
                requestedOn[req.uuid] = this
                val request = JSONObject().put("id", req.uuid)
                req.gid?.let { request.put("g", GroupManager.b64(it)) }
                ch.send(PeerProtocol.frame(PeerProtocol.FILE_REQUEST, request))
                any = true
            }
            // Files the contact asked us for.
            while (true) {
                val (uuid, gid) = uploadRequests.tryReceive().getOrNull() ?: break
                val m = (if (gid != null) groups.outgoingFile(contactId, gid, uuid) else repo.outgoingFile(contactId, uuid))
                    ?: continue // deleted in the meantime
                val key = "${m.id}:$contactId"
                if (!inFlightGroup.add(key)) continue
                try {
                    sendFile(m, gid)
                    any = true
                } finally {
                    inFlightGroup.remove(key)
                }
            }
            // Pending read receipts (only if the user enabled them: see markChatSeen).
            val read = repo.pendingReadReceipts(contactId)
            if (read.isNotEmpty()) {
                read.chunked(READ_BATCH).forEach { batch ->
                    ch.send(PeerProtocol.frame(PeerProtocol.READ, JSONObject().put("ids", JSONArray(batch))))
                }
                repo.markReceiptsSent(contactId, read)
                any = true
            }
            // Edited messages (after queued messages: the original always arrives first).
            for (e in repo.pendingEdits(contactId)) {
                ch.send(PeerProtocol.frame(PeerProtocol.EDIT, JSONObject().put("id", e.uuid).put("body", e.text)))
                repo.markEditSent(e)
                any = true
            }
            // Emoji reactions added (or removed) while the contact was unreachable.
            for (r in repo.pendingReactions(contactId)) {
                ch.send(PeerProtocol.frame(PeerProtocol.REACTION, JSONObject().put("id", r.uuid).put("e", r.emoji.orEmpty())))
                repo.markReactionSent(r)
                any = true
            }
            return any
        }

        private suspend fun fileMeta(m: Message): JSONObject {
            val sha = repo.fileSha256(m.id) ?: throw IOException("Hash mancante")
            return JSONObject().put("id", m.uuid).put("name", m.body).put("mime", m.fileMime ?: "application/octet-stream")
                .put("size", m.fileSize).put("sha", android.util.Base64.encodeToString(sha, android.util.Base64.NO_WRAP))
                .withReply(m).withExtras(m)
        }

        /**
         * Timed message ("x"), "view once" ("v") and file caption ("cap"): older versions ignore
         * them (they simply don't see the caption).
         */
        private fun JSONObject.withExtras(m: Message) = apply {
            m.expireMs?.let { put("x", it) }
            if (m.isViewOnce && m.kind == MessageKind.FILE) put("v", 1)
            if (m.kind == MessageKind.FILE) m.caption?.let { put("cap", it) }
            // Several timed photos/videos sent together: a single timer (older versions ignore it).
            if (m.kind == MessageKind.FILE && m.expireMs != null) m.timedGroup?.let { put("tg", it) }
        // Voice note waveform (older versions ignore it and show a plain seek bar).
        if (m.isAudio) m.waveform?.let { put("wf", it) }
        }

        private fun expireOf(j: JSONObject): Long? = j.optLong("x", 0).takeIf { it > 0 }

        /** Reply: id of the quoted message (field "r"; older versions ignore it). */
        private fun JSONObject.withReply(m: Message) = apply { m.replyTo?.let { put("r", it) } }

        /** Id of the message quoted by an incoming reply (only a valid id, otherwise ignored). */
        private fun replyOf(j: JSONObject): String? = j.optString("r").takeIf(Sanitize::isValidId)

        private suspend fun sendOffer(m: Message) = ch.send(PeerProtocol.frame(PeerProtocol.FILE_OFFER, fileMeta(m)))

        /** Sends the content of a file requested by the contact ([gid] = a group file). */
        private suspend fun sendFile(m: Message, gid: ByteArray?) {
            val header = fileMeta(m)
            gid?.let { header.put("g", GroupManager.b64(it)) }
            ch.send(PeerProtocol.frame(PeerProtocol.FILE_HEADER, header))
            var sent = 0L
            var lastReport = 0L
            store.openInput(m.storageKey).use { input ->
                val buf = ByteArray(PeerProtocol.CHUNK_SIZE)
                while (true) {
                    // In a call with this contact: the file waits, voice has priority
                    // (a 48 KB chunk over Tor would stall the audio for a second or more).
                    while (calls?.isActiveWith(contactId) == true) kotlinx.coroutines.delay(500)
                    val n = input.readNBytesCompat(buf)
                    if (n <= 0) break
                    ch.send(PeerProtocol.frame(PeerProtocol.FILE_CHUNK, buf.copyOf(n)))
                    sent += n
                    lastActivity = System.currentTimeMillis()
                    if (sent - lastReport >= PROGRESS_STEP) {
                        repo.setTransferred(m.id, sent)
                        lastReport = sent
                    }
                }
            }
            ch.send(PeerProtocol.frame(PeerProtocol.FILE_END))
            repo.setTransferred(m.id, sent)
        }

        // ------------------------------------------------ Receiving

        private var incoming: IncomingFile? = null
        @Volatile private var lastPong = 0L

        private suspend fun readLoop() {
            try {
                while (true) {
                    val frame = ch.receive()
                    val now = System.currentTimeMillis()
                    lastActivity = now
                    lastReceived = now
                    if (frame.isEmpty()) {
                        // Empty signal from the other side: answer (at most every 20 s), so they
                        // also know the connection is alive.
                        if (now - lastPong > PONG_MIN_INTERVAL) {
                            lastPong = now
                            runCatching { ch.send(ByteArray(0)) }
                        }
                        continue
                    }
                    try { when (frame[0]) {
                        PeerProtocol.TEXT -> onText(PeerProtocol.json(frame))
                        PeerProtocol.ACK -> onAck(PeerProtocol.json(frame))
                        PeerProtocol.FILE_HEADER -> onFileHeader(PeerProtocol.json(frame))
                        PeerProtocol.FILE_CHUNK -> onFileChunk(PeerProtocol.body(frame))
                        PeerProtocol.FILE_END -> onFileEnd()
                        PeerProtocol.READ -> onRead(PeerProtocol.json(frame))
                        PeerProtocol.REACTION -> onReaction(PeerProtocol.json(frame))
                        PeerProtocol.EDIT -> onEdit(PeerProtocol.json(frame))
                        PeerProtocol.SECURE_INVITE -> PeerProtocol.json(frame).optString("i").takeIf { it.length in 90..200 }
                            ?.let { repo.incomingSecureInvite(contact(), it) }
                        PeerProtocol.DELETE -> PeerProtocol.json(frame).let { j ->
                            val gid = groupIdOf(j)
                            if (gid != null) groups.incomingDelete(contact(), gid, remoteId(j)) else repo.incomingDelete(contact(), remoteId(j))
                            dropStalePreview(gid)
                        }
                        PeerProtocol.FILE_OFFER -> onFileOffer(PeerProtocol.json(frame))
                        PeerProtocol.FILE_REQUEST -> {
                            val j = PeerProtocol.json(frame)
                            uploadRequests.trySend(remoteId(j) to groupIdOf(j))
                            wake()
                        }
                        PeerProtocol.GROUP_INVITE -> groups.onInvite(contact(), PeerProtocol.json(frame))
                            ?.let { notifier.groupInvite(it.fromName, it.groupName) }
                        PeerProtocol.GROUP_JOIN -> groups.onJoin(contact(), PeerProtocol.json(frame))
                        PeerProtocol.GROUP_DECLINE -> groups.onDecline(contact(), PeerProtocol.json(frame))
                        PeerProtocol.GROUP_ROSTER -> groups.onRoster(contact(), PeerProtocol.json(frame))
                        PeerProtocol.GROUP_LEAVE -> groups.onLeave(contact(), PeerProtocol.json(frame))
                        // Per-connection limit: nobody can make us resend messages forever.
                        PeerProtocol.GROUP_HAVE -> if (++syncRequests <= MAX_SYNC_REQUESTS) {
                            groups.onHave(contact(), PeerProtocol.json(frame))?.let { reply ->
                                reply.send.forEach(::relay)
                                reply.want?.let { control(PeerProtocol.frame(PeerProtocol.GROUP_WANT, it)) }
                            }
                        }
                        PeerProtocol.GROUP_WANT -> if (++syncRequests <= MAX_SYNC_REQUESTS) {
                            groups.onWant(contact(), PeerProtocol.json(frame)).forEach(::relay)
                        }
                        PeerProtocol.GROUP_KEY -> groups.onGroupKey(contact(), PeerProtocol.json(frame))
                        PeerProtocol.PROFILE -> onProfile(PeerProtocol.json(frame))
                        // The author entrusts me with delivering their messages to members they cannot reach.
                        PeerProtocol.GROUP_DELEGATE -> if (++syncRequests <= MAX_SYNC_REQUESTS) {
                            groups.onDelegate(contact(), PeerProtocol.json(frame))
                        }
                        PeerProtocol.PEER_REQUEST -> groups.onPeerRequest(contact(), PeerProtocol.json(frame))
                            ?.let { notifier.peerRequest(it.name, it.groupName) }
                        PeerProtocol.PEER_ACCEPT -> groups.onPeerAccept(contact())
                        PeerProtocol.GROUP_SEEN -> groups.onSeen(contact(), PeerProtocol.json(frame))
                        PeerProtocol.GROUP_READ -> groups.onRead(contact(), PeerProtocol.json(frame))
                        // Chat timer from older versions: no longer exists (it is per message now).
                        PeerProtocol.CHAT_TIMER -> Unit
                        PeerProtocol.PIN -> PeerProtocol.json(frame).let { j ->
                            if (j.has("g")) groups.onPin(contact(), j)
                            else repo.incomingPin(contact(), j.optString("id").takeIf(Sanitize::isValidId))
                        }
                        PeerProtocol.POLL_VOTE -> groups.onPollVote(contact(), PeerProtocol.json(frame))
                        PeerProtocol.GROUP_INFO -> groups.onInfo(contact(), PeerProtocol.json(frame))
                        PeerProtocol.VIEW_ONCE_OPENED -> PeerProtocol.json(frame).let { j ->
                            if (j.has("g")) groups.onViewOnceOpened(contact(), j)
                            else j.optString("id").takeIf(Sanitize::isValidId)?.let { repo.incomingViewOnceOpened(contact(), it) }
                        }
                        // Calls: the CallManager checks who is calling and the state. Signals reload
                        // the contact (blocked? calls disabled?); voice does not: 25 packets per
                        // second, a database read for each slowed down reception and caused gaps
                        // in the audio. The CallManager accepts it only from the contact it is
                        // already in a call with.
                        PeerProtocol.CALL_AUDIO -> calls?.onAudio(contactId, frame)
                        // Video pieces: same fast path as the voice.
                        PeerProtocol.CALL_VIDEO -> calls?.onVideo(contactId, frame)
                        PeerProtocol.CALL_OFFER, PeerProtocol.CALL_RINGING, PeerProtocol.CALL_ACCEPT,
                        PeerProtocol.CALL_END, PeerProtocol.CALL_VIDEO_CTRL -> calls?.onFrame(contact(), frame)
                        PeerProtocol.BYE -> return
                    } } catch (e: Exception) {
                        // Protocol violations (IOException) close the session. An unexpected error
                        // on ONE frame (odd data, database error) is skipped instead: otherwise the
                        // session would always drop on the same message and everything after it
                        // would stay stuck.
                        if (e is IOException || e is kotlinx.coroutines.CancellationException) throw e
                        // JSON errors quote the received data (it can be message text): debug only.
                        Log.w(TAG, "Frame ${frame[0]} da $contactId ignorato: ${e.javaClass.simpleName}" +
                            if (com.example.tuio.BuildConfig.DEBUG) ": ${e.message}" else "")
                    }
                }
            } catch (_: IOException) {
                // connection closed
            } finally {
                isOpen = false
                incoming?.let { f ->
                    runCatching { f.out?.close() }
                    f.slot?.let { repo.abortIncomingFile(it) }
                    f.owned?.let(receivingNow::remove)
                }
                incoming = null
                // Requests made here can be resent on another session.
                requestedOn.entries.removeIf { it.value === this }
            }
        }

        /** The session's contact; if deleted or blocked in the meantime, the session closes. */
        private suspend fun contact(): Contact =
            repo.getContact(contactId)?.takeIf { !it.blocked } ?: throw IOException("Contatto eliminato o bloccato")

        /** Remote id: must be a canonical UUID, otherwise the peer is malicious and we close. */
        private fun remoteId(j: JSONObject): String =
            j.getString("id").takeIf(Sanitize::isValidId) ?: throw IOException("Id messaggio non valido")

        /**
         * New group message saved: notification, relay to the members connected right now (no new
         * connections: battery) and request for the missing links.
         */
        /**
         * Notification of a received message. If the user chose to see the text in notifications,
         * group mentions become names ("@Anna") and polls readable text.
         */
        private suspend fun notifyMessage(chat: Contact, m: com.example.tuio.data.Message, mentionedBy: String? = null) {
            val readable = if (notifier.showPreview() && m.kind == MessageKind.TEXT) {
                com.example.tuio.data.Polls.plain(if (chat.isGroup) groups.plainMentions(chat.id, m.body) else m.body)
            } else null
            notifier.incomingMessage(chat, m, repo.unreadCount(chat.id), mentionedBy, readable)
        }

        private suspend fun onGroupIncoming(inc: GroupManager.Incoming) {
            lastGroupActivity = System.currentTimeMillis()
            val m = inc.message
            // Mention: the message contains the reference to MY group key (not a name).
            val myId = com.example.tuio.data.Mentions.id(identity.identity(ConnectionMode.HIDDEN).publicKey)
            val mentionedBy = m.senderName?.takeIf { m.kind == MessageKind.TEXT && com.example.tuio.data.Mentions.mentions(m.body, myId) }
            // Auto-downloading file: the notification comes when it is complete (see finishIncoming).
            if (!m.hidden) notifyMessage(inc.group, m, mentionedBy)
            val members = groups.memberPeers(inc.group.id)
            for ((id, link) in links) {
                if (id != contactId && id != inc.message.senderId && id in members) link.relay(inc.message.id)
            }
            groups.wantFrame(inc.group, inc.missing)?.let { control(PeerProtocol.frame(PeerProtocol.GROUP_WANT, it)) }
        }

        /** Group id (field "g"): null = 1:1 message; present but invalid = malicious peer. */
        private fun groupIdOf(j: JSONObject): ByteArray? {
            if (!j.has("g")) return null
            return GroupManager.gidFrom(j) ?: throw IOException("Id gruppo non valido")
        }

        /** My profile photo (version and small JPEG, "" = removed or not shared). */
        private fun sendMyPhoto() {
            val (ts, jpeg) = repo.myPhotoForSending()
            if (ts == 0L) return // never set: nothing to say
            ch.send(PeerProtocol.frame(PeerProtocol.PROFILE, JSONObject().put("t", ts).put("p", jpeg?.let(GroupManager::b64).orEmpty())))
        }

        /**
         * Profile photo from the contact: the version of mine they have ({h}: if old I send the new
         * one) and/or theirs ({t, p}). Real contacts only; photo decoded in the isolated process.
         */
        private suspend fun onProfile(j: JSONObject) {
            val c = contact()
            if (c.status != ContactStatus.ACTIVE) return
            if (j.has("h") && identity.profilePhotoTs > j.optLong("h", 0)) {
                val (ts, jpeg) = repo.myPhotoForSending()
                if (ts > 0) control(PeerProtocol.frame(PeerProtocol.PROFILE, JSONObject().put("t", ts).put("p", jpeg?.let(GroupManager::b64).orEmpty())))
            }
            if (j.has("t")) {
                val p = j.optString("p")
                val bytes = if (p.isEmpty()) null else {
                    runCatching { android.util.Base64.decode(p, android.util.Base64.NO_WRAP) }.getOrNull()
                        ?.takeIf { it.size <= TuIoRepository.MAX_GROUP_PHOTO_BYTES } ?: return
                }
                repo.incomingProfilePhoto(contactId, j.optLong("t", 0), bytes)
            }
        }

        private suspend fun onAck(j: JSONObject) {
            val uuid = j.getString("id")
            val gid = groupIdOf(j)
            if (j.optInt("p", 0) == 1) {
                // Only the announcement of a file still downloading was received: not "delivered"
                // yet (another ack will come when the file is complete). We only stop relaying it
                // to them.
                if (gid != null) groups.onRelayAck(contact(), gid, uuid, notifyAuthor = false)
                return
            }
            if (gid != null) {
                groups.markDeliveryDelivered(contactId, gid, uuid)
                // Someone else's message I had passed to them: I tell the author.
                groups.onRelayAck(contact(), gid, uuid)
            } else {
                repo.markDelivered(contactId, uuid)
            }
        }

        private suspend fun onText(j: JSONObject) {
            val uuid = remoteId(j)
            val body = j.getString("body")
            if (body.length > TuIoRepository.MAX_INCOMING_TEXT_CHARS) throw IOException("Messaggio troppo lungo")
            val c = contact()
            val gid = groupIdOf(j)
            val replyTo = replyOf(j)
            when {
                gid != null -> groups.incomingText(c, gid, uuid, body, replyTo, j)?.let { onGroupIncoming(it) }
                // A group member who is not my contact cannot write to me privately
                // (unless they just accepted my contact request).
                c.isGroupPeer && !groups.onPeerAccept(c) -> Unit
                else -> contact().let { now ->
                    repo.incomingText(now, uuid, body, replyTo, expireOf(j))?.let { notifyMessage(now, it) }
                }
            }
            ack(uuid, gid)
        }

        private suspend fun onRead(j: JSONObject) {
            val arr = j.getJSONArray("ids")
            if (arr.length() > READ_BATCH) throw IOException("Troppe conferme in un frame")
            val ids = (0 until arr.length()).map { arr.getString(it) }.filter(Sanitize::isValidId)
            if (ids.isNotEmpty()) repo.markRead(contactId, ids)
        }

        /** The contact edited one of their messages: same length limit as texts. */
        private suspend fun onEdit(j: JSONObject) {
            val uuid = remoteId(j)
            val body = j.getString("body")
            if (body.isBlank() || body.length > TuIoRepository.MAX_INCOMING_TEXT_CHARS) throw IOException("Modifica non valida")
            val gid = groupIdOf(j)
            if (gid != null) groups.incomingEdit(contact(), gid, uuid, body) else repo.incomingEdit(contact(), uuid, body)
            dropStalePreview(gid)
        }

        /**
         * Message deleted "for everyone" or edited: if notifications show the text, the chat's one
         * might still contain the old version. It is removed (the chat keeps its unread count in the
         * list); without text in notifications there is nothing to hide.
         */
        private suspend fun dropStalePreview(gid: ByteArray?) {
            if (!notifier.showPreview()) return
            val chatId = if (gid != null) groups.chatIdOf(gid) else contact().id
            chatId?.let(notifier::clearForContact)
        }

        /** The contact's reaction: only a short emoji, no control characters ("" = removed). */
        private suspend fun onReaction(j: JSONObject) {
            val uuid = remoteId(j)
            val emoji = j.optString("e")
            if (emoji.length > PeerProtocol.MAX_REACTION_CHARS || emoji.any { it.isISOControl() }) {
                throw IOException("Reazione non valida")
            }
            val gid = groupIdOf(j)
            if (gid != null) groups.incomingReaction(contact(), gid, uuid, emoji.takeIf { it.isNotBlank() })
            else repo.incomingReaction(contact(), uuid, emoji.takeIf { it.isNotBlank() })
        }

        /** Metadata of an announced/sent file, validated (see Sanitize). */
        private inner class FileMeta(j: JSONObject) {
            val uuid = remoteId(j)
            val size = j.getLong("size").also {
                if (it < 0 || it > TuIoRepository.MAX_FILE_SIZE) throw IOException("File troppo grande")
            }
            val sha: ByteArray = android.util.Base64.decode(j.getString("sha"), android.util.Base64.NO_WRAP).also {
                if (it.size != 32) throw IOException("Hash non valido")
            }
            // Cleaned name and MIME type inferred locally: never trust the declared one.
            val name = Sanitize.fileName(j.getString("name"))
            val mime = Sanitize.mimeFor(name)
            val gid = groupIdOf(j)
            val replyTo = replyOf(j)
        }

        /** File announcement: notify right away; the content will arrive only if we request it. */
        private suspend fun onFileOffer(j: JSONObject) {
            val meta = FileMeta(j)
            val c = contact()
            when {
                meta.gid != null -> groups.incomingFileOffer(
                    c, meta.gid, meta.uuid, j.getString("name"), j.optString("mime"), meta.name, meta.mime,
                    meta.size, meta.sha, autoDownload(meta.mime), meta.replyTo, j,
                )?.let { onGroupIncoming(it) }
                // No private files from someone who is only a group member (unless a request was just accepted).
                c.isGroupPeer && !groups.onPeerAccept(c) -> Unit
                else -> contact().let { now ->
                    repo.incomingFileOffer(
                        now, meta.uuid, meta.name, meta.mime, meta.size, meta.sha, autoDownload(meta.mime), meta.replyTo,
                        expireOf(j), j.optInt("v", 0) == 1, caption = j.optString("cap").take(TuIoRepository.MAX_CAPTION_CHARS * 2),
                        timedGroup = j.optString("tg").takeIf { it.isNotEmpty() },
                    waveform = j.optString("wf").takeIf { it.isNotEmpty() },
                    )
                        // Auto-download: no notification now, it comes when the file is complete.
                        ?.takeIf { !it.hidden }
                        ?.let { notifyMessage(now, it) }
                }
            }
            // Auto-download in progress (nothing visible here yet): "partial" ack, the real one is
            // sent when the file is complete (see finishIncoming).
            val awaiting = if (meta.gid != null) groups.awaitingFile(meta.gid, meta.uuid)
                else repo.awaitingFile(contactId, meta.uuid)
            ack(meta.uuid, meta.gid, pending = awaiting)
            wake() // if the download is automatic, the request goes out right away
        }

        private suspend fun onFileHeader(j: JSONObject) {
            if (incoming != null) throw IOException("Trasferimento già in corso")
            val meta = FileMeta(j)
            val c = contact()
            // Group file: it goes into the group chat (the storage key uses its id).
            var chatId = contactId
            var groupChat: Long? = null
            var slot = if (meta.gid != null) {
                groups.beginIncomingFile(c, meta.gid, meta.uuid, meta.size, meta.sha)?.let { (s, groupId) -> chatId = groupId; groupChat = groupId; s }
            } else if (c.isGroupPeer) {
                null
            } else {
                repo.beginIncomingFile(c, meta.uuid, meta.name, meta.mime, meta.size, meta.sha)
            }
            requestedHere.remove(meta.uuid)
            requestedOn.remove(meta.uuid, this)
            // The same file is already arriving on another session: this data is discarded.
            var owned: Long? = null
            if (slot != null) {
                if (receivingNow.add(slot.messageId)) owned = slot.messageId else slot = null
            }
            // Space may have run out in the meantime: the data is discarded, without retrying.
            if (slot != null && !store.hasRoomFor(meta.size)) {
                repo.markNoSpace(slot.messageId)
                slot = null
            }
            incoming = IncomingFile(
                uuid = meta.uuid,
                slot = slot,
                size = meta.size,
                expectedSha = meta.sha,
                out = slot?.let { store.openOutput(storageKey(meta.uuid, chatId, outgoing = false)) },
                owned = owned,
                groupChat = groupChat,
                gid = meta.gid,
            )
        }

        private suspend fun onFileChunk(data: ByteArray) {
            val f = incoming ?: throw IOException("Blocco senza intestazione")
            f.received += data.size
            if (f.received > f.size) throw IOException("File più grande del dichiarato")
            f.digest.update(data)
            try {
                f.out?.write(data)
            } catch (_: IOException) {
                // Write failed (storage full): partial file deleted, the rest is discarded and the
                // file is NOT requested again automatically (no endless retries).
                runCatching { f.out?.close() }
                f.out = null
                f.slot?.let { repo.markNoSpace(it.messageId) }
                f.slot = null
                return
            }
            val slot = f.slot
            if (slot != null && f.received - f.lastReport >= PROGRESS_STEP) {
                repo.setTransferred(slot.messageId, f.received)
                f.lastReport = f.received
            }
        }

        private suspend fun onFileEnd() {
            val f = incoming ?: throw IOException("Fine file inattesa")
            incoming = null
            try {
                finishIncoming(f)
            } finally {
                f.owned?.let(receivingNow::remove)
            }
        }

        private suspend fun finishIncoming(f: IncomingFile) {
            f.out?.close()
            val slot = f.slot
            if (slot != null) {
                val ok = f.received == f.size && MessageDigest.isEqual(f.digest.digest(), f.expectedSha)
                if (!ok) {
                    repo.abortIncomingFile(slot)
                    throw IOException("File corrotto o manomesso")
                }
                repo.setTransferred(slot.messageId, f.received)
                val c = contact()
                val wasHidden = repo.isHidden(slot.messageId)
                val done = repo.completeIncomingFile(c, slot)
                // Notify now if the message was hidden (auto-download: it appears now) or if the
                // sender has an older version (no announcement). The others were already notified
                // at the announcement.
                if (done != null && (wasHidden || !slot.fromOffer)) {
                    val chat = f.groupChat?.let { repo.getContact(it) } ?: c
                    notifyMessage(chat, done)
                }
                // It was hidden (the announcement had been acked only "partially"): now it is really
                // delivered. The file always comes from the author, i.e. from this connection.
                if (done != null && wasHidden) runCatching { ack(f.uuid, f.gid) }
            }
        }

        /** [pending] = file announced but still downloading (older versions ignore it). */
        private fun ack(uuid: String, gid: ByteArray? = null, pending: Boolean = false) = ch.send(
            PeerProtocol.frame(PeerProtocol.ACK, JSONObject().put("id", uuid).apply {
                gid?.let { put("g", GroupManager.b64(it)) }
                if (pending) put("p", 1)
            })
        )
    }

    private class IncomingFile(
        val uuid: String,
        var slot: TuIoRepository.IncomingFileSlot?,
        val size: Long,
        val expectedSha: ByteArray,
        var out: OutputStream?,
        /** Id of the message whose file this session is receiving (see [receivingNow]). */
        val owned: Long? = null,
        /** Group file: group chat id (for the notification when the file is complete). */
        val groupChat: Long? = null,
        /** Group file: group id (for the ack when the file is complete). */
        val gid: ByteArray? = null,
    ) {
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        var lastReport = 0L
    }

    // ================================================================== Network

    private fun registerNetworkCallback() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    resetBackoff()
                    repo.requestWork()
                    requestGroupSync(null)
                }
            })
        }
    }

    private fun java.io.InputStream.readNBytesCompat(buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return if (total == 0) -1 else total
    }

    companion object {
        private const val TAG = "ConnectionManager"
        private const val HANDSHAKE_TIMEOUT = 120_000
        private const val TOR_TIMEOUT = 120_000
        private const val DIRECT_TIMEOUT = 3_000
        private const val DIRECT_HANDSHAKE_TIMEOUT = 15_000
        private const val IDLE_TIMEOUT = 60_000L
        /** App open: connection kept ready up to 5 minutes without messages. */
        private const val FOREGROUND_IDLE_TIMEOUT = 5 * 60_000L
        private const val PROGRESS_STEP = 256 * 1024L
        private const val MAX_INCOMING = 16
        private const val READ_BATCH = 200
        /** Members to sync with: per group in the background (battery) or when opening the chat. */
        private const val SYNC_PEERS_BACKGROUND = 2
        private const val SYNC_PEERS_CHAT = 3
        /** HAVE/WANT requests accepted per connection (one per shared group plus a few links). */
        private const val MAX_SYNC_REQUESTS = 40
        /** "Lively" group (messages in the last 2 minutes): connection open up to 3 minutes without traffic. */
        private const val GROUP_ACTIVE_WINDOW = 2 * 60_000L
        private const val GROUP_IDLE_TIMEOUT = 3 * 60_000L
        /** As a hub: connections open up to 10 minutes and sync with everyone every 15. */
        private const val HUB_IDLE_TIMEOUT = 10 * 60_000L
        private const val HUB_SYNC_INTERVAL = 15 * 60_000L
        /** Group spreading checks (leader fallback, delegations): at most every 20 s. */
        private const val GROUP_MAINTENANCE_INTERVAL = 20_000L
        /** Periodic recovery: first check after 10 minutes, then every 5; per group at most every 30. */
        private const val GROUP_RESYNC_FIRST = 10 * 60_000L
        private const val GROUP_RESYNC_CHECK = 5 * 60_000L
        private const val GROUP_RESYNC_INTERVAL = 30 * 60_000L
        /** Self-check of our onions: first after 3 minutes, then every 30 (3 if it just failed). */
        private const val SELF_CHECK_FIRST = 3 * 60_000L
        private const val SELF_CHECK_INTERVAL = 30 * 60_000L
        private const val SELF_CHECK_RETRY = 3 * 60_000L
        /** After 3 consecutive failed connections Tor's cache is cleared (at most every 10 minutes). */
        private const val NEWNYM_AFTER_FAILURES = 3
        private const val NEWNYM_MIN_INTERVAL = 10 * 60_000L
        /** Empty signal every 45 s on connections to keep ready; silent for 2.5 minutes = dead. */
        private const val PING_INTERVAL = 45_000L
        private const val PONG_MIN_INTERVAL = 20_000L
        private const val LIVENESS_TIMEOUT = 150_000L
        /** Chat open: each keep-alive (about every minute) keeps the connection ready for 90 s. */
        private const val KEEP_WINDOW = 90_000L
        /** Tor not answering for 4 checks in a row (2 minutes) = dead. */
        private const val TOR_DEAD_CHECKS = 4

        /**
         * Wait before retrying after [n] failed attempts: often at first (15 s, then 30 s for the first
         * minutes: the contact might be back any moment), then less and less (up to 15 minutes) so as
         * not to waste battery on a phone that is off. Writing, opening the chat or the network
         * coming back reset the wait.
         */
        internal fun retryDelay(n: Int): Long = when {
            n <= 1 -> 15_000L
            n <= 6 -> 30_000L
            else -> minOf(60_000L shl minOf(n - 7, 4), 15 * 60_000L)
        }
        /** Fixed direct port per identity: between 20000 and 49999 (outside well-known service ports). */
        private const val DIRECT_PORT_BASE = 20_000
        private const val DIRECT_PORT_RANGE = 30_000
    }
}
