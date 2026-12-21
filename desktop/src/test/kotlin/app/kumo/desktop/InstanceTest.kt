package app.kumo.desktop

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class InstanceTest {
    private val root = Files.createTempDirectory("kumo-instance").toFile()
    private val data = File(root, "Kumo").apply { mkdirs() }

    @After fun cleanup() {
        Instance.release()
        root.deleteRecursively()
    }

    @Test fun secondStartFindsTheLockAndAsksToShow() {
        assertTrue(Instance.start(data, emptyArray()))
        // Same folder again (here the same JVM; another process gets the same answer from the system).
        assertFalse(Instance.start(data, emptyArray()))
        assertTrue(File(data, Instance.SHOW).exists())
        runBlocking { withTimeout(5_000) { Instance.showRequests.first() } }
    }

    @Test fun afterUpdateStartsOnlyWithAFreshMarker() {
        assertFalse(Instance.start(data, arrayOf(Instance.AFTER_UPDATE_ARG)))
        File(data, Instance.RELAUNCH).writeText("")
        File(data, Instance.RELAUNCH).setLastModified(System.currentTimeMillis() - 11 * 60_000L)
        assertFalse(Instance.start(data, arrayOf(Instance.AFTER_UPDATE_ARG)))
        File(data, Instance.RELAUNCH).setLastModified(System.currentTimeMillis())
        assertTrue(Instance.start(data, arrayOf(Instance.AFTER_UPDATE_ARG)))
        assertFalse("used once", File(data, Instance.RELAUNCH).exists())
    }

    @Test fun normalStartForgetsAnOldMarker() {
        File(data, Instance.RELAUNCH).writeText("")
        assertTrue(Instance.start(data, emptyArray()))
        assertFalse(File(data, Instance.RELAUNCH).exists())
    }

    /**
     * The installer's script (packaging/windows/close-kumo.ps1, joined into one line as the build
     * does) against a real Kumo lock: it asks to quit, Kumo writes the marker and releases the
     * lock, the script returns at once.
     */
    @Test fun installerScriptClosesKumoAndWaitsForTheLock() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assertTrue(Instance.start(data, emptyArray()))
        val quitter = Thread {
            runBlocking { withTimeout(20_000) { Instance.quitRequests.first() } }
            Thread.sleep(1_000) // Tor and the window closing
            Instance.release()
        }.apply { start() }
        val script = File("packaging/windows/close-kumo.ps1").readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }.joinToString(" ")
        val powershell = File(System.getenv("SystemRoot"), "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
        val started = System.currentTimeMillis()
        val p = ProcessBuilder(powershell.absolutePath, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script)
            .redirectErrorStream(true).apply { environment()["APPDATA"] = root.absolutePath }.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue("script timed out", p.waitFor(40, TimeUnit.SECONDS))
        assertEquals(out, 0, p.exitValue())
        val took = System.currentTimeMillis() - started
        quitter.join(5_000)
        assertTrue("marker for the reopening", File(data, Instance.RELAUNCH).exists())
        assertTrue("returned when the lock was released, not at its time limit ($took ms)", took < 15_000)
    }

    @Test fun installerScriptDoesNothingWithoutKumo() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val script = File("packaging/windows/close-kumo.ps1").readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }.joinToString(" ")
        val powershell = File(System.getenv("SystemRoot"), "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
        val p = ProcessBuilder(powershell.absolutePath, "-NoProfile", "-NonInteractive", "-Command", script)
            .redirectErrorStream(true).apply { environment()["APPDATA"] = root.absolutePath }.start()
        p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        assertFalse(File(data, Instance.QUIT).exists())
    }
}
