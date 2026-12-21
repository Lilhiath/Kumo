package app.kumo.desktop.lock

import app.kumo.desktop.SecretVault
import java.io.File

/**
 * "Erase everything" of the anti-coercion PIN. The master key goes first: from that instant
 * every sealed file (identity, keys, database key, attachments' keys, linked phone) is unreadable
 * for good, even if a file can't be deleted right away. Then all files are deleted; what Windows
 * keeps open until Kumo exits is deleted when it quits, or at the next start (a marker says so).
 */
object Wipe {
    private const val MARKER = "wipe.pending"

    @Volatile var requested = false
        private set

    fun now(dataDir: File, vault: SecretVault) {
        requested = true
        runCatching { File(dataDir, MARKER).createNewFile() }
        runCatching { vault.destroy() }
        deleteAll(dataDir)
    }

    /** At start and when quitting: finishes an interrupted erase. */
    fun finishPending(dataDir: File) {
        val marker = File(dataDir, MARKER)
        if (!marker.exists()) return
        if (deleteAll(dataDir)) marker.delete()
    }

    /**
     * true = nothing is left (except the marker and the empty lock file of the running Kumo, which
     * Windows can't delete while it is held: see Instance).
     */
    private fun deleteAll(dir: File): Boolean {
        val keep = setOf(MARKER, app.kumo.desktop.Instance.LOCK)
        dir.listFiles()?.filter { it.name !in keep }?.forEach { runCatching { it.deleteRecursively() } }
        return dir.listFiles()?.all { it.name in keep } ?: true
    }
}
