package app.kumo.desktop

import java.io.File

/**
 * Where Kumo keeps its data.
 *
 * Portable mode (e.g. a work PC without admin rights, or a USB stick): if a folder named
 * [PORTABLE_DIR] sits next to the app (next to Kumo.exe in the portable ZIP), everything goes there
 * and nothing is written in the user profile; the master key is then protected by a passphrase
 * instead of the OS key store, so the folder works on any computer. KUMO_DATA_DIR forces a folder
 * (development: portable mode with `gradlew run`).
 *
 * Otherwise: the per-user data folder, in the usual place for each system.
 */
object AppDirs {
    const val PORTABLE_DIR = "KumoData"

    private val portableDir: File? by lazy {
        System.getenv("KUMO_DATA_DIR")?.takeIf { it.isNotBlank() }?.let { return@lazy File(it).apply { mkdirs() } }
        // Set by the native launcher (jpackage): path of Kumo.exe / Kumo.app / bin/Kumo.
        val launcher = System.getProperty("jpackage.app-path")?.let(::File) ?: return@lazy null
        // Windows: Kumo\Kumo.exe; macOS: Kumo.app/Contents/MacOS/Kumo (KumoData next to Kumo.app).
        generateSequence(launcher.parentFile) { it.parentFile }.take(4)
            .map { File(it, PORTABLE_DIR) }.firstOrNull { it.isDirectory }
    }

    /** Data travel with the app (passphrase instead of the OS key store). */
    val portable: Boolean get() = portableDir != null

    val data: File by lazy {
        portableDir?.apply { ownerOnly() } ?: run {
            val os = System.getProperty("os.name").lowercase()
            val home = System.getProperty("user.home")
            when {
                os.startsWith("windows") -> File(System.getenv("APPDATA") ?: "$home\\AppData\\Roaming", "Kumo")
                os.contains("mac") -> File(home, "Library/Application Support/Kumo")
                else -> File(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share", "kumo")
            }.apply { mkdirs(); ownerOnly() }
        }
    }

    /**
     * Linux/macOS: only the owner can enter the data folder (a umask of 002, Ubuntu's default, left
     * it group-readable). Its contents are encrypted anyway; this also hides names and sizes.
     * No-op where POSIX permissions don't exist (Windows, FAT USB sticks).
     */
    internal fun File.ownerOnly() {
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
    }
}
