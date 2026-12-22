package app.kumo.desktop.call

import app.kumo.desktop.t

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A sound problem during a call; [micSettings] = the panel offers Windows' microphone settings. */
data class AudioProblem(val text: String, val micSettings: Boolean)

/** Call frame types, the phone's (PeerProtocol). */
object CallWire {
    const val CALL_OFFER: Byte = 29    // {id, c?: [codecs], v?, vc?}
    const val CALL_RINGING: Byte = 30  // {id}
    const val CALL_ACCEPT: Byte = 31   // {id, c?, v?}
    const val CALL_END: Byte = 32      // {id, r}: hangup, declined, busy, timeout
    const val CALL_AUDIO: Byte = 33    // [seq hi][seq lo][voice]
    const val CALL_VIDEO: Byte = 38
    const val CALL_VIDEO_CTRL: Byte = 39

    fun isCall(type: Byte) = type in CALL_OFFER..CALL_AUDIO || type == CALL_VIDEO || type == CALL_VIDEO_CTRL
}

sealed interface CallState {
    data object Idle : CallState
    /** [video] = a video call was asked for. */
    data class Outgoing(val contactId: Long, val callId: String, val ringing: Boolean, val video: Boolean = false) : CallState
    /** [video] = the caller wants a video call. */
    data class Incoming(val contactId: Long, val callId: String, val video: Boolean = false) : CallState
    /** [video] = both sides can send video (cameras can be turned on and off during the call). */
    data class Active(val contactId: Long, val callId: String, val since: Long, val reconnecting: Boolean = false, val codec: String = "", val video: Boolean = false) : CallState
    data class Ended(val contactId: Long, val reason: EndReason) : CallState
}

enum class EndReason { HANGUP, DECLINED, BUSY, NO_ANSWER, UNREACHABLE, LOST }

/** What the call engine needs from the peer connections. */
interface CallTransport {
    /** Sent right away on the contact's open session; false = no session. */
    fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean
    fun isLinked(contactId: Long): Boolean
    /** Connect now (an outgoing call, or to come back after a drop). */
    fun warmUp(contactId: Long)
}

/** Local side effects: the chat notices, who may call, and what to do while Kumo is locked. */
interface CallHost {
    /** A real, non-blocked 1:1 contact with calls on (not a group, a group member or the Vault). */
    fun canCall(contactId: Long): Boolean
    /** Empty Kumo of the anti-coercion PIN on screen: nothing rings, the caller hears "busy". */
    fun silenced(): Boolean
    /** Notice in the chat: "📞 Chiamata · 2:31", "📞 Chiamata persa"... ([missed] counts as unread). */
    fun callNotice(contactId: Long, text: String, missed: Boolean)
}

/**
 * 1:1 voice and video calls of the desktop account, interoperable with the phones' CallManager:
 * same signals, same audio and video packets, over the same Noise channel as messages (always
 * through Tor here). Opus when both sides support it (the desktop always does), μ-law otherwise.
 * Video ([CallVideo]) when both sides can do it: offered only if this computer has the decoder
 * and its sandbox ([CallMedia.video]); otherwise the call stays voice only, as with old phones.
 *
 * Signals are handled one at a time, in order (an END overtaking its OFFER left phones ringing).
 */
class CallEngine(
    private val transport: CallTransport,
    private val host: CallHost,
    private val scope: CoroutineScope,
    private val media: CallMedia = CallMedia.SYSTEM,
    /** No voice from the other side for this long (session apparently open): call dropped. */
    private val silenceTimeout: Long = 20_000L,
) {
    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()
    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()
    private val _audioProblem = MutableStateFlow<AudioProblem?>(null)
    /** "Microfono non disponibile" and the like, while the call goes on. */
    val audioProblem: StateFlow<AudioProblem?> = _audioProblem.asStateFlow()

    private val _rings = MutableSharedFlow<Long>(extraBufferCapacity = 4)
    /** An incoming call started ringing (for the notification and to bring the window up). */
    val rings: SharedFlow<Long> = _rings

    private val lock = Any()
    @Volatile private var audio: CallAudio? = null
    private var timer: Job? = null
    private var reconnectJob: Job? = null
    private var problemJob: Job? = null
    private var silenceJob: Job? = null
    /** When the other side's voice last arrived (ms, monotonic): it never stops, even muted. */
    @Volatile private var lastHeard = 0L
    /** The call that just ended here, to tell the other side again if it missed the END. */
    @Volatile private var lastEnded: EndedCall? = null
    @Volatile private var lastEndRepeat = 0L

    private class EndedCall(val contactId: Long, val callId: String, val until: Long)
    @Volatile private var peerOffersOpus = false
    @Volatile private var peerOffersVideo = false
    private val tones = Tones(enabled = media.tones)

    /** This computer can show video in calls (the camera itself may still be missing). */
    val canVideo: Boolean get() = media.video != null
    private val _video = MutableStateFlow<CallVideo?>(null)
    /** The video of the ongoing video call (pictures, my preview, camera problems), null otherwise. */
    val video: StateFlow<CallVideo?> = _video.asStateFlow()
    private val _cameraOn = MutableStateFlow(false)
    /** My camera is wanted on. */
    val cameraOn: StateFlow<Boolean> = _cameraOn.asStateFlow()
    private val _cameraSending = MutableStateFlow(false)
    /** My camera is actually sending. */
    val cameraSending: StateFlow<Boolean> = _cameraSending.asStateFlow()
    private val _remoteCamera = MutableStateFlow(false)
    /** The other side's camera is on. */
    val remoteCamera: StateFlow<Boolean> = _remoteCamera.asStateFlow()

    /** Counters of the current call's incoming voice, never the audio. */
    fun audioStats(): AudioStats? = audio?.stats()

    private val inbox = Channel<Pair<Long, ByteArray>>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for ((contactId, frame) in inbox) runCatching { handleSignal(contactId, frame) }
        }
        // Whatever closed an incoming call (answer, decline, caller hung up, timeout), the ringtone stops.
        scope.launch { state.collect { s -> if (s !is CallState.Incoming) tones.stopRinging() } }
    }

    // ================================================================ User actions

    /** A call to [contactId]; [video] = a video call (my camera on from the start). */
    fun start(contactId: Long, video: Boolean = false) = scope.launch(Dispatchers.IO) {
        if (!host.canCall(contactId)) return@launch
        val callId = UUID.randomUUID().toString()
        val withVideo = video && canVideo
        synchronized(lock) {
            if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) return@launch
            _state.value = CallState.Outgoing(contactId, callId, ringing = false, video = withVideo)
        }
        _muted.value = false
        _cameraOn.value = withVideo
        val linked = withTimeoutOrNull(CONNECT_TIMEOUT) {
            while (!transport.isLinked(contactId)) {
                transport.warmUp(contactId)
                delay(500)
                if (!isCurrent(callId)) return@withTimeoutOrNull false
            }
            true
        } == true
        if (!isCurrent(callId)) return@launch
        // As the phones do: "v" = I can do video, "vc" = this is a video call.
        val offer = frame(CallWire.CALL_OFFER, JSONObject().put("id", callId).put("c", JSONArray().put(OpusCodec.NAME)).apply {
            if (canVideo) {
                put("v", 1)
                if (withVideo) put("vc", 1)
            }
        })
        if (!linked || !transport.sendCallFrame(contactId, offer)) {
            end(EndReason.UNREACHABLE, missed = false)
            return@launch
        }
        startTimer(callId, RING_TIMEOUT) {
            transport.sendCallFrame(contactId, signal(CallWire.CALL_END, callId, "timeout"))
            end(EndReason.NO_ANSWER, missed = false)
        }
    }

    /** I answer; [withCamera] = with my camera on (otherwise voice, the camera can be turned on later). */
    fun accept(withCamera: Boolean = false) = scope.launch(Dispatchers.IO) {
        val s = _state.value as? CallState.Incoming ?: return@launch
        tones.stopRinging()
        val opus = peerOffersOpus
        val withVideo = peerOffersVideo && canVideo
        val accept = frame(CallWire.CALL_ACCEPT, JSONObject().put("id", s.callId).apply {
            if (opus) put("c", OpusCodec.NAME)
            if (withVideo) put("v", 1)
        })
        _cameraOn.value = withVideo && withCamera
        if (!transport.sendCallFrame(s.contactId, accept)) { end(EndReason.LOST, missed = false); return@launch }
        goActive(s.contactId, s.callId, opus, withVideo)
    }

    fun decline() = scope.launch(Dispatchers.IO) {
        val s = _state.value as? CallState.Incoming ?: return@launch
        transport.sendCallFrame(s.contactId, signal(CallWire.CALL_END, s.callId, "declined"))
        end(EndReason.DECLINED, missed = false)
    }

    fun hangUp() = scope.launch(Dispatchers.IO) {
        val (contactId, callId) = when (val s = _state.value) {
            is CallState.Outgoing -> s.contactId to s.callId
            is CallState.Active -> s.contactId to s.callId
            is CallState.Incoming -> s.contactId to s.callId
            else -> return@launch
        }
        transport.sendCallFrame(contactId, signal(CallWire.CALL_END, callId, "hangup"))
        end(EndReason.HANGUP, missed = false)
    }

    fun setMuted(on: Boolean) {
        _muted.value = on
        audio?.muted = on
    }

    /** My camera on/off during a video call. */
    fun setCamera(on: Boolean) {
        val s = _state.value as? CallState.Active ?: return
        if (!s.video) return
        _cameraOn.value = on
        _video.value?.setCamera(on)
    }

    fun isActiveWith(contactId: Long) = (_state.value as? CallState.Active)?.contactId == contactId

    /** Kumo quits or the account closes: the call ends properly (the other side is told). */
    fun shutdown() {
        val s = _state.value
        val (contactId, callId) = when (s) {
            is CallState.Outgoing -> s.contactId to s.callId
            is CallState.Active -> s.contactId to s.callId
            is CallState.Incoming -> s.contactId to s.callId
            else -> null to null
        }
        if (contactId != null && callId != null) runCatching { transport.sendCallFrame(contactId, signal(CallWire.CALL_END, callId, "hangup")) }
        audio?.stop(); audio = null
        _video.value?.stop(); _video.value = null
        tones.close()
        _state.value = CallState.Idle
    }

    // ================================================================ From the network

    /** A call frame on the authenticated session of [contactId]. Voice takes the fast path. */
    fun onFrame(contactId: Long, frame: ByteArray) {
        if (frame.isEmpty()) return
        when (frame[0]) {
            CallWire.CALL_AUDIO -> {
                val s = _state.value
                if (s is CallState.Active && s.contactId == contactId) {
                    lastHeard = nowMs()
                    if (frame.size > 1) audio?.onPacket(frame.copyOfRange(1, frame.size))
                } else repeatEnd(contactId)
            }
            CallWire.CALL_VIDEO -> {
                val s = _state.value
                if (s is CallState.Active && s.video && s.contactId == contactId) _video.value?.onPacket(frame)
                else if (s !is CallState.Active || s.contactId != contactId) repeatEnd(contactId)
            }
            // Camera on/off and full frame requests go in order with the other signals.
            else -> inbox.trySend(contactId to frame)
        }
    }

    /**
     * Voice or video still coming for a call that ended here: the other side missed the END (it
     * went out while the session was dropping) and would stay "in the call". It is told again, at
     * most once a second, for a minute; a different call id is ignored there.
     */
    private fun repeatEnd(contactId: Long) {
        val e = lastEnded ?: return
        val now = nowMs()
        if (e.contactId != contactId || now > e.until || now - lastEndRepeat < 1_000) return
        val s = _state.value
        if (s !is CallState.Idle && s !is CallState.Ended) return
        lastEndRepeat = now
        scope.launch(Dispatchers.IO) { runCatching { transport.sendCallFrame(contactId, signal(CallWire.CALL_END, e.callId, "hangup")) } }
    }

    /** The session with a contact closed: an ongoing call tries to come back for a few seconds. */
    fun onLinkClosed(contactId: Long) {
        val s = _state.value
        when {
            s is CallState.Active && s.contactId == contactId -> startReconnect(s)
            s is CallState.Incoming && s.contactId == contactId -> scope.launch(Dispatchers.IO) { end(EndReason.LOST, missed = true) }
            s is CallState.Outgoing && s.contactId == contactId && s.ringing -> scope.launch(Dispatchers.IO) { end(EndReason.LOST, missed = false) }
        }
    }

    private suspend fun handleSignal(contactId: Long, frame: ByteArray) {
        val j = runCatching { JSONObject(String(frame, 1, frame.size - 1)) }.getOrNull() ?: return
        val callId = j.optString("id").takeIf(::isValidId) ?: return
        when (frame[0]) {
            CallWire.CALL_OFFER -> {
                peerOffersOpus = j.optJSONArray("c")?.let { a -> (0 until minOf(a.length(), 8)).any { a.optString(it) == OpusCodec.NAME } } == true
                peerOffersVideo = j.optInt("v") == 1
                onOffer(contactId, callId, video = peerOffersVideo && j.optInt("vc") == 1 && canVideo)
            }
            CallWire.CALL_RINGING -> synchronized(lock) {
                val s = _state.value
                if (s is CallState.Outgoing && s.callId == callId && s.contactId == contactId && !s.ringing) {
                    _state.value = s.copy(ringing = true)
                    tones.ringback()
                }
            }
            CallWire.CALL_ACCEPT -> {
                val s = _state.value
                if (s is CallState.Outgoing && s.callId == callId && s.contactId == contactId) {
                    if (goActive(contactId, callId, j.optString("c") == OpusCodec.NAME, j.optInt("v") == 1 && canVideo)) tones.connected()
                }
            }
            CallWire.CALL_END -> if (isCurrent(callId) && currentContact() == contactId) {
                val wasIncoming = _state.value is CallState.Incoming
                val reason = when (j.optString("r")) {
                    "declined" -> EndReason.DECLINED
                    "busy" -> EndReason.BUSY
                    "timeout" -> EndReason.NO_ANSWER
                    else -> EndReason.HANGUP
                }
                end(reason, missed = wasIncoming)
            }
            CallWire.CALL_VIDEO_CTRL -> {
                val s = _state.value
                if (s is CallState.Active && s.callId == callId && s.contactId == contactId && s.video) {
                    if (j.has("on")) {
                        val on = j.optBoolean("on")
                        _remoteCamera.value = on
                        if (!on) _video.value?.onRemoteCameraOff()
                    }
                    if (j.optInt("kf") == 1) _video.value?.requestKeyFrame()
                }
            }
        }
    }

    private fun onOffer(contactId: Long, callId: String, video: Boolean) {
        if (!host.canCall(contactId)) {
            transport.sendCallFrame(contactId, signal(CallWire.CALL_END, callId, "declined"))
            return
        }
        // The empty Kumo: nothing rings; the missed call is found in the real Kumo later.
        if (host.silenced()) {
            transport.sendCallFrame(contactId, signal(CallWire.CALL_END, callId, "busy"))
            host.callNotice(contactId, MISSED, missed = true)
            return
        }
        val busy = synchronized(lock) {
            if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) true
            else { _state.value = CallState.Incoming(contactId, callId, video); false }
        }
        if (busy) {
            transport.sendCallFrame(contactId, signal(CallWire.CALL_END, callId, "busy"))
            if (currentContact() != contactId) {
                tones.callWaiting()
                host.callNotice(contactId, MISSED, missed = true)
            }
            return
        }
        startTimer(callId, RING_TIMEOUT) { end(EndReason.NO_ANSWER, missed = true) }
        transport.sendCallFrame(contactId, signal(CallWire.CALL_RINGING, callId))
        tones.startRinging(RING_TIMEOUT + 5_000)
        _rings.tryEmit(contactId)
        if (!isCurrent(callId)) tones.stopRinging()
    }

    // ================================================================ Internals

    /** The call becomes "ongoing"; [withVideo] = both sides can do video. */
    private fun goActive(contactId: Long, callId: String, opus: Boolean, withVideo: Boolean = false): Boolean {
        synchronized(lock) {
            if (!isCurrent(callId)) return false
            timer?.cancel()
            tones.stopAll()
            val codec: VoiceCodec = if (opus) OpusCodec() else UlawCodec()
            val a = CallAudio({ f -> transport.sendCallFrame(contactId, f) }, codec, direct = false, media = media)
            a.muted = _muted.value
            audio = a
            a.start()
            val tools = media.video
            if (withVideo && tools != null) {
                val v = CallVideo(
                    tools,
                    send = { f -> transport.sendCallFrame(contactId, f) },
                    askKeyFrame = { sendVideoCtrl(contactId, callId, keyFrame = true) },
                    onSending = { on ->
                        _cameraSending.value = on
                        sendVideoCtrl(contactId, callId, on = on)
                    },
                )
                _video.value = v
                if (_cameraOn.value) v.setCamera(true)
            } else _cameraOn.value = false
            _state.value = CallState.Active(contactId, callId, System.currentTimeMillis(), codec = codec.name, video = withVideo && tools != null)
            lastHeard = nowMs()
            watchSilence(callId)
        }
        problemJob?.cancel()
        problemJob = scope.launch(Dispatchers.IO) {
            delay(1_500)
            // Windows' privacy switches are read once per call (they don't change by themselves).
            val block = if (media.source == null) MicAccess.block() else null
            // Checked again while the call lasts: a silent microphone shows only after a while,
            // and goes away once Windows lets the sound through.
            while (true) {
                val a = audio ?: return@launch
                val p = problemOf(a, block)
                // Not after the call ended (end() clears it under the same lock).
                synchronized(lock) { if (audio === a) _audioProblem.value = p }
                delay(2_000)
            }
        }
        return true
    }

    private fun startReconnect(s: CallState.Active) {
        synchronized(lock) {
            val cur = _state.value as? CallState.Active ?: return
            if (cur.callId != s.callId || cur.reconnecting) return
            _state.value = cur.copy(reconnecting = true)
        }
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            val back = withTimeoutOrNull(RECONNECT_TIMEOUT) {
                while (!transport.isLinked(s.contactId)) {
                    if (!isCurrent(s.callId)) return@withTimeoutOrNull false
                    transport.warmUp(s.contactId)
                    delay(500)
                }
                true
            } == true
            if (!isCurrent(s.callId)) return@launch
            if (back) {
                synchronized(lock) {
                    (_state.value as? CallState.Active)?.takeIf { it.callId == s.callId }?.let {
                        _state.value = it.copy(reconnecting = false)
                        lastHeard = nowMs()
                    }
                }
                // Pieces in flight were lost with the old session: both pictures restart from a
                // full frame, and the other side learns again whether my camera is on.
                if (s.video) {
                    _video.value?.requestKeyFrame()
                    sendVideoCtrl(s.contactId, s.callId, on = _cameraSending.value, keyFrame = true)
                }
            } else end(EndReason.LOST, missed = false)
        }
    }

    /** Not cancellable: often called from the timer or the reconnection, which it cancels. */
    private suspend fun end(reason: EndReason, missed: Boolean) = withContext(NonCancellable) {
        val prev: CallState
        synchronized(lock) {
            prev = _state.value
            if (prev is CallState.Idle || prev is CallState.Ended) return@withContext
            timer?.cancel()
            reconnectJob?.cancel()
            problemJob?.cancel()
            silenceJob?.cancel()
            callIdOf(prev)?.let { id -> lastEnded = EndedCall(currentContact() ?: -1, id, nowMs() + REPEAT_END_MS) }
            audio?.stop()
            audio = null
            _video.value?.stop()
            _video.value = null
            _cameraOn.value = false
            _cameraSending.value = false
            _remoteCamera.value = false
            tones.stopRinging()
            _audioProblem.value = null
            val contactId = currentContact() ?: return@withContext
            _state.value = CallState.Ended(contactId, reason)
        }
        if (prev !is CallState.Incoming) tones.end(reason)
        runCatching {
            when (prev) {
                is CallState.Active -> host.callNotice(prev.contactId, "📞 Chiamata · " + duration(((System.currentTimeMillis() - prev.since) / 1000).toInt()), missed = false)
                is CallState.Outgoing -> host.callNotice(prev.contactId, "📞 Chiamata senza risposta", missed = false)
                is CallState.Incoming -> host.callNotice(prev.contactId, MISSED, missed = missed || reason != EndReason.DECLINED)
                else -> Unit
            }
        }
        delay(ENDED_SHOWN)
        synchronized(lock) {
            if (_state.value is CallState.Ended) { _state.value = CallState.Idle; _muted.value = false }
        }
    }

    private fun problemOf(a: CallAudio, block: MicAccess.Block?): AudioProblem? = when {
        block != null -> AudioProblem(MicAccess.describe(block), micSettings = true)
        a.micFailed && a.speakerFailed -> AudioProblem(t("Microfono e altoparlanti non disponibili"), micSettings = true)
        a.micFailed -> AudioProblem(t("Microfono non disponibile: l'altra persona non ti sente"), micSettings = true)
        a.micSilent -> AudioProblem(t("Il microfono non registra nulla: forse è disattivato in Windows. L'altra persona non ti sente."), micSettings = true)
        a.speakerFailed -> AudioProblem(t("Altoparlanti non disponibili"), micSettings = false)
        else -> null
    }

    private fun currentContact(): Long? = when (val s = _state.value) {
        is CallState.Outgoing -> s.contactId
        is CallState.Incoming -> s.contactId
        is CallState.Active -> s.contactId
        is CallState.Ended -> s.contactId
        CallState.Idle -> null
    }

    /**
     * Nothing from the other side for [silenceTimeout] while the session looks open: its END was
     * lost, or the session died without closing. The call is closed as dropped instead of staying
     * open for ever (voice arrives every few tens of ms, silence included).
     */
    private fun watchSilence(callId: String) {
        silenceJob?.cancel()
        silenceJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(minOf(2_000L, silenceTimeout / 4))
                val s = (_state.value as? CallState.Active)?.takeIf { it.callId == callId } ?: return@launch
                if (s.reconnecting) continue
                if (nowMs() - lastHeard > silenceTimeout) {
                    end(EndReason.LOST, missed = false)
                    return@launch
                }
            }
        }
    }

    private fun callIdOf(s: CallState): String? = when (s) {
        is CallState.Outgoing -> s.callId
        is CallState.Incoming -> s.callId
        is CallState.Active -> s.callId
        else -> null
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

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

    /** Video signal ({on} camera state, {kf} full frame request), sent off the calling thread. */
    private fun sendVideoCtrl(contactId: Long, callId: String, on: Boolean? = null, keyFrame: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            val j = JSONObject().put("id", callId)
            on?.let { j.put("on", it) }
            if (keyFrame) j.put("kf", 1)
            runCatching { transport.sendCallFrame(contactId, frame(CallWire.CALL_VIDEO_CTRL, j)) }
        }
    }

    private fun frame(type: Byte, j: JSONObject) = byteArrayOf(type) + j.toString().toByteArray()
    private fun signal(type: Byte, callId: String, reason: String? = null) =
        frame(type, JSONObject().put("id", callId).apply { reason?.let { put("r", it) } })

    companion object {
        private const val CONNECT_TIMEOUT = 60_000L
        private const val RING_TIMEOUT = 45_000L
        private const val RECONNECT_TIMEOUT = 20_000L
        private const val ENDED_SHOWN = 2_000L
        /** For how long after the end the END is repeated to a side still sending. */
        private const val REPEAT_END_MS = 60_000L
        const val MISSED = "📞 Chiamata persa"
        private val UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        fun isValidId(id: String) = UUID_REGEX.matches(id)

        fun duration(secs: Int): String =
            if (secs >= 3600) "%d:%02d:%02d".format(secs / 3600, secs / 60 % 60, secs % 60)
            else "%d:%02d".format(secs / 60, secs % 60)
    }
}
