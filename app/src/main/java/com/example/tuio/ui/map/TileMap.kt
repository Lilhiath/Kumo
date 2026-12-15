package com.example.tuio.ui.map

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.tuio.net.TorHttp
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan
import kotlinx.coroutines.launch

/** Web Mercator in "tile units": at zoom z the world is 2^z tiles wide. */
internal object WebMercator {
    fun lonToTile(lon: Double, z: Double) = (lon + 180.0) / 360.0 * 2.0.pow(z)
    fun latToTile(lat: Double, z: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-MAX_LAT, MAX_LAT))
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * 2.0.pow(z)
    }
    fun tileToLon(x: Double, z: Double) = x / 2.0.pow(z) * 360.0 - 180.0
    fun tileToLat(y: Double, z: Double) = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y / 2.0.pow(z)))))
    /** Longitude brought back into -180..180. */
    fun wrapLon(lon: Double) = ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
    const val MAX_LAT = 85.0
}

/**
 * Map tiles from OpenStreetMap, ONLY through Tor ([TorHttp]) and kept ONLY in memory: nothing
 * written to disk, so the phone keeps no trace of the places looked at.
 *
 * Speed over Tor comes from:
 * - two workers (OpenStreetMap tile usage policy), each with its own kept-open connection
 *   ([TorHttp.KeepAlive]): after the first tile, each one costs a single round trip;
 * - downloading only what a map on screen wants NOW: every map ([want]) replaces its list at
 *   each move, so tiles of places already scrolled past are not downloaded at all, and the
 *   most recently moved map is served first;
 * - lists ordered from the view center outwards, with low-resolution tiles first where nothing
 *   is shown yet (the whole view is covered quickly, then sharpens).
 * A failed tile is retried after a while.
 */
internal object MapTiles {
    private const val HOST = "tile.openstreetmap.org"
    private const val MAX_TILE_BYTES = 300 * 1024
    private const val RETRY_MS = 20_000L
    private const val WORKERS = 2
    private const val IDLE_CLOSE_MS = 45_000L
    private val cache = LruCache<String, ImageBitmap>(200)
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val loading = ConcurrentHashMap.newKeySet<String>()

    /** Tiles wanted by each map on screen, most recently updated last. */
    private val wanted = LinkedHashMap<Any, List<Triple<Int, Int, Int>>>()
    private val lock = Any()
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var workers = 0

    /** Bumped at every tile that arrives: maps on screen redraw. */
    var version by mutableIntStateOf(0)
        private set

    fun key(z: Int, x: Int, y: Int) = "$z/$x/$y"
    fun cached(z: Int, x: Int, y: Int): ImageBitmap? = cache.get(key(z, x, y))

    /** The tiles [owner] (a map on screen) needs, in order of importance; replaces its previous list. */
    fun want(http: TorHttp, owner: Any, tiles: List<Triple<Int, Int, Int>>) {
        synchronized(lock) {
            wanted.remove(owner)
            if (tiles.isNotEmpty()) wanted[owner] = tiles
            while (workers < WORKERS) {
                workers++
                scope.launch { work(http) }
            }
        }
        wake.trySend(Unit)
    }

    /** [owner] left the screen: its tiles are no longer needed. */
    fun release(owner: Any) {
        synchronized(lock) { wanted.remove(owner) }
    }

    /**
     * Next tile to download (most recently moved map first), marked as loading if [take];
     * null = nothing to do.
     */
    private fun next(take: Boolean = true): Triple<Int, Int, Int>? = synchronized(lock) {
        val now = System.currentTimeMillis()
        for (list in wanted.values.toList().asReversed()) for (t in list) {
            val k = key(t.first, t.second, t.third)
            if (cache.get(k) != null || (failedAt[k] ?: 0L) > now - RETRY_MS || k in loading) continue
            if (take) loading.add(k)
            return t
        }
        null
    }

    private suspend fun work(http: TorHttp) {
        val conn = http.KeepAlive(HOST)
        try {
            while (true) {
                val t = next()
                if (t == null) {
                    // Nothing to do: wait for new requests; after a long pause close the connection.
                    val woken = kotlinx.coroutines.withTimeoutOrNull(IDLE_CLOSE_MS) { wake.receive() }
                    if (woken == null) {
                        // Checked under the lock [want] uses to start workers: no request is lost.
                        synchronized(lock) {
                            if (next(take = false) == null) {
                                workers--
                                return
                            }
                        }
                    }
                    continue
                }
                val (z, x, y) = t
                val k = key(z, x, y)
                try {
                    if (!http.ready) throw java.io.IOException("Tor non pronto")
                    val bytes = conn.get("/$z/$x/$y.png", MAX_TILE_BYTES, "image/png")
                    val opts = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: throw java.io.IOException("Tessera non valida")
                    cache.put(k, bmp.asImageBitmap())
                    failedAt.remove(k)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { version++ }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failedAt[k] = System.currentTimeMillis()
                } finally {
                    loading.remove(k)
                }
                // Another worker may be waiting for work this one cannot take on in parallel.
                wake.trySend(Unit)
            }
        } finally {
            conn.close()
        }
    }
}

/**
 * What the map shows: center and zoom (fractional, [MIN_ZOOM]..[MAX_ZOOM]). Screen
 * computations need the view size ([viewport]) and the tile size on screen ([tilePx]).
 */
class MapState(lat: Double, lon: Double, zoom: Double) {
    var lat by mutableDoubleStateOf(lat.coerceIn(-WebMercator.MAX_LAT, WebMercator.MAX_LAT))
        private set
    var lon by mutableDoubleStateOf(WebMercator.wrapLon(lon))
        private set
    var zoom by mutableDoubleStateOf(zoom.coerceIn(MIN_ZOOM, MAX_ZOOM))
        private set
    internal var viewport by mutableStateOf(IntSize.Zero)
    internal var tilePx = 256f

    fun moveTo(lat: Double, lon: Double, zoom: Double = this.zoom) {
        this.lat = lat.coerceIn(-WebMercator.MAX_LAT, WebMercator.MAX_LAT)
        this.lon = WebMercator.wrapLon(lon)
        this.zoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
    }

    /** Drags the map by [delta] screen pixels (content follows the finger). */
    fun pan(delta: Offset) {
        val cx = WebMercator.lonToTile(lon, zoom) - delta.x / tilePx
        val cy = (WebMercator.latToTile(lat, zoom) - delta.y / tilePx).coerceIn(0.0, 2.0.pow(zoom))
        lat = WebMercator.tileToLat(cy, zoom).coerceIn(-WebMercator.MAX_LAT, WebMercator.MAX_LAT)
        lon = WebMercator.wrapLon(WebMercator.tileToLon(cx, zoom))
    }

    /** Zooms by [factor] keeping the point under [focus] (offset from the view center) still. */
    fun zoomAround(factor: Float, focus: Offset) {
        if (factor <= 0f || factor == 1f) return
        val newZoom = (zoom + log2(factor.toDouble())).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val px = WebMercator.lonToTile(lon, zoom) + focus.x / tilePx
        val py = WebMercator.latToTile(lat, zoom) + focus.y / tilePx
        val k = 2.0.pow(newZoom - zoom)
        val cx = px * k - focus.x / tilePx
        val cy = (py * k - focus.y / tilePx).coerceIn(0.0, 2.0.pow(newZoom))
        zoom = newZoom
        lat = WebMercator.tileToLat(cy, newZoom).coerceIn(-WebMercator.MAX_LAT, WebMercator.MAX_LAT)
        lon = WebMercator.wrapLon(WebMercator.tileToLon(cx, newZoom))
    }

    /** Screen position (in the map view) of a point. */
    fun toScreen(lat: Double, lon: Double): Offset {
        var dx = WebMercator.lonToTile(lon, zoom) - WebMercator.lonToTile(this.lon, zoom)
        val world = 2.0.pow(zoom)
        if (dx > world / 2) dx -= world else if (dx < -world / 2) dx += world
        val dy = WebMercator.latToTile(lat, zoom) - WebMercator.latToTile(this.lat, zoom)
        return Offset(viewport.width / 2f + (dx * tilePx).toFloat(), viewport.height / 2f + (dy * tilePx).toFloat())
    }

    /** Coordinates of a screen position (in the map view). */
    fun toLatLon(p: Offset): Pair<Double, Double> {
        val x = WebMercator.lonToTile(lon, zoom) + (p.x - viewport.width / 2f) / tilePx
        val y = (WebMercator.latToTile(lat, zoom) + (p.y - viewport.height / 2f) / tilePx).coerceIn(0.0, 2.0.pow(zoom))
        return WebMercator.tileToLat(y, zoom) to WebMercator.wrapLon(WebMercator.tileToLon(x, zoom))
    }

    /** Screen pixels for [meters] around the center (accuracy circle). */
    fun metersToPx(meters: Double): Float {
        val metersPerTile = cos(Math.toRadians(lat)) * EARTH_CIRCUMFERENCE / 2.0.pow(zoom)
        return (meters / metersPerTile * tilePx).toFloat()
    }

    companion object {
        const val MIN_ZOOM = 2.0
        const val MAX_ZOOM = 19.0
        private const val EARTH_CIRCUMFERENCE = 40_075_016.686
    }
}

/**
 * OpenStreetMap map drawn in Compose (no map library: nothing to add to the app's size, and full
 * control over the network: tiles only through Tor, only in memory).
 *
 * [interactive] = drag, pinch and double tap to zoom, [onTap] with the tapped coordinates;
 * [onUserGesture] = the user moved the map (e.g. to stop following the GPS position).
 * [overlay] draws on top (pins, accuracy circle) using the state's projections.
 */
@Composable
fun TileMap(
    state: MapState,
    http: TorHttp,
    modifier: Modifier = Modifier,
    interactive: Boolean = true,
    onTap: ((Double, Double) -> Unit)? = null,
    onUserGesture: () -> Unit = {},
    overlay: DrawScope.() -> Unit = {},
) {
    val density = LocalDensity.current.density
    // OSM tiles are 256 px: shown a bit larger on dense screens (readable labels).
    state.tilePx = 256f * (density / 2f).coerceAtLeast(1f)
    val scope = rememberCoroutineScope()
    val torReady by produceState(http.ready) {
        while (true) { value = http.ready; kotlinx.coroutines.delay(2_000) }
    }
    val size = state.viewport
    val z = floor(state.zoom).toInt().coerceIn(0, 19)
    val scale = 2.0.pow(state.zoom - z)
    val ts = state.tilePx * scale
    val cx = WebMercator.lonToTile(state.lon, z.toDouble())
    val cy = WebMercator.latToTile(state.lat, z.toDouble())
    val n = 1 shl z
    val halfW = size.width / 2.0 / ts
    val halfH = size.height / 2.0 / ts
    val xs = floor(cx - halfW).toInt()..floor(cx + halfW).toInt()
    val ys = floor(cy - halfH).toInt().coerceAtLeast(0)..floor(cy + halfH).toInt().coerceAtMost(n - 1)
    val needed = if (size == IntSize.Zero) emptyList() else
        ys.flatMap { y -> xs.map { x -> Triple(z, Math.floorMod(x, n), y) } }

    val owner = androidx.compose.runtime.remember { Any() }
    androidx.compose.runtime.DisposableEffect(owner) { onDispose { MapTiles.release(owner) } }
    LaunchedEffect(needed, torReady) {
        if (!torReady) return@LaunchedEffect
        // Nearest to the center first.
        val sharp = needed.sortedBy { (_, x, y) -> (x + 0.5 - cx).let { it * it } + (y + 0.5 - cy).let { it * it } }
        // Where nothing at all can be shown yet, a tile two levels up first: one download covers
        // 16 tiles of the view (blurry), so the map appears at once and then sharpens.
        val coarse = sharp.mapNotNull { (tz, tx, ty) ->
            if (tz < 3 || MapTiles.cached(tz, tx, ty) != null) return@mapNotNull null
            if ((1..4).any { up -> tz - up >= 0 && MapTiles.cached(tz - up, tx shr up, ty shr up) != null }) null
            else Triple(tz - 2, tx shr 2, ty shr 2)
        }.distinct()
        MapTiles.want(http, owner, coarse + sharp)
    }

    val gestureCallback by androidx.compose.runtime.rememberUpdatedState(onUserGesture)
    val tapCallback by androidx.compose.runtime.rememberUpdatedState(onTap)
    var gestures = modifier.onSizeChanged { state.viewport = it }
    if (interactive) {
        gestures = gestures.pointerInput(Unit) {
            mapGestures(
                state = state,
                scope = scope,
                onGesture = { gestureCallback() },
                onTap = { p -> tapCallback?.let { cb -> state.toLatLon(p).let { (a, o) -> cb(a, o) } } },
            )
        }
    }
    // Clipped: edge tiles extend beyond the view and must not cover what is around the map.
    Box(gestures.clipToBounds().background(LandColor)) {
        Canvas(Modifier.fillMaxSize()) {
            @Suppress("UNUSED_EXPRESSION") MapTiles.version // redraw when tiles arrive
            for (y in ys) for (x in xs) {
                val left = ((x - cx) * ts + this.size.width / 2).toFloat()
                val top = ((y - cy) * ts + this.size.height / 2).toFloat()
                drawTile(z, Math.floorMod(x, n), y, Offset(left, top), ts.toFloat())
            }
            overlay()
        }
        // Attribution required by OpenStreetMap (short form on small previews); on full maps it
        // links to their copyright page, as their attribution guidelines ask.
        val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
        Text(
            if (interactive) "© OpenStreetMap contributors" else "© OpenStreetMap",
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF333333),
            modifier = Modifier.align(Alignment.BottomEnd).background(Color(0xB3FFFFFF))
                .then(
                    if (interactive) Modifier.clickable {
                        runCatching { uriHandler.openUri("https://www.openstreetmap.org/copyright") }
                    } else Modifier,
                )
                .padding(horizontal = 4.dp, vertical = 1.dp),
        )
        if (!torReady) {
            Text(
                androidx.compose.ui.res.stringResource(com.example.tuio.R.string.location_waiting_tor),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White,
                modifier = Modifier.align(Alignment.Center).background(Color(0x99000000)).padding(8.dp),
            )
        }
    }
}

/**
 * A tile; if it has not arrived yet, the matching part of a lower-zoom tile already in memory
 * (blurry rather than empty while zooming in).
 */
private fun DrawScope.drawTile(z: Int, x: Int, y: Int, topLeft: Offset, size: Float) {
    val dst = IntSize(kotlin.math.ceil(size).toInt() + 1, kotlin.math.ceil(size).toInt() + 1)
    val dstOffset = IntOffset(topLeft.x.toInt(), topLeft.y.toInt())
    MapTiles.cached(z, x, y)?.let { drawImage(it, dstOffset = dstOffset, dstSize = dst); return }
    for (up in 1..4) {
        val pz = z - up
        if (pz < 0) break
        val parent = MapTiles.cached(pz, x shr up, y shr up) ?: continue
        val part = 256 shr up
        val sx = (x and ((1 shl up) - 1)) * part
        val sy = (y and ((1 shl up) - 1)) * part
        drawImage(parent, srcOffset = IntOffset(sx, sy), srcSize = IntSize(part, part), dstOffset = dstOffset, dstSize = dst)
        return
    }
}

/** Map pin with the tip on [at]. */
fun DrawScope.drawPin(at: Offset, color: Color = PinColor) {
    val r = 11.dp.toPx()
    val head = Offset(at.x, at.y - r * 2.2f)
    val path = Path().apply {
        moveTo(at.x, at.y)
        lineTo(head.x - r * 0.8f, head.y + r * 0.6f)
        lineTo(head.x + r * 0.8f, head.y + r * 0.6f)
        close()
    }
    drawCircle(Color(0x55000000), r * 0.35f, at)
    drawPath(path, color)
    drawCircle(color, r, head)
    drawCircle(Color.White, r * 0.4f, head)
}

/** "You are here" dot with the GPS accuracy circle ([radiusPx]). */
fun DrawScope.drawMyLocation(at: Offset, radiusPx: Float) {
    if (radiusPx > 6.dp.toPx()) {
        drawCircle(MyLocationColor.copy(alpha = 0.15f), radiusPx, at)
        drawCircle(MyLocationColor.copy(alpha = 0.5f), radiusPx, at, style = Stroke(1.5.dp.toPx()))
    }
    drawCircle(Color.White, 8.dp.toPx(), at)
    drawCircle(MyLocationColor, 6.dp.toPx(), at)
}

private val LandColor = Color(0xFFE8E4DA)
val PinColor = Color(0xFFE53935)
private val MyLocationColor = Color(0xFF1E88E5)

