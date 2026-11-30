package com.example.tuio.net

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The "phone" part of the call:
 * - communication mode and audio focus (music pauses, other sounds duck);
 * - where the voice comes out: Bluetooth or wired headset if connected, otherwise the earpiece, or
 *   the speakerphone; if you plug or unplug the headset during the call it adapts by itself;
 * - the tones: ringback (it rings on the other side), busy, call ended, second incoming call.
 */
class CallRoute(context: Context) {

    private val am = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var previousMode = AudioManager.MODE_NORMAL
    private var focus: AudioFocusRequest? = null
    @Volatile private var speaker = false
    private var tones: ToneGenerator? = null

    /** Is the voice coming out of the headset (Bluetooth or wired)? To show it on screen. */
    val headset = MutableStateFlow(false)

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = applyRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = applyRoute()
    }

    /** Call start (outgoing or just answered). */
    @Synchronized
    fun enter() {
        if (active) return
        active = true
        speaker = false
        runCatching {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(VOICE_ATTRS)
                .build()
            am.requestAudioFocus(req)
            focus = req
        }
        previousMode = am.mode.takeIf { it != AudioManager.MODE_IN_COMMUNICATION } ?: AudioManager.MODE_NORMAL
        runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
        runCatching { am.registerAudioDeviceCallback(deviceCallback, main) }
        applyRoute()
    }

    /** Call end: everything back as before. */
    @Synchronized
    fun leave() {
        if (!active) return
        active = false
        stopTone()
        runCatching { tones?.release() }
        tones = null
        runCatching { am.unregisterAudioDeviceCallback(deviceCallback) }
        speaker = false
        headset.value = false
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = false; am.stopBluetoothSco(); am.isBluetoothScoOn = false }
        }
        runCatching { am.mode = previousMode }
        runCatching { focus?.let(am::abandonAudioFocusRequest) }
        focus = null
    }

    fun setSpeaker(on: Boolean) {
        speaker = on
        applyRoute()
    }

    /**
     * Reasserts the phone mode. Since Android 13 the system drops it if for a few seconds the app
     * neither plays nor records (it happens while connecting over Tor): it must be set again when
     * audio starts (ringback, voice).
     */
    @Synchronized
    fun ensureCallMode() {
        if (!active) return
        runCatching { if (am.mode != AudioManager.MODE_IN_COMMUNICATION) am.mode = AudioManager.MODE_IN_COMMUNICATION }
        applyRoute()
    }

    /** Headset (Bluetooth or wired) connected right now. */
    fun headsetConnected(): Boolean = runCatching {
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADSETS }
    }.getOrDefault(false)

    private fun applyRoute() {
        if (!active) return
        headset.value = !speaker && headsetConnected()
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = am.availableCommunicationDevices
                val target = if (speaker) {
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } else {
                    // Headsets first (in HEADSETS order), then the earpiece.
                    HEADSETS.firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
                        ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                }
                if (target != null) am.setCommunicationDevice(target) else am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                if (speaker) {
                    am.stopBluetoothSco(); am.isBluetoothScoOn = false
                    am.isSpeakerphoneOn = true
                } else {
                    am.isSpeakerphoneOn = false
                    val bt = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    if (bt) { am.startBluetoothSco(); am.isBluetoothScoOn = true }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Toni

    /** Ringback tone (the other phone is ringing), until [stopTone] is called. */
    fun startRingback() {
        ensureCallMode()
        play(ToneGenerator.TONE_SUP_RINGTONE, -1)
    }

    /** Short tone when the other person answers. */
    fun connectedBeep() = play(ToneGenerator.TONE_PROP_BEEP, 150)

    /** Another call arrives during a call (and is rejected as "busy"). */
    fun callWaitingBeep() = play(ToneGenerator.TONE_SUP_CALL_WAITING, 900)

    /** Call-ended sound; returns its duration in ms (to wait for it before closing). */
    fun endTone(reason: EndReason): Long {
        val (tone, ms) = when (reason) {
            EndReason.BUSY, EndReason.DECLINED -> ToneGenerator.TONE_SUP_BUSY to 2_400
            EndReason.NO_ANSWER, EndReason.UNREACHABLE, EndReason.LOST -> ToneGenerator.TONE_SUP_CONGESTION to 1_500
            EndReason.HANGUP -> ToneGenerator.TONE_PROP_PROMPT to 400
        }
        play(tone, ms)
        return ms.toLong()
    }

    @Synchronized
    fun stopTone() {
        runCatching { tones?.stopTone() }
    }

    @Synchronized
    private fun play(tone: Int, ms: Int) {
        runCatching {
            val g = tones ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, TONE_VOLUME).also { tones = it }
            g.stopTone()
            g.startTone(tone, ms)
        }
    }

    companion object {
        private const val TONE_VOLUME = 70
        private val VOICE_ATTRS: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        /** Headsets, in order of preference. */
        private val HEADSETS = buildList {
            if (Build.VERSION.SDK_INT >= 31) { add(AudioDeviceInfo.TYPE_BLE_HEADSET) }
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        }
    }
}
