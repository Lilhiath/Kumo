package com.example.tuio

import com.example.tuio.data.Locations
import com.example.tuio.data.Polls
import com.example.tuio.net.TorHttp
import com.example.tuio.ui.map.MapState
import com.example.tuio.ui.map.WebMercator
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LocationsTest {

    @Test
    fun encodeParseRoundTrip() {
        val body = Locations.encode(45.464204, 9.189982, "Duomo di Milano")!!
        val p = Locations.parse(body)!!
        assertEquals(45.4642, p.lat, 1e-5)
        assertEquals(9.18998, p.lon, 1e-5)
        assertEquals("Duomo di Milano", p.label)
        assertEquals("45.46420, 9.18998", p.coordinates)
    }

    @Test
    fun olderVersionsSeeReadableTextAndLink() {
        val body = Locations.encode(-33.856784, 151.215297, "Sydney Opera House")!!
        val lines = body.split('\n')
        assertTrue(lines[0].endsWith("📍 Sydney Opera House"))
        assertEquals("https://www.openstreetmap.org/?mlat=-33.85678&mlon=151.21530#map=17/-33.85678/151.21530", lines[1])
        assertEquals("📍 Sydney Opera House\n" + lines[1], Polls.plain(body))
    }

    @Test
    fun emptyLabelUsesCoordinates() {
        val p = Locations.parse(Locations.encode(41.9, 12.5, "  ")!!)!!
        assertEquals("41.90000, 12.50000", p.label)
    }

    @Test
    fun labelIsCleaned() {
        val p = Locations.parse(Locations.encode(1.0, 2.0, "Via\nRoma⁣⁡ 1")!!)!!
        assertEquals("Via Roma 1", p.label)
    }

    @Test
    fun invalidInputsAreRejected() {
        assertNull(Locations.encode(91.0, 0.0, "x"))
        assertNull(Locations.encode(0.0, 181.0, "x"))
        assertNull(Locations.encode(Double.NaN, 0.0, "x"))
        assertNull(Locations.parse("📍 Roma\nhttps://www.openstreetmap.org/?mlat=41.9&mlon=12.5")) // no marker: normal text
        val good = Locations.encode(41.9, 12.5, "Roma")!!
        assertNull(Locations.parse(good.replace("openstreetmap.org", "evil.example")))
        assertNull(Locations.parse(good + "\nextra"))
        assertNull(Locations.parse(good.replace("mlat=41.90000", "mlat=99.00000")))
        assertEquals("normal text", Polls.plain("normal text"))
    }

    @Test
    fun geoUriForOtherApps() {
        val uri = Locations.geoUri(Locations.Place(45.0, 9.0, "Piazza & Co"))
        assertEquals("geo:45.00000,9.00000?q=45.00000,9.00000(Piazza%20%26%20Co)", uri)
    }

    @Test
    fun mercatorRoundTrip() {
        for (z in listOf(2.0, 10.5, 17.0)) {
            for ((lat, lon) in listOf(0.0 to 0.0, 45.46 to 9.19, -33.86 to 151.21, 84.0 to -179.0)) {
                assertEquals(lon, WebMercator.tileToLon(WebMercator.lonToTile(lon, z), z), 1e-9)
                assertEquals(lat, WebMercator.tileToLat(WebMercator.latToTile(lat, z), z), 1e-9)
            }
        }
        assertEquals(1.0, WebMercator.lonToTile(0.0, 1.0), 1e-12)   // zoom 1: Greenwich in the middle
        assertEquals(-170.0, WebMercator.wrapLon(190.0), 1e-9)
    }

    @Test
    fun mapZoomKeepsFocusPointStill() {
        val s = MapState(45.0, 9.0, 12.0)
        s.viewport = IntSize(1000, 1000)
        s.tilePx = 256f
        val focus = Offset(200f, -150f)
        val before = s.toLatLon(Offset(500f, 500f) + focus)
        s.zoomAround(2f, focus)
        assertEquals(13.0, s.zoom, 1e-9)
        val after = s.toLatLon(Offset(500f, 500f) + focus)
        assertEquals(before.first, after.first, 1e-6)
        assertEquals(before.second, after.second, 1e-6)
    }

    @Test
    fun mapPanFollowsTheFinger() {
        val s = MapState(45.0, 9.0, 14.0)
        s.viewport = IntSize(800, 800)
        s.tilePx = 256f
        val target = s.toLatLon(Offset(500f, 300f))
        s.pan(Offset(-100f, 100f))              // finger moved left/down: what was at (500,300) is now at (400,400)
        val now = s.toScreen(target.first, target.second)
        assertEquals(400f, now.x, 0.5f)
        assertEquals(400f, now.y, 0.5f)
    }

    @Test
    fun httpResponseWithLengthAndChunked() {
        val plain = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nX: y\r\n\r\nhello".byteInputStream()
        assertEquals("hello", String(TorHttp.readResponse(plain, 100)))
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n4;x=1\r\ndefg\r\n0\r\n\r\n".byteInputStream()
        assertEquals("abcdefg", String(TorHttp.readResponse(chunked, 100)))
    }

    @Test
    fun httpKeepAliveReadsBackToBackResponses() {
        val stream = ("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nab" +
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\ncd\r\n0\r\n\r\n" +
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nef").byteInputStream()
        val first = TorHttp.readResponseKeepAlive(stream, 100)
        assertEquals("ab", String(first.first)); assertEquals(true, first.second)
        val second = TorHttp.readResponseKeepAlive(stream, 100)
        assertEquals("cd", String(second.first)); assertEquals(true, second.second)
        val third = TorHttp.readResponseKeepAlive(stream, 100)
        assertEquals("ef", String(third.first)); assertEquals(false, third.second)
        val untilClose = TorHttp.readResponseKeepAlive("HTTP/1.1 200 OK\r\n\r\nxyz".byteInputStream(), 100)
        assertEquals("xyz", String(untilClose.first)); assertEquals(false, untilClose.second)
    }

    @Test
    fun httpErrorsAndLimits() {
        try {
            TorHttp.readResponse("HTTP/1.1 429 Too Many\r\n\r\n".byteInputStream(), 100)
            fail()
        } catch (e: TorHttp.HttpError) {
            assertEquals(429, e.code)
        }
        try {
            TorHttp.readResponse("HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\n".byteInputStream(), 100)
            fail()
        } catch (e: java.io.IOException) {
            assertNotNull(e.message)
        }
    }
}
