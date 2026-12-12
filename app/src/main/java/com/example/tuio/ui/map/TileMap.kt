package com.example.tuio.ui.map

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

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
 * written to disk, so the phone keeps no trace of the places looked at. At most two downloads at
 * a time (OpenStreetMap tile usage policy); a failed tile is retried after a while.
 */
internal object MapTiles {
    private const val URL = "https://tile.openstreetmap.org/%d/%d/%d.png"
    private const val MAX_TILE_BYTES = 300 * 1024
    private const val RETRY_MS = 20_000L
    private val cache = LruCache<String, ImageBitmap>(140)
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val loading = ConcurrentHashMap.newKeySet<String>()
    private val downloads = Semaphore(2)

    /** Bumped at every tile that arrives: maps on screen redraw. */
    var version by mutableIntStateOf(0)
        private set

    fun key(z: Int, x: Int, y: Int) = "$z/$x/$y"
    fun cached(z: Int, x: Int, y: Int): ImageBitmap? = cache.get(key(z, x, y))

    suspend fun load(http: TorHttp, z: Int, x: Int, y: Int) {
        val k = key(z, x, y)
        if (cache.get(k) != null) return
        if ((failedAt[k] ?: 0L) > System.currentTimeMillis() - RETRY_MS) return
        if (!loading.add(k)) return
        try {
            val bytes = downloads.withPermit { http.get(URL.format(z, x, y), MAX_TILE_BYTES, "image/png") }
            val opts = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: throw java.io.IOException("Tessera non valida")
            cache.put(k, bmp.asImageBitmap())
            failedAt.remove(k)
            version++
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            failedAt[k] = System.currentTimeMillis()
        } finally {
            loading.remove(k)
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

    LaunchedEffect(needed, torReady) {
        if (!torReady) return@LaunchedEffect
        // Nearest to the center first.
        needed.sortedBy { (_, x, y) -> (x - cx) * (x - cx) + (y - cy) * (y - cy) }.forEach { (tz, tx, ty) ->
            if (MapTiles.cached(tz, tx, ty) == null) scope.launch { MapTiles.load(http, tz, tx, ty) }
        }
    }

    val gestureCallback by androidx.compose.runtime.rememberUpdatedState(onUserGesture)
    var gestures = modifier.onSizeChanged { state.viewport = it }
    if (interactive) {
        gestures = gestures
            .pointerInput(Unit) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    gestureCallback()
                    state.pan(pan)
                    val center = Offset(state.viewport.width / 2f, state.viewport.height / 2f)
                    state.zoomAround(zoom, centroid - center)
                }
            }
            .pointerInput(onTap) {
                detectTapGestures(
                    onTap = { p -> onTap?.let { cb -> state.toLatLon(p).let { (a, o) -> cb(a, o) } } },
                    onDoubleTap = { p ->
                        gestureCallback()
                        state.zoomAround(2f, p - Offset(state.viewport.width / 2f, state.viewport.height / 2f))
                    },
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
        // Attribution required by OpenStreetMap (short form on small previews).
        Text(
            if (interactive) "© OpenStreetMap contributors" else "© OpenStreetMap",
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF333333),
            modifier = Modifier.align(Alignment.BottomEnd).background(Color(0xB3FFFFFF)).padding(horizontal = 4.dp, vertical = 1.dp),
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

