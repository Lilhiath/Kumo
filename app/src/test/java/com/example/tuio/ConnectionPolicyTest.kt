package com.example.tuio

import com.example.tuio.data.TuIoRepository
import com.example.tuio.net.ConnectionManager
import com.example.tuio.ui.settings.noEmoji
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regole di connessione e limiti: logica pura, senza rete né database. */
class ConnectionPolicyTest {

    @Test
    fun retryIsFastAtFirstThenBacksOff() {
        assertEquals(15_000L, ConnectionManager.retryDelay(1))
        // I primi minuti: si riprova spesso (il contatto potrebbe tornare a momenti).
        for (n in 2..6) assertEquals(30_000L, ConnectionManager.retryDelay(n))
        // Poi sempre meno spesso, per la batteria.
        assertEquals(60_000L, ConnectionManager.retryDelay(7))
        assertEquals(120_000L, ConnectionManager.retryDelay(8))
        // Mai più di 15 minuti, anche dopo moltissimi tentativi.
        assertEquals(15 * 60_000L, ConnectionManager.retryDelay(50))
        for (n in 1..100) assertTrue(ConnectionManager.retryDelay(n) <= 15 * 60_000L)
        for (n in 1..99) assertTrue(ConnectionManager.retryDelay(n + 1) >= ConnectionManager.retryDelay(n))
    }

    @Test
    fun longestTextFitsInOneEncryptedFrame() {
        // Caso peggiore: ogni carattere scritto da JSON come \\uXXXX (6 byte), più id, risposta,
        // timer e nomi dei campi (abbondanti 400 byte). Il frame ne ha 65535, meno il tag di
        // cifratura (16) e il byte del tipo.
        val worst = TuIoRepository.MAX_TEXT_CHARS * 6 + 400
        assertTrue(worst <= 65_535 - 16 - 1)
    }

    @Test
    fun settingsTitlesLoseLeadingEmoji() {
        assertEquals("App lock", "🔒 App lock".noEmoji())
        assertEquals("Read receipts", "✓✓ Read receipts".noEmoji())
        assertEquals("Plain title", "Plain title".noEmoji())
        assertEquals("🔒", "🔒".noEmoji()) // solo emoji: resta com'è
    }
}
