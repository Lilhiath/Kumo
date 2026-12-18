import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Temporary folders for tests, deleted with their contents when the test JVM exits
 * (File.deleteOnExit only removes empty folders, so test data used to pile up in %TEMP%).
 * Databases still open are closed first: Windows doesn't delete an open file.
 */
object TestDirs {
    private val dirs = ConcurrentLinkedQueue<File>()
    private val open = ConcurrentLinkedQueue<AutoCloseable>()

    /** Prefixes used by these tests: leftovers of earlier runs (a file still locked at exit) are removed. */
    private val PREFIX = Regex("""kumo-(account|appdirs|vault|files|group|peer|photo|profile|att|bridges|interop|reach|rt|tor)\d+""")

    init {
        val hourAgo = System.currentTimeMillis() - 3_600_000
        File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.isDirectory && PREFIX.matches(f.name) && f.lastModified() < hourAgo }
            ?.forEach { runCatching { it.deleteRecursively() } }
        Runtime.getRuntime().addShutdownHook(Thread {
            open.forEach { runCatching { it.close() } }
            dirs.forEach { runCatching { it.deleteRecursively() } }
        })
    }

    fun create(prefix: String): File = Files.createTempDirectory(prefix).toFile().also(dirs::add)

    fun <T : AutoCloseable> closeAtExit(c: T): T = c.also(open::add)
}
