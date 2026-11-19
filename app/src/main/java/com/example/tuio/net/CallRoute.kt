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
 * Parte "telefono" della chiamata:
 * - modalità comunicazione e focus audio (la musica si mette in pausa, gli altri suoni si abbassano);
 * - dove esce la voce: cuffie Bluetooth o con filo se collegate, altrimenti la capsula, oppure
 *   il vivavoce; se colleghi o scolleghi le cuffie durante la chiamata si adegua da sola;
 * - i toni: libero (squilla dall'altra parte), occupato, fine chiamata, seconda chiamata in arrivo.
 */
class CallRoute(context: Context) {

    private val am = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var previousMode = AudioManager.MODE_NORMAL
    private var focus: AudioFocusRequest? = null
    @Volatile private var speaker = false
    private var tones: ToneGenerator? = null

    /** La voce esce dalle cuffie (Bluetooth o con filo)? Per mostrarlo nella schermata. */
    val headset = MutableStateFlow(false)

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = applyRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = applyRoute()
    }

    /** Inizio chiamata (in uscita o appena risposto). */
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

    /** Fine chiamata: tutto come prima. */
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
     * Riafferma la modalità telefono. Da Android 13 il sistema la toglie se per qualche secondo
     * l'app non suona né registra (succede mentre ci si collega via Tor): va rimessa quando parte
     * l'audio (tono di libero, voce).
     */
    @Synchronized
    fun ensureCallMode() {
        if (!active) return
        runCatching { if (am.mode != AudioManager.MODE_IN_COMMUNICATION) am.mode = AudioManager.MODE_IN_COMMUNICATION }
        applyRoute()
    }

    /** Cuffie (Bluetooth o con filo) collegate in questo momento. */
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
                    // Prima le cuffie (nell'ordine di HEADSETS), poi la capsula.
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

    /** Tono di libero (l'altro telefono squilla), finché non si chiama [stopTone]. */
    fun startRingback() {
        ensureCallMode()
        play(ToneGenerator.TONE_SUP_RINGTONE, -1)
    }

    /** Tono breve quando l'altro risponde. */
    fun connectedBeep() = play(ToneGenerator.TONE_PROP_BEEP, 150)

    /** Durante una chiamata arriva un'altra chiamata (che viene rifiutata come "occupato"). */
    fun callWaitingBeep() = play(ToneGenerator.TONE_SUP_CALL_WAITING, 900)

    /** Suono di fine chiamata; ritorna la sua durata in ms (per aspettarla prima di chiudere). */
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
        /** Cuffie, in ordine di preferenza. */
        private val HEADSETS = buildList {
            if (Build.VERSION.SDK_INT >= 31) { add(AudioDeviceInfo.TYPE_BLE_HEADSET) }
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        }
    }
}
