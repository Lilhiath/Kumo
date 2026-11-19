package com.example.tuio

import com.example.tuio.data.Sanitize
import com.example.tuio.data.storageKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class SanitizeTest {

    @Test
    fun `solo UUID canonici sono id validi`() {
        assertTrue(Sanitize.isValidId(UUID.randomUUID().toString()))
        assertFalse(Sanitize.isValidId("../../shared_prefs/tuio_vault"))
        assertFalse(Sanitize.isValidId("abc"))
        assertFalse(Sanitize.isValidId(UUID.randomUUID().toString().uppercase()))
    }

    @Test
    fun `i file in arrivo non possono sovrascrivere quelli di altri`() {
        val id = UUID.randomUUID().toString()
        assertNotEquals(storageKey(id, 1, outgoing = true), storageKey(id, 1, outgoing = false))
        assertNotEquals(storageKey(id, 1, outgoing = false), storageKey(id, 2, outgoing = false))
    }

    @Test
    fun `nomi ripuliti da caratteri invisibili e override di direzione`() {
        // "foto‮gnp.exe" verrebbe mostrato come "fotoexe.png"
        assertEquals("fotognp.exe", Sanitize.displayText("foto‮gnp.exe", 40))
        assertEquals("Mario Rossi", Sanitize.displayText("  Mario\n\tRossi​ ", 40))
    }

    @Test
    fun `nomi file senza percorsi`() {
        assertEquals("_etc_passwd", Sanitize.fileName("/etc/passwd"))
        assertEquals("file", Sanitize.fileName(".."))
        assertEquals("bashrc", Sanitize.fileName(".bashrc"))
    }

    @Test
    fun `indirizzi diretti - solo IP letterali e porte valide`() {
        assertEquals("192.168.1.10:40000", Sanitize.directEndpoint("192.168.1.10:40000"))
        assertEquals("[2001:db8::1]:40000", Sanitize.directEndpoint("[2001:db8::1]:40000"))
        assertNull(Sanitize.directEndpoint("example.com:40000"))   // nome host: niente DNS fuori da Tor
        assertNull(Sanitize.directEndpoint("127.0.0.1:40000"))     // loopback
        assertNull(Sanitize.directEndpoint("192.168.1.10:22"))     // porta privilegiata
        assertNull(Sanitize.directEndpoint("224.0.0.1:40000"))     // multicast
        assertNull(Sanitize.directEndpoint("999.1.1.1:40000"))
    }
}
