package com.example.tuio.net

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.example.tuio.data.Contact
import com.example.tuio.data.GroupEvent
import com.example.tuio.data.Sanitize
import com.example.tuio.data.TuIoRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/** Stato della chiamata (una sola per volta). */
sealed interface CallState {
    data object Idle : CallState
    /** In uscita: [ringing] = il telefono dell'altro sta squillando. */
    data class Outgoing(val contactId: Long, val callId: String, val ringing: Boolean) : CallState
    data class Incoming(val contactId: Long, val callId: String) : CallState
    /**
     * In corso dal momento [since]; [direct] = collegamento diretto (altrimenti Tor);
     * [reconnecting] = il collegamento è caduto e si sta ricollegando (la chiamata resta aperta).
     */
    data class Active(
        val contactId: Long,
        val callId: String,
        val since: Long,
        val direct: Boolean,
        val reconnecting: Boolean = false,
    ) : CallState
    /** Appena finita (resta a schermo un paio di secondi). */
    data class Ended(val contactId: Long, val reason: EndReason) : CallState
}

enum class EndReason { HANGUP, DECLINED, BUSY, NO_ANSWER, UNREACHABLE, LOST }

/** Collegamento verso i contatti, fornito dal gestore delle connessioni. */
interface CallTransport {
    fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean
    fun isLinked(contactId: Long): Boolean
    fun isDirect(contactId: Long): Boolean
    fun warmUp(contactId: Long, urgent: Boolean)
}

/**
 * Chiamate vocali 1:1. Viaggiano sullo stesso canale cifrato e autenticato dei messaggi (Noise):
 * diretto per i contatti Veloci quando i telefoni si raggiungono, altrimenti Tor. Attive per tutti
 * i contatti; si possono disattivare per singola chat (scheda del contatto).
 *
 * Gestione come una telefonata: suoneria e vibrazione (rispettando silenzioso/vibrazione del
 * telefono), tono di libero, occupato e fine chiamata, cuffie e vivavoce, schermo spento
 * all'orecchio, servizio in primo piano ([CallService]) per continuare con Kumo in background,
 * riconnessione automatica se il collegamento cade per qualche secondo.
 */
class CallManager(
    private val context: Context,
    private val repo: TuIoRepository,
    private val notifier: Notifier,
    private val scope: CoroutineScope,
) {
    @Volatile var transport: CallTransport? = null

    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()
    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()
    private val _speaker = MutableStateFlow(false)
    val speaker: StateFlow<Boolean> = _speaker.asStateFlow()

    /** La voce esce dalle cuffie. */
    val headset: StateFlow<Boolean> get() = route.headset

    /** Schermata di chiamata ridotta (si usa Kumo con la barra "torna alla chiamata" in alto). */
    val minimized = MutableStateFlow(false)

    /** "Rispondi" toccato nella notifica: la schermata di chiamata risponde appena aperta. */
    val answerRequested = MutableStateFlow(false)

    /** Contatto della chiamata attuale (per la notifica fissa). */
    @Volatile var peer: Contact? = null
        private set

    private val route = CallRoute(context)
    private var audio: CallAudio? = null
    private var timer: Job? = null
    private var reconnectJob: Job? = null
    @Volatile private var ringtone: Ringtone? = null
    @Volatile private var ringing = false
    private var ringWatchdog: Job? = null
    private var proximity: PowerManager.WakeLock? = null
    private val lock = Any()
    /** L'ultima offerta ricevuta proponeva Opus (vale per la chiamata in arrivo corrente). */
    @Volatile private var peerOffersOpus = false

    /** Segnali di chiamata dalla rete, gestiti uno alla volta e nell'ordine di arrivo. */
    private val inbox = Channel<Pair<Contact, ByteArray>>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for ((contact, frame) in inbox) runCatching { handleSignal(contact, frame) }
                .onFailure { Log.w(TAG, "Segnale di chiamata non gestito: ${it.javaClass.simpleName}") }
        }
        // Rete di sicurezza: appena la chiamata non è più "in arrivo" (risposta, rifiutata, il
        // chiamante ha riagganciato, nessuna risposta, collegamento caduto...) la suoneria, la
        // vibrazione e la notifica si fermano, qualunque sia la strada che ha chiuso la chiamata.
        scope.launch {
            state.collect { s ->
                if (s !is CallState.Incoming) {
                    stopRinging()
                    notifier.cancelCall()
                    answerRequested.value = false
                }
                if (s is CallState.Incoming || s is CallState.Idle) minimized.value = false
            }
        }
    }

    // ================================================================ Azioni dell'utente

    /** Chiamo un contatto (dalla chat). Il permesso del microfono è già stato concesso. */
    fun start(contactId: Long) = scope.launch(Dispatchers.IO) {
        // Chiamate disattivate per questo contatto (o contatto bloccato, eliminato...): niente.
        val target = repo.getContact(contactId)?.takeIf { it.canCall } ?: return@launch
        val callId = UUID.randomUUID().toString()
        synchronized(lock) {
            if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) return@launch
            _state.value = CallState.Outgoing(contactId, callId, ringing = false)
        }
        peer = target
        _muted.value = false
        _speaker.value = false
        // Modalità telefono già adesso: il tono di libero si sente dalla capsula (o dalle cuffie).
        route.enter()
        // Da qui la chiamata continua anche se esci da Kumo o spegni lo schermo.
        CallService.start(context)
        val t = transport ?: return@launch end(EndReason.UNREACHABLE, notify = false)
        // Collegamento con il contatto (via Tor può richiedere decine di secondi).
        val linked = withTimeoutOrNull(CONNECT_TIMEOUT) {
            while (!t.isLinked(contactId)) {
                t.warmUp(contactId, urgent = true)
                delay(500)
                if (!isCurrent(callId)) return@withTimeoutOrNull false
            }
            true
        } == true
        if (!isCurrent(callId)) return@launch
        // Nell'offerta dico quali codec so usare: Opus se il telefono lo supporta (le versioni
        // vecchie ignorano il campo e la chiamata resta in μ-law).
        val offer = PeerProtocol.frame(
            PeerProtocol.CALL_OFFER,
            JSONObject().put("id", callId).apply { if (OpusCodec.supported) put("c", org.json.JSONArray().put(OpusCodec.NAME)) },
        )
        if (!linked || !t.sendCallFrame(contactId, offer)) {
            end(EndReason.UNREACHABLE, notify = false)
            return@launch
        }
        startTimer(callId, RING_TIMEOUT) {
            t.sendCallFrame(contactId, frame(PeerProtocol.CALL_END, callId, "timeout"))
            end(EndReason.NO_ANSWER, notify = false)
        }
    }

    /** Rispondo alla chiamata in arrivo. Il permesso del microfono è già stato concesso. */
    fun accept() = scope.launch(Dispatchers.IO) {
        val s = _state.value as? CallState.Incoming ?: return@launch
        stopRinging()
        notifier.cancelCall()
        // Opus solo se l'ha proposto chi chiama e lo supporta anche questo telefono.
        val opus = peerOffersOpus && OpusCodec.supported
        val accept = PeerProtocol.frame(
            PeerProtocol.CALL_ACCEPT,
            JSONObject().put("id", s.callId).apply { if (opus) put("c", OpusCodec.NAME) },
        )
        if (transport?.sendCallFrame(s.contactId, accept) != true) {
            end(EndReason.LOST, notify = false)
            return@launch
        }
        if (goActive(s.contactId, s.callId, opus)) CallService.start(context)
    }

    /** Rifiuto la chiamata in arrivo. */
    fun decline() = scope.launch(Dispatchers.IO) {
        val s = _state.value as? CallState.Incoming ?: return@launch
        transport?.sendCallFrame(s.contactId, frame(PeerProtocol.CALL_END, s.callId, "declined"))
        end(EndReason.DECLINED, notify = false)
    }

    /** Riaggancio (o annullo la chiamata che sto facendo). */
    fun hangUp() = scope.launch(Dispatchers.IO) {
        val (contactId, callId) = when (val s = _state.value) {
            is CallState.Outgoing -> s.contactId to s.callId
            is CallState.Active -> s.contactId to s.callId
            is CallState.Incoming -> s.contactId to s.callId
            else -> return@launch
        }
        transport?.sendCallFrame(contactId, frame(PeerProtocol.CALL_END, callId, "hangup"))
        end(EndReason.HANGUP, notify = false)
    }

    /** In chiamata con questo contatto (l'invio dei file aspetta, la voce ha la precedenza). */
    fun isActiveWith(contactId: Long): Boolean = (_state.value as? CallState.Active)?.contactId == contactId

    fun setMuted(on: Boolean) {
        _muted.value = on
        audio?.muted = on
    }

    fun setSpeaker(on: Boolean) {
        _speaker.value = on
        route.setSpeaker(on)
        // In vivavoce lo schermo resta acceso; all'orecchio si spegne avvicinandolo.
        if (on) releaseProximity() else if (_state.value is CallState.Active) acquireProximity()
    }

    // ================================================================ Dalla rete

    /**
     * Voce ricevuta sul canale autenticato del contatto [contactId]: va subito alla riproduzione,
     * senza letture del database. Si accetta solo dal contatto con cui la chiamata è in corso.
     */
    fun onAudio(contactId: Long, frame: ByteArray) {
        val s = _state.value
        if (s is CallState.Active && s.contactId == contactId && frame.size > 1) {
            audio?.onPacket(frame.copyOfRange(1, frame.size))
        }
    }

    /** Segnale di chiamata (offerta, squillo, risposta, fine) da un contatto, gestito in ordine. */
    fun onFrame(contact: Contact, frame: ByteArray) {
        if (frame.isEmpty() || frame[0] == PeerProtocol.CALL_AUDIO) return
        inbox.trySend(contact to frame)
    }

    private suspend fun handleSignal(contact: Contact, frame: ByteArray) {
        val type = frame[0]
        val j = runCatching { PeerProtocol.json(frame) }.getOrNull() ?: return
        val callId = j.optString("id").takeIf(Sanitize::isValidId) ?: return
        run {
            when (type) {
                PeerProtocol.CALL_OFFER -> {
                    peerOffersOpus = j.optJSONArray("c")?.let { a -> (0 until a.length()).any { a.optString(it) == OpusCodec.NAME } } == true
                    onOffer(contact, callId)
                }
                PeerProtocol.CALL_RINGING -> {
                    synchronized(lock) {
                        val s = _state.value
                        if (s is CallState.Outgoing && s.callId == callId && !s.ringing) {
                            _state.value = s.copy(ringing = true)
                            route.startRingback()
                        }
                    }
                }
                PeerProtocol.CALL_ACCEPT -> {
                    val s = _state.value
                    val opus = j.optString("c") == OpusCodec.NAME && OpusCodec.supported
                    if (s is CallState.Outgoing && s.callId == callId && goActive(s.contactId, callId, opus)) {
                        route.connectedBeep()
                    }
                }
                PeerProtocol.CALL_END -> if (isCurrent(callId)) {
                    val wasIncoming = _state.value is CallState.Incoming
                    val reason = when (j.optString("r")) {
                        "declined" -> EndReason.DECLINED
                        "busy" -> EndReason.BUSY
                        "timeout" -> EndReason.NO_ANSWER
                        else -> EndReason.HANGUP
                    }
                    // Chi chiamava ha riagganciato prima che rispondessi: chiamata persa.
                    end(reason, notify = wasIncoming)
                }
            }
        }
    }

    /**
     * Il collegamento con un contatto si è chiuso. Chiamata in corso: si prova a ricollegarsi per
     * qualche secondo (la voce riprende da sola); in arrivo o mentre squilla: la chiamata è caduta.
     */
    fun onLinkClosed(contactId: Long) {
        val s = _state.value
        when {
            s is CallState.Active && s.contactId == contactId -> startReconnect(s)
            s is CallState.Incoming && s.contactId == contactId ->
                scope.launch(Dispatchers.IO) { end(EndReason.LOST, notify = true) }
            // In uscita, finché si sta ancora collegando, il collegamento non c'è ancora: si aspetta.
            s is CallState.Outgoing && s.contactId == contactId && s.ringing ->
                scope.launch(Dispatchers.IO) { end(EndReason.LOST, notify = false) }
        }
    }

    private fun startReconnect(s: CallState.Active) {
        synchronized(lock) {
            val cur = _state.value as? CallState.Active ?: return
            if (cur.callId != s.callId || cur.reconnecting) return
            _state.value = cur.copy(reconnecting = true)
        }
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            val t = transport
            val back = t != null && withTimeoutOrNull(RECONNECT_TIMEOUT) {
                while (!t.isLinked(s.contactId)) {
                    if (!isCurrent(s.callId)) return@withTimeoutOrNull false
                    t.warmUp(s.contactId, urgent = true)
                    delay(500)
                }
                true
            } == true
            if (!isCurrent(s.callId)) return@launch
            if (back) {
                synchronized(lock) {
                    val cur = _state.value as? CallState.Active
                    if (cur != null && cur.callId == s.callId) {
                        _state.value = cur.copy(reconnecting = false, direct = t.isDirect(s.contactId))
                    }
                }
            } else {
                end(EndReason.LOST, notify = false)
            }
        }
    }

    private suspend fun onOffer(contact: Contact, callId: String) {
        val t = transport ?: return
        // Solo contatti veri, attivi, non bloccati e con le chiamate non disattivate per questa chat.
        if (!contact.canCall) {
            t.sendCallFrame(contact.id, frame(PeerProtocol.CALL_END, callId, "declined"))
            return
        }
        val busy = synchronized(lock) {
            if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) {
                true
            } else {
                _state.value = CallState.Incoming(contact.id, callId)
                false
            }
        }
        if (busy) {
            // Sono già in chiamata: all'altro risulta "occupato", io sento un avviso e trovo la
            // chiamata persa nella sua chat.
            t.sendCallFrame(contact.id, frame(PeerProtocol.CALL_END, callId, "busy"))
            val s = _state.value
            if ((s is CallState.Active || s is CallState.Outgoing) && s.contactIdOrNull() != contact.id) {
                route.callWaitingBeep()
                runCatching {
                    repo.addCallEvent(contact.id, GroupEvent.CALL_MISSED, null)
                    notifier.missedCall(contact)
                }
            }
            return
        }
        peer = contact
        startTimer(callId, RING_TIMEOUT) { end(EndReason.NO_ANSWER, notify = true) }
        t.sendCallFrame(contact.id, frame(PeerProtocol.CALL_RINGING, callId))
        startRinging(callId)
        notifier.incomingCall(contact)
        // La chiamata potrebbe essere già finita nel frattempo (timeout, collegamento caduto).
        if (!isCurrent(callId)) {
            stopRinging()
            notifier.cancelCall()
        }
    }

    // ================================================================ Interno

    /** La chiamata diventa "in corso". false = nel frattempo è finita (nulla da fare). */
    private fun goActive(contactId: Long, callId: String, opus: Boolean): Boolean {
        synchronized(lock) {
            if (!isCurrent(callId)) return false
            timer?.cancel()
            stopRinging()
            route.stopTone()
            route.enter()
            _muted.value = false
            // Opus concordato ma non avviabile qui (raro): si chiude la chiamata invece di mandare
            // voce che l'altro non saprebbe decodificare.
            val codec: VoiceCodec = if (opus) OpusCodec.create() ?: run {
                Log.w(TAG, "Opus concordato ma non disponibile")
                scope.launch(Dispatchers.IO) {
                    transport?.sendCallFrame(contactId, frame(PeerProtocol.CALL_END, callId, "hangup"))
                    end(EndReason.LOST, notify = false)
                }
                return false
            } else UlawCodec()
            if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Codec della chiamata: ${codec.name}")
            val a = CallAudio(context, { f -> transport?.sendCallFrame(contactId, f) == true }, codec)
            audio = a
            a.start()
            route.ensureCallMode()
            _state.value = CallState.Active(contactId, callId, System.currentTimeMillis(), transport?.isDirect(contactId) == true)
        }
        if (!_speaker.value) acquireProximity()
        return true
    }

    /**
     * Fine della chiamata: audio fermo, suono di fine, avviso nella chat, poi la schermata sparisce.
     * Non annullabile: spesso la chiude proprio il timer (nessuna risposta) o la riconnessione, che
     * qui dentro vengono annullati; senza NonCancellable la chiusura si fermerebbe a metà.
     */
    private suspend fun end(reason: EndReason, notify: Boolean) = withContext(NonCancellable) { endNow(reason, notify) }

    private suspend fun endNow(reason: EndReason, notify: Boolean) {
        val prev: CallState
        synchronized(lock) {
            prev = _state.value
            if (prev is CallState.Idle || prev is CallState.Ended) return
            timer?.cancel()
            reconnectJob?.cancel()
            audio?.stop()
            audio = null
            stopRinging()
            releaseProximity()
            notifier.cancelCall()
            val contactId = prev.contactIdOrNull() ?: return
            _state.value = CallState.Ended(contactId, reason)
        }
        // Suono di fine (occupato, rifiutata, caduta...) solo per chi era già "al telefono".
        val toneMs = if (prev is CallState.Incoming) 0L else route.endTone(reason)
        recordEvent(prev, notify)
        delay(maxOf(ENDED_SHOWN, toneMs))
        synchronized(lock) {
            // Se nel frattempo è iniziata un'altra chiamata, l'audio resta suo.
            if (_state.value is CallState.Ended) {
                route.leave()
                _state.value = CallState.Idle
                peer = null
                _speaker.value = false
                _muted.value = false
            }
        }
    }

    /** Avviso nella chat ("📞 Chiamata · 2:31", "📞 Chiamata persa"). */
    private suspend fun recordEvent(prev: CallState, missedNotification: Boolean) {
        runCatching {
            when (prev) {
                is CallState.Active -> {
                    val secs = ((System.currentTimeMillis() - prev.since) / 1000).toInt()
                    // Chi ha chiamato non lo sappiamo qui: l'avviso dice solo la durata.
                    repo.addCallEvent(prev.contactId, GroupEvent.CALL_DONE, formatDuration(secs))
                }
                is CallState.Outgoing -> repo.addCallEvent(prev.contactId, GroupEvent.CALL_OUT_NO_ANSWER, null)
                is CallState.Incoming -> {
                    repo.addCallEvent(prev.contactId, GroupEvent.CALL_MISSED, null)
                    if (missedNotification) repo.getContact(prev.contactId)?.let(notifier::missedCall)
                }
                else -> Unit
            }
        }.onFailure { Log.w(TAG, "Avviso chiamata non salvato: ${it.javaClass.simpleName}") }
    }

    private fun isCurrent(callId: String) = when (val s = _state.value) {
        is CallState.Outgoing -> s.callId == callId
        is CallState.Incoming -> s.callId == callId
        is CallState.Active -> s.callId == callId
        else -> false
    }

    private fun startTimer(callId: String, ms: Long, onTimeout: suspend () -> Unit) {
        timer?.cancel()
        timer = scope.launch(Dispatchers.IO) {
            delay(ms)
            if (isCurrent(callId) && _state.value !is CallState.Active) onTimeout()
        }
    }

    /**
     * Suoneria e vibrazione come una telefonata, rispettando la modalità del telefono. Si fermano
     * appena la chiamata non è più in arrivo (vedi init) e comunque dopo [RING_TIMEOUT] + 5 s.
     */
    @Synchronized
    private fun startRinging(callId: String) {
        if (ringing || !isCurrent(callId) || _state.value !is CallState.Incoming) return
        ringing = true
        ringWatchdog?.cancel()
        ringWatchdog = scope.launch {
            delay(RING_TIMEOUT + 5_000)
            stopRinging()
        }
        val mode = runCatching { context.getSystemService(AudioManager::class.java).ringerMode }
            .getOrDefault(AudioManager.RINGER_MODE_NORMAL)
        if (mode == AudioManager.RINGER_MODE_NORMAL) runCatching {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(context, uri)?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                isLooping = true
                play()
            }
        }
        if (mode != AudioManager.RINGER_MODE_SILENT) runCatching {
            context.getSystemService(Vibrator::class.java)
                ?.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 1),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
                )
        }
    }

    @Synchronized
    private fun stopRinging() {
        if (!ringing && ringtone == null) return
        ringing = false
        ringWatchdog?.cancel()
        ringWatchdog = null
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { context.getSystemService(Vibrator::class.java)?.cancel() }
    }

    /** All'orecchio lo schermo si spegne (niente tocchi per sbaglio), come nelle telefonate. */
    private fun acquireProximity() {
        if (proximity?.isHeld == true || _speaker.value) return
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "kumo:call").apply {
                    acquire(MAX_CALL_MS)
                }
            }
        }
    }

    private fun releaseProximity() {
        runCatching { proximity?.takeIf { it.isHeld }?.release() }
        proximity = null
    }

    private fun frame(type: Byte, callId: String, reason: String? = null) =
        PeerProtocol.frame(type, JSONObject().put("id", callId).apply { reason?.let { put("r", it) } })

    companion object {
        private const val TAG = "CallManager"
        /** Tempo massimo per collegarsi al contatto prima di arrendersi (Tor può essere lento). */
        private const val CONNECT_TIMEOUT = 60_000L
        /** Squilli senza risposta. */
        private const val RING_TIMEOUT = 45_000L
        /** Collegamento caduto durante la chiamata: tempo per ricollegarsi prima di chiuderla. */
        private const val RECONNECT_TIMEOUT = 20_000L
        private const val ENDED_SHOWN = 2_000L
        private const val MAX_CALL_MS = 4 * 60 * 60_000L

        fun formatDuration(secs: Int): String =
            if (secs >= 3600) "%d:%02d:%02d".format(secs / 3600, secs / 60 % 60, secs % 60)
            else "%d:%02d".format(secs / 60, secs % 60)
    }
}
