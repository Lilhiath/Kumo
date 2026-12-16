package app.kumo.desktop

import java.io.File

/** Per-user data folder, in the usual place for each system. */
object AppDirs {
    val data: File by lazy {
        val os = System.getProperty("os.name").lowercase()
        val home = System.getProperty("user.home")
        when {
            os.startsWith("windows") -> File(System.getenv("APPDATA") ?: "$home\\AppData\\Roaming", "Kumo")
            os.contains("mac") -> File(home, "Library/Application Support/Kumo")
            else -> File(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share", "kumo")
        }.apply { mkdirs() }
    }
}
