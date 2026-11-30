package com.example.tuio

import com.example.tuio.data.TuIoRepository
import com.example.tuio.net.ConnectionManager
import com.example.tuio.ui.settings.noEmoji
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Connection rules and limits: pure logic, no network nor database. */
class ConnectionPolicyTest {

    @Test
    fun retryIsFastAtFirstThenBacksOff() {
        assertEquals(15_000L, ConnectionManager.retryDelay(1))
        // The first minutes: retry often (the contact might be back any moment).
        for (n in 2..6) assertEquals(30_000L, ConnectionManager.retryDelay(n))
        // Then less and less often, for the battery.
        assertEquals(60_000L, ConnectionManager.retryDelay(7))
        assertEquals(120_000L, ConnectionManager.retryDelay(8))
        // Never more than 15 minutes, even after very many attempts.
        assertEquals(15 * 60_000L, ConnectionManager.retryDelay(50))
        for (n in 1..100) assertTrue(ConnectionManager.retryDelay(n) <= 15 * 60_000L)
        for (n in 1..99) assertTrue(ConnectionManager.retryDelay(n + 1) >= ConnectionManager.retryDelay(n))
    }

    @Test
    fun longestTextFitsInOneEncryptedFrame() {
        // Worst case: every character written by JSON as \\uXXXX (6 bytes), plus id, reply,
        // timer and field names (a generous 400 bytes). The frame has 65535, minus the
        // encryption tag (16) and the type byte.
        val worst = TuIoRepository.MAX_TEXT_CHARS * 6 + 400
        assertTrue(worst <= 65_535 - 16 - 1)
    }

    @Test
    fun settingsTitlesLoseLeadingEmoji() {
        assertEquals("App lock", "🔒 App lock".noEmoji())
        assertEquals("Read receipts", "✓✓ Read receipts".noEmoji())
        assertEquals("Plain title", "Plain title".noEmoji())
        assertEquals("🔒", "🔒".noEmoji()) // emoji only: stays as is
    }
}
