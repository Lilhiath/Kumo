package app.kumo.desktop

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption

/**
 * One Kumo per data folder, and the hand-over with the installer.
 *
 * The running Kumo holds a lock on [LOCK] in the data folder (released by the system when the
 * process ends, even after a crash). A second start finds it taken, leaves a [SHOW] request and
 * exits: the running one comes to the front. Two processes on the same database and Tor folder
 * would step on each other.
 *
 * Updates (Windows installer, packaging/windows): before replacing the files the installer leaves
 * a [QUIT] request and waits for the lock to be released. Kumo then writes [RELAUNCH] and quits
 * normally (Tor stopped, database closed). After the files are in place the installer starts
 * `Kumo.exe --after-update`, which runs only if [RELAUNCH] is there and fresh, so a Kumo that
 * wasn't open stays closed.
 *
 * Requests are empty files: whoever can write in the data folder is already this user.
 */
object Instance {
    const val LOCK = "instance.lock"
    const val SHOW = "show-request"
    const val QUIT = "quit-for-update"
    const val RELAUNCH = "relaunch-after-update"
    const val AFTER_UPDATE_ARG = "--after-update"
    private const val RELAUNCH_MAX_AGE_MS = 10 * 60_000L
    private const val POLL_MS = 500L

    // Kept for the life of the process: the lock goes with them.
    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    // Kept until read: a request that comes before the window is up isn't lost.
    private val _showRequests = Channel<Unit>(Channel.CONFLATED)
    /** Kumo was started again: bring the window up. One collector. */
    val showRequests: Flow<Unit> = _showRequests.receiveAsFlow()

    private val _quitRequests = Channel<Unit>(Channel.CONFLATED)
    /** The installer is about to replace Kumo's files: quit (the marker is already written). One collector. */
    val quitRequests: Flow<Unit> = _quitRequests.receiveAsFlow()

    /**
     * true = this process is the Kumo of [dataDir] and goes on; false = it must exit (another one is
     * running and was asked to show itself, or an `--after-update` start with nothing to reopen).
     */
    fun start(dataDir: File, args: Array<String>): Boolean {
        val relaunch = File(dataDir, RELAUNCH)
        if (AFTER_UPDATE_ARG in args) {
            val fresh = relaunch.isFile && System.currentTimeMillis() - relaunch.lastModified() in 0..RELAUNCH_MAX_AGE_MS
            if (!fresh) return false
        }
        if (!acquire(dataDir)) {
            runCatching { File(dataDir, SHOW).createNewFile() }
            return false
        }
        // Normal start or reopened after an update: an old marker must not reopen Kumo later.
        relaunch.delete()
        File(dataDir, QUIT).delete()
        File(dataDir, SHOW).delete()
        watch(dataDir)
        return true
    }

    /** Takes the lock of [dataDir]; false if another process holds it. */
    internal fun acquire(dataDir: File): Boolean {
        dataDir.mkdirs()
        val ch = runCatching {
            FileChannel.open(File(dataDir, LOCK).toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        }.getOrElse { return true } // A folder where no lock can be made (read-only): don't block the start.
        val l = runCatching { ch.tryLock() }.getOrNull()
        if (l == null) {
            runCatching { ch.close() }
            return false
        }
        channel = ch
        lock = l
        return true
    }

    /** Releases the lock (tests). */
    internal fun release() {
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        lock = null
        channel = null
    }

    private fun watch(dataDir: File) {
        Thread({
            val show = File(dataDir, SHOW)
            val quit = File(dataDir, QUIT)
            while (true) {
                if (show.exists()) {
                    show.delete()
                    _showRequests.trySend(Unit)
                }
                if (quit.exists()) {
                    quit.delete()
                    runCatching { File(dataDir, RELAUNCH).writeText("") }
                    _quitRequests.trySend(Unit)
                }
                try { Thread.sleep(POLL_MS) } catch (_: InterruptedException) { return@Thread }
            }
        }, "kumo-instance").apply { isDaemon = true; start() }
    }
}
