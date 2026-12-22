package com.example.tuio.net

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.PowerManager
import android.os.SystemClock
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

/** Call state (only one at a time). */
sealed interface CallState {
    data object Idle : CallState
    /** Outgoing: [ringing] = the other phone is ringing; [video] = video call requested. */
    data class Outgoing(val contactId: Long, val callId: String, val ringing: Boolean, val video: Boolean = false) : CallState
    /** [video] = the caller wants a video call. */
    data class Incoming(val contactId: Long, val callId: String, val video: Boolean = false) : CallState
    /**
     * Ongoing since [since]; [direct] = direct connection (otherwise Tor);
     * [reconnecting] = the connection dropped and is reconnecting (the call stays open);
     * [video] = both phones can send video (cameras can be turned on and off during the call).
     */
    data class Active(
        val contactId: Long,
        val callId: String,
        val since: Long,
        val direct: Boolean,
        val reconnecting: Boolean = false,
        val video: Boolean = false,
    ) : CallState
    /** Just ended (stays on screen for a couple of seconds). */
    data class Ended(val contactId: Long, val reason: EndReason) : CallState
}

enum class EndReason { HANGUP, DECLINED, BUSY, NO_ANSWER, UNREACHABLE, LOST }

/** Link to contacts, provided by the connection manager. */
interface CallTransport {
    fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean
    fun isLinked(contactId: Long): Boolean
    fun isDirect(contactId: Long): Boolean
    fun warmUp(contactId: Long, urgent: Boolean)
}

/**
 * 1:1 voice calls. They travel over the same encrypted and authenticated channel as messages
 * (Noise): direct for Fast contacts when the phones can reach each other, otherwise Tor. Enabled
 * for all contacts; they can be disabled per chat (contact sheet).
 *
 * Handled like a phone call: ringtone and vibration (respecting the phone's silent/vibrate mode),
 * ringback, busy and call-ended tones, headset and speakerphone, screen off at the ear, foreground
 * service ([CallService]) to continue with Kumo in the background, automatic reconnection if the
 * connection drops for a few seconds.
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

    /** The voice is coming out of the headset. */
    val headset: StateFlow<Boolean> get() = route.headset

    /** Call screen minimized (Kumo is used with the "back to call" bar at the top). */
    val minimized = MutableStateFlow(false)

    /** "Answer" tapped in the notification: the call screen answers as soon as it opens. */
    val answerRequested = MutableStateFlow(false)

    /** My camera is wanted on (it really runs only with Kumo on screen: see [cameraSending]). */
    private val _cameraOn = MutableStateFlow(false)
    val cameraOn: StateFlow<Boolean> = _cameraOn.asStateFlow()
    private val _frontCamera = MutableStateFlow(true)
    val frontCamera: StateFlow<Boolean> = _frontCamera.asStateFlow()
    /** My camera is actually sending. */
    private val _cameraSending = MutableStateFlow(false)
    val cameraSending: StateFlow<Boolean> = _cameraSending.asStateFlow()
    /** The contact's camera is on. */
    private val _remoteCamera = MutableStateFlow(false)
    val remoteCamera: StateFlow<Boolean> = _remoteCamera.asStateFlow()
    /** Video arriving from the contact (size and rotation), null = none to show. */
    private val _remoteVideo = MutableStateFlow<VideoFormat?>(null)
    val remoteVideo: StateFlow<VideoFormat?> = _remoteVideo.asStateFlow()

    /** Contact of the current call (for the persistent notification). */
    @Volatile var peer: Contact? = null
        private set

    private val route = CallRoute(context)
    private var audio: CallAudio? = null
    @Volatile private var video: CallVideo? = null
    private var timer: Job? = null
    private var reconnectJob: Job? = null
    private var silenceJob: Job? = null
    /** When the other side's voice last arrived (elapsedRealtime): it never stops, even muted. */
    @Volatile private var lastHeard = 0L
    /** The call that just ended here, to tell the other side again if it missed the END. */
    @Volatile private var lastEnded: EndedCall? = null
    @Volatile private var lastEndRepeat = 0L

    private class EndedCall(val contactId: Long, val callId: String, val until: Long)
    @Volatile private var ringtone: Ringtone? = null
    @Volatile private var ringing = false
    private var ringWatchdog: Job? = null
    private var proximity: PowerManager.WakeLock? = null
    private val lock = Any()
    /** The last received offer proposed Opus (applies to the current incoming call). */
    @Volatile private var peerOffersOpus = false
    /** The last received offer can do video. */
    @Volatile private var peerOffersVideo = false

    /** Call signals from the network, handled one at a time and in arrival order. */
    private val inbox = Channel<Pair<Contact, ByteArray>>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for ((contact, frame) in inbox) runCatching { handleSignal(contact, frame) }
                .onFailure { Log.w(TAG, "Segnale di chiamata non gestito: ${it.javaClass.simpleName}") }
        }
        // Safety net: as soon as the call is no longer "incoming" (answered, declined, the caller
        // hung up, no answer, connection dropped...) the ringtone, vibration and notification stop,
        // whichever path closed the call.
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

    // ================================================================ User actions

    /**
     * I call a contact (from the chat). The microphone permission has already been granted (and the
     * camera one for a [video] call; without it the call starts with the camera off).
     */
    fun start(contactId: Long, video: Boolean = false) = scope.launch(Dispatchers.IO) {
        // Calls disabled for this contact (or contact blocked, deleted...): nothing.
        val target = repo.getContact(contactId)?.takeIf { it.canCall } ?: return@launch
        val callId = UUID.randomUUID().toString()
        synchronized(lock) {
            if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) return@launch
            _state.value = CallState.Outgoing(contactId, callId, ringing = false, video = video && CallVideo.supported)
        }
        peer = target
        _muted.value = false
        // Video call: speakerphone, as the phone is held in front of you.
        _speaker.value = video
        _cameraOn.value = video
        _frontCamera.value = true
        // Phone mode right away: the ringback is heard from the earpiece (or the headset).
        route.enter()
        if (video) route.setSpeaker(true)
        // From here the call continues even if you leave Kumo or turn off the screen.
        CallService.start(context)
        val t = transport ?: return@launch end(EndReason.UNREACHABLE, notify = false)
        // Connection with the contact (over Tor it may take tens of seconds).
        val linked = withTimeoutOrNull(CONNECT_TIMEOUT) {
            while (!t.isLinked(contactId)) {
                t.warmUp(contactId, urgent = true)
                delay(500)
                if (!isCurrent(callId)) return@withTimeoutOrNull false
            }
            true
        } == true
        if (!isCurrent(callId)) return@launch
        // In the offer I state which codecs I can use: Opus if the phone supports it (old versions
        // ignore the field and the call stays on μ-law).
        val offer = PeerProtocol.frame(
            PeerProtocol.CALL_OFFER,
            JSONObject().put("id", callId).apply {
                if (OpusCodec.supported) put("c", org.json.JSONArray().put(OpusCodec.NAME))
                if (CallVideo.supported) {
                    put("v", 1)
                    if (video) put("vc", 1)
                }
            },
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

    /**
     * I answer the incoming call. The microphone permission has already been granted.
     * [withCamera] = answer a video call with my camera on (otherwise voice only, camera can be
     * turned on later).
     */
    fun accept(withCamera: Boolean = false) = scope.launch(Dispatchers.IO) {
        val s = _state.value as? CallState.Incoming ?: return@launch
        stopRinging()
        notifier.cancelCall()
        // Opus only if the caller proposed it and this phone supports it too.
        val opus = peerOffersOpus && OpusCodec.supported
        val canVideo = peerOffersVideo && CallVideo.supported
        val accept = PeerProtocol.frame(
            PeerProtocol.CALL_ACCEPT,
            JSONObject().put("id", s.callId).apply {
                if (opus) put("c", OpusCodec.NAME)
                if (canVideo) put("v", 1)
            },
        )
        _cameraOn.value = canVideo && withCamera
        _frontCamera.value = true
        if (_cameraOn.value) _speaker.value = true
        if (transport?.sendCallFrame(s.contactId, accept) != true) {
            end(EndReason.LOST, notify = false)
            return@launch
        }
        if (goActive(s.contactId, s.callId, opus, canVideo)) CallService.start(context)
    }

    /** I decline the incoming call. */
    fun decline() = scope.launch(Dispatchers.IO) {
        val s = _state.value as? CallState.Incoming ?: return@launch
        transport?.sendCallFrame(s.contactId, frame(PeerProtocol.CALL_END, s.callId, "declined"))
        end(EndReason.DECLINED, notify = false)
    }

    /** I hang up (or cancel the call I am making). */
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

    /** In a call with this contact (file sending waits, voice has priority). */
    fun isActiveWith(contactId: Long): Boolean = (_state.value as? CallState.Active)?.contactId == contactId

    fun setMuted(on: Boolean) {
        _muted.value = on
        audio?.muted = on
    }

    fun setSpeaker(on: Boolean) {
        _speaker.value = on
        route.setSpeaker(on)
        // On speakerphone the screen stays on; at the ear it turns off when brought close.
        if (on) releaseProximity() else if (_state.value is CallState.Active) acquireProximity()
    }

    /** My camera on/off during a video call (the camera permission has already been granted). */
    fun setCamera(on: Boolean) {
        val s = _state.value as? CallState.Active ?: return
        if (!s.video) return
        _cameraOn.value = on
        video?.setCamera(on, _frontCamera.value)
        if (on) {
            // Phone held in front of you: speakerphone (unless a headset is in use), screen on.
            if (!_speaker.value && !headset.value) setSpeaker(true)
            releaseProximity()
        }
    }

    /** Front (selfie) / back camera. */
    fun switchCamera() {
        _frontCamera.value = !_frontCamera.value
        if (_cameraOn.value) video?.setCamera(true, _frontCamera.value)
    }

    /** Where to show my camera (null = call screen not on display). */
    fun setLocalPreview(provider: androidx.camera.core.Preview.SurfaceProvider?) {
        video?.setLocalPreview(provider)
    }

    /** Where to draw the contact's video (null = surface gone; waits until it is no longer used). */
    fun setRemoteSurface(surface: android.view.Surface?) {
        video?.setRemoteSurface(surface)
    }

    // ================================================================ From the network

    /**
     * Voice received on the authenticated channel of contact [contactId]: goes straight to
     * playback, without database reads. Accepted only from the contact the call is ongoing with.
     */
    fun onAudio(contactId: Long, frame: ByteArray) {
        val s = _state.value
        if (s is CallState.Active && s.contactId == contactId) {
            lastHeard = SystemClock.elapsedRealtime()
            if (frame.size > 1) audio?.onPacket(frame.copyOfRange(1, frame.size))
        } else repeatEnd(contactId)
    }

    /** Piece of video from contact [contactId] (fast path, like the voice). */
    fun onVideo(contactId: Long, frame: ByteArray) {
        val s = _state.value
        if (s is CallState.Active && s.video && s.contactId == contactId) video?.onPacket(frame)
        else if (s !is CallState.Active || s.contactId != contactId) repeatEnd(contactId)
    }

    /**
     * Voice or video still coming for a call that ended here: the other side missed the END (it
     * went out while the connection was dropping) and would stay "in the call". It is told again,
     * at most once a second, for a minute; a different call id is ignored there.
     */
    private fun repeatEnd(contactId: Long) {
        val e = lastEnded ?: return
        val now = SystemClock.elapsedRealtime()
        if (e.contactId != contactId || now > e.until || now - lastEndRepeat < 1_000) return
        val s = _state.value
        if (s !is CallState.Idle && s !is CallState.Ended) return
        lastEndRepeat = now
        scope.launch(Dispatchers.IO) { transport?.sendCallFrame(contactId, frame(PeerProtocol.CALL_END, e.callId, "hangup")) }
    }

    /** Call signal (offer, ringing, answer, end) from a contact, handled in order. */
    fun onFrame(contact: Contact, frame: ByteArray) {
        if (frame.isEmpty() || frame[0] == PeerProtocol.CALL_AUDIO || frame[0] == PeerProtocol.CALL_VIDEO) return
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
                    peerOffersVideo = j.optInt("v") == 1
                    onOffer(contact, callId, video = peerOffersVideo && j.optInt("vc") == 1 && CallVideo.supported)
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
                    val canVideo = j.optInt("v") == 1 && CallVideo.supported
                    if (s is CallState.Outgoing && s.callId == callId && s.contactId == contact.id &&
                        goActive(s.contactId, callId, opus, canVideo)
                    ) {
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
                    // The caller hung up before I answered: missed call.
                    end(reason, notify = wasIncoming)
                }
                PeerProtocol.CALL_VIDEO_CTRL -> {
                    val s = _state.value
                    if (s is CallState.Active && s.callId == callId && s.contactId == contact.id && s.video) {
                        if (j.has("on")) {
                            val on = j.optBoolean("on")
                            _remoteCamera.value = on
                            if (!on) video?.onRemoteCameraOff()
                        }
                        if (j.optInt("kf") == 1) video?.requestKeyFrame()
                    }
                }
            }
        }
    }

    /**
     * The connection with a contact closed. Ongoing call: try to reconnect for a few seconds (the
     * voice resumes by itself); incoming or while ringing: the call dropped.
     */
    fun onLinkClosed(contactId: Long) {
        val s = _state.value
        when {
            s is CallState.Active && s.contactId == contactId -> startReconnect(s)
            s is CallState.Incoming && s.contactId == contactId ->
                scope.launch(Dispatchers.IO) { end(EndReason.LOST, notify = true) }
            // Outgoing, while still connecting, there is no connection yet: wait.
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
                        lastHeard = SystemClock.elapsedRealtime()
                    }
                }
                // Pieces in flight were lost with the old connection: both pictures restart from
                // a full frame, and the other side learns again whether my camera is on.
                video?.requestKeyFrame()
                if (cur(s.callId)?.video == true) sendVideoCtrl(s.contactId, s.callId, on = _cameraSending.value, keyFrame = true)
            } else {
                end(EndReason.LOST, notify = false)
            }
        }
    }

    private suspend fun onOffer(contact: Contact, callId: String, video: Boolean) {
        val t = transport ?: return
        // Only real, active, non-blocked contacts with calls not disabled for this chat.
        if (!contact.canCall) {
            t.sendCallFrame(contact.id, frame(PeerProtocol.CALL_END, callId, "declined"))
            return
        }
        // Empty Kumo on screen (anti-coercion PIN): nothing rings, the caller gets "busy" and the
        // missed call is found in the real Kumo later.
        if (notifier.silenced()) {
            t.sendCallFrame(contact.id, frame(PeerProtocol.CALL_END, callId, "busy"))
            runCatching { repo.addCallEvent(contact.id, GroupEvent.CALL_MISSED, null) }
            return
        }
        val busy = synchronized(lock) {
            if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) {
                true
            } else {
                _state.value = CallState.Incoming(contact.id, callId, video)
                false
            }
        }
        if (busy) {
            // I am already in a call: the other person gets "busy", I hear a notice and find the
            // missed call in their chat.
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
        notifier.incomingCall(contact, video)
        // The call may have ended in the meantime (timeout, connection dropped).
        if (!isCurrent(callId)) {
            stopRinging()
            notifier.cancelCall()
        }
    }

    // ================================================================ Internals

    /**
     * The call becomes "ongoing". [canVideo] = both phones can do video. false = it ended in the
     * meantime (nothing to do).
     */
    private fun goActive(contactId: Long, callId: String, opus: Boolean, canVideo: Boolean): Boolean {
        synchronized(lock) {
            if (!isCurrent(callId)) return false
            timer?.cancel()
            stopRinging()
            route.stopTone()
            route.enter()
            _muted.value = false
            // Opus agreed but not startable here (rare): close the call instead of sending voice
            // the other side could not decode.
            val codec: VoiceCodec = if (opus) OpusCodec.create() ?: run {
                Log.w(TAG, "Opus concordato ma non disponibile")
                scope.launch(Dispatchers.IO) {
                    transport?.sendCallFrame(contactId, frame(PeerProtocol.CALL_END, callId, "hangup"))
                    end(EndReason.LOST, notify = false)
                }
                return false
            } else UlawCodec()
            if (com.example.tuio.BuildConfig.DEBUG) Log.d(TAG, "Codec della chiamata: ${codec.name}")
            // Packet size and initial reserve depend on the route at the start (kept for the call).
            val a = CallAudio(context, { f -> transport?.sendCallFrame(contactId, f) == true }, codec, direct = transport?.isDirect(contactId) == true)
            audio = a
            a.start()
            route.ensureCallMode()
            val direct = transport?.isDirect(contactId) == true
            if (canVideo) {
                video = CallVideo(
                    context, scope,
                    send = { f -> transport?.sendCallFrame(contactId, f) == true },
                    direct = direct,
                    askKeyFrame = { sendVideoCtrl(contactId, callId, keyFrame = true) },
                    onSending = { on ->
                        _cameraSending.value = on
                        sendVideoCtrl(contactId, callId, on = on)
                    },
                    remoteFormat = _remoteVideo,
                ).also { v -> if (_cameraOn.value) v.setCamera(true, _frontCamera.value) }
            } else {
                _cameraOn.value = false
            }
            _state.value = CallState.Active(contactId, callId, System.currentTimeMillis(), direct, video = canVideo)
            lastHeard = SystemClock.elapsedRealtime()
            watchSilence(callId)
        }
        // Speakerphone chosen for a video call: applied now that the call audio is set up.
        if (_speaker.value) route.setSpeaker(true)
        if (!_speaker.value && !_cameraOn.value) acquireProximity()
        return true
    }

    private fun cur(callId: String) = (_state.value as? CallState.Active)?.takeIf { it.callId == callId }

    /** Video signal ({on} camera state, {kf} full frame request), sent off the calling thread. */
    private fun sendVideoCtrl(contactId: Long, callId: String, on: Boolean? = null, keyFrame: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            val j = JSONObject().put("id", callId)
            on?.let { j.put("on", it) }
            if (keyFrame) j.put("kf", 1)
            transport?.sendCallFrame(contactId, PeerProtocol.frame(PeerProtocol.CALL_VIDEO_CTRL, j))
        }
    }

    /**
     * End of the call: audio stopped, end sound, notice in the chat, then the screen disappears.
     * Not cancellable: it is often closed by the timer (no answer) or the reconnection itself, which
     * get cancelled in here; without NonCancellable the shutdown would stop halfway.
     */
    private suspend fun end(reason: EndReason, notify: Boolean) = withContext(NonCancellable) { endNow(reason, notify) }

    private suspend fun endNow(reason: EndReason, notify: Boolean) {
        val prev: CallState
        synchronized(lock) {
            prev = _state.value
            if (prev is CallState.Idle || prev is CallState.Ended) return
            timer?.cancel()
            reconnectJob?.cancel()
            silenceJob?.cancel()
            prev.callIdOrNull()?.let { id ->
                lastEnded = EndedCall(prev.contactIdOrNull() ?: -1, id, SystemClock.elapsedRealtime() + REPEAT_END_MS)
            }
            audio?.stop()
            audio = null
            video?.stop()
            video = null
            _cameraOn.value = false
            _cameraSending.value = false
            _remoteCamera.value = false
            _remoteVideo.value = null
            stopRinging()
            releaseProximity()
            notifier.cancelCall()
            val contactId = prev.contactIdOrNull() ?: return
            _state.value = CallState.Ended(contactId, reason)
        }
        // End sound (busy, declined, dropped...) only for whoever was already "on the phone".
        val toneMs = if (prev is CallState.Incoming) 0L else route.endTone(reason)
        recordEvent(prev, notify)
        delay(maxOf(ENDED_SHOWN, toneMs))
        synchronized(lock) {
            // If another call started in the meantime, the audio stays with it.
            if (_state.value is CallState.Ended) {
                route.leave()
                _state.value = CallState.Idle
                peer = null
                _speaker.value = false
                _muted.value = false
            }
        }
    }

    /** Notice in the chat ("📞 Call · 2:31", "📞 Missed call"). */
    private suspend fun recordEvent(prev: CallState, missedNotification: Boolean) {
        runCatching {
            when (prev) {
                is CallState.Active -> {
                    val secs = ((System.currentTimeMillis() - prev.since) / 1000).toInt()
                    // We don't know here who called: the notice says only the duration.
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

    /**
     * Nothing from the other side for [SILENCE_TIMEOUT] while the connection looks open: its END
     * was lost, or the connection died without closing. The call is closed as dropped instead of
     * staying open for ever (voice arrives every few tens of ms, silence included).
     */
    private fun watchSilence(callId: String) {
        silenceJob?.cancel()
        silenceJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(2_000)
                val s = cur(callId) ?: return@launch
                if (s.reconnecting) continue
                if (SystemClock.elapsedRealtime() - lastHeard > SILENCE_TIMEOUT) {
                    Log.w(TAG, "Nessun audio dall'altra parte: chiamata chiusa")
                    end(EndReason.LOST, notify = false)
                    return@launch
                }
            }
        }
    }

    private fun CallState.callIdOrNull(): String? = when (this) {
        is CallState.Outgoing -> callId
        is CallState.Incoming -> callId
        is CallState.Active -> callId
        else -> null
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
     * Ringtone and vibration like a phone call, respecting the phone's mode. They stop as soon as
     * the call is no longer incoming (see init) and in any case after [RING_TIMEOUT] + 5 s.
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

    /** At the ear the screen turns off (no accidental touches), as in phone calls. */
    private fun acquireProximity() {
        if (proximity?.isHeld == true || _speaker.value || _cameraOn.value) return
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
        /** Max time to connect to the contact before giving up (Tor can be slow). */
        private const val CONNECT_TIMEOUT = 60_000L
        /** Ringing without answer. */
        private const val RING_TIMEOUT = 45_000L
        /** Connection dropped during the call: time to reconnect before closing it. */
        private const val RECONNECT_TIMEOUT = 20_000L
        private const val ENDED_SHOWN = 2_000L
        /** No voice from the other side for this long (connection apparently open): call dropped. */
        private const val SILENCE_TIMEOUT = 20_000L
        /** For how long after the end the END is repeated to a side still sending. */
        private const val REPEAT_END_MS = 60_000L
        private const val MAX_CALL_MS = 4 * 60 * 60_000L

        fun formatDuration(secs: Int): String =
            if (secs >= 3600) "%d:%02d:%02d".format(secs / 3600, secs / 60 % 60, secs % 60)
            else "%d:%02d".format(secs / 60, secs % 60)
    }
}
