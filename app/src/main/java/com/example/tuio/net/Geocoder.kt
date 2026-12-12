package com.example.tuio.net

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Place search and reverse lookup with OpenStreetMap's Nominatim, through Tor ([TorHttp]).
 * Usage policy respected: at most one request per second, an app User-Agent, searches only on
 * request (no search-as-you-type), results credited to OpenStreetMap in the UI.
 */
class Geocoder(private val http: TorHttp) {

    data class Result(val name: String, val detail: String, val lat: Double, val lon: Double, val zoom: Double)

    private val lock = Mutex()
    private var lastAt = 0L

    /** Streets, cities, places matching [query] (in the phone's language when available). */
    suspend fun search(query: String, language: String): List<Result> {
        val q = java.net.URLEncoder.encode(query.trim().take(MAX_QUERY), "UTF-8")
        val json = request("$BASE/search?q=$q&format=jsonv2&limit=$LIMIT", language)
        val arr = JSONArray(json)
        return (0 until arr.length()).mapNotNull { i -> parse(arr.optJSONObject(i)) }
    }

    /** Short address of a point (e.g. "Via Roma 12, Milano"); null = nothing there. */
    suspend fun reverse(lat: Double, lon: Double, language: String): String? {
        val json = request(
            "$BASE/reverse?lat=${fmt(lat)}&lon=${fmt(lon)}&format=jsonv2&zoom=18", language,
        )
        val o = JSONObject(json)
        if (o.has("error")) return null
        return parse(o)?.let { r -> listOf(r.name, r.detail).filter { it.isNotBlank() }.joinToString(", ") }
            ?.takeIf { it.isNotBlank() }
    }

    private suspend fun request(url: String, language: String): String = lock.withLock {
        val wait = lastAt + MIN_INTERVAL_MS - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        try {
            String(http.get(url, MAX_BYTES, "application/json", language), Charsets.UTF_8)
        } finally {
            lastAt = System.currentTimeMillis()
        }
    }

    companion object {
        private const val BASE = "https://nominatim.openstreetmap.org"
        private const val LIMIT = 8
        private const val MAX_QUERY = 200
        private const val MAX_BYTES = 512 * 1024
        private const val MIN_INTERVAL_MS = 1_100L

        private fun fmt(v: Double) = String.format(java.util.Locale.ROOT, "%.6f", v)

        /**
         * A Nominatim result: the first part of the address as the name, the next two as detail
         * (the full address is long: "Via Roma, 12, Centro, Milano, Lombardia, 20121, Italia").
         * The zoom depends on what it is: country, city, street, building.
         */
        internal fun parse(o: JSONObject?): Result? {
            o ?: return null
            val lat = o.optString("lat").toDoubleOrNull() ?: return null
            val lon = o.optString("lon").toDoubleOrNull() ?: return null
            if (!com.example.tuio.data.Locations.valid(lat, lon)) return null
            val parts = o.optString("display_name").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val named = o.optString("name").trim()
            // "12, Via Roma, ..." → "Via Roma 12": house numbers come first in Nominatim's address.
            val (name, rest) = when {
                parts.size >= 2 && parts[0].all { it.isDigit() || it in "/-abcABC" } -> "${parts[1]} ${parts[0]}" to parts.drop(2)
                named.isNotEmpty() && parts.firstOrNull() == named -> named to parts.drop(1)
                else -> (parts.firstOrNull() ?: named) to parts.drop(1)
            }
            if (name.isBlank()) return null
            val detail = rest.filter { p -> p.none { it.isDigit() } || p.any { it.isLetter() } }.take(2).joinToString(", ")
            val rank = o.optInt("place_rank", 30)
            val zoom = when {
                rank <= 4 -> 5.0     // country
                rank <= 8 -> 7.0     // region
                rank <= 12 -> 9.0    // province
                rank <= 18 -> 13.0   // city, town
                rank <= 26 -> 16.0   // street
                else -> 18.0         // building, shop, address
            }
            return Result(name, detail, lat, lon, zoom)
        }
    }
}
