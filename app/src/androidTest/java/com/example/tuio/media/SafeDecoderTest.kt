package com.example.tuio.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * Images (chats, groups, contact photos, gallery) ALL go through the isolated decoding process: if
 * that process does not start, no image is shown. This test really checks it.
 * (In the 1.11 development build the process crashed at startup because the app initialized the vault in it.)
 */
@RunWith(AndroidJUnit4::class)
class SafeDecoderTest {
    @Test
    fun isolatedProcessDecodesAnImage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val src = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val png = ByteArrayOutputStream().also { src.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        // Off the main thread, as in the app.
        var result: Bitmap? = null
        val t = Thread { result = SafeDecoder.decodeBitmap(context, png, 64) }
        t.start(); t.join(15_000)
        assertNotNull("Il processo isolato non ha decodificato l'immagine", result)
        assertEquals(40, result!!.width)
        assertEquals(Color.RED, result!!.getPixel(5, 5))
    }
}
