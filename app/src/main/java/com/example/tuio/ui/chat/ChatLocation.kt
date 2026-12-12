package com.example.tuio.ui.chat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.example.tuio.R
import com.example.tuio.TuIoApp
import com.example.tuio.data.Locations
import com.example.tuio.net.Geocoder
import com.example.tuio.net.TorHttp
import com.example.tuio.ui.components.BarIcons
import com.example.tuio.ui.components.KumoIcon
import com.example.tuio.ui.components.KumoIcons
import com.example.tuio.ui.map.MapState
import com.example.tuio.ui.map.TileMap
import com.example.tuio.ui.map.animateTo
import com.example.tuio.ui.map.drawMyLocation
import com.example.tuio.ui.map.drawPin
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.Bar
import com.example.tuio.ui.theme.TextPrimary
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

private val Context.container get() = (applicationContext as TuIoApp).container

/** Where the label of the point comes from: typed by the user (never overwritten), search, automatic. */
private enum class LabelSource { AUTO, SEARCH, TYPED }

private enum class GpsStatus { IDLE, WAITING, DENIED, OFF }

/**
 * Picking a location to send. Whatever the way (search, own position, tap on the map), the map is
 * always shown and the point to send is the pin in the CENTER: dragging the map moves it, a tap
 * brings it where tapped. Own position: live accuracy, warning when it is poor.
 * Map, search and address lookup go only through Tor.
 */
@Composable
fun LocationPickerDialog(onSend: (lat: Double, lon: Double, label: String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val http = context.container.torHttp
    val geocoder = context.container.geocoder
    val language = remember { java.util.Locale.getDefault().toLanguageTag() }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val state = remember { MapState(START_LAT, START_LON, START_ZOOM) }

    var label by rememberSaveable { mutableStateOf("") }
    var labelSource by remember { mutableStateOf(LabelSource.AUTO) }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Geocoder.Result>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf(false) }

    var gps by remember { mutableStateOf(GpsStatus.IDLE) }
    var fix by remember { mutableStateOf<Location?>(null) }
    var following by remember { mutableStateOf(false) }
    var approximate by remember { mutableStateOf(false) }
    /** Next GPS fix: fly there (Google Maps style); later small updates just follow. */
    var flyToFix by remember { mutableStateOf(false) }
    var flight by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun flyTo(lat: Double, lon: Double, zoom: Double = state.zoom) {
        flight?.cancel()
        flight = scope.launch { state.animateTo(lat, lon, zoom) }
    }

    /** The user chose a point some other way: stop following the GPS, label to be recomputed. */
    fun userMoved() {
        following = false
        if (labelSource == LabelSource.SEARCH) labelSource = LabelSource.AUTO
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val fine = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarse = granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fine || coarse) {
            approximate = !fine
            following = true
            flyToFix = true
            gps = GpsStatus.WAITING
        } else gps = GpsStatus.DENIED
    }
    fun useMyLocation() {
        val fine = hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = hasPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine || coarse) {
            approximate = !fine
            following = true
            gps = GpsStatus.WAITING
            val f = fix
            if (f != null) flyTo(f.latitude, f.longitude, maxOf(state.zoom, FIX_ZOOM)) else flyToFix = true
            if (labelSource != LabelSource.TYPED) labelSource = LabelSource.AUTO
        } else {
            permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    // GPS: only while this screen is open and the user asked for their position.
    LaunchedEffect(gps == GpsStatus.WAITING) {
        if (gps != GpsStatus.WAITING) return@LaunchedEffect
        try {
            locationUpdates(context).collect { loc ->
                val cur = fix
                // Keep the most accurate recent fix (a worse one only if the old one is stale).
                if (cur == null || loc.accuracy <= cur.accuracy * 1.2f || loc.time - cur.time > STALE_MS) {
                    fix = loc
                    when {
                        !following -> Unit
                        flyToFix -> { flyToFix = false; flyTo(loc.latitude, loc.longitude, maxOf(state.zoom, FIX_ZOOM)) }
                        // Small updates while following: no animation (unless a flight is still going).
                        flight?.isActive != true -> state.moveTo(loc.latitude, loc.longitude, maxOf(state.zoom, FIX_ZOOM))
                    }
                }
            }
        } catch (_: LocationOffException) {
            gps = GpsStatus.OFF
        }
    }

    // Address of the point (when the map stops), unless the user typed a name or picked a result.
    LaunchedEffect(state.lat, state.lon, labelSource) {
        if (labelSource != LabelSource.AUTO) return@LaunchedEffect
        delay(REVERSE_DELAY_MS)
        if (state.zoom < MIN_REVERSE_ZOOM) { label = ""; return@LaunchedEffect }
        label = runCatching { geocoder.reverse(state.lat, state.lon, language) }.getOrNull().orEmpty()
    }

    fun search() {
        val q = query.trim()
        if (q.isEmpty() || searching) return
        focus.clearFocus()
        searching = true
        searchError = false
        scope.launch {
            results = runCatching { geocoder.search(q, language) }.onFailure { searchError = true }.getOrNull()
            searching = false
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        SecureDialogWindow()
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
                // Title bar.
                Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(BarIcons.Back, stringResource(R.string.action_back), tint = TextPrimary) }
                    Text(stringResource(R.string.location_title), style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                }
                // Search.
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(200); if (it.isEmpty()) results = null },
                    placeholder = { Text(stringResource(R.string.location_search_hint)) },
                    singleLine = true,
                    trailingIcon = {
                        if (searching) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        else IconButton(onClick = ::search) { KumoIcon(KumoIcons.Search, stringResource(R.string.location_search), 24.dp) }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { search() }),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    TileMap(
                        state = state,
                        http = http,
                        modifier = Modifier.fillMaxSize(),
                        onTap = { lat, lon -> userMoved(); flyTo(lat, lon) },
                        onUserGesture = { userMoved(); flight?.cancel() },
                    ) {
                        fix?.let { f -> drawMyLocation(state.toScreen(f.latitude, f.longitude), state.metersToPx(f.accuracy.toDouble())) }
                        drawPin(Offset(size.width / 2, size.height / 2))
                    }
                    // Search results over the map.
                    val list = results
                    if (list != null || searchError) {
                        Surface(
                            color = Bar,
                            shape = RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp),
                            shadowElevation = 6.dp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(max = 320.dp),
                        ) {
                            when {
                                searchError -> Text(stringResource(R.string.location_search_error), color = TextSecondary, modifier = Modifier.padding(16.dp))
                                list.isNullOrEmpty() -> Text(stringResource(R.string.location_search_none), color = TextSecondary, modifier = Modifier.padding(16.dp))
                                else -> LazyColumn {
                                    items(list) { r ->
                                        Column(
                                            Modifier.fillMaxWidth().clickable {
                                                following = false
                                                flyTo(r.lat, r.lon, r.zoom)
                                                label = listOf(r.name, r.detail).filter { it.isNotBlank() }.joinToString(", ")
                                                labelSource = LabelSource.SEARCH
                                                results = null
                                            }.padding(horizontal = 16.dp, vertical = 10.dp),
                                        ) {
                                            Text(r.name, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            if (r.detail.isNotBlank()) Text(r.detail, color = TextSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        HorizontalDivider(color = TextSecondary.copy(alpha = 0.15f))
                                    }
                                }
                            }
                        }
                    }
                    // Own position.
                    Surface(
                        color = Bar,
                        shape = RoundedCornerShape(24.dp),
                        shadowElevation = 4.dp,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).padding(bottom = 16.dp)
                            .clip(RoundedCornerShape(24.dp)).clickable { useMyLocation() },
                    ) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("◎", color = if (following) Accent else TextPrimary, style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.location_my), color = TextPrimary, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                // Point to send.
                Column(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val accuracyNote = gpsNote(gps, fix, following, approximate)
                    if (accuracyNote != null) {
                        Text(accuracyNote.first, color = if (accuracyNote.second) Color(0xFFFFB74D) else TextSecondary, style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text(stringResource(R.string.location_move_hint), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it.take(Locations.MAX_LABEL); labelSource = if (it.isBlank()) LabelSource.AUTO else LabelSource.TYPED },
                        label = { Text(stringResource(R.string.location_label_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            Locations.Place(state.lat, state.lon, "").coordinates,
                            color = TextSecondary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            enabled = state.zoom >= MIN_SEND_ZOOM,
                            onClick = { onSend(state.lat, state.lon, label.trim()) },
                        ) { Text(stringResource(R.string.chat_send)) }
                    }
                    if (state.zoom < MIN_SEND_ZOOM) {
                        Text(stringResource(R.string.location_zoom_in), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/** Text about the GPS and whether it is a warning; null = nothing to say. */
@Composable
private fun gpsNote(gps: GpsStatus, fix: Location?, following: Boolean, approximate: Boolean): Pair<String, Boolean>? = when {
    gps == GpsStatus.DENIED -> stringResource(R.string.location_denied) to true
    gps == GpsStatus.OFF -> stringResource(R.string.location_off) to true
    !following -> null
    approximate -> stringResource(R.string.location_approximate) to true
    fix == null -> stringResource(R.string.location_no_fix) to false
    fix.accuracy > POOR_ACCURACY_M -> stringResource(R.string.location_inaccurate, fix.accuracy.toInt()) to true
    fix.accuracy > GOOD_ACCURACY_M -> stringResource(R.string.location_improving, fix.accuracy.toInt()) to false
    else -> stringResource(R.string.location_accuracy, fix.accuracy.toInt()) to false
}

/**
 * A shared location seen in full screen: map (moving it does not change anything), the pin,
 * name and coordinates, "open in another app" and "copy coordinates".
 */
@Composable
fun LocationViewerDialog(place: Locations.Place, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val state = remember(place) { MapState(place.lat, place.lon, VIEW_ZOOM) }
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        SecureDialogWindow()
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(BarIcons.Back, stringResource(R.string.action_back), tint = TextPrimary) }
                    Text(place.label, style = MaterialTheme.typography.titleMedium, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    TileMap(state = state, http = context.container.torHttp, modifier = Modifier.fillMaxSize()) {
                        drawPin(state.toScreen(place.lat, place.lon))
                    }
                    Surface(
                        color = Bar, shape = RoundedCornerShape(24.dp), shadowElevation = 4.dp,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).padding(bottom = 16.dp)
                            .clip(RoundedCornerShape(24.dp)).clickable { scope.launch { state.animateTo(place.lat, place.lon, maxOf(state.zoom, VIEW_ZOOM)) } },
                    ) {
                        Text("◎", color = TextPrimary, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
                    }
                }
                Column(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(place.label, color = TextPrimary, fontWeight = FontWeight.Medium)
                    Text(place.coordinates, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("", place.coordinates))
                            Toast.makeText(context, R.string.location_copied, Toast.LENGTH_SHORT).show()
                        }) { Text(stringResource(R.string.location_copy)) }
                        Button(onClick = {
                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(Locations.geoUri(place)))
                            runCatching { context.startActivity(android.content.Intent.createChooser(intent, null)) }
                                .onFailure { Toast.makeText(context, R.string.location_no_app, Toast.LENGTH_SHORT).show() }
                        }) { Text(stringResource(R.string.location_open_with)) }
                    }
                }
            }
        }
    }
}

/**
 * Location inside a chat bubble: map preview (loaded through Tor), name and coordinates.
 * Tap = full screen (or select, in selection mode); long press = select.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LocationContent(place: Locations.Place, selectionMode: Boolean, onSelect: () -> Unit, onOpen: () -> Unit) {
    val context = LocalContext.current
    val state = remember(place) { MapState(place.lat, place.lon, PREVIEW_ZOOM) }
    Column(Modifier.width(250.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(8.dp))
                .combinedClickable(onClick = { if (selectionMode) onSelect() else onOpen() }, onLongClick = onSelect),
        ) {
            TileMap(state = state, http = context.container.torHttp, modifier = Modifier.fillMaxSize(), interactive = false) {
                drawPin(Offset(size.width / 2, size.height / 2))
            }
        }
        Text(place.label, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(place.coordinates, color = TextPrimary.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall)
    }
}

private fun hasPermission(context: Context, p: String) =
    ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

private class LocationOffException : Exception()

/**
 * Position updates from the phone's own location providers (no Google services needed): GPS,
 * network and, on Android 12+, the system "fused" one. A recent last-known position comes first.
 * Fails with [LocationOffException] if location is off. Stops when collection stops.
 */
@SuppressLint("MissingPermission") // checked by the caller
private fun locationUpdates(context: Context): Flow<Location> = callbackFlow {
    val lm = context.getSystemService(LocationManager::class.java)
    val providers = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
    }.filter { p -> lm != null && runCatching { p in lm.allProviders && lm.isProviderEnabled(p) }.getOrDefault(false) }
    if (lm == null || providers.isEmpty()) {
        close(LocationOffException())
        return@callbackFlow
    }
    val now = System.currentTimeMillis()
    providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
        .filter { now - it.time < LAST_KNOWN_MAX_AGE_MS }
        .minByOrNull { it.accuracy }
        ?.let { trySend(it) }
    // All methods implemented: before Android 11 they have no default implementation.
    val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) { trySend(location) }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }
    providers.forEach { p -> runCatching { lm.requestLocationUpdates(p, 1_000L, 0f, listener, Looper.getMainLooper()) } }
    awaitClose { lm.removeUpdates(listener) }
}

private const val START_LAT = 30.0
private const val START_LON = 10.0
private const val START_ZOOM = 2.5
private const val FIX_ZOOM = 17.0
private const val VIEW_ZOOM = 16.0
private const val PREVIEW_ZOOM = 15.0
/** Below this zoom the point would be too vague to send. */
private const val MIN_SEND_ZOOM = 10.0
private const val MIN_REVERSE_ZOOM = 12.0
private const val REVERSE_DELAY_MS = 1_500L
private const val STALE_MS = 10_000L
private const val LAST_KNOWN_MAX_AGE_MS = 2 * 60_000L
private const val GOOD_ACCURACY_M = 25f
private const val POOR_ACCURACY_M = 100f
