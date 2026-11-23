package com.example.tuio.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgesTest {
    @Test
    fun parsesPastedBridges() {
        val text = """
            Bridge obfs4 1.2.3.4:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abc iat-mode=0
            webtunnel [2001:db8::1]:443 0123456789ABCDEF0123456789ABCDEF01234567 url=https://example.com/x ver=0.0.1
            5.6.7.8:9001 0123456789ABCDEF0123456789ABCDEF01234567

            ciao come stai
            obfs4 1.2.3.4:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abc iat-mode=0
        """.trimIndent()
        val lines = Bridges.parse(text)
        assertEquals(3, lines.size) // testo libero scartato, doppione tolto, "Bridge " tolto
        assertEquals("obfs4", Bridges.transportOf(lines[0]))
        assertEquals("webtunnel", Bridges.transportOf(lines[1]))
        assertNull(Bridges.transportOf(lines[2])) // bridge semplice: nessun trasporto
    }

    @Test
    fun rejectsInjectedTorOptions() {
        // Un a capo nascosto o caratteri di controllo non devono poter aggiungere opzioni a torrc.
        val lines = Bridges.parse("obfs4 1.2.3.4:443 FP cert=x\u0000\nSocksPort 0.0.0.0:9050\nControlPort 9051")
        assertEquals(0, lines.size)
    }
}
