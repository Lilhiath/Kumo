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
 * Gestisce tutte le connessioni P2P. Nessun server: ogni telefono è allo stesso tempo client e
 * "server" per i propri contatti.
 *
 * In ascolto:
 * - un onion service Tor per ciascuna identità (Veloce e Invisibile)
 * - una porta diretta (solo identità Veloce) per i contatti sulla stessa rete o via IPv6
 *
 * In uscita, per ogni contatto con messaggi in coda:
 * - Veloce: prima i suoi indirizzi diretti (se noti), poi Tor
 * - Invisibile: SOLO Tor. Mai ripiego sulla connessione diretta.
 *
 * Ogni connessione inizia con un handshake Noise IK: le chiavi statiche autenticano entrambi i
 * lati e chiavi effimere nuove proteggono la singola sessione (forward secrecy).
 */
class ConnectionManager(
    private val context: Context,
    private val repo: TuIoRepository,
    private val identity: IdentityManager,
    private val store: AttachmentStore,
    private val tor: TorRuntime,
    private val notifier: Notifier,
    private val scope: CoroutineScope,
    /** Download automatico per questo tipo MIME? (impostazioni immagini/video) */
    private val autoDownload: (String?) -> Boolean,
    /** In carica e in Wi-Fi: faccio da nodo per i miei gruppi. */
    private val hub: HubMonitor,
) {
    private val _connected = MutableStateFlow<Set<Long>>(emptySet())
    val connected: StateFlow<Set<Long>> = _connected.asStateFlow()
    val torState: StateFlow<TorState> get() = tor.state

    private val links = ConcurrentHashMap<Long, PeerLink>()

    /** Chiamate vocali (impostato dall'AppContainer). */
    @Volatile var calls: CallManager? = null

    /** Le chiamate usano il collegamento già aperto con il contatto (stesso canale cifrato). */
    val callTransport = object : CallTransport {
        override fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean =
            links[contactId]?.takeIf { it.isOpen }?.sendNow(frame) == true
        override fun isLinked(contactId: Long): Boolean = links[contactId]?.isOpen == true
        override fun isDirect(contactId: Long): Boolean = links[contactId]?.direct == true
        override fun warmUp(contactId: Long, urgent: Boolean) = this@ConnectionManager.warmUp(contactId, urgent)
    }
    /** Tutte le sessioni aperte (con lo stesso contatto possono essercene due, se ci si è collegati insieme). */
    private val allLinks: MutableSet<PeerLink> = ConcurrentHashMap.newKeySet()
    private val connecting: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val inFlight: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    /** Consegne di gruppo in corso ("messaggio:membro"): lo stesso messaggio va a più membri insieme. */
    private val inFlightGroup: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val groups get() = repo.groups
    /**
     * Membri di gruppo con cui collegarsi anche senza nulla da inviare, per recuperare i messaggi
     * persi (all'avvio, quando torna la rete, aprendo la chat di un gruppo).
     */
    private val syncWanted: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val nextAttempt = ConcurrentHashMap<Long, Long>()
    private val failures = ConcurrentHashMap<Long, Int>()
    private val refusals = ConcurrentHashMap<Long, Int>()
    /**
     * Se i due telefoni si collegano nello stesso momento ci sono due sessioni attive: ogni file va
     * chiesto su UNA sola ([requestedOn]: id del file → sessione) e ricevuto da una sola
     * ([receivingNow]: id del messaggio). Altrimenti due trasferimenti scrivono lo stesso file e,
     * chiudendosi, la seconda sessione cancellava il file appena arrivato (tornava "da scaricare").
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
            // Processo appena partito: nessuna sessione è aperta, quindi tutto ciò che è rimasto
            // "inviato ma non confermato" (processo chiuso da un aggiornamento o da Android prima
            // che la sessione finisse) torna in coda. Chi riceve scarta i doppioni.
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
            // Ho cambiato la mia foto profilo: ai contatti già collegati la mando subito (agli altri
            // al prossimo collegamento: il repository li segna da cercare).
            launch {
                repo.myProfileRevision.drop(1).collect { links.values.forEach { it.profileChanged() } }
            }
            // Da nodo: mi collego a tutti i membri dei miei gruppi (e lo ripeto ogni tanto), così
            // raccolgo e diffondo i messaggi per chi è rimasto indietro. Smettendo, lo dico a chi è collegato.
            launch {
                hub.isHub.collectLatest { on ->
                    if (on) {
                        // collectLatest interrompe il ciclo (al delay) appena non si è più nodo.
                        while (true) {
                            requestGroupSync(null, perGroup = com.example.tuio.data.MAX_GROUP_MEMBERS)
                            delay(HUB_SYNC_INTERVAL)
                        }
                    } else {
                        links.values.forEach { it.resync() }
                    }
                }
            }

            // Recupero periodico nei gruppi: dove da un po' non mi confronto con nessun membro, mi
            // collego a uno (a rotazione) e ci scambiamo i messaggi mancanti in entrambi i sensi.
            // Così chi era assente li riceve dagli altri membri attivi anche se l'autore è offline.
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
                    requestGroupSync(null) // tornato online: recupero i messaggi dei gruppi
                    selfCheckLoop(torServers)
                }.onFailure { Log.e(TAG, "Tor non disponibile", it) }
            }

            // Messaggi a tempo: cancellati appena scadono (controllo ogni 30 s). Intanto si controlla
            // anche che Tor sia vivo.
            launch {
                var torDead = 0
                while (true) {
                    runCatching { repo.purgeExpired() }.onFailure { Log.e(TAG, "purgeExpired", it) }
                    if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Tor: ${tor.diagnostics()} links=${links.keys} connecting=$connecting")
                    torDead = if (tor.state.value == TorState.Online && !tor.isAlive()) torDead + 1 else 0
                    if (torDead >= TOR_DEAD_CHECKS && !AppVisibility.foreground) {
                        // Tor non risponde più da minuti e non si può riavviare nello stesso processo:
                        // si chiude Kumo, Android riavvia da solo il servizio (START_STICKY) con un Tor
                        // nuovo. Solo con l'app chiusa, per non sparire sotto gli occhi dell'utente.
                        Log.e(TAG, "Tor non risponde: riavvio del servizio")
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }
                    delay(30_000)
                }
            }

            // Ciclo principale: alla richiesta (nuovo messaggio, rete cambiata) o ogni 30 s.
            while (isActive) {
                runCatching { processPending() }.onFailure { Log.e(TAG, "processPending", it) }
                withTimeoutOrNull(30_000) { repo.workSignal.receive() }
            }
        }
    }

    /**
     * L'utente ha aperto la chat con questo contatto: ci si collega subito, così quando preme invio
     * il collegamento (lento da costruire via Tor) è spesso già pronto. Se è già collegato, lo si
     * tiene aperto. [urgent] = appena aperta la chat (ignora l'attesa tra i tentativi); le chiamate
     * periodiche successive rispettano invece l'attesa, per non insistere se il contatto non c'è.
     */
    fun warmUp(contactId: Long, urgent: Boolean) {
        links[contactId]?.let { it.keepAlive(); return }
        if (urgent) nextAttempt.remove(contactId)
        syncWanted.add(contactId)
        repo.requestWork()
    }

    /**
     * Chiude subito la connessione attiva con un contatto (es. appena bloccato): niente più
     * messaggi in arrivo e nessuna nuova connessione finché resta bloccato.
     */
    fun disconnect(contactId: Long) {
        links[contactId]?.close()
        nextAttempt.remove(contactId)
        failures.remove(contactId)
        refusals.remove(contactId)
    }

    /**
     * Porta per le connessioni dirette (modalità Veloce): SEMPRE la stessa per questa identità.
     * Con una porta casuale a ogni avvio, dopo un aggiornamento o un riavvio entrambi i telefoni
     * avevano salvata la porta vecchia dell'altro: la connessione diretta falliva anche sulla stessa
     * Wi-Fi e tutto dipendeva da Tor finché una connessione non riusciva ad aggiornarla. La porta è
     * derivata dalla chiave (diversa per ogni utente) e la si dice solo ai contatti Veloci.
     * Se fosse occupata da un'altra app si ripiega su una porta casuale.
     */
    private fun openDirectServer(): ServerSocket {
        val key = identity.identity(ConnectionMode.FAST).publicKey
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key + "kumo-direct-port".toByteArray())
        val n = ((digest[0].toInt() and 0xFF) shl 8) or (digest[1].toInt() and 0xFF)
        val preferred = DIRECT_PORT_BASE + n % DIRECT_PORT_RANGE
        return runCatching {
            ServerSocket().apply {
                reuseAddress = true // riavvio dell'app: la porta si riapre subito
                bind(java.net.InetSocketAddress(preferred))
            }
        }.getOrElse {
            Log.w(TAG, "Porta diretta fissa occupata: uso una porta casuale")
            ServerSocket(0)
        }
    }

    /**
     * Auto-verifica: ogni tanto Kumo prova a raggiungere i propri onion service passando da Tor,
     * come farebbe un contatto. Se per due volte di fila non ci riesce, nessuno può raggiungerci
     * (punti di ingresso caduti, descrittore non aggiornato, guardia difettosa): l'onion service
     * viene ripubblicato e la cache di Tor svuotata, senza aspettare che l'utente riavvii l'app.
     */
    private suspend fun selfCheckLoop(torServers: Map<ConnectionMode, ServerSocket>) {
        val fails = mutableMapOf<ConnectionMode, Int>()
        val republished = mutableSetOf<ConnectionMode>()
        delay(SELF_CHECK_FIRST) // il primo descrittore ha bisogno di qualche minuto per diffondersi
        while (true) {
            var allOk = true
            for ((mode, server) in torServers) {
                // Un contatto ci ha appena raggiunti via Tor: l'onion funziona, niente test (batteria).
                if (System.currentTimeMillis() - (lastTorInbound[mode] ?: 0L) < SELF_CHECK_INTERVAL) {
                    fails.remove(mode)
                    republished.remove(mode)
                    continue
                }
                // Senza rete (modalità aereo, niente campo) il test fallirebbe per forza: non è colpa
                // di Tor e non va contato, altrimenti si cambierebbero le guardie senza motivo.
                if (!networkUsable()) {
                    allOk = false
                    continue
                }
                val ok = probeSelf(mode) ?: continue // Tor non pronto: si riprova al giro dopo
                if (!ok && !networkUsable()) continue // la rete è caduta durante il test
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
                    // Già ripubblicato e ancora irraggiungibile: il problema è lo stato di Tor
                    // (guardie). Al prossimo avvio si riparte pulito, come dopo una reinstallazione.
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

    /** true = il nostro onion risponde, false = irraggiungibile, null = Tor non pronto. */
    private fun probeSelf(mode: ConnectionMode): Boolean? {
        val socks = tor.socksPort ?: return null
        return runCatching {
            socksConnect(socks, Onion.address(identity.onionPublicKey(mode)), TorRuntime.VIRTUAL_PORT, TOR_TIMEOUT).close()
        }.isSuccess
    }

    /** Ultima connessione in arrivo riuscita via Tor, per modalità: prova che il nostro onion funziona. */
    private val lastTorInbound = ConcurrentHashMap<ConnectionMode, Long>()

    /** C'è una rete che arriva davvero a Internet (non solo Wi-Fi collegato senza accesso). */
    private fun networkUsable(): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    /** Collegamenti via Tor falliti di fila (a qualunque contatto): dopo alcuni si svuota la cache. */
    private val torFailures = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var lastNewIdentity = 0L

    private fun onConnectFailed() {
        if (!networkUsable()) return // senza rete i fallimenti non dicono niente su Tor
        if (torFailures.incrementAndGet() < NEWNYM_AFTER_FAILURES) return
        val now = System.currentTimeMillis()
        if (now - lastNewIdentity < NEWNYM_MIN_INTERVAL) return
        torFailures.set(0)
        lastNewIdentity = now
        tor.newIdentity()
        Log.i(TAG, "Collegamenti falliti di fila: cache di Tor svuotata")
    }

    // ================================================================== Uscita

    /**
     * Recupero dei messaggi dei gruppi: mi collego ai membri visti più di recente (basta che uno sia
     * online per avere tutto quello che mi manca). [groupId] null = tutti i gruppi; [now] = subito,
     * ignorando l'attesa tra un tentativo e l'altro (l'utente ha appena aperto la chat).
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
     * Diffusione nei gruppi (al massimo ogni [GROUP_MAINTENANCE_INTERVAL]):
     * - capofila (nodi, rami dell'albero) in attesa tra un tentativo e l'altro o muti dopo l'invio:
     *   la rete di sicurezza parte subito per i membri che gli erano affidati;
     * - membri che non raggiungo da tempo: la consegna è affidata anche a membri attivi.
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
        // L'utente ha appena fatto qualcosa (messaggio, download, accettazione): si riprova subito,
        // senza aspettare l'attesa crescente dei tentativi falliti.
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
                    Log.w(TAG, "Connessione a ${contact.id} fallita: ${e.message}")
                    onConnectFailed()
                    scheduleRetry(contact.id)
                    // Era un capofila (nodo o ramo) per miei messaggi di gruppo? Allora gli altri
                    // membri li ricevono subito da me, senza aspettare la rete di sicurezza.
                    if (runCatching { groups.onPeerUnreachable(listOf(contact.id)) }.getOrDefault(0) > 0) repo.requestWork()
                    // Solo un tentativo di recupero: niente insistenza (batteria). Ci pensa il prossimo evento.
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
        // Veloce: prima la connessione diretta (stessa rete). Se l'indirizzo salvato è vecchio (altra
        // rete, app riavviata) o risponde un altro dispositivo, si passa subito a Tor nello stesso
        // tentativo invece di aspettare il prossimo.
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

    /** Handshake Noise sul socket già aperto (diretto: tempo breve, si risponde in un attimo). */
    private suspend fun handshake(contact: Contact, socket: Socket, viaTor: Boolean): Noise.Result {
        socket.soTimeout = if (viaTor) HANDSHAKE_TIMEOUT else DIRECT_HANDSHAKE_TIMEOUT
        val payload = HandshakePayload(
            name = identity.displayName,
            onionKey = identity.onionPublicKey(contact.mode),
            token = contact.inviteToken,
            directEndpoints = ownEndpoints(contact.mode),
        )
        return try {
            Noise.initiate(socket, identity.identity(contact.mode), contact.publicKey, payload.encode())
        } catch (e: java.io.EOFException) {
            // Via Tor arriviamo proprio al suo onion: se chiude subito senza rispondere non ci
            // riconosce più (ci ha eliminato). Dopo 2 rifiuti di fila lo segnaliamo all'utente.
            // Su un indirizzo diretto no: potrebbe essere un altro dispositivo con quell'IP.
            if (viaTor && refusals.merge(contact.id, 1, Int::plus)!! >= 2) repo.markRefused(contact.id)
            throw e
        }
    }

    /** Handshake riuscito: contatto aggiornato e sessione avviata (dura finché resta aperta). */
    private suspend fun finishConnect(contact: Contact, socket: Socket, result: Noise.Result) {
        try {
            refusals.remove(contact.id)
            torFailures.set(0)
            val remote = HandshakePayload.decode(result.remotePayload)
            repo.onHandshake(contact.id, remote.directEndpoints.takeIf { contact.mode == ConnectionMode.FAST })
            failures.remove(contact.id)
            nextAttempt.remove(contact.id)
            runLink(contact.id, socket, result.channel)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /** Connessione diretta a uno degli indirizzi noti del contatto (solo modalità Veloce). */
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

    // ================================================================== Ingresso

    private fun CoroutineScope.acceptLoop(server: ServerSocket, mode: ConnectionMode, direct: Boolean) = launch {
        while (isActive) {
            val socket = runCatching { server.accept() }.getOrElse { delay(1_000); continue }
            if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Connessione in arrivo ($mode${if (direct) ", diretta" else ""})")
            // Limite alle connessioni in arrivo contemporanee: protegge da chi apre molte
            // connessioni senza completare l'handshake per esaurire le risorse.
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
        // La porta diretta è raggiungibile da chiunque sulla stessa rete: tempo breve per completare
        // l'handshake, così nessuno può occupare a lungo i posti per le connessioni in arrivo.
        socket.soTimeout = if (direct) DIRECT_HANDSHAKE_TIMEOUT else HANDSHAKE_TIMEOUT
        var contactId: Long? = null
        var remote: HandshakePayload? = null
        val result = Noise.respond(socket, identity.identity(mode)) { remoteStatic, payloadBytes ->
            val p = HandshakePayload.decode(payloadBytes)
            remote = p
            contactId = repo.authorizePeer(mode, remoteStatic, p.name, p.onionKey, p.token)
            if (contactId == null) null
            else HandshakePayload(identity.displayName, null, null, ownEndpoints(mode)).encode()
        }
        val id = contactId
        if (result == null || id == null) {
            Log.w(TAG, "Connessione ${if (direct) "diretta" else "Tor"} rifiutata: chiave sconosciuta")
            socket.close()
            return
        }
        repo.onHandshake(id, remote?.directEndpoints.takeIf { mode == ConnectionMode.FAST })
        failures.remove(id)
        nextAttempt.remove(id)
        if (!direct) lastTorInbound[mode] = System.currentTimeMillis()
        runLink(id, socket, result.channel)
    }

    // ================================================================== Sessione

    private suspend fun runLink(contactId: Long, socket: Socket, channel: SecureChannel) {
        val link = PeerLink(contactId, socket, channel)
        if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Collegato con $contactId")
        // Se entrambi si collegano nello stesso momento restano attive due sessioni: è innocuo
        // (inFlight evita invii doppi e il destinatario scarta i duplicati) e si chiudono da sole.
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
            // C'era una seconda sessione con lo stesso contatto ancora aperta: resta lei, il contatto
            // resta "collegato" e non se ne apre una terza.
            if (links.remove(contactId, link)) {
                allLinks.firstOrNull { it.contactId == contactId && it.isOpen }?.let { links.putIfAbsent(contactId, it) }
            }
            _connected.value = links.keys.toSet()
            // Nessun collegamento rimasto con lui: un'eventuale chiamata in corso è caduta.
            if (!links.containsKey(contactId)) calls?.onLinkClosed(contactId)
            // Messaggi scritti su questa sessione ma mai confermati (sessione caduta prima della
            // conferma): tornano in coda e partono alla prossima. Chi li riceve scarta i doppioni.
            runCatching { repo.requeueUnconfirmed(contactId) }
            runCatching { groups.requeueUnconfirmed(contactId) }
            repo.requestWork() // eventuali messaggi rimasti verranno ritentati
        }
    }

    private inner class PeerLink(val contactId: Long, private val socket: Socket, private val ch: SecureChannel) {
        private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
        /** File che il contatto ci ha chiesto di inviargli (id, gruppo), serviti dal writer. */
        private val uploadRequests = Channel<Pair<String, ByteArray?>>(Channel.UNLIMITED)
        /** Download già chiesti su questa connessione (per non ripetere la richiesta). */
        private val requestedHere = mutableSetOf<String>()
        @Volatile private var lastActivity = System.currentTimeMillis()
        /** Ultimo frame ricevuto (anche vuoto): se tace troppo a lungo il collegamento è morto. */
        @Volatile private var lastReceived = System.currentTimeMillis()
        /** Collegamento da tenere pronto fino a quest'ora (chat aperta su questo contatto). */
        @Volatile private var keepUntil = 0L
        @Volatile private var lastPing = 0L
        /** Messaggi di gruppo da ritrasmettere a questo membro (firmati dall'autore). */
        private val relayQueue = Channel<Long>(Channel.UNLIMITED)
        /** Frame di controllo della catena da mandare (HAVE/WANT), già pronti. */
        private val controlQueue = Channel<ByteArray>(Channel.UNLIMITED)
        @Volatile private var haveSent = false
        /** Foto profilo: versioni già confrontate su questo collegamento / mia foto cambiata da mandare. */
        @Volatile private var profileHelloSent = false
        @Volatile private var profileDirty = false
        /** Richieste di sincronizzazione ricevute su questo collegamento (limite anti-abuso). */
        private var syncRequests = 0
        /** Ultimo messaggio di gruppo scambiato: in una conversazione viva il collegamento resta aperto di più. */
        @Volatile private var lastGroupActivity = 0L

        fun wake() {
            wakeSignal.trySend(Unit)
        }

        /** La chat con questo contatto è aperta: il collegamento non va chiuso per inattività. */
        fun keepAlive() {
            val now = System.currentTimeMillis()
            lastActivity = now
            keepUntil = now + KEEP_WINDOW
        }

        /** Ritrasmetti questo messaggio di gruppo al membro (se non l'ha già, lo scarterà). */
        fun relay(messageId: Long) {
            relayQueue.trySend(messageId)
            wake()
        }

        /** Confronta di nuovo i messaggi dei gruppi in comune (es. l'utente ha aperto la chat). */
        fun resync() {
            haveSent = false
            wake()
        }

        fun control(frame: ByteArray) {
            controlQueue.trySend(frame)
            wake()
        }

        /** Ho cambiato la mia foto (o la scelta di condividerla): la mando subito a questo contatto. */
        fun profileChanged() {
            profileDirty = true
            wake()
        }

        @Volatile var isOpen = true
            private set

        /** Collegamento diretto (non via Tor: Tor arriva sempre da 127.0.0.1). */
        val direct: Boolean = runCatching { !socket.inetAddress.isLoopbackAddress }.getOrDefault(false)

        /** Invio immediato (audio e segnali di chiamata), senza passare dalla coda dei messaggi. */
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
            // Niente algoritmo di Nagle: i pacchetti piccoli (voce ogni 40 ms, conferme, "sta
            // scrivendo") partono subito invece di aspettare la conferma del precedente. Con Nagle
            // la voce arrivava a ondate e la riproduzione restava a secco (buchi nell'audio).
            runCatching { socket.tcpNoDelay = true }
            val writer = launch(Dispatchers.IO) {
                try {
                    while (isActive) {
                        val sent = sendQueued()
                        if (sent) lastActivity = System.currentTimeMillis()
                        withTimeoutOrNull(5_000) { wakeSignal.receive() }
                        // Gruppo in piena conversazione: il collegamento resta aperto qualche minuto in più,
                        // così i messaggi successivi arrivano subito (riaprire un circuito Tor costa di più).
                        val now = System.currentTimeMillis()
                        val idleLimit = when {
                            hub.isHub.value -> HUB_IDLE_TIMEOUT // da nodo (in carica e Wi-Fi) si resta raggiungibili
                            // App aperta: la conversazione è probabilmente in corso, il collegamento resta
                            // pronto (un collegamento fermo non consuma quasi nulla). In background si
                            // torna subito ai tempi brevi.
                            AppVisibility.foreground -> FOREGROUND_IDLE_TIMEOUT
                            now - lastGroupActivity < GROUP_ACTIVE_WINDOW -> GROUP_IDLE_TIMEOUT
                            else -> IDLE_TIMEOUT
                        }
                        if (now - lastActivity > idleLimit) {
                            runCatching { ch.send(PeerProtocol.frame(PeerProtocol.BYE)) }
                            ch.close()
                            break
                        }
                        // Chat aperta (o gruppo vivo, o nodo): un segnale vuoto ogni tanto tiene sveglio il
                        // collegamento anche dall'altra parte (che altrimenti lo chiuderebbe dopo 60 s,
                        // costringendo a ricostruire il percorso Tor) e rivela un collegamento morto: se
                        // dall'altra parte non arriva più nulla, lo si chiude e i messaggi non confermati
                        // tornano in coda. Le versioni precedenti ignorano i frame vuoti.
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

        // ------------------------------------------------ Invio

        private suspend fun sendQueued(): Boolean {
            var any = false
            // Messaggi di controllo dei gruppi per primi (inviti, liste membri, "sì" alle richieste di
            // contatto: così arriva prima dei messaggi privati che lo seguono).
            var outboxSent = false
            for (o in groups.outbox(contactId)) {
                ch.send(byteArrayOf(o.type) + o.payload.toByteArray())
                groups.outboxSent(o.id)
                outboxSent = true
                any = true
            }
            if (outboxSent) groups.cleanup()
            // Foto profilo (solo tra contatti veri): ci diciamo quale versione abbiamo l'uno dell'altro.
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
            // Catena dei gruppi: all'apertura del collegamento ci diciamo quali messaggi abbiamo.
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
            // Messaggi di altri che devo passare a questo membro (sono un ramo dell'albero o un nodo).
            for (id in groups.queuedRelays(contactId)) {
                val peer = peerContact ?: repo.getContact(contactId)?.also { peerContact = it } ?: break
                // Non può vederlo (entrato dopo) o non è ritrasmissibile: si toglie, non si riprova.
                val (type, j) = groups.frameFor(id, peer) ?: run { groups.dropRelay(id, contactId); null } ?: continue
                ch.send(PeerProtocol.frame(type, j))
                groups.markRelaySent(id, contactId)
                lastGroupActivity = System.currentTimeMillis()
                any = true
            }
            while (true) {
                val id = relayQueue.tryReceive().getOrNull() ?: break
                val peer = peerContact ?: repo.getContact(contactId)?.also { peerContact = it } ?: break
                // Solo ciò che il membro può vedere (niente cronologia di prima del suo ingresso).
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
                        // Solo l'annuncio: il contenuto parte quando il destinatario lo richiede.
                        MessageKind.FILE -> sendOffer(m)
                        MessageKind.EVENT -> Unit // avvisi locali: mai in coda (per sicurezza)
                    }
                    repo.markSent(m.id)
                    any = true
                } finally {
                    inFlight.remove(m.id)
                }
            }
            // Messaggi dei gruppi per questo membro (testi e annunci di file, con l'id del gruppo).
            for (d in groups.queuedDeliveries(contactId)) {
                val key = "${d.message.id}:$contactId"
                if (!inFlightGroup.add(key)) continue
                try {
                    // Il messaggio così come l'ho firmato (catena): uguale per tutti i membri.
                    val (type, j0) = groups.frameFor(d.message.id) ?: run {
                        val g = GroupManager.b64(d.gid)
                        when (d.message.kind) {
                            MessageKind.TEXT -> PeerProtocol.TEXT to JSONObject().put("id", d.message.uuid).put("body", d.message.body).put("g", g).withReply(d.message)
                            MessageKind.FILE -> PeerProtocol.FILE_OFFER to fileMeta(d.message).put("g", g)
                            MessageKind.EVENT -> null
                        }
                    } ?: continue
                    // Ramo dell'albero: lo passerà ai suoi membri (campo non firmato, solo un'indicazione).
                    val j = if (d.tree) j0.put("tr", GroupManager.TREE_K) else j0
                    ch.send(PeerProtocol.frame(type, j))
                    lastGroupActivity = System.currentTimeMillis()
                    groups.markDeliverySent(d.message.id, contactId)
                    any = true
                } finally {
                    inFlightGroup.remove(key)
                }
            }
            // Download che l'utente (o il download automatico) ha richiesto a questo contatto.
            for (req in repo.downloadRequests(contactId) + groups.downloadRequests(contactId)) {
                if (req.uuid in requestedHere) continue
                // Già chiesto su un'altra sessione ancora aperta con lo stesso contatto.
                val owner = requestedOn[req.uuid]
                if (owner != null && owner !== this && owner.isOpen) continue
                // Telefono quasi pieno: niente download (e niente traffico) finché l'utente non libera
                // spazio e tocca "Riprova".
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
            // File che il contatto ci ha chiesto.
            while (true) {
                val (uuid, gid) = uploadRequests.tryReceive().getOrNull() ?: break
                val m = (if (gid != null) groups.outgoingFile(contactId, gid, uuid) else repo.outgoingFile(contactId, uuid))
                    ?: continue // eliminato nel frattempo
                val key = "${m.id}:$contactId"
                if (!inFlightGroup.add(key)) continue
                try {
                    sendFile(m, gid)
                    any = true
                } finally {
                    inFlightGroup.remove(key)
                }
            }
            // Conferme di lettura in sospeso (solo se l'utente le ha attivate: vedi markChatSeen).
            val read = repo.pendingReadReceipts(contactId)
            if (read.isNotEmpty()) {
                read.chunked(READ_BATCH).forEach { batch ->
                    ch.send(PeerProtocol.frame(PeerProtocol.READ, JSONObject().put("ids", JSONArray(batch))))
                }
                repo.markReceiptsSent(contactId, read)
                any = true
            }
            // Messaggi modificati (dopo i messaggi in coda: l'originale arriva sempre prima).
            for (e in repo.pendingEdits(contactId)) {
                ch.send(PeerProtocol.frame(PeerProtocol.EDIT, JSONObject().put("id", e.uuid).put("body", e.text)))
                repo.markEditSent(e)
                any = true
            }
            // Reazioni con emoji messe (o tolte) mentre il contatto non era raggiungibile.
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
         * Messaggio a tempo ("x"), "visualizza una volta" ("v") e didascalia di un file ("cap"): le
         * versioni precedenti li ignorano (la didascalia semplicemente non la vedono).
         */
        private fun JSONObject.withExtras(m: Message) = apply {
            m.expireMs?.let { put("x", it) }
            if (m.isViewOnce && m.kind == MessageKind.FILE) put("v", 1)
            if (m.kind == MessageKind.FILE) m.caption?.let { put("cap", it) }
            // Più foto/video a tempo inviati insieme: un solo timer (le versioni precedenti lo ignorano).
            if (m.kind == MessageKind.FILE && m.expireMs != null) m.timedGroup?.let { put("tg", it) }
        }

        private fun expireOf(j: JSONObject): Long? = j.optLong("x", 0).takeIf { it > 0 }

        /** Risposta: id del messaggio citato (campo "r"; le versioni precedenti lo ignorano). */
        private fun JSONObject.withReply(m: Message) = apply { m.replyTo?.let { put("r", it) } }

        /** Id del messaggio citato da una risposta in arrivo (solo un id valido, altrimenti ignorato). */
        private fun replyOf(j: JSONObject): String? = j.optString("r").takeIf(Sanitize::isValidId)

        private suspend fun sendOffer(m: Message) = ch.send(PeerProtocol.frame(PeerProtocol.FILE_OFFER, fileMeta(m)))

        /** Invia il contenuto di un file richiesto dal contatto ([gid] = file di un gruppo). */
        private suspend fun sendFile(m: Message, gid: ByteArray?) {
            val header = fileMeta(m)
            gid?.let { header.put("g", GroupManager.b64(it)) }
            ch.send(PeerProtocol.frame(PeerProtocol.FILE_HEADER, header))
            var sent = 0L
            var lastReport = 0L
            store.openInput(m.storageKey).use { input ->
                val buf = ByteArray(PeerProtocol.CHUNK_SIZE)
                while (true) {
                    // In chiamata con questo contatto: il file aspetta, la voce ha la precedenza
                    // (un blocco da 48 KB su Tor bloccherebbe l'audio per un secondo o più).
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

        // ------------------------------------------------ Ricezione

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
                        // Segnale vuoto dell'altro: si risponde (al massimo ogni 20 s), così anche lui sa
                        // che il collegamento è vivo.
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
                        // Limite per collegamento: nessuno può farci rimandare messaggi all'infinito.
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
                        // L'autore mi affida la consegna di suoi messaggi a membri che non raggiunge.
                        PeerProtocol.GROUP_DELEGATE -> if (++syncRequests <= MAX_SYNC_REQUESTS) {
                            groups.onDelegate(contact(), PeerProtocol.json(frame))
                        }
                        PeerProtocol.PEER_REQUEST -> groups.onPeerRequest(contact(), PeerProtocol.json(frame))
                            ?.let { notifier.peerRequest(it.name, it.groupName) }
                        PeerProtocol.PEER_ACCEPT -> groups.onPeerAccept(contact())
                        PeerProtocol.GROUP_SEEN -> groups.onSeen(contact(), PeerProtocol.json(frame))
                        PeerProtocol.GROUP_READ -> groups.onRead(contact(), PeerProtocol.json(frame))
                        // Timer della chat delle versioni precedenti: non esiste più (ora è per messaggio).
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
                        // Chiamate: il CallManager controlla chi chiama e lo stato. I segnali ricaricano
                        // il contatto (bloccato? chiamate disattivate?); la voce no: 25 pacchetti al
                        // secondo, una lettura del database per ognuno rallentava la ricezione e
                        // creava buchi nell'audio. Il CallManager la accetta solo dal contatto con
                        // cui è già in chiamata.
                        PeerProtocol.CALL_AUDIO -> calls?.onAudio(contactId, frame)
                        PeerProtocol.CALL_OFFER, PeerProtocol.CALL_RINGING, PeerProtocol.CALL_ACCEPT,
                        PeerProtocol.CALL_END -> calls?.onFrame(contact(), frame)
                        PeerProtocol.BYE -> return
                    } } catch (e: Exception) {
                        // Violazioni del protocollo (IOException) chiudono la sessione. Un errore
                        // imprevisto su UN frame (dato strano, errore del database) invece si salta:
                        // altrimenti la sessione cadrebbe sempre sullo stesso messaggio e tutto
                        // quello che viene dopo resterebbe bloccato.
                        if (e is IOException || e is kotlinx.coroutines.CancellationException) throw e
                        Log.w(TAG, "Frame ${frame[0]} da $contactId ignorato: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            } catch (_: IOException) {
                // connessione chiusa
            } finally {
                isOpen = false
                incoming?.let { f ->
                    runCatching { f.out?.close() }
                    f.slot?.let { repo.abortIncomingFile(it) }
                    f.owned?.let(receivingNow::remove)
                }
                incoming = null
                // Le richieste fatte qui potranno ripartire su un'altra sessione.
                requestedOn.entries.removeIf { it.value === this }
            }
        }

        /** Contatto della sessione; se nel frattempo è stato eliminato o bloccato si chiude. */
        private suspend fun contact(): Contact =
            repo.getContact(contactId)?.takeIf { !it.blocked } ?: throw IOException("Contatto eliminato o bloccato")

        /** Id remoto: deve essere un UUID canonico, altrimenti il peer è malevolo e si chiude. */
        private fun remoteId(j: JSONObject): String =
            j.getString("id").takeIf(Sanitize::isValidId) ?: throw IOException("Id messaggio non valido")

        /**
         * Nuovo messaggio di gruppo salvato: notifica, ritrasmissione ai membri collegati in questo
         * momento (nessuna nuova connessione: batteria) e richiesta degli anelli mancanti.
         */
        /**
         * Notifica di un messaggio ricevuto. Se l'utente ha scelto di vedere il testo nelle notifiche,
         * le menzioni dei gruppi diventano nomi ("@Anna") e i sondaggi testo leggibile.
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
            // Menzione: il messaggio contiene il riferimento alla MIA chiave di gruppo (non un nome).
            val myId = com.example.tuio.data.Mentions.id(identity.identity(ConnectionMode.HIDDEN).publicKey)
            val mentionedBy = m.senderName?.takeIf { m.kind == MessageKind.TEXT && com.example.tuio.data.Mentions.mentions(m.body, myId) }
            // File in scaricamento automatico: la notifica arriva quando è completo (vedi finishIncoming).
            if (!m.hidden) notifyMessage(inc.group, m, mentionedBy)
            val members = groups.memberPeers(inc.group.id)
            for ((id, link) in links) {
                if (id != contactId && id != inc.message.senderId && id in members) link.relay(inc.message.id)
            }
            groups.wantFrame(inc.group, inc.missing)?.let { control(PeerProtocol.frame(PeerProtocol.GROUP_WANT, it)) }
        }

        /** Id del gruppo (campo "g"): null = messaggio 1:1; presente ma non valido = peer malevolo. */
        private fun groupIdOf(j: JSONObject): ByteArray? {
            if (!j.has("g")) return null
            return GroupManager.gidFrom(j) ?: throw IOException("Id gruppo non valido")
        }

        /** La mia foto profilo (versione e JPEG piccolo, "" = tolta o non condivisa). */
        private fun sendMyPhoto() {
            val (ts, jpeg) = repo.myPhotoForSending()
            if (ts == 0L) return // mai impostata: niente da dire
            ch.send(PeerProtocol.frame(PeerProtocol.PROFILE, JSONObject().put("t", ts).put("p", jpeg?.let(GroupManager::b64).orEmpty())))
        }

        /**
         * Foto profilo dal contatto: la versione che ha della mia ({h}: se è vecchia gli mando quella
         * nuova) e/o la sua ({t, p}). Solo contatti veri; foto decodificata nel processo isolato.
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
                // Ricevuto solo l'annuncio di un file che si sta ancora scaricando: non è ancora
                // "consegnato" (arriverà un'altra conferma a file completo). Si smette solo di
                // ritrasmetterglielo.
                if (gid != null) groups.onRelayAck(contact(), gid, uuid, notifyAuthor = false)
                return
            }
            if (gid != null) {
                groups.markDeliveryDelivered(contactId, gid, uuid)
                // Un messaggio di un altro che gli avevo passato io: lo dico all'autore.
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
                // Un membro di un gruppo che non è un mio contatto non può scrivermi in privato
                // (a meno che non abbia appena accettato la mia richiesta di contatto).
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

        /** Il contatto ha modificato un suo messaggio: stesso limite di lunghezza dei testi. */
        private suspend fun onEdit(j: JSONObject) {
            val uuid = remoteId(j)
            val body = j.getString("body")
            if (body.isBlank() || body.length > TuIoRepository.MAX_INCOMING_TEXT_CHARS) throw IOException("Modifica non valida")
            val gid = groupIdOf(j)
            if (gid != null) groups.incomingEdit(contact(), gid, uuid, body) else repo.incomingEdit(contact(), uuid, body)
            dropStalePreview(gid)
        }

        /**
         * Messaggio eliminato "per tutti" o modificato: se le notifiche mostrano il testo, quella
         * della chat potrebbe contenere ancora la versione vecchia. Si toglie (la chat resta con i
         * non letti nell'elenco); senza testo nelle notifiche non c'è nulla da nascondere.
         */
        private suspend fun dropStalePreview(gid: ByteArray?) {
            if (!notifier.showPreview()) return
            val chatId = if (gid != null) groups.chatIdOf(gid) else contact().id
            chatId?.let(notifier::clearForContact)
        }

        /** Reazione del contatto: solo un'emoji corta, senza caratteri di controllo ("" = tolta). */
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

        /** Metadati di un file annunciato/inviato, validati (vedi Sanitize). */
        private inner class FileMeta(j: JSONObject) {
            val uuid = remoteId(j)
            val size = j.getLong("size").also {
                if (it < 0 || it > TuIoRepository.MAX_FILE_SIZE) throw IOException("File troppo grande")
            }
            val sha: ByteArray = android.util.Base64.decode(j.getString("sha"), android.util.Base64.NO_WRAP).also {
                if (it.size != 32) throw IOException("Hash non valido")
            }
            // Nome ripulito e tipo MIME dedotto localmente: mai fidarsi di quello dichiarato.
            val name = Sanitize.fileName(j.getString("name"))
            val mime = Sanitize.mimeFor(name)
            val gid = groupIdOf(j)
            val replyTo = replyOf(j)
        }

        /** Annuncio di un file: notifica subito; il contenuto arriverà solo se lo chiediamo. */
        private suspend fun onFileOffer(j: JSONObject) {
            val meta = FileMeta(j)
            val c = contact()
            when {
                meta.gid != null -> groups.incomingFileOffer(
                    c, meta.gid, meta.uuid, j.getString("name"), j.optString("mime"), meta.name, meta.mime,
                    meta.size, meta.sha, autoDownload(meta.mime), meta.replyTo, j,
                )?.let { onGroupIncoming(it) }
                // Niente file privati da chi è solo un membro di un gruppo (salvo richiesta appena accettata).
                c.isGroupPeer && !groups.onPeerAccept(c) -> Unit
                else -> contact().let { now ->
                    repo.incomingFileOffer(
                        now, meta.uuid, meta.name, meta.mime, meta.size, meta.sha, autoDownload(meta.mime), meta.replyTo,
                        expireOf(j), j.optInt("v", 0) == 1, caption = j.optString("cap").take(TuIoRepository.MAX_CAPTION_CHARS * 2),
                        timedGroup = j.optString("tg").takeIf { it.isNotEmpty() },
                    )
                        // Scaricamento automatico: niente notifica ora, arriva quando il file è completo.
                        ?.takeIf { !it.hidden }
                        ?.let { notifyMessage(now, it) }
                }
            }
            // Scaricamento automatico in corso (qui non si vede ancora nulla): conferma "parziale",
            // quella vera parte a file completo (vedi finishIncoming).
            val awaiting = if (meta.gid != null) groups.awaitingFile(meta.gid, meta.uuid)
                else repo.awaitingFile(contactId, meta.uuid)
            ack(meta.uuid, meta.gid, pending = awaiting)
            wake() // se il download è automatico, la richiesta parte subito
        }

        private suspend fun onFileHeader(j: JSONObject) {
            if (incoming != null) throw IOException("Trasferimento già in corso")
            val meta = FileMeta(j)
            val c = contact()
            // File di un gruppo: va nella chat del gruppo (la chiave nell'archivio usa il suo id).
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
            // Lo stesso file sta già arrivando su un'altra sessione: questi dati si scartano.
            var owned: Long? = null
            if (slot != null) {
                if (receivingNow.add(slot.messageId)) owned = slot.messageId else slot = null
            }
            // Lo spazio potrebbe essere finito nel frattempo: i dati vengono scartati, senza riprovare.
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
                // Scrittura fallita (memoria piena): file parziale cancellato, il resto viene scartato
                // e il file NON viene richiesto di nuovo in automatico (niente tentativi infiniti).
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
                // Notifica ora se il messaggio era nascosto (scaricamento automatico: compare adesso)
                // o se il mittente ha una versione precedente (senza annuncio). Gli altri erano già
                // stati notificati all'annuncio.
                if (done != null && (wasHidden || !slot.fromOffer)) {
                    val chat = f.groupChat?.let { repo.getContact(it) } ?: c
                    notifyMessage(chat, done)
                }
                // Era nascosto (l'annuncio era stato confermato solo "in parte"): ora è davvero
                // consegnato. Il file arriva sempre dall'autore, cioè da questo collegamento.
                if (done != null && wasHidden) runCatching { ack(f.uuid, f.gid) }
            }
        }

        /** [pending] = file annunciato ma ancora in scaricamento (le versioni precedenti lo ignorano). */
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
        /** Id del messaggio di cui questa sessione sta ricevendo il file (vedi [receivingNow]). */
        val owned: Long? = null,
        /** File di un gruppo: id della chat del gruppo (per la notifica a file completo). */
        val groupChat: Long? = null,
        /** File di un gruppo: id del gruppo (per la conferma a file completo). */
        val gid: ByteArray? = null,
    ) {
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        var lastReport = 0L
    }

    // ================================================================== Rete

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
        /** App aperta: collegamento tenuto pronto fino a 5 minuti senza messaggi. */
        private const val FOREGROUND_IDLE_TIMEOUT = 5 * 60_000L
        private const val PROGRESS_STEP = 256 * 1024L
        private const val MAX_INCOMING = 16
        private const val READ_BATCH = 200
        /** Membri con cui sincronizzarsi: per gruppo in background (batteria) o aprendo la chat. */
        private const val SYNC_PEERS_BACKGROUND = 2
        private const val SYNC_PEERS_CHAT = 3
        /** Richieste HAVE/WANT accettate per collegamento (una per gruppo in comune più qualche anello). */
        private const val MAX_SYNC_REQUESTS = 40
        /** Gruppo "vivo" (messaggi negli ultimi 2 minuti): collegamento aperto fino a 3 minuti senza traffico. */
        private const val GROUP_ACTIVE_WINDOW = 2 * 60_000L
        private const val GROUP_IDLE_TIMEOUT = 3 * 60_000L
        /** Da nodo: collegamenti aperti fino a 10 minuti e sincronizzazione con tutti ogni 15. */
        private const val HUB_IDLE_TIMEOUT = 10 * 60_000L
        private const val HUB_SYNC_INTERVAL = 15 * 60_000L
        /** Controlli sulla diffusione nei gruppi (ripiego dai capofila, deleghe): ogni 20 s al massimo. */
        private const val GROUP_MAINTENANCE_INTERVAL = 20_000L
        /** Recupero periodico: primo controllo dopo 10 minuti, poi ogni 5; per gruppo ogni 30 al massimo. */
        private const val GROUP_RESYNC_FIRST = 10 * 60_000L
        private const val GROUP_RESYNC_CHECK = 5 * 60_000L
        private const val GROUP_RESYNC_INTERVAL = 30 * 60_000L
        /** Auto-verifica dei nostri onion: prima dopo 3 minuti, poi ogni 30 (3 se è appena fallita). */
        private const val SELF_CHECK_FIRST = 3 * 60_000L
        private const val SELF_CHECK_INTERVAL = 30 * 60_000L
        private const val SELF_CHECK_RETRY = 3 * 60_000L
        /** Dopo 3 collegamenti falliti di fila si svuota la cache di Tor (al massimo ogni 2 minuti). */
        private const val NEWNYM_AFTER_FAILURES = 3
        private const val NEWNYM_MIN_INTERVAL = 10 * 60_000L
        /** Segnale vuoto ogni 45 s sui collegamenti da tenere pronti; muto per 2 minuti e mezzo = morto. */
        private const val PING_INTERVAL = 45_000L
        private const val PONG_MIN_INTERVAL = 20_000L
        private const val LIVENESS_TIMEOUT = 150_000L
        /** Chat aperta: ogni conferma (circa ogni minuto) tiene pronto il collegamento per 90 s. */
        private const val KEEP_WINDOW = 90_000L
        /** Tor che non risponde per 4 controlli di fila (2 minuti) = morto. */
        private const val TOR_DEAD_CHECKS = 4

        /**
         * Attesa prima di riprovare dopo [n] tentativi falliti: subito spesso (15 s, poi 30 s per i primi
         * minuti: il contatto potrebbe tornare a momenti), poi sempre meno (fino a 15 minuti) per non
         * consumare batteria con un telefono spento. Scrivere, aprire la chat o il ritorno della rete
         * azzerano l'attesa.
         */
        internal fun retryDelay(n: Int): Long = when {
            n <= 1 -> 15_000L
            n <= 6 -> 30_000L
            else -> minOf(60_000L shl minOf(n - 7, 4), 15 * 60_000L)
        }
        /** Porta diretta fissa per identità: tra 20000 e 49999 (fuori dalle porte dei servizi noti). */
        private const val DIRECT_PORT_BASE = 20_000
        private const val DIRECT_PORT_RANGE = 30_000
    }
}
