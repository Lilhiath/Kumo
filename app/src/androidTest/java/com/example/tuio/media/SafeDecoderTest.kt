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
 * Le immagini (chat, gruppi, foto dei contatti, galleria) passano TUTTE dal processo isolato di
 * decodifica: se quel processo non parte, nessuna immagine si vede. Questo test lo verifica davvero.
 * (Nella 1.11 di sviluppo il processo si chiudeva all'avvio perché l'app ci inizializzava la cassaforte.)
 */
@RunWith(AndroidJUnit4::class)
class SafeDecoderTest {
    @Test
    fun isolatedProcessDecodesAnImage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val src = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val png = ByteArrayOutputStream().also { src.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        // Fuori dal thread principale, come nell'app.
        var result: Bitmap? = null
        val t = Thread { result = SafeDecoder.decodeBitmap(context, png, 64) }
        t.start(); t.join(15_000)
        assertNotNull("Il processo isolato non ha decodificato l'immagine", result)
        assertEquals(40, result!!.width)
        assertEquals(Color.RED, result!!.getPixel(5, 5))
    }
}
