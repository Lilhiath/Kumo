package com.example.tuio.ui.map

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Map gestures like Google Maps:
 * - one finger drags, and on release the map keeps gliding and slows down (fling);
 * - two fingers: pinch to zoom and move at the same time;
 * - double tap: zoom in (animated) on that point;
 * - two-finger tap: zoom out (animated);
 * - double tap, hold and drag: one-finger zoom (down = in, up = out);
 * - single tap: [onTap], only once it is clear it isn't a double tap.
 * Any new touch stops a running fling or zoom animation. [onGesture] = the user moved the map.
 */
internal suspend fun PointerInputScope.mapGestures(
    state: MapState,
    scope: CoroutineScope,
    onGesture: () -> Unit,
    onTap: (Offset) -> Unit,
) {
    var motion: Job? = null
    var pendingTap: Job? = null
    var lastTapUp = 0L
    var lastTapAt = Offset.Zero
    val velocity = VelocityTracker()
    fun center() = Offset(state.viewport.width / 2f, state.viewport.height / 2f)

    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        // A touch while the map is still moving only stops it (as in Google Maps).
        val stopped = motion?.isActive == true
        motion?.cancel()
        val doubleTap = down.uptimeMillis - lastTapUp < viewConfiguration.doubleTapTimeoutMillis &&
            (down.position - lastTapAt).getDistance() < viewConfiguration.touchSlop * 4
        if (doubleTap) pendingTap?.cancel()
        velocity.resetTracking()
        velocity.addPosition(down.uptimeMillis, down.position)
        var maxPointers = 1
        var pastSlop = false
        var twoFingerCentroid = down.position
        var lastUp: Long
        // Two-finger gesture: total zoom/pan before it counts as a move (otherwise it is a tap).
        var multiZoom = 1f
        var multiPan = Offset.Zero
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.count { it.pressed }
            if (pressed == 0) { lastUp = event.changes.maxOf { it.uptimeMillis }; break }
            maxPointers = maxOf(maxPointers, pressed)
            if (pressed >= 2) {
                val zoom = event.calculateZoom()
                val pan = event.calculatePan()
                twoFingerCentroid = event.calculateCentroid()
                if (!pastSlop) {
                    multiZoom *= zoom
                    multiPan += pan
                    val span = event.changes.filter { it.pressed }.let { c -> hypot(c[0].position.x - c[1].position.x, c[0].position.y - c[1].position.y) }
                    if (kotlin.math.abs(1 - multiZoom) * span / 2 > viewConfiguration.touchSlop || multiPan.getDistance() > viewConfiguration.touchSlop) {
                        pastSlop = true
                    }
                }
                if (pastSlop) {
                    onGesture()
                    state.pan(pan)
                    state.zoomAround(zoom, twoFingerCentroid - center())
                    event.changes.forEach { it.consume() }
                }
                // The finger that stays after a pinch must not fling or one-finger-zoom.
                velocity.resetTracking()
            } else {
                val change = event.changes.first { it.pressed }
                if (!pastSlop && (change.position - down.position).getDistance() > viewConfiguration.touchSlop) pastSlop = true
                if (pastSlop) {
                    onGesture()
                    val delta = change.positionChange()
                    if (doubleTap && maxPointers == 1) {
                        // One-finger zoom around the first touch: drag down = zoom in.
                        state.zoomAround(exp(delta.y / ONE_FINGER_ZOOM_PX), down.position - center())
                    } else {
                        state.pan(delta)
                        velocity.addPosition(change.uptimeMillis, change.position)
                    }
                    change.consume()
                }
            }
        }

        when {
            stopped && !pastSlop -> Unit
            // Two-finger tap: zoom out.
            !pastSlop && maxPointers >= 2 && lastUp - down.uptimeMillis < TWO_FINGER_TAP_MS -> {
                onGesture()
                motion = scope.launch { state.animateZoomBy(-1.0, twoFingerCentroid - center()) }
            }
            // Double tap: zoom in where tapped.
            !pastSlop && doubleTap && maxPointers == 1 -> {
                lastTapUp = 0L
                onGesture()
                motion = scope.launch { state.animateZoomBy(1.0, down.position - center()) }
            }
            // Single tap: wait to be sure it isn't the first of a double tap.
            !pastSlop && maxPointers == 1 -> {
                lastTapUp = lastUp
                lastTapAt = down.position
                val at = down.position
                pendingTap = scope.launch {
                    delay(viewConfiguration.doubleTapTimeoutMillis)
                    onTap(at)
                }
            }
            // Drag released: keep gliding.
            pastSlop && maxPointers == 1 && !doubleTap -> {
                val v = velocity.calculateVelocity()
                var start = Offset(v.x, v.y)
                // Very fast flicks: capped, so the map doesn't shoot across the world.
                val speed = start.getDistance()
                if (speed > MAX_FLING_SPEED) start *= MAX_FLING_SPEED / speed
                if (start.getDistance() > MIN_FLING_SPEED) {
                    motion = scope.launch {
                        var previous = Offset.Zero
                        AnimationState(Offset.VectorConverter, Offset.Zero, start).animateDecay(exponentialDecay(frictionMultiplier = 2.2f)) {
                            state.pan(value - previous)
                            previous = value
                        }
                    }
                }
            }
        }
    }
}

/** Animated zoom by [levels] (1 = twice as close) keeping the point at [focus] (offset from center) still. */
internal suspend fun MapState.animateZoomBy(levels: Double, focus: Offset) {
    val target = (zoom + levels).coerceIn(MapState.MIN_ZOOM, MapState.MAX_ZOOM)
    val total = target - zoom
    if (total == 0.0) return
    var done = 0f
    animate(0f, 1f, animationSpec = tween(ZOOM_ANIM_MS, easing = FastOutSlowInEasing)) { value, _ ->
        val step = (value - done) * total
        done = value
        zoomAround(exp(step * ln(2.0)).toFloat(), focus)
    }
}

/**
 * Animated camera move ("flight") to a point: position and zoom glide together (Google Maps
 * style) instead of jumping. Far jumps first zoom out a bit, then in.
 */
suspend fun MapState.animateTo(lat: Double, lon: Double, zoom: Double = this.zoom) {
    val fromLat = this.lat
    val fromLon = this.lon
    val fromZoom = this.zoom
    val toZoom = zoom.coerceIn(MapState.MIN_ZOOM, MapState.MAX_ZOOM)
    // Longitude: the short way around.
    var dLon = lon - fromLon
    if (dLon > 180) dLon -= 360 else if (dLon < -180) dLon += 360
    // How far, in screens at the current zoom: far moves dip out to show where they go.
    val far = (hypot(WebMercator.lonToTile(fromLon + dLon, fromZoom) - WebMercator.lonToTile(fromLon, fromZoom),
        WebMercator.latToTile(lat, fromZoom) - WebMercator.latToTile(fromLat, fromZoom)) * tilePx /
        maxOf(1, maxOf(viewport.width, viewport.height))).coerceAtLeast(0.0)
    val dip = if (far > 2) minOf(ln(far) / ln(2.0), 6.0) else 0.0
    animate(0f, 1f, animationSpec = tween(if (dip > 0) FLY_FAR_MS else FLY_MS, easing = FastOutSlowInEasing)) { t, _ ->
        val f = t.toDouble()
        val z = fromZoom + (toZoom - fromZoom) * f - dip * 4 * f * (1 - f)
        moveTo(fromLat + (lat - fromLat) * f, fromLon + dLon * f, z)
    }
}

private const val ONE_FINGER_ZOOM_PX = 220f
private const val TWO_FINGER_TAP_MS = 300L
private const val MIN_FLING_SPEED = 300f
private const val MAX_FLING_SPEED = 7_000f
private const val ZOOM_ANIM_MS = 260
private const val FLY_MS = 450
private const val FLY_FAR_MS = 900
