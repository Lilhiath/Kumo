package com.example.tuio

import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.ui.chat.canOpenExternally
import com.example.tuio.ui.chat.canSave
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Timed and "once" messages: never saved to the phone, photos/videos never opened with other apps. */
class EphemeralExportTest {

    private fun file(mime: String, expireMs: Long? = null, viewOnce: Int = 0) = Message(
        id = 1, uuid = "u", contactId = 1, outgoing = false, kind = MessageKind.FILE, body = "f",
        fileMime = mime, fileSize = 10, transferred = 10, timestamp = 0, state = MessageState.RECEIVED,
        viewOnce = viewOnce, expireMs = expireMs,
    )

    @Test
    fun normalFilesCanBeSavedAndOpened() {
        assertTrue(canSave(file("image/jpeg")))
        assertTrue(canOpenExternally(file("image/jpeg")))
        assertTrue(canOpenExternally(file("application/pdf")))
    }

    @Test
    fun timedFilesAreNeverSaved() {
        assertFalse(canSave(file("image/jpeg", expireMs = 60_000)))
        assertFalse(canSave(file("application/pdf", expireMs = 60_000)))
    }

    @Test
    fun timedMediaStaysInsideKumoButDocumentsCanBeRead() {
        assertFalse(canOpenExternally(file("image/jpeg", expireMs = 60_000)))
        assertFalse(canOpenExternally(file("video/mp4", expireMs = 60_000)))
        assertTrue(canOpenExternally(file("application/pdf", expireMs = 60_000)))
    }

    @Test
    fun viewOnceIsNeverExported() {
        assertFalse(canSave(file("image/jpeg", viewOnce = 1)))
        assertFalse(canOpenExternally(file("image/jpeg", viewOnce = 1)))
    }
}
