package com.example.tuio.net

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Audio di una chiamata (sperimentale).
 *
 * - Cattura dal microfono in modalità "comunicazione" con cancellazione dell'eco, riduzione del
 *   rumore e guadagno automatico del telefono (quando disponibili).
 * - Codifica [VoiceCodec]: Opus a 16 kHz se entrambi i telefoni lo supportano (voce più chiara e un
 *   quarto dei dati), altrimenti G.711 μ-law a 8 kHz. Ogni pacchetto è 40 ms di voce, preceduto da
 *   un numero di sequenza.
 * - Invio su un thread a parte: se la rete rallenta, i pacchetti più vecchi si scartano invece di
 *   accumulare ritardo.
 * - Riproduzione con un piccolo buffer: parte con ~120 ms e, se i pacchetti si accumulano (Tor che
 *   li consegna a ondate), salta i più vecchi oltre ~600 ms per non far crescere il ritardo.
 */
class CallAudio(
    @Suppress("unused") private val context: Context,
    /** Invia un pacchetto audio (frame completo) al contatto; false = collegamento non disponibile. */
    private val send: (ByteArray) -> Boolean,
    /** Codec concordato con l'altro telefono all'inizio della chiamata. */
    private val codec: VoiceCodec = UlawCodec(),
) {
    private val sampleRate = codec.sampleRate
    private val frameSamples = codec.frameSamples
    private val frameNs = frameSamples * 1_000_000_000L / sampleRate

    @Volatile private var running = false
    @Volatile var muted = false

    private var recordThread: Thread? = null
    private var sendThread: Thread? = null
    private var playThread: Thread? = null
    private val outgoing = LinkedBlockingDeque<ByteArray>(MAX_SEND_QUEUE)
    private val incoming = ArrayDeque<ShortArray>()
    private val incomingLock = Object()
    private var lastSeq = -1

    // Statistiche (solo log di debug).
    @Volatile private var statSent = 0
    @Volatile private var statSendFail = 0
    @Volatile private var statDroppedOut = 0
    @Volatile private var statRecv = 0
    @Volatile private var statDroppedIn = 0
    @Volatile private var statUnderrun = 0
    private var lastStatAt = 0L

    @SuppressLint("MissingPermission") // il permesso del microfono lo chiede la schermata di chiamata
    fun start() {
        if (running) return
        running = true
        recordThread = Thread({ recordLoop() }, "kumo-call-rec").apply { start() }
        sendThread = Thread({ sendLoop() }, "kumo-call-send").apply { start() }
        playThread = Thread({ playLoop() }, "kumo-call-play").apply { start() }
    }

    fun stop() {
        if (!running) return
        running = false
        synchronized(incomingLock) { incomingLock.notifyAll() }
        listOf(recordThread, sendThread, playThread).forEach { runCatching { it?.join(1_000) } }
        recordThread = null; sendThread = null; playThread = null
        outgoing.clear()
        synchronized(incomingLock) { incoming.clear() }
        codec.close()
    }

    /** Pacchetto audio ricevuto (senza il byte di tipo): numero di sequenza + campioni μ-law. */
    fun onPacket(payload: ByteArray) {
        if (!running || payload.size < 3 || payload.size > MAX_PACKET) return
        val seq = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        // Pacchetto vecchio o doppio (dopo un giro del contatore a 16 bit si riparte).
        if (lastSeq >= 0) {
            val diff = (seq - lastSeq) and 0xFFFF
            if (diff == 0 || diff > 0x8000) return
        }
        // Pacchetti saltati (scartati dal mittente quando la rete rallenta): il salto del numero di
        // sequenza li rivela. Si segnano come "vuoti" così la riproduzione li maschera.
        val missing = if (lastSeq < 0) 0 else (((seq - lastSeq) and 0xFFFF) - 1).coerceIn(0, MAX_GAP_FILL)
        lastSeq = seq
        val pcm = codec.decode(payload.copyOfRange(2, payload.size))?.takeIf { it.isNotEmpty() } ?: return
        synchronized(incomingLock) {
            repeat(missing) { incoming.addLast(GAP) }
            incoming.addLast(pcm)
            statRecv++
            // Troppo ritardo accumulato: si tengono solo gli ultimi pacchetti.
            while (incoming.size > MAX_PLAY_QUEUE) { incoming.removeFirst(); statDroppedIn++ }
            incomingLock.notifyAll()
        }
    }

    /**
     * Microfono, ricreato se il sistema lo chiude (cambio di dispositivo audio, server audio
     * riavviato). Il ritmo è sempre quello reale: 25 pacchetti al secondo, mai di più, anche se il
     * microfono restituisse dati più in fretta (succede su alcuni dispositivi cambiando uscita audio).
     */
    private fun recordLoop() {
        var seq = 0
        val startedAt = System.nanoTime()
        var produced = 0L
        var failures = 0
        while (running && failures < MAX_MIC_RESTARTS) {
            val result = recordSession(seq, startedAt, produced)
            seq = result.first
            produced = result.second
            if (running) {
                failures++
                Thread.sleep(200)
            }
        }
    }

    /** Una sessione del microfono; ritorna (prossimo numero di sequenza, pacchetti prodotti). */
    @SuppressLint("MissingPermission")
    private fun recordSession(startSeq: Int, startedAt: Long, alreadyProduced: Long): Pair<Int, Long> {
        var seq = startSeq
        var produced = alreadyProduced
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, frameSamples * 2 * 4),
            )
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "Microfono non disponibile")
            record?.release()
            return seq to produced
        }
        // Effetti del telefono: eco (fondamentale in vivavoce), rumore, volume.
        val effects = listOfNotNull(
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId) else null,
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId) else null,
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(record.audioSessionId) else null,
        )
        effects.forEach { runCatching { it.enabled = true } }
        val buf = ShortArray(frameSamples)
        try {
            record.startRecording()
            var errors = 0
            while (running) {
                var read = 0
                var error = 0
                while (read < frameSamples && running) {
                    val n = record.read(buf, read, frameSamples - read)
                    if (n <= 0) { error = n; break }
                    read += n
                }
                if (error < 0) {
                    // Microfono chiuso dal sistema: si ricrea (vedi recordLoop).
                    if (error == AudioRecord.ERROR_DEAD_OBJECT || ++errors > 50) break
                    Thread.sleep(20)
                    continue
                }
                if (read < frameSamples) continue
                errors = 0
                // Metronomo: un pacchetto ogni 40 ms di tempo reale. In anticipo di poco si aspetta;
                // se il microfono corre (dati più veloci del tempo reale) il pacchetto si scarta.
                produced++
                val dueNs = produced * frameNs
                val elapsed = System.nanoTime() - startedAt
                if (dueNs > elapsed + MAX_AHEAD_NS) { produced--; Thread.sleep(10); continue }
                if (dueNs > elapsed) Thread.sleep((dueNs - elapsed) / 1_000_000)
                if (muted) continue
                val payload = codec.encode(buf) ?: continue
                val frame = ByteArray(3 + payload.size)
                frame[0] = PeerProtocol.CALL_AUDIO
                frame[1] = (seq shr 8).toByte()
                frame[2] = seq.toByte()
                System.arraycopy(payload, 0, frame, 3, payload.size)
                seq = (seq + 1) and 0xFFFF
                // Coda piena (rete lenta): via il pacchetto più vecchio, conta il presente.
                if (!outgoing.offerLast(frame)) {
                    outgoing.pollFirst()
                    outgoing.offerLast(frame)
                    statDroppedOut++
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Registrazione interrotta: ${e.javaClass.simpleName}")
        } finally {
            runCatching { record.stop() }
            effects.forEach { runCatching { it.release() } }
            record.release()
        }
        return seq to produced
    }

    private fun sendLoop() {
        while (running) {
            val frame = outgoing.pollFirst(200, TimeUnit.MILLISECONDS) ?: continue
            if (send(frame)) statSent++ else { statSendFail++; Thread.sleep(50) }
            logStats()
        }
    }

    private fun playLoop() {
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                // Cuscinetto hardware ~160 ms: assorbe i rallentamenti del thread (GC, CPU) senza
                // far "scattare" l'uscita audio.
                .setBufferSizeInBytes(maxOf(minBuf, frameSamples * 2 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return
        val silence = ShortArray(frameSamples)
        var buffering = true
        var lastFrame: ShortArray? = null   // ultimo frame vero, per mascherare i vuoti
        var conceal = 0                      // vuoti mascherati di fila
        try {
            track.play()
            while (running) {
                val item: ShortArray? = synchronized(incomingLock) {
                    if (buffering && incoming.size >= START_FRAMES) buffering = false
                    if (buffering) null else incoming.pollFirst().also { if (it != null) trimDelay() }
                }
                val out: ShortArray = when {
                    // Audio vero (dopo un vuoto mascherato entra con una breve dissolvenza).
                    item != null && item.isNotEmpty() -> {
                        if (conceal > 0) fadeIn(item, (1f - conceal.toFloat() / CONCEAL_FRAMES).coerceAtLeast(0f))
                        lastFrame = item; conceal = 0; item
                    }
                    // Vuoto segnalato (pacchetto perso) in mezzo al parlato: si maschera, poi
                    // continua l'audio che segue (nessun riavvio del buffer).
                    item != null -> { statUnderrun++; concealment(lastFrame, ++conceal) }
                    // In attesa della scorta iniziale.
                    buffering -> silence
                    // Coda vuota (pacchetti in ritardo): si maschera per ~200 ms...
                    conceal < CONCEAL_FRAMES && lastFrame != null -> { statUnderrun++; concealment(lastFrame, ++conceal) }
                    // ...poi silenzio e si riaspetta un minimo di scorta, per non andare a scatti.
                    else -> { buffering = true; conceal = 0; lastFrame = null; silence }
                }
                // write() è bloccante: scandisce il tempo reale.
                track.write(out, 0, out.size)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Riproduzione interrotta: ${e.javaClass.simpleName}")
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    /**
     * Copia via via più attenuata dell'ultimo frame: riempie un vuoto (pacchetto perso o in ritardo)
     * senza il "clic" del silenzio netto, sfumando verso zero se il vuoto dura più frame.
     */
    private fun concealment(last: ShortArray?, step: Int): ShortArray =
        concealFrame(last, step, CONCEAL_FRAMES) ?: ShortArray(frameSamples)

    /**
     * Gli orologi dei due telefoni non vanno mai esattamente alla stessa velocità: chi registra un
     * filo più veloce di chi riproduce fa crescere la coda, e con lei il ritardo. Oltre una soglia si
     * salta un pacchetto, di preferenza una pausa (non si sente); se il ritardo è già alto, anche voce.
     * Va chiamata con [incomingLock] in mano.
     */
    private fun trimDelay() {
        val next = incoming.peekFirst() ?: return
        val skip = incoming.size > HIGH_PLAY_QUEUE || (incoming.size > TARGET_PLAY_QUEUE && isQuiet(next))
        if (skip) { incoming.removeFirst(); statDroppedIn++ }
    }

    private fun logStats() {
        if (!com.example.tuio.BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        if (now - lastStatAt < 5_000) return
        lastStatAt = now
        val queued = synchronized(incomingLock) { incoming.size }
        Log.d(TAG, "inviati=$statSent falliti=$statSendFail scartatiOut=$statDroppedOut ricevuti=$statRecv " +
            "scartatiIn=$statDroppedIn vuoti=$statUnderrun codaIn=$queued codaOut=${outgoing.size}")
    }

    companion object {
        private const val TAG = "CallAudio"
        /** Dimensione massima di un pacchetto ricevuto (numero di sequenza + voce codificata). */
        private const val MAX_PACKET = 4_000
        /** Anticipo massimo tollerato sul tempo reale. */
        private const val MAX_AHEAD_NS = 200_000_000L
        private const val MAX_MIC_RESTARTS = 5
        /** Pacchetti in attesa di invio al massimo (~1 s). */
        private const val MAX_SEND_QUEUE = 25
        /** Scorta minima prima di riprodurre (~120 ms). */
        private const val START_FRAMES = 3
        /** Ritardo massimo accumulato nella riproduzione (~720 ms). */
        private const val MAX_PLAY_QUEUE = 18
        /** Oltre ~280 ms di scorta si saltano le pause... */
        private const val TARGET_PLAY_QUEUE = 7
        /** ...oltre ~480 ms anche la voce. */
        private const val HIGH_PLAY_QUEUE = 12
        /** Quanti frame mascherare al massimo prima di arrendersi al silenzio (~200 ms). */
        private const val CONCEAL_FRAMES = 5
        /** Vuoti consecutivi da riempire al massimo per un salto di sequenza (~400 ms). */
        private const val MAX_GAP_FILL = 10
        /** Segnaposto di "vuoto" nella coda di riproduzione (frame perso, da mascherare). */
        private val GAP = ShortArray(0)
        /** Livello medio sotto cui un pacchetto è "pausa" (circa -40 dBFS). */
        private const val QUIET_LEVEL = 330

        /**
         * Frame di mascheramento numero [step] (1, 2, ...) ricavato dall'ultimo frame vero:
         * - copie alternate rovesciate/dritte, così ogni giunzione è continua (la fine di una
         *   copia è uguale all'inizio della successiva): niente "clic";
         * - volume che scende in modo continuo dentro il frame, fino a zero dopo [max] frame.
         * null = vuoto troppo lungo, silenzio.
         */
        internal fun concealFrame(last: ShortArray?, step: Int, max: Int): ShortArray? {
            if (last == null || last.isEmpty() || step < 1 || step > max) return null
            val n = last.size
            val g0 = 1f - (step - 1).toFloat() / max
            val g1 = 1f - step.toFloat() / max
            val reversed = step % 2 == 1
            return ShortArray(n) { i ->
                val src = if (reversed) last[n - 1 - i] else last[i]
                val g = g0 + (g1 - g0) * i / n
                (src * g).toInt().toShort()
            }
        }

        /**
         * Breve dissolvenza in entrata (~5 ms) sul primo frame vero dopo un vuoto mascherato, dal
         * volume [from] a cui era arrivato il mascheramento (0 = dal silenzio) fino al pieno.
         */
        internal fun fadeIn(pcm: ShortArray, from: Float) {
            val len = minOf(FADE_IN_SAMPLES, pcm.size)
            for (i in 0 until len) {
                val g = from + (1f - from) * i / len
                pcm[i] = (pcm[i] * g).toInt().toShort()
            }
        }

        private const val FADE_IN_SAMPLES = 40

        /** Pacchetto quasi silenzioso (media dei valori assoluti). */
        internal fun isQuiet(pcm: ShortArray): Boolean {
            if (pcm.isEmpty()) return true
            var sum = 0L
            for (s in pcm) sum += kotlin.math.abs(s.toInt())
            return sum / pcm.size < QUIET_LEVEL
        }

        // ------------------------------------------------ G.711 μ-law
        private const val BIAS = 0x84
        private const val CLIP = 32635

        fun ulawEncode(sample: Short): Byte {
            var s = sample.toInt()
            val sign = if (s < 0) 0x80 else 0
            if (s < 0) s = -s
            if (s > CLIP) s = CLIP
            s += BIAS
            var exponent = 7
            var mask = 0x4000
            while (exponent > 0 && (s and mask) == 0) { exponent--; mask = mask shr 1 }
            val mantissa = (s shr (exponent + 3)) and 0x0F
            return (sign or (exponent shl 4) or mantissa).inv().toByte()
        }

        fun ulawDecode(b: Byte): Short {
            val u = b.toInt().inv() and 0xFF
            val sign = u and 0x80
            val exponent = (u shr 4) and 0x07
            val mantissa = u and 0x0F
            val magnitude = ((mantissa shl 3) + BIAS) shl exponent
            val sample = magnitude - BIAS
            return (if (sign != 0) -sample else sample).toShort()
        }
    }
}
