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
        val started = System.currentTimeMillis()
        val p = installerScript()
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
        val p = installerScript()
        p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        assertFalse(File(data, Instance.QUIT).exists())
    }

    /**
     * A Kumo that can't be asked to quit (before 0.1.3: no lock) still running from the installed
     * folder is ended, so Windows doesn't stop the update with "files in use"; the same program
     * running from elsewhere (a portable Kumo, anything else) is left alone. A copy of ping.exe
     * named Kumo.exe stands in for it.
     */
    @Test fun installerScriptEndsAnOldKumoOnlyInTheInstalledFolder() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val ping = File(System.getenv("SystemRoot"), "System32\\PING.EXE")
        val installed = File(root, "installed").apply { mkdirs() }
        val elsewhere = File(root, "portable").apply { mkdirs() }
        val old = File(installed, "Kumo.exe").also { ping.copyTo(it) }
        val portable = File(elsewhere, "Kumo.exe").also { ping.copyTo(it) }
        val a = ProcessBuilder(old.absolutePath, "-n", "120", "127.0.0.1").redirectErrorStream(true).start()
        val b = ProcessBuilder(portable.absolutePath, "-n", "120", "127.0.0.1").redirectErrorStream(true).start()
        try {
            Thread.sleep(500)
            val p = installerScript(installed.absolutePath)
            val out = p.inputStream.bufferedReader().readText()
            assertTrue("script timed out", p.waitFor(40, TimeUnit.SECONDS))
            assertEquals(out, 0, p.exitValue())
            assertTrue("the installed one is ended", a.waitFor(5, TimeUnit.SECONDS))
            assertTrue("the other one keeps running", b.isAlive)
        } finally {
            a.destroyForcibly(); b.destroyForcibly()
            a.waitFor(5, TimeUnit.SECONDS); b.waitFor(5, TimeUnit.SECONDS)
        }
    }

    /**
     * The script as the MSI runs it (one line), with this test's data folder and install folders,
     * never the real ones (the real Uninstall entries would point at the user's Kumo).
     */
    private fun installerScript(installDirs: String = File(root, "no-install").absolutePath): Process {
        val script = File("packaging/windows/close-kumo.ps1").readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }.joinToString(" ")
        val powershell = File(System.getenv("SystemRoot"), "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
        return ProcessBuilder(powershell.absolutePath, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script)
            .redirectErrorStream(true)
            .apply { environment()["APPDATA"] = root.absolutePath; environment()["KUMO_INSTALL_DIRS"] = installDirs }
            .start()
    }
}
