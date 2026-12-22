package app.kumo.desktop.call

import app.kumo.desktop.t
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine

/**
 * Whether Windows lets Kumo use the microphone. Many computers ship with microphone access off
 * (Settings > Privacy & security > Microphone): the line then opens but records only silence.
 * Kumo doesn't change the system's privacy settings itself; it says which switch is off and opens
 * that page of Settings.
 */
object MicAccess {
    enum class Block {
        /** "Microphone access" off for every app on this computer (an administrator's switch). */
        DEVICE,
        /** "Microphone access" off for this user. */
        USER,
        /** "Let desktop apps access your microphone" off. */
        DESKTOP_APPS,
    }

    private val windows = System.getProperty("os.name").startsWith("Windows")
    /** Windows' settings pages can be opened (other systems: no button). */
    val available: Boolean get() = windows
    /** The first switch that blocks the microphone, null if none does (or not on Windows). */
    fun block(): Block? = blockOf("microphone")

    /** The same for another device of Windows' privacy settings ("webcam" for the camera). */
    internal fun blockOf(capability: String): Block? {
        if (!windows) return null
        val store = "SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\$capability"
        return when {
            value("HKLM\\$store") == "Deny" -> Block.DEVICE
            value("HKCU\\$store") == "Deny" -> Block.USER
            value("HKCU\\$store\\NonPackaged") == "Deny" -> Block.DESKTOP_APPS
            else -> null
        }
    }

    /** What is off and who can change it. */
    fun describe(b: Block): String = when (b) {
        Block.DEVICE -> t("Il microfono è disattivato in Windows per tutto il computer: può riattivarlo solo un amministratore.")
        Block.USER -> t("L'accesso al microfono è disattivato in Windows: l'altra persona non ti sente.")
        Block.DESKTOP_APPS -> t("Windows non lascia usare il microfono alle app desktop: l'altra persona non ti sente.")
    }

    /** The microphone page of Windows Settings (nothing elsewhere). */
    fun openSettings(): Boolean = windows && open("ms-settings:privacy-microphone")

    /** Windows' sound settings: input device, its volume, a muted or disabled microphone. */
    fun openSoundSettings(): Boolean = windows && open("ms-settings:sound")

    internal fun open(uri: String) = runCatching {
        // explorer.exe from the Windows folder, not whatever "explorer" the PATH finds first.
        val explorer = java.io.File(System.getenv("SystemRoot") ?: "C:\\Windows", "explorer.exe")
        ProcessBuilder(explorer.absolutePath, uri).start()
        true
    }.getOrDefault(false)

    /** "Value" of a ConsentStore key through reg.exe (read only), null if missing. */
    private fun value(key: String): String? = runCatching {
        val reg = java.io.File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\reg.exe")
        val p = ProcessBuilder(reg.absolutePath, "query", key, "/v", "Value").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(5, TimeUnit.SECONDS) || p.exitValue() != 0) return@runCatching null
        parse(out)
    }.getOrNull()

    /** The data of the "Value" line in reg.exe's output. */
    internal fun parse(regOutput: String): String? = regOutput.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("Value ") && "REG_SZ" in it }
        ?.substringAfter("REG_SZ")?.trim()

    /**
     * The microphone test of Settings: the level of the input, nothing kept or sent. [onLevel]
     * gets 0..1 about 20 times a second until [stop]; [opened] false = no microphone could be opened.
     */
    class Test(private val onLevel: (Float) -> Unit) {
        @Volatile private var running = true
        @Volatile private var line: TargetDataLine? = null
        @Volatile var opened: Boolean? = null
            private set
        /** Loudest sample so far: 0 after a while = Windows gives only silence. */
        @Volatile var peak = 0
            private set

        fun start() = Thread({
            val format = AudioFormat(48_000f, 16, 1, true, false)
            val l = runCatching { AudioSystem.getTargetDataLine(format).apply { open(format, 9_600); start() } }.getOrNull()
            opened = l != null
            if (l == null) return@Thread
            line = l
            val buf = ByteArray(4_800)
            try {
                while (running) {
                    val n = l.read(buf, 0, buf.size)
                    if (n <= 0) break
                    var max = 0
                    var i = 0
                    while (i + 1 < n) {
                        val s = kotlin.math.abs(((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt())
                        if (s > max) max = s
                        i += 2
                    }
                    if (max > peak) peak = max
                    // Square root: a normal voice fills a good part of the bar.
                    onLevel(kotlin.math.sqrt(max / 32_768f).coerceIn(0f, 1f))
                }
            } catch (_: Exception) {
            } finally {
                runCatching { l.stop(); l.close() }
            }
        }, "kumo-mic-test").apply { isDaemon = true; start() }

        fun stop() {
            running = false
            line?.let { runCatching { it.stop(); it.close() } }
        }
    }
}
