package com.example.tuio

import com.example.tuio.ui.contacts.cropAxis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Profile photo crop: panning must never crash the app. */
class AvatarCropTest {

    @Test
    fun smallImageExactlyFillingCircleDoesNotCrash() {
        // Small photo scaled up to fill the circle: by rounding its length may end up just
        // slightly shorter than the circle (before: coerceIn with inverted bounds → crash).
        val d = 928.8f
        for (side in listOf(48, 64, 37, 101, 3)) {
            val scale = d / side
            val len = side * scale
            listOf(-5000f, 0f, 75.6f, 5000f).forEach { o ->
                val x = cropAxis(o, 540f, d, len)
                assertTrue(x.isFinite())
            }
        }
    }

    @Test
    fun imageShorterThanCircleStaysCentered() {
        val x = cropAxis(o = 999f, c = 500f, d = 400f, len = 399.99f)
        assertEquals(500f - 399.99f / 2, x, 0.01f)
    }

    @Test
    fun largeImageIsClampedToCoverTheCircle() {
        // Circle from 300 to 700; image 1000 wide: the left edge lies between -300 and 300.
        assertEquals(300f, cropAxis(800f, 500f, 400f, 1000f), 0f)
        assertEquals(-300f, cropAxis(-900f, 500f, 400f, 1000f), 0f)
        assertEquals(10f, cropAxis(10f, 500f, 400f, 1000f), 0f)
    }
}
