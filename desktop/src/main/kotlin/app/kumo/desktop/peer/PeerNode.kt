package app.kumo.desktop.peer

import app.kumo.desktop.account.AttachmentStore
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
    val groups: GroupStore = GroupStore(store.db, store, identity),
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

    private val _invites = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    /** A contact invited me to a group (for the notification: their name only). */
    val invites: SharedFlow<Long> = _invites

    private val _peerRequests = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    /** A group member asked to add each other (for the notification: their name only). */
    val peerRequests: SharedFlow<Long> = _peerRequests

    fun start(scope: CoroutineScope, server: ServerSocket) {
        jobs += scope.launch(Dispatchers.IO) { acceptLoop(server) }
        jobs += scope.launch(Dispatchers.IO) { connectLoop(this) }
        // New network or resume from sleep: the backoffs were about the old network, retry now.
        jobs += scope.launch(Dispatchers.IO) {
            tor.networkChanges.collect { nextAttempt.clear(); failures.clear(); work.trySend(Unit) }
        }
        jobs += scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { store.purgeExpired() }
                // Scheduled messages whose time has come go out.
                runCatching { store.releaseDueScheduled() }.getOrNull()?.forEach(::wake)
                delay(15_000)
            }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }; jobs.clear()
        links.values.forEach { it.close() }
    }

    /** Something to send (or a new contact): try now instead of at the next round. */
    fun wake(contactId: Long? = null) {
        if (contactId != null) {
            nextAttempt.remove(contactId); failures.remove(contactId)
            // No link of its own: it may be a group, whose members are resolved (off this thread) below.
            links[contactId]?.wake() ?: wokenGroups.add(contactId)
        }
        work.trySend(Unit)
    }

    private val wokenGroups = ConcurrentHashMap.newKeySet<Long>()

    // ------------------------------------------------------------------ Calls

    /** The call engine (set by the account): call frames go to it, voice on the fast path. */
    @Volatile var calls: app.kumo.desktop.call.CallEngine? = null
    /** Contacts to connect to now even with nothing to send (a call), until the given time. */
    private val wanted = ConcurrentHashMap<Long, Long>()

    val callTransport = object : app.kumo.desktop.call.CallTransport {
        override fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean =
            links[contactId]?.takeIf { it.isOpen }?.sendNow(frame) ?: false
        override fun isLinked(contactId: Long) = links[contactId]?.isOpen == true
        override fun warmUp(contactId: Long) {
            if (links[contactId]?.isOpen == true) return
            wanted[contactId] = System.currentTimeMillis() + WANTED_MS
            nextAttempt.remove(contactId); failures.remove(contactId)
            work.trySend(Unit)
        }
    }

    /** Last authenticated contact that reached us through our onion (0 = none yet). */
    @Volatile var lastInbound = 0L
        private set

    /** A message was saved in [chat]: an archived chat comes back, and the screen may notify. */
    private fun newMessage(chat: Long) {
        runCatching { store.onIncoming(chat) }
        _incoming.tryEmit(chat)
    }

    /** Blocked: its open session is closed at once (new ones are refused by PeerStore.authorizePeer). */
    fun disconnect(contactId: Long) {
        links.remove(contactId)?.close()
        _connected.value = _connected.value - contactId
    }

    /** Something for every contact (my profile photo changed): open sessions too. */
    fun wakeAll() {
        links.values.forEach { it.wake() }
        work.trySend(Unit)
    }

    // ------------------------------------------------------------------ Outgoing

    private suspend fun connectLoop(scope: CoroutineScope) {
        while (scope.isActive) {
            for (g in wokenGroups.toList()) {
                wokenGroups.remove(g)
                for (p in runCatching { groups.peers(g) }.getOrDefault(emptyList())) {
                    nextAttempt.remove(p); failures.remove(p); links[p]?.wake()
                }
            }
            if (tor.socksPort > 0) {
                val now = System.currentTimeMillis()
                wanted.entries.removeIf { it.value < now }
                val urgent = wanted.keys.mapNotNull { id -> runCatching { store.contact(id) }.getOrNull()?.takeIf { it.kind == "CONTACT" } }
                val toReach = runCatching { store.contactsToReach() }.getOrDefault(emptyList())
                for (c in urgent + toReach.filter { r -> urgent.none { it.id == r.id } }) {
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
            try {
                socket.connect(InetSocketAddress.createUnresolved(Onion.address(c.onionKey), TorRuntime.VIRTUAL_PORT), CONNECT_TIMEOUT)
            } catch (e: Exception) {
                tor.reportConnect(false)
                throw e
            }
            tor.reportConnect(true)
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
        // Only through our onion (the listener is loopback-only): proof that we are reachable.
        lastInbound = System.currentTimeMillis()
        session(id, socket, result.channel)
    }

    // ------------------------------------------------------------------ Session

    /** Runs until the connection closes. Two sessions with the same contact (both dialed at once) are harmless. */
    private fun session(contactId: Long, socket: Socket, channel: SecureChannel) {
        // Contact deleted or blocked in the meantime: nothing to talk about.
        val link = runCatching { Link(contactId, socket, channel) }.getOrElse { runCatching { channel.close() }; runCatching { socket.close() }; return }
        links[contactId] = link
        _connected.value = links.filterValues { it.isOpen }.keys
        try {
            link.run()
        } finally {
            link.close()
            links.remove(contactId, link)
            _connected.value = links.filterValues { it.isOpen }.keys
            if (links[contactId]?.isOpen != true) calls?.onLinkClosed(contactId)
            runCatching { store.requeueUnconfirmed(contactId) }
            runCatching { groups.requeueUnconfirmed(contactId) }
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

        /** A call frame, sent right away from the caller's thread (the channel serializes writers). */
        fun sendNow(frame: ByteArray): Boolean = runCatching {
            ch.send(frame)
            lastActivity = System.currentTimeMillis()
            true
        }.getOrElse { close(); false }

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
                abandonTransfer()
            }
        }

        /** Files the contact asked us for (id and group, if a group file), served by the writer. */
        private val uploads = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, ByteArray?>>()
        /** Group messages to pass to this member right away (answers to HAVE / WANT). */
        private val relayNow = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        /** Control frames produced while reading (GROUP_WANT), sent by the writer. */
        private val control = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        /** Sync requests accepted on this session (HAVE, WANT, DELEGATE): bounded. */
        private var syncRequests = 0
        @Volatile private var haveSent = false
        @Volatile private var profileHelloSent = false
        private var profileFrames = 0
        private var infoFrames = 0

        /** My photo for this contact: version and JPEG ("" = removed); null if never set. */
        private fun myPhotoFrame(): ByteArray? {
            val (ts, jpeg) = store.myPhoto()
            if (ts == 0L) return null
            return PeerWire.frame(PeerWire.PROFILE, JSONObject().put("t", ts).put("p", jpeg?.let(PeerWire::b64).orEmpty()))
        }

        /**
         * {h}: the version of my photo they have (older → mine goes back). {t, p}: theirs, only from
         * real active contacts, decoded by the pure-Java decoder and re-encoded before it is kept.
         */
        private fun onProfile(j: JSONObject) {
            if (peer.isGroupPeer || peer.isGroup || ++profileFrames > MAX_PROFILE_FRAMES) return
            if (j.has("h")) {
                val (ts, _) = store.myPhoto()
                if (ts > j.optLong("h", 0)) myPhotoFrame()?.let { control.add(it); wake() }
            }
            if (j.has("t")) {
                val ts = j.optLong("t", 0)
                if (ts <= store.peerPhotoTs(contactId)) return
                val p = j.optString("p")
                if (p.length > PeerWire.MAX_PHOTO_BYTES * 4 / 3 + 4) return
                val image = if (p.isEmpty()) null else {
                    val raw = runCatching { PeerWire.unb64(p) }.getOrNull() ?: return
                    app.kumo.desktop.account.ProfilePhoto.fromReceived(raw) ?: return
                }
                store.incomingPhoto(contactId, ts, image)
            }
        }
        /** The other side's key (their group identity too: the desktop knows only HIDDEN keys). */
        @Volatile private var peer: Contact = store.contact(contactId) ?: throw IOException("unknown contact")
        private val peerKey: ByteArray = peer.noiseKey
        private var peerRequestFrames = 0

        /** A hidden group member became my contact during this session ("let's add each other"). */
        private fun becameContact() {
            store.contact(contactId)?.let { peer = it }
            wake()
        }

        /** A private message from a hidden group member: allowed only if it means they accepted my request. */
        private fun privateAllowed(): Boolean {
            if (!peer.isGroupPeer) return true
            if (!groups.onPeerAccept(contactId)) return false
            becameContact()
            return true
        }
        /** Downloads already requested on this session (writer adds, reader removes: concurrent set). */
        private val requestedHere: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** The file being received (one at a time, as the phone sends them). */
        private var receiving: Receiving? = null

        private fun sendQueued(): Boolean {
            var any = false
            // Group control frames first (join, leave, lists, reactions, receipts...).
            var outboxSent = false
            for (o in groups.outbox(contactId)) {
                if (!isOpen) break
                ch.send(byteArrayOf(o.type) + o.payload.toByteArray())
                groups.outboxSent(o.id)
                outboxSent = true
                any = true
            }
            if (outboxSent) groups.cleanup()
            // Group chain: on a new connection we tell each other which messages we have.
            if (!haveSent) {
                haveSent = true
                groups.haveFrames(peerKey).forEach { ch.send(PeerWire.frame(PeerWire.GROUP_HAVE, it)) }
            }
            // Profile photos (real contacts only): which version of theirs I have, and mine if it changed.
            if (!peer.isGroupPeer && !peer.isGroup) {
                if (!profileHelloSent) {
                    profileHelloSent = true
                    ch.send(PeerWire.frame(PeerWire.PROFILE, JSONObject().put("h", store.peerPhotoTs(contactId))))
                    // They will ask (with an older {h}) if they need mine: no separate push needed.
                    store.profilePushDone(contactId)
                    any = true
                } else if (store.profilePush(contactId)) {
                    store.profilePushDone(contactId)
                    myPhotoFrame()?.let { ch.send(it); any = true }
                }
            }
            while (isOpen) { ch.send(control.poll() ?: break); any = true }
            // Others' messages I pass to this member (tree branch, delegation, sync).
            for (id in groups.queuedRelays(contactId)) {
                if (!isOpen) break
                val (type, j) = groups.frameFor(id, peerKey) ?: run { groups.dropRelay(id, contactId); null } ?: continue
                ch.send(PeerWire.frame(type, j))
                groups.markRelaySent(id, contactId)
                any = true
            }
            while (isOpen) {
                val id = relayNow.poll() ?: break
                // Only what they can see (nothing from before they joined).
                val (type, j) = groups.frameFor(id, peerKey) ?: continue
                ch.send(PeerWire.frame(type, j))
                any = true
            }
            // My group messages for this member.
            for (id in groups.queuedDeliveries(contactId)) {
                if (!isOpen) break
                val (type, j) = groups.frameFor(id) ?: continue
                ch.send(PeerWire.frame(type, j))
                groups.markDeliverySent(id, contactId)
                any = true
            }
            for ((uuid, gid) in groups.downloadRequests(contactId)) {
                if (!isOpen || !requestedHere.add(uuid)) continue
                ch.send(PeerWire.frame(PeerWire.FILE_REQUEST, JSONObject().put("id", uuid).put("g", PeerWire.b64(gid))))
                any = true
            }
            for (m in store.queued(contactId)) {
                if (!isOpen) break
                val f = m.file
                if (f != null) ch.send(PeerWire.frame(PeerWire.FILE_OFFER, fileMeta(m.uuid, f).withExtras(m)))
                else ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", m.uuid).put("body", m.body).apply { m.replyTo?.let { put("r", it) } }.withExtras(m)))
                store.setState(m.id, "SENT")
                any = true
            }
            // My edits (after the queued messages: the original always arrives first).
            for (e in store.pendingEdits(contactId)) {
                if (!isOpen) break
                ch.send(PeerWire.frame(PeerWire.EDIT, JSONObject().put("id", e.uuid).put("body", e.text)))
                store.markEditSent(e)
                any = true
            }
            // The message I pinned (or unpinned) at the top of our chat.
            if (isOpen && !peer.isGroupPeer) store.pendingPin(contactId)?.let { pin ->
                ch.send(PeerWire.frame(PeerWire.PIN, JSONObject().put("id", pin)))
                store.markPinSent(contactId, pin)
                any = true
            }
            for (r in store.pendingReactions(contactId)) {
                if (!isOpen) break
                ch.send(PeerWire.frame(PeerWire.REACTION, JSONObject().put("id", r.uuid).put("e", r.emoji.orEmpty())))
                store.markReactionSent(r)
                any = true
            }
            // Only when the user opted in (otherwise nothing is ever marked to send).
            val read = store.pendingReceipts(contactId)
            if (isOpen && read.isNotEmpty()) {
                ch.send(PeerWire.frame(PeerWire.READ, JSONObject().put("ids", org.json.JSONArray(read))))
                store.markReceiptsSent(contactId, read)
                any = true
            }
            for (uuid in store.downloadRequests(contactId)) {
                if (!isOpen || !requestedHere.add(uuid)) continue
                ch.send(PeerWire.frame(PeerWire.FILE_REQUEST, JSONObject().put("id", uuid)))
                any = true
            }
            while (isOpen) {
                val (uuid, gid) = uploads.poll() ?: break
                // Only ours, only in this chat (or a group file meant for this member).
                val m = (if (gid != null) groups.outgoingFile(contactId, gid, uuid) else store.outgoingFile(contactId, uuid)) ?: continue
                sendFile(m.uuid, m.file!!, gid)
                any = true
            }
            return any
        }

        /** Timed (x) and "view once" (v, photos only): as the phone's withExtras. */
        private fun JSONObject.withExtras(m: ChatMessage) = apply {
            m.expireMs?.let { put("x", it) }
            if (m.viewOnce == 1 && m.file != null) put("v", 1)
        }

        private fun fileMeta(uuid: String, f: FileInfo) = JSONObject().put("id", uuid).put("name", f.name).put("mime", f.mime)
            .put("size", f.size).put("sha", PeerWire.b64(f.sha)).apply { f.caption?.let { put("cap", it) } }

        private fun sendFile(uuid: String, f: FileInfo, gid: ByteArray?) {
            ch.send(PeerWire.frame(PeerWire.FILE_HEADER, fileMeta(uuid, f).apply { gid?.let { put("g", PeerWire.b64(it)) } }))
            store.files.openInput(f.ref!!, f.key!!).use { input ->
                val buf = ByteArray(PeerWire.CHUNK_SIZE)
                while (isOpen) {
                    val n = input.readNBytes(buf, 0, buf.size)
                    if (n <= 0) break
                    ch.send(PeerWire.frame(PeerWire.FILE_CHUNK, buf.copyOf(n)))
                    lastActivity = System.currentTimeMillis()
                    // In a call with this contact the voice comes first: the file goes on slowly.
                    if (calls?.isActiveWith(contactId) == true) Thread.sleep(CALL_CHUNK_PAUSE_MS)
                }
            }
            ch.send(PeerWire.frame(PeerWire.FILE_END))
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
                    PeerWire.ACK -> onAck(PeerWire.json(frame))
                    PeerWire.READ -> PeerWire.json(frame).takeIf { !it.has("g") }?.let { store.onRead(contactId, PeerWire.ids(it)) }
                    PeerWire.FILE_OFFER -> PeerWire.json(frame).takeIf { !it.has("g") }?.let(::onFileOffer)
                    PeerWire.FILE_REQUEST -> PeerWire.json(frame).let { j ->
                        if (uploads.size < MAX_UPLOAD_QUEUE) { uploads += remoteId(j) to groupIdOf(j); wake() }
                    }
                    PeerWire.FILE_HEADER -> onFileHeader(PeerWire.json(frame))
                    PeerWire.FILE_CHUNK -> onFileChunk(frame)
                    PeerWire.FILE_END -> onFileEnd()
                    PeerWire.EDIT -> PeerWire.json(frame).let { j ->
                        val body = j.getString("body")
                        if (body.isBlank() || body.length > PeerWire.MAX_TEXT_CHARS) throw IOException("bad edit")
                        val gid = groupIdOf(j)
                        if (gid != null) groups.incomingEdit(contactId, peerKey, gid, remoteId(j), body)
                        else if (!peer.isGroupPeer) store.incomingEdit(contactId, remoteId(j), body)
                    }
                    PeerWire.DELETE -> PeerWire.json(frame).let { j ->
                        val gid = groupIdOf(j)
                        if (gid != null) groups.incomingDelete(contactId, peerKey, gid, remoteId(j))
                        else if (!peer.isGroupPeer) store.incomingDelete(contactId, remoteId(j))
                    }
                    PeerWire.PIN -> PeerWire.json(frame).let { j ->
                        // Groups' pins are not shown on the computer yet.
                        if (!j.has("g") && privateAllowed()) store.incomingPin(contactId, j.optString("id").takeIf(PeerWire::isValidId))
                    }
                    PeerWire.VIEW_ONCE_OPENED -> PeerWire.json(frame).let { j ->
                        if (!j.has("g")) j.optString("id").takeIf(PeerWire::isValidId)?.let { store.incomingViewOnceOpened(contactId, it) }
                    }
                    PeerWire.REACTION -> PeerWire.json(frame).let { j ->
                        val uuid = remoteId(j)
                        val emoji = PeerWire.reaction(j.optString("e"))
                        val gid = groupIdOf(j)
                        if (gid != null) groups.incomingReaction(contactId, peerKey, gid, uuid, emoji)
                        else if (!peer.isGroupPeer) store.incomingReaction(contactId, uuid, emoji)
                    }
                    // Groups. Invites only from real contacts (checked in GroupStore).
                    PeerWire.GROUP_INVITE -> if (groups.onInvite(contactId, PeerWire.json(frame))) _invites.tryEmit(contactId)
                    PeerWire.GROUP_ROSTER -> { groups.onRoster(contactId, peerKey, PeerWire.json(frame)); work.trySend(Unit) }
                    // As admin, these change the list: it goes to every member (open sessions too).
                    PeerWire.GROUP_JOIN -> { groups.onJoin(contactId, peerKey, PeerWire.json(frame)); wakeAll() }
                    PeerWire.GROUP_DECLINE -> groups.onDecline(contactId, PeerWire.json(frame))
                    PeerWire.GROUP_LEAVE -> { groups.onLeave(peerKey, PeerWire.json(frame)); wakeAll() }
                    PeerWire.GROUP_KEY -> { groups.onGroupKey(peerKey, PeerWire.json(frame)); wakeAll() }
                    // Each may carry a photo to decode: a few per session are plenty.
                    PeerWire.GROUP_INFO -> if (++infoFrames <= MAX_INFO_FRAMES) groups.onInfo(peerKey, PeerWire.json(frame))
                    PeerWire.PROFILE -> onProfile(PeerWire.json(frame))
                    PeerWire.POLL_VOTE -> groups.onPollVote(peerKey, PeerWire.json(frame))
                    // "Let's add each other" between group members: a few frames per session are plenty.
                    PeerWire.PEER_REQUEST -> if (++peerRequestFrames <= MAX_PEER_REQUEST_FRAMES) {
                        when (groups.onPeerRequest(contactId, peerKey, PeerWire.json(frame))) {
                            GroupStore.RequestResult.NEW -> _peerRequests.tryEmit(contactId)
                            GroupStore.RequestResult.CONTACT -> becameContact()
                            GroupStore.RequestResult.IGNORED -> Unit
                        }
                    }
                    PeerWire.PEER_ACCEPT -> if (groups.onPeerAccept(contactId)) becameContact()
                    PeerWire.GROUP_READ -> groups.onRead(contactId, PeerWire.json(frame))
                    PeerWire.GROUP_HAVE -> if (++syncRequests <= MAX_SYNC_REQUESTS) {
                        groups.onHave(peerKey, PeerWire.json(frame))?.let { reply ->
                            relayNow += reply.send
                            reply.want?.let { control += PeerWire.frame(PeerWire.GROUP_WANT, it) }
                            wake()
                        }
                    }
                    PeerWire.GROUP_WANT -> if (++syncRequests <= MAX_SYNC_REQUESTS) {
                        relayNow += groups.onWant(peerKey, PeerWire.json(frame)); wake()
                    }
                    PeerWire.GROUP_DELEGATE -> if (++syncRequests <= MAX_SYNC_REQUESTS) {
                        if (groups.onDelegate(contactId, peerKey, PeerWire.json(frame)) > 0) work.trySend(Unit)
                    }
                    PeerWire.BYE -> return
                    // Calls: 1:1 with real contacts only (not group members or groups).
                    in app.kumo.desktop.call.CallWire.CALL_OFFER..app.kumo.desktop.call.CallWire.CALL_AUDIO,
                    app.kumo.desktop.call.CallWire.CALL_VIDEO, app.kumo.desktop.call.CallWire.CALL_VIDEO_CTRL ->
                        if (peer.kind == "CONTACT") calls?.onFrame(contactId, frame)
                    // Everything else (groups, calls, profile photos...) is not supported
                    // on the desktop account yet and is ignored, as older phone versions do.
                    else -> Unit
                }
            }
        }

        private fun onText(j: JSONObject) {
            val uuid = remoteId(j)
            val body = j.getString("body")
            if (body.length > PeerWire.MAX_TEXT_CHARS) throw IOException("text too long")
            val gid = groupIdOf(j)
            when {
                gid != null -> groups.incomingText(contactId, peerKey, gid, uuid, body, PeerWire.replyOf(j), j)?.let(::onGroupIncoming)
                // A group member who is not my contact can't write to me privately
                // (unless they just accepted my request to add each other).
                !privateAllowed() -> Unit
                else -> {
                    val expire = j.optLong("x", 0).takeIf { it > 0 }
                    if (store.incomingText(contactId, uuid, body, expire, viewOnce = j.optInt("v", 0) == 1, replyTo = PeerWire.replyOf(j))) newMessage(contactId)
                }
            }
            ack(uuid, gid)
        }

        /** A group message just saved: notification, and the chain links we lack asked for. */
        private fun onGroupIncoming(inc: GroupIncoming) {
            newMessage(inc.groupId)
            groups.wantFrame(inc.groupId, inc.missing)?.let { control += PeerWire.frame(PeerWire.GROUP_WANT, it) }
            wake()
            work.trySend(Unit) // passing it on (tree) may need other connections
        }

        private fun onAck(j: JSONObject) {
            val uuid = remoteId(j)
            val gid = groupIdOf(j)
            if (j.optInt("p", 0) == 1) {
                // Only the announcement of a file still downloading: not "delivered" yet.
                if (gid != null) groups.onRelayAck(contactId, peerKey, gid, uuid, notifyAuthor = false)
                return
            }
            if (gid != null) {
                groups.markDeliveryDelivered(contactId, gid, uuid)
                // Someone else's message I passed to them: I tell its author.
                groups.onRelayAck(contactId, peerKey, gid, uuid, notifyAuthor = true)
            } else store.onAck(contactId, uuid)
        }

        /** Group id ("g"): null = 1:1; present but invalid = malicious peer, the session closes. */
        private fun groupIdOf(j: JSONObject): ByteArray? {
            if (!j.has("g")) return null
            return runCatching { PeerWire.unb64(j.getString("g")) }.getOrNull()?.takeIf { it.size == GroupStore.GID_LEN } ?: throw IOException("bad group id")
        }

        /** Announced file: validated, name sanitized, MIME inferred locally (the sender's is not trusted). */
        private inner class Meta(j: JSONObject) {
            val uuid = remoteId(j)
            val size = j.getLong("size").also { if (it < 0 || it > PeerWire.MAX_FILE_SIZE) throw IOException("file too large") }
            val sha: ByteArray = runCatching { PeerWire.unb64(j.getString("sha")) }.getOrNull()?.takeIf { it.size == 32 } ?: throw IOException("bad hash")
            val rawName: String = j.getString("name")
            val name = PeerWire.fileName(rawName)
            val mime = PeerWire.mimeFor(name)
            val gid = groupIdOf(j)
        }

        private fun onFileOffer(j: JSONObject) {
            val meta = Meta(j)
            // Photos and voice notes download by themselves (opened only with the memory-safe
            // decoders), the rest on request.
            val auto = meta.mime in AUTO_MIME && meta.size <= AUTO_MAX && store.files.hasRoomFor(meta.size)
            if (meta.gid != null) {
                val res = groups.incomingFileOffer(
                    contactId, peerKey, meta.gid, meta.uuid, meta.rawName, j.optString("mime"), meta.name, meta.mime,
                    meta.size, meta.sha, auto, PeerWire.replyOf(j), j,
                )
                res?.first?.let(::onGroupIncoming)
                ack(meta.uuid, meta.gid, partial = res?.second == true)
                return
            }
            if (!privateAllowed()) { ack(meta.uuid); return }
            val result = store.incomingFileOffer(
                contactId, meta.uuid, meta.name, meta.mime, meta.size, meta.sha,
                caption = PeerWire.caption(j.optString("cap").takeIf { it.isNotEmpty() }),
                expireMs = j.optLong("x", 0).takeIf { it > 0 }, viewOnce = j.optInt("v", 0) == 1, auto = auto,
                replyTo = PeerWire.replyOf(j),
            )
            if (result != null) newMessage(contactId)
            // Downloading automatically: "announcement received" only; the real ack when it is complete.
            ack(meta.uuid, partial = result == true)
            if (result == true) wake()
        }

        private inner class Receiving(
            val uuid: String, val gid: ByteArray?, val slot: FileSlot?, val sealed: AttachmentStore.Sealed?, var out: java.io.OutputStream?,
        ) {
            val digest: java.security.MessageDigest = java.security.MessageDigest.getInstance("SHA-256")
            var received = 0L
        }

        private fun onFileHeader(j: JSONObject) {
            if (receiving != null) throw IOException("transfer already in progress")
            val meta = Meta(j)
            // Only a file we asked for, with the size and hash it was announced with; anything
            // else is read and thrown away.
            val slot = when {
                meta.gid != null -> groups.beginIncomingFile(contactId, meta.gid, meta.uuid, meta.size, meta.sha)
                peer.isGroupPeer -> null
                else -> store.beginIncomingFile(contactId, meta.uuid, meta.size, meta.sha)
            }?.takeIf { store.files.hasRoomFor(meta.size) }
            val sealed = slot?.let { store.files.newSealed() }
            receiving = Receiving(meta.uuid, meta.gid, slot, sealed, sealed?.let(store.files::openOutput))
        }

        private fun onFileChunk(frame: ByteArray) {
            val f = receiving ?: throw IOException("chunk without header")
            val n = frame.size - 1
            f.received += n
            val limit = f.slot?.size ?: PeerWire.MAX_FILE_SIZE
            if (f.received > limit) throw IOException("file larger than announced")
            f.digest.update(frame, 1, n)
            try {
                f.out?.write(frame, 1, n)
            } catch (_: IOException) {
                // Disk full or similar: this copy is dropped, the user can retry.
                runCatching { f.out?.close() }
                f.out = null
                f.sealed?.let { store.files.discard(it.ref) }
                f.slot?.let { store.failIncomingFile(it.messageId) }
            }
        }

        private fun onFileEnd() {
            val f = receiving ?: throw IOException("unexpected file end")
            receiving = null
            // Only now: while the data was arriving the file was still "requested" in the store, and
            // forgetting it at the header made the next round ask for the same file again (the
            // phone sent it twice). After a failure the user can ask again on this session.
            requestedHere.remove(f.uuid)
            val slot = f.slot ?: return
            val sealed = f.sealed ?: return
            val out = f.out ?: return
            out.close()
            val ok = f.received == slot.size && java.security.MessageDigest.isEqual(f.digest.digest(), slot.sha)
            if (!ok) {
                store.files.discard(sealed.ref)
                store.failIncomingFile(slot.messageId)
                throw IOException("file corrupted or tampered with")
            }
            store.files.commit(sealed.ref)
            if (!store.completeIncomingFile(slot.messageId, sealed.ref, sealed.key)) store.files.delete(sealed.ref)
            ack(f.uuid, f.gid)
        }

        /** Partial transfer when the session ends: dropped; still REQUESTED, so it is asked again next time. */
        fun abandonTransfer() {
            val f = receiving ?: return
            receiving = null
            runCatching { f.out?.close() }
            f.sealed?.let { store.files.discard(it.ref) }
        }

        private fun ack(uuid: String, gid: ByteArray? = null, partial: Boolean = false) =
            ch.send(PeerWire.frame(PeerWire.ACK, JSONObject().put("id", uuid).apply {
                gid?.let { put("g", PeerWire.b64(it)) }
                if (partial) put("p", 1)
            }))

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
        private const val MAX_UPLOAD_QUEUE = 64
        private const val MAX_SYNC_REQUESTS = 50
        private val AUTO_MIME = setOf("image/jpeg", "image/png", "image/gif", "image/bmp", "audio/mp4", "audio/ogg")
        private const val AUTO_MAX = 16L * 1024 * 1024
        /** Profile frames per session: each may cost an image decode, so a few are enough. */
        private const val MAX_PROFILE_FRAMES = 8
        private const val MAX_INFO_FRAMES = 40
        private const val MAX_PEER_REQUEST_FRAMES = 4
        /** How long a call keeps trying to open a session with the contact. */
        private const val WANTED_MS = 90_000L
        private const val CALL_CHUNK_PAUSE_MS = 150L
    }
}
