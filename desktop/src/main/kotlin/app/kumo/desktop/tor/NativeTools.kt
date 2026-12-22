package app.kumo.desktop.tor

import java.io.File

/**
 * tor, its libraries and GeoIP files, and lyrebird, as shipped with the app (from the Tor Expert
 * Bundle, see extractTor in build.gradle.kts). They are run from the installation folder, never
 * copied to the data folder: nothing executable is ever written where Kumo keeps its data.
 */
object NativeTools {
    private val WINDOWS = System.getProperty("os.name").lowercase().startsWith("windows")

    /** Folder with the tools: the app's resources when installed or run with Gradle, else tests' kumo.native.dir. */
    fun dir(): File? = (System.getProperty("compose.application.resources.dir") ?: System.getProperty("kumo.native.dir"))
        ?.let(::File)?.takeIf { it.isDirectory }

    fun tor(): File? = dir()?.let { File(it, if (WINDOWS) "tor.exe" else "tor") }?.takeIf { it.isFile }

    fun lyrebird(): File? = dir()?.let { File(it, if (WINDOWS) "lyrebird.exe" else "lyrebird") }?.takeIf { it.isFile }

    /** The minimal FFmpeg that decodes videos, always run in the sandbox (see media/Sandbox.kt). */
    fun decoder(): File? = dir()?.let { File(it, if (WINDOWS) "ffmpeg.exe" else "ffmpeg") }?.takeIf { it.isFile }

    /** The decoder of the other side's video in a call, always run in the sandbox like [decoder]. */
    fun videoDecoder(): File? = dir()?.let { File(it, if (WINDOWS) "kumo-vdec.exe" else "kumo-vdec") }?.takeIf { it.isFile }

    /** This computer's camera in a call, captured and encoded (local data only, see tools/ffmpeg). */
    fun camera(): File? = dir()?.let { File(it, if (WINDOWS) "kumo-vcam.exe" else "kumo-vcam") }?.takeIf { it.isFile }

    fun geoip(): File? = dir()?.let { File(it, "geoip") }?.takeIf { it.isFile }
    fun geoip6(): File? = dir()?.let { File(it, "geoip6") }?.takeIf { it.isFile }

    /** Environment for running tor: on Linux its shared libraries are next to it. */
    fun configure(env: MutableMap<String, String>, torExe: File) {
        if (WINDOWS) return
        val libs = torExe.parentFile.absolutePath
        env["LD_LIBRARY_PATH"] = listOfNotNull(libs, env["LD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() }).joinToString(":")
    }
}
