package app.kumo.desktop.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.kumo.desktop.net.TorHttp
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Web Mercator in "tile units": at zoom z the world is 2^z tiles wide. */
object WebMercator {
    fun lonToTile(lon: Double, z: Double) = (lon + 180.0) / 360.0 * 2.0.pow(z)
    fun latToTile(lat: Double, z: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-MAX_LAT, MAX_LAT))
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * 2.0.pow(z)
    }
    fun tileToLon(x: Double, z: Double) = x / 2.0.pow(z) * 360.0 - 180.0
    fun tileToLat(y: Double, z: Double) = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y / 2.0.pow(z)))))
    fun wrapLon(lon: Double) = ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
    const val MAX_LAT = 85.0
}

/**
 * OpenStreetMap tiles, ONLY through Tor and kept ONLY in memory (nothing on disk: the computer
 * keeps no trace of the places looked at). As on the phone: two workers (OSM tile policy), each
 * with a kept-open connection; only the tiles a map on screen wants now, nearest to the center
 * first, low-resolution ones first where nothing is shown yet. A failed tile is retried later.
 */
internal object MapTiles {
    private const val HOST = "tile.openstreetmap.org"
    private const val MAX_TILE_BYTES = 300 * 1024
    private const val RETRY_MS = 20_000L
    private const val WORKERS = 2
    private const val IDLE_CLOSE_MS = 45_000L
    private const val CACHE = 300

    private val cache = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ImageBitmap>) = size > CACHE
    }
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val loading = ConcurrentHashMap.newKeySet<String>()
    private val wanted = LinkedHashMap<Any, List<Triple<Int, Int, Int>>>()
    private val lock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workers = 0

    /** Bumped at every tile that arrives: maps on screen redraw. */
    var version by mutableIntStateOf(0)
        private set

    private fun key(z: Int, x: Int, y: Int) = "$z/$x/$y"
    fun cached(z: Int, x: Int, y: Int): ImageBitmap? = synchronized(cache) { cache[key(z, x, y)] }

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

    fun release(owner: Any) {
        synchronized(lock) { wanted.remove(owner) }
    }

    private fun next(take: Boolean = true): Triple<Int, Int, Int>? = synchronized(lock) {
        val now = System.currentTimeMillis()
        for (list in wanted.values.toList().asReversed()) for (t in list) {
            val k = key(t.first, t.second, t.third)
            if (cached(t.first, t.second, t.third) != null || (failedAt[k] ?: 0L) > now - RETRY_MS || k in loading) continue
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
                    val woken = withTimeoutOrNull(IDLE_CLOSE_MS) { wake.receive() }
                    if (woken == null) synchronized(lock) {
                        if (next(take = false) == null) { workers--; return }
                    }
                    continue
                }
                val (z, x, y) = t
                val k = key(z, x, y)
                try {
                    if (!http.ready) throw java.io.IOException("Tor non pronto")
                    val bytes = conn.get("/$z/$x/$y.png", MAX_TILE_BYTES, "image/png")
                    // A PNG from OpenStreetMap over a checked TLS connection; still bounded in size.
                    val img = org.jetbrains.skia.Image.makeFromEncoded(bytes)
                    if (img.width != 256 || img.height != 256) throw java.io.IOException("Tessera non valida")
                    synchronized(cache) { cache[k] = img.toComposeImageBitmap() }
                    failedAt.remove(k)
                    version++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failedAt[k] = System.currentTimeMillis()
                } finally {
                    loading.remove(k)
                }
                wake.trySend(Unit)
            }
        } finally {
            conn.close()
        }
    }
}

/** What the map shows: center and zoom (fractional, [MIN_ZOOM]..[MAX_ZOOM]). */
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

    /** Drags the map by [delta] screen pixels (content follows the mouse). */
    fun pan(delta: Offset) {
        val cx = WebMercator.lonToTile(lon, zoom) - delta.x / tilePx
        val cy = (WebMercator.latToTile(lat, zoom) - delta.y / tilePx).coerceIn(0.0, 2.0.pow(zoom))
        lat = WebMercator.tileToLat(cy, zoom).coerceIn(-WebMercator.MAX_LAT, WebMercator.MAX_LAT)
        lon = WebMercator.wrapLon(WebMercator.tileToLon(cx, zoom))
    }

    /** Zooms by [factor] keeping the point under [focus] (offset from the view center) still. */
    fun zoomAround(factor: Double, focus: Offset) {
        if (factor <= 0.0 || factor == 1.0) return
        val newZoom = (zoom + log2(factor)).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val px = WebMercator.lonToTile(lon, zoom) + focus.x / tilePx
        val py = WebMercator.latToTile(lat, zoom) + focus.y / tilePx
        val k = 2.0.pow(newZoom - zoom)
        val cx = px * k - focus.x / tilePx
        val cy = (py * k - focus.y / tilePx).coerceIn(0.0, 2.0.pow(newZoom))
        zoom = newZoom
        lat = WebMercator.tileToLat(cy, newZoom).coerceIn(-WebMercator.MAX_LAT, WebMercator.MAX_LAT)
        lon = WebMercator.wrapLon(WebMercator.tileToLon(cx, newZoom))
    }

    fun toScreen(lat: Double, lon: Double): Offset {
        var dx = WebMercator.lonToTile(lon, zoom) - WebMercator.lonToTile(this.lon, zoom)
        val world = 2.0.pow(zoom)
        if (dx > world / 2) dx -= world else if (dx < -world / 2) dx += world
        val dy = WebMercator.latToTile(lat, zoom) - WebMercator.latToTile(this.lat, zoom)
        return Offset(viewport.width / 2f + (dx * tilePx).toFloat(), viewport.height / 2f + (dy * tilePx).toFloat())
    }

    fun toLatLon(p: Offset): Pair<Double, Double> {
        val x = WebMercator.lonToTile(lon, zoom) + (p.x - viewport.width / 2f) / tilePx
        val y = (WebMercator.latToTile(lat, zoom) + (p.y - viewport.height / 2f) / tilePx).coerceIn(0.0, 2.0.pow(zoom))
        return WebMercator.tileToLat(y, zoom) to WebMercator.wrapLon(WebMercator.tileToLon(x, zoom))
    }

    companion object {
        const val MIN_ZOOM = 2.0
        const val MAX_ZOOM = 19.0
    }
}

/**
 * OpenStreetMap map drawn in Compose (no map library; tiles only through Tor, only in memory).
 * [interactive]: drag, mouse wheel and double click to zoom, [onTap] with the clicked point;
 * [onUserGesture]: the user moved the map. [overlay] draws on top (pins).
 */
@OptIn(ExperimentalComposeUiApi::class)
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
    state.tilePx = 256f * density.coerceAtLeast(1f)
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
    val needed = if (size == IntSize.Zero) emptyList() else ys.flatMap { y -> xs.map { x -> Triple(z, Math.floorMod(x, n), y) } }

    val owner = remember { Any() }
    DisposableEffect(owner) { onDispose { MapTiles.release(owner) } }
    LaunchedEffect(needed, torReady) {
        if (!torReady) return@LaunchedEffect
        val sharp = needed.distinct().sortedBy { (_, x, y) -> (x + 0.5 - cx).let { it * it } + (y + 0.5 - cy).let { it * it } }
        val coarse = sharp.mapNotNull { (tz, tx, ty) ->
            if (tz < 3 || MapTiles.cached(tz, tx, ty) != null) return@mapNotNull null
            if ((1..4).any { up -> tz - up >= 0 && MapTiles.cached(tz - up, tx shr up, ty shr up) != null }) null
            else Triple(tz - 2, tx shr 2, ty shr 2)
        }.distinct()
        MapTiles.want(http, owner, coarse + sharp)
    }

    val gesture by rememberUpdatedState(onUserGesture)
    val tap by rememberUpdatedState(onTap)
    var m = modifier.onSizeChanged { state.viewport = it }
    if (interactive) {
        m = m.pointerInput(Unit) {
            detectDragGestures { change, drag -> change.consume(); state.pan(drag); gesture() }
        }.pointerInput(Unit) {
            detectTapGestures(
                onDoubleTap = { p ->
                    state.zoomAround(2.0, p - Offset(state.viewport.width / 2f, state.viewport.height / 2f)); gesture()
                },
                onTap = { p -> tap?.let { cb -> state.toLatLon(p).let { (a, o) -> cb(a, o) } } },
            )
        }.onPointerEvent(PointerEventType.Scroll) { e ->
            val c = e.changes.first()
            val dy = c.scrollDelta.y
            if (dy != 0f) {
                state.zoomAround(2.0.pow(-dy / 2.0), c.position - Offset(state.viewport.width / 2f, state.viewport.height / 2f))
                gesture()
            }
        }
    }
    // Clipped: edge tiles extend beyond the view and must not cover what is around the map.
    Box(m.clipToBounds().background(LandColor)) {
        Canvas(Modifier.fillMaxSize()) {
            @Suppress("UNUSED_EXPRESSION") MapTiles.version
            for (y in ys) for (x in xs) {
                val left = ((x - cx) * ts + this.size.width / 2).toFloat()
                val top = ((y - cy) * ts + this.size.height / 2).toFloat()
                drawTile(z, Math.floorMod(x, n), y, Offset(left, top), ts.toFloat())
            }
            overlay()
        }
        // Attribution required by OpenStreetMap.
        Text(
            if (interactive) "© OpenStreetMap contributors" else "© OpenStreetMap",
            style = MaterialTheme.typography.labelSmall, color = Color(0xFF333333),
            modifier = Modifier.align(Alignment.BottomEnd).background(Color(0xB3FFFFFF)).padding(horizontal = 4.dp, vertical = 1.dp),
        )
        if (!torReady) Text(
            "In attesa di Tor…", style = MaterialTheme.typography.bodySmall, color = Color.White,
            modifier = Modifier.align(Alignment.Center).background(Color(0x99000000)).padding(8.dp),
        )
    }
}

/** A tile; if it has not arrived yet, the matching part of a lower-zoom tile already in memory. */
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

private val LandColor = Color(0xFFE8E4DA)
val PinColor = Color(0xFFE53935)
