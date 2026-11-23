package com.example.tuio.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Il registro errori non deve MAI contenere testi delle eccezioni (potrebbero contenere dati). */
class CrashLogTest {
    @Test
    fun reportHasNoExceptionMessages() {
        val secret = "messaggio segreto per Bea +39 333 1234567"
        val error = IllegalStateException(secret, RuntimeException("chiave=abc123 $secret"))
        val text = CrashLog.report("main", error, 0L)
        assertFalse(text.contains(secret))
        assertFalse(text.contains("abc123"))
        assertTrue(text.contains("java.lang.IllegalStateException"))
        assertTrue(text.contains("Caused by: java.lang.RuntimeException"))
        assertTrue(text.contains("CrashLogTest.reportHasNoExceptionMessages"))
    }

    @Test
    fun threadNamesAreSanitized() {
        assertEquals("main", CrashLog.safeThread("main"))
        assertEquals("DefaultDispatcher-worker-#", CrashLog.safeThread("DefaultDispatcher-worker-12"))
        assertEquals("other", CrashLog.safeThread("download foto_di_Bea@casa.jpg"))
    }
}
