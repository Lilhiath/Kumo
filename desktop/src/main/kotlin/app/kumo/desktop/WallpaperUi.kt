package app.kumo.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.kumo.desktop.account.AccountFiles
import app.kumo.desktop.account.Wallpapers
import app.kumo.desktop.peer.ChatMessage
import app.kumo.desktop.peer.PeerStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Decoded wallpapers, in memory only: Kumo's own images and the user's (as Kumo re-encoded them). */
private object WallCache {
    private val map = object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ImageBitmap>) = size > 16
    }
    @Synchronized fun get(k: String) = map[k]
    @Synchronized fun put(k: String, v: ImageBitmap) { map[k] = v }

    fun resource(path: String): ImageBitmap? = get(path) ?: runCatching {
        val bytes = WallCache::class.java.classLoader.getResourceAsStream(path)!!.use { it.readBytes() }
        org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
    }.getOrNull()?.also { put(path, it) }

    fun image(store: PeerStore, img: Wallpapers.Img): ImageBitmap? = get(img.ref) ?: Wallpapers.readImage(store, img)?.let { jpeg ->
        runCatching { org.jetbrains.skia.Image.makeFromEncoded(jpeg).toComposeImageBitmap() }.getOrNull()
    }?.also { put(img.ref, it) }
}

/**
 * The wallpaper behind a chat or the chat list ([spec] as in [Wallpapers]). [dim] darkens it so
 * the text stays readable (the list more, its text sits directly on it), as on the phone.
 */
@Composable
fun ChatBackdrop(store: PeerStore, spec: String, modifier: Modifier = Modifier, dim: Float = 0f, plain: Color = ChatBackground) {
    Box(modifier.clipToBounds().background(plain)) {
        when {
            spec.startsWith("p:") -> Wallpapers.Preset.of(spec.removePrefix("p:"))?.let { p ->
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val path = p.resource(landscape = maxWidth > maxHeight)
                    val img by produceState(WallCache.get(path), path) { if (value == null) value = withContext(Dispatchers.IO) { WallCache.resource(path) } }
                    img?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                }
            }
            spec.startsWith("i:") -> Wallpapers.image(spec)?.let { w ->
                val img by produceState(WallCache.get(w.ref), w.ref) { if (value == null) value = withContext(Dispatchers.IO) { WallCache.image(store, w) } }
                img?.let {
                    Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    // The user's photos slightly darker: messages stay readable on any photo.
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
                }
            }
        }
        if (dim > 0f && spec.isNotEmpty()) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
    }
}

/**
 * Choosing a wallpaper. From a chat ([contactId]): for this chat or for all chats; from Settings
 * ([contactId] null): for all chats or the chat list. [fromPhoto]: a photo of the chat, only the
 * scope is asked.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WallpaperDialog(store: PeerStore, contactId: Long?, home: Boolean = false, fromPhoto: ChatMessage? = null, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var allChats by remember { mutableStateOf(contactId == null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val slot: Wallpapers.Slot = when {
        home -> Wallpapers.Slot.Home
        allChats || contactId == null -> Wallpapers.Slot.AllChats
        else -> Wallpapers.Slot.Chat(contactId)
    }
    val current by produceState<String?>(null, slot) { value = withContext(Dispatchers.IO) { Wallpapers.spec(store, slot) } }
    fun choose(make: () -> Wallpapers.Choice?) {
        if (busy) return
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val c = make() ?: return@runCatching false
                    // "All chats" chosen from inside a chat: that chat follows the shared one again.
                    Wallpapers.apply(store, slot, c, alsoClearChats = allChats && contactId != null)
                    true
                }.getOrDefault(false)
            }
            busy = false
            if (ok) onClose() else error = "Immagine non leggibile: prova un JPEG o un PNG."
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (home) "Sfondo dell'elenco chat" else "Sfondo delle chat") },
        text = {
            Column(Modifier.width(520.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (contactId != null && !home) Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(!allChats, { allChats = false }, colors = RadioButtonDefaults.colors(selectedColor = Accent))
                    Text("Solo questa chat", color = TextPrimary, modifier = Modifier.clickable { allChats = false })
                    RadioButton(allChats, { allChats = true }, colors = RadioButtonDefaults.colors(selectedColor = Accent))
                    Text("Tutte le chat", color = TextPrimary, modifier = Modifier.clickable { allChats = true })
                }
                if (fromPhoto == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile("Tinta unita", selected = current == "", onClick = { choose { Wallpapers.Choice.Plain } }) {
                        Box(Modifier.fillMaxSize().background(ChatBackground))
                    }
                    Wallpapers.Preset.entries.forEach { p ->
                        Tile(p.label, selected = current == "p:${p.id}", onClick = { choose { Wallpapers.Choice.Of(p) } }) {
                            val img by produceState(WallCache.get(p.thumb), p) { if (value == null) value = withContext(Dispatchers.IO) { WallCache.resource(p.thumb) } }
                            img?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                        }
                    }
                    Tile("Dal computer…", selected = current?.startsWith("i:") == true, onClick = {
                        val d = java.awt.FileDialog(null as java.awt.Frame?, "Scegli un'immagine", java.awt.FileDialog.LOAD)
                        d.isVisible = true
                        val f = d.files.firstOrNull()
                        if (f != null) choose { AccountFiles.decodeLocalImage(f, 2400)?.let { Wallpapers.Choice.Image(it) } }
                    }) {
                        Box(Modifier.fillMaxSize().background(SurfaceColor), contentAlignment = Alignment.Center) { Text("🖼", style = MaterialTheme.typography.headlineMedium) }
                    }
                    if (contactId != null && !allChats && !home) Tile("Come le altre chat", selected = current == null, onClick = { choose { Wallpapers.Choice.SameAsOthers } }) {
                        Box(Modifier.fillMaxSize().background(SurfaceColor), contentAlignment = Alignment.Center) { Text("↺", color = TextPrimary, style = MaterialTheme.typography.headlineMedium) }
                    }
                }
                Text(
                    "Gli sfondi restano su questo computer e non vengono mai inviati. Le immagini che scegli vengono ridotte, ricodificate e salvate cifrate dentro Kumo; l'originale non viene toccato.",
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = Danger, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            if (fromPhoto != null) TextButton({
                choose { fromPhoto.file?.let { AccountFiles.decodePhoto(store, it, 2400) }?.let { Wallpapers.Choice.Image(it) } }
            }, enabled = !busy) { Text("Usa come sfondo", color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text("Chiudi") } },
    )
}

@Composable
private fun Tile(label: String, selected: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.width(92.dp).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(92.dp, 120.dp).clip(RoundedCornerShape(8.dp))
                .border(BorderStroke(if (selected) 3.dp else 1.dp, if (selected) Accent else Bar), RoundedCornerShape(8.dp)),
        ) { content() }
        Text(label, color = if (selected) Accent else TextPrimary, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp).height(32.dp))
    }
}
