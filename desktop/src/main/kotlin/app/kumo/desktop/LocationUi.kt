package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kumo.desktop.map.MapState
import app.kumo.desktop.map.TileMap
import app.kumo.desktop.map.drawPin
import app.kumo.desktop.net.Geocoder
import app.kumo.desktop.net.TorHttp
import com.example.tuio.data.Locations
import kotlinx.coroutines.launch

/** A shared location in a chat: map preview (through Tor), name and coordinates; a click opens it. */
@Composable
fun LocationBody(place: Locations.Place, http: TorHttp, onOpen: () -> Unit) {
    Column(Modifier.width(300.dp).clickable(onClick = onOpen)) {
        val state = remember(place) { MapState(place.lat, place.lon, 15.0) }
        TileMap(state, http, Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(8.dp)), interactive = false) {
            drawPin(state.toScreen(place.lat, place.lon))
        }
        androidx.compose.foundation.layout.Row(Modifier.padding(top = 6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Ic(com.example.tuio.ui.components.KumoIcons.Location, 18.dp)
            androidx.compose.foundation.layout.Spacer(Modifier.width(6.dp))
            Text(place.label, color = TextPrimary, fontWeight = FontWeight.SemiBold)
        }
        Text(place.coordinates, color = TextSecondary, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
    }
}

/** A location, large: map to move around, copy the coordinates, open on openstreetmap.org (asks first). */
@Composable
fun LocationViewer(place: Locations.Place, http: TorHttp, onClose: () -> Unit) {
    val state = remember(place) { MapState(place.lat, place.lon, 16.0) }
    var opening by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(place.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.width(760.dp)) {
                TileMap(state, http, Modifier.fillMaxWidth().height(460.dp).clip(RoundedCornerShape(8.dp))) {
                    drawPin(state.toScreen(place.lat, place.lon))
                }
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(place.coordinates, color = TextSecondary, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                    TextButton({ state.moveTo(place.lat, place.lon, 16.0) }) { Text(t("Centra"), color = Accent) }
                    TextButton({
                        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(place.coordinates), null)
                        copied = true
                    }) { Text(if (copied) t("Copiate") else t("Copia le coordinate"), color = Accent) }
                }
                Text(
                    t("La mappa arriva da OpenStreetMap attraverso Tor e resta solo in memoria. Trascina per spostarti, rotella o doppio clic per lo zoom."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClose) { Text(t("Chiudi")) } },
        dismissButton = { TextButton({ opening = true }) { Text(t("Apri su OpenStreetMap…"), color = TextSecondary) } },
    )
    if (opening) LinkDialog(Locations.osmUrl(place.lat, place.lon)) { opening = false }
}

/**
 * Choosing a place to send. The computer has no GPS: search an address (Nominatim, only when
 * asked, through Tor) or move the map; the pin in the middle is the point sent. The name is
 * looked up for that point unless the user typed one.
 */
@Composable
fun LocationPicker(http: TorHttp, geocoder: Geocoder, onSend: (Double, Double, String) -> Unit, onClose: () -> Unit) {
    val state = remember { MapState(START_LAT, START_LON, 5.0) }
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Geocoder.Result>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var label by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf(false) }
    var moved by remember { mutableStateOf(false) }
    fun search() {
        val q = query.trim()
        if (q.length < 2 || searching) return
        searching = true; error = null
        scope.launch {
            results = runCatching { geocoder.search(q) }.onFailure { error = t("Ricerca non riuscita (Tor è collegato?).") }.getOrNull()
            searching = false
        }
    }
    // The name of the point under the pin, once the map stops moving (not while dragging:
    // Nominatim allows one request per second, and only what is needed).
    LaunchedEffect(state.lat, state.lon, typed) {
        if (typed || !moved || state.zoom < 12) return@LaunchedEffect
        kotlinx.coroutines.delay(1_200)
        runCatching { geocoder.reverse(state.lat, state.lon) }.getOrNull()?.let { if (!typed) label = it.take(Locations.MAX_LABEL) }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Invia una posizione")) },
        text = {
            Column(Modifier.width(760.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        query, { query = it.take(200); results = null }, singleLine = true,
                        placeholder = { Text(t("Cerca un indirizzo o un luogo"), color = TextSecondary) },
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent),
                        modifier = Modifier.weight(1f).onPreviewKeyEvent { e ->
                            if (e.key == Key.Enter && e.type == KeyEventType.KeyDown) { search(); true } else false
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                    if (searching) CircularProgressIndicator(color = Accent, modifier = Modifier.size(28.dp))
                    else Button({ search() }, enabled = query.trim().length >= 2, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(t("Cerca")) }
                }
                Box(Modifier.fillMaxWidth().height(400.dp).clip(RoundedCornerShape(8.dp))) {
                    TileMap(
                        state, http, Modifier.fillMaxSize(),
                        onTap = { a, o -> state.moveTo(a, o); moved = true },
                        onUserGesture = { moved = true },
                    ) {
                        drawPin(Offset(size.width / 2, size.height / 2))
                    }
                    results?.let { list ->
                        Column(Modifier.align(Alignment.TopStart).padding(8.dp).width(340.dp).background(SurfaceColor, RoundedCornerShape(8.dp))) {
                            if (list.isEmpty()) Text(t("Nessun risultato."), color = TextSecondary, modifier = Modifier.padding(10.dp))
                            LazyColumn(Modifier.heightIn(max = 300.dp)) {
                                items(list) { r ->
                                    Column(Modifier.fillMaxWidth().clickable {
                                        state.moveTo(r.lat, r.lon, r.zoom)
                                        results = null; moved = false
                                        if (!typed) label = listOf(r.name, r.detail).filter { it.isNotBlank() }.joinToString(", ").take(Locations.MAX_LABEL)
                                    }.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                        Text(r.name, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (r.detail.isNotBlank()) Text(r.detail, color = TextSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            Text(t("Risultati da OpenStreetMap (Nominatim)"), color = TextSecondary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(8.dp))
                        }
                    }
                }
                OutlinedTextField(
                    label, { label = it.replace('\n', ' ').take(Locations.MAX_LABEL); typed = it.isNotBlank() }, singleLine = true,
                    label = { Text(t("Nome del luogo (facoltativo)")) },
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = Danger, style = MaterialTheme.typography.bodySmall) }
                if (state.zoom < 10) Text(t("Avvicinati con lo zoom per scegliere il punto preciso."), color = Accent, style = MaterialTheme.typography.bodySmall)
                Text(
                    t("Il punto inviato è quello sotto lo spillo al centro: sposta la mappa, cliccaci sopra o cerca un indirizzo. Mappa e ricerca passano da Tor e OpenStreetMap non sa chi sei; la posizione arriva cifrata solo a chi è nella chat."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton({ onSend(state.lat, state.lon, label) }, enabled = state.zoom >= 10) { Text(t("Invia questa posizione"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

// Opening view of the picker: Italy (the desktop UI is in Italian), zoomed out.
private const val START_LAT = 42.5
private const val START_LON = 12.5
