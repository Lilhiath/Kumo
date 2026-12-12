package com.example.tuio.data

import java.util.Locale

/**
 * Shared locations. Like polls, a location is a normal text message (end-to-end encrypted and,
 * in groups, signed by its author) with an invisible marker at the start, so older versions of
 * Kumo show it as readable text with a link:
 *
 *   📍 Via Roma 1, Milano
 *   https://www.openstreetmap.org/?mlat=45.46420&mlon=9.18998#map=17/45.46420/9.18998
 *
 * Coordinates have 5 decimals (about 1 m): more would only be noise.
 */
object Locations {
    /** Invisible marker (U+2063 U+2061), different from the polls' ones. */
    private const val MARK = "⁣⁡📍 "
    const val MAX_LABEL = 200
    private val URL = Regex("""^https://www\.openstreetmap\.org/\?mlat=(-?\d{1,2}\.\d{1,7})&mlon=(-?\d{1,3}\.\d{1,7})(#\S*)?$""")

    data class Place(val lat: Double, val lon: Double, val label: String) {
        /** "45.46420, 9.18998" */
        val coordinates: String get() = format(lat) + ", " + format(lon)
    }

    /** Message text for a location; null = invalid coordinates. */
    fun encode(lat: Double, lon: Double, label: String): String? {
        if (!valid(lat, lon)) return null
        val name = clean(label).ifEmpty { format(lat) + ", " + format(lon) }
        return MARK + name + "\n" + osmUrl(lat, lon)
    }

    /** The location contained in the text, or null if it is a normal message. */
    fun parse(body: String): Place? {
        if (!body.startsWith(MARK)) return null
        val lines = body.removePrefix(MARK).split('\n')
        if (lines.size != 2) return null
        val m = URL.matchEntire(lines[1].trim()) ?: return null
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lon = m.groupValues[2].toDoubleOrNull() ?: return null
        if (!valid(lat, lon)) return null
        val label = clean(lines[0]).ifEmpty { return null }
        return Place(lat, lon, label)
    }

    /** Readable text (previews, copy, search): what older versions show, without the marker. */
    fun plain(body: String): String = parse(body)?.let { "📍 " + it.label + "\n" + osmUrl(it.lat, it.lon) } ?: body

    fun osmUrl(lat: Double, lon: Double): String {
        val a = format(lat); val o = format(lon)
        return "https://www.openstreetmap.org/?mlat=$a&mlon=$o#map=17/$a/$o"
    }

    /** "geo:" link for other map apps (with a pin and the label). */
    fun geoUri(p: Place): String {
        val a = format(p.lat); val o = format(p.lon)
        return "geo:$a,$o?q=$a,$o(" + java.net.URLEncoder.encode(p.label, "UTF-8").replace("+", "%20") + ")"
    }

    fun valid(lat: Double, lon: Double) = lat.isFinite() && lon.isFinite() && lat in -85.0..85.0 && lon in -180.0..180.0

    private fun format(v: Double) = String.format(Locale.ROOT, "%.5f", v)

    /** A single line, without control characters or the invisible markers. */
    private fun clean(s: String): String =
        s.replace('\n', ' ').replace('\r', ' ').filter { !it.isISOControl() && it !in "⁡⁢⁣⁤" }.trim().take(MAX_LABEL)
}
