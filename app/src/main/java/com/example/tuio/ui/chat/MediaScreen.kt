package com.example.tuio.ui.chat

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.tuio.R
import com.example.tuio.data.AttachmentStore
import com.example.tuio.data.Contact
import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.data.TuIoRepository
import com.example.tuio.ui.components.BackTopBar
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.dayLabel
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Sezioni della schermata "Media e documenti" di una chat. */
enum class MediaTab(@StringRes val label: Int) {
    IMAGES(R.string.media_tab_images),
    VIDEOS(R.string.media_tab_videos),
    DOCUMENTS(R.string.media_tab_documents),
    OTHER(R.string.media_tab_other);

    companion object {
        fun of(m: Message): MediaTab = when {
            m.isImage -> IMAGES
            m.isVideo -> VIDEOS
            isDocument(m.fileMime) -> DOCUMENTS
            else -> OTHER // vocali, archivi, APK e tutto il resto
        }

        /** PDF, testi, documenti Office / LibreOffice, e-book. */
        private fun isDocument(mime: String?): Boolean {
            val m = mime ?: return false
            return m == "application/pdf" || m.startsWith("text/") || m == "application/rtf" ||
                m == "application/msword" || m.startsWith("application/vnd.ms-") ||
                m.startsWith("application/vnd.openxmlformats-officedocument") ||
                m.startsWith("application/vnd.oasis.opendocument") || m == "application/epub+zip"
        }
    }
}

class MediaViewModel(
    repository: TuIoRepository,
    private val store: AttachmentStore,
    contactId: Long,
) : ViewModel() {
    val contact: StateFlow<Contact?> = repository.observeContact(contactId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Solo i file presenti sul telefono (inviati, oppure ricevuti e scaricati), dal più recente. */
    val media: StateFlow<Map<MediaTab, List<Message>>> = repository.observeMessages(contactId)
        .map { list ->
            // "Visualizza una volta" e messaggi a tempo esclusi: si aprono solo dalla chat (qui
            // si potrebbero aprire con altre app e tenerne una copia).
            list.filter { it.kind == MessageKind.FILE && it.state !in NOT_ON_DEVICE && !it.isViewOnce && it.expireMs == null }
                .sortedByDescending { it.timestamp }
                .groupBy(MediaTab::of)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Anteprima: le foto si decodificano ridotte, dei video si prende un fotogramma. */
    suspend fun thumbnail(m: Message): Bitmap? = withContext(Dispatchers.IO) {
        if (m.isVideo) videoFrame(m) else store.thumbnail(m.storageKey, THUMB_PX)
    }

    private fun videoFrame(m: Message): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(EncryptedMediaDataSource(store, m.storageKey))
            retriever.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB_PX, THUMB_PX)
        } finally {
            retriever.release()
        }
    }.getOrNull()

    suspend fun exportForViewing(m: Message): Uri = withContext(Dispatchers.IO) { check(canSave(m)) { "Non esportabile" }; store.exportForViewing(m.storageKey, m.body) }

    /** Archivio cifrato, per il lettore video a schermo intero (streaming decifrato). */
    val attachments: AttachmentStore get() = store

    suspend fun fullImage(m: Message): Bitmap? = withContext(Dispatchers.IO) { store.thumbnail(m.storageKey, FULL_IMAGE_PX) }
    suspend fun animated(m: Message): android.graphics.drawable.Drawable? =
        withContext(Dispatchers.IO) { store.animatedDrawable(m.storageKey) }

    private companion object {
        const val THUMB_PX = 360
        val NOT_ON_DEVICE = setOf(
            MessageState.OFFERED, MessageState.REQUESTED, MessageState.RECEIVING, MessageState.NO_SPACE,
            MessageState.PENDING_APPROVAL, MessageState.REJECTED,
        )
    }
}

@Composable
fun MediaScreen(viewModel: MediaViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val contact by viewModel.contact.collectAsStateWithLifecycle()
    val media by viewModel.media.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    // Foto e video si guardano a schermo intero DENTRO Kumo; da lì, volendo, con un'altra app.
    val video = rememberChatVideoController(viewModel.attachments, fullscreenOnly = true)
    var viewerFor by remember { mutableStateOf<Message?>(null) }

    // Si apre con un'altra app (copia temporanea in chiaro): prima l'avviso, se attivo.
    val open = rememberExternalOpener<Message> { m ->
        scope.launch {
            runCatching {
                val uri = viewModel.exportForViewing(m)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, m.fileMime ?: "*/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                )
            }.onFailure {
                Toast.makeText(
                    context,
                    if (it is ActivityNotFoundException) R.string.chat_error_no_app else R.string.chat_error_open,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    video.onOpenExternal = { key -> media.values.flatten().firstOrNull { it.storageKey == key }?.let(open) }
    viewerFor?.let { m ->
        FullscreenImage(
            title = m.body,
            animated = m.isAnimatable,
            loadBitmap = { viewModel.fullImage(m) },
            loadAnimated = { viewModel.animated(m) },
            onClose = { viewerFor = null },
            onOpenExternal = { open(m) },
            onSave = null,
        )
    }

    Scaffold(topBar = { BackTopBar(stringResource(R.string.media_title, contact?.name.orEmpty()), onBack) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
                MediaTab.entries.forEachIndexed { i, t ->
                    val count = media[t]?.size ?: 0
                    Tab(
                        selected = tab == i,
                        onClick = { tab = i },
                        text = { Text(stringResource(t.label) + if (count > 0) " ($count)" else "") },
                    )
                }
            }
            val current = MediaTab.entries[tab]
            val items = media[current].orEmpty()
            if (items.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.media_empty), color = TextSecondary, textAlign = TextAlign.Center)
                }
            } else if (current == MediaTab.IMAGES || current == MediaTab.VIDEOS) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(110.dp),
                    contentPadding = PaddingValues(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                        InfoBox(stringResource(R.string.media_info), modifier = Modifier.padding(4.dp))
                    }
                    items(items, key = { it.id }) { m ->
                        MediaTile(m, viewModel::thumbnail) {
                            if (m.isVideo) video.playFullscreen(m.storageKey) else viewerFor = m
                        }
                    }
                }
            } else {
                LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { InfoBox(stringResource(R.string.media_info)) }
                    items(items, key = { it.id }) { m -> FileRow(m) { open(m) } }
                }
            }
        }
    }
}

@Composable
private fun MediaTile(m: Message, thumbnail: suspend (Message) -> Bitmap?, onClick: () -> Unit) {
    val bmp by produceState<Bitmap?>(null, m.id) { value = thumbnail(m) }
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.3f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        bmp?.let { Image(it.asImageBitmap(), contentDescription = m.body, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            ?: com.example.tuio.ui.components.KumoIcon(
                if (m.isVideo) com.example.tuio.ui.components.KumoIcons.Video else com.example.tuio.ui.components.KumoIcons.Gallery,
                null, 32.dp,
            )
        if (m.isVideo) {
            Text(
                "▶",
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }
        if (m.isGif) {
            Text(
                "GIF",
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun FileRow(m: Message, onClick: () -> Unit) {
    val context = LocalContext.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            com.example.tuio.ui.components.KumoIcon(
                if (m.isAudio) com.example.tuio.ui.components.KumoIcons.Mic else com.example.tuio.ui.components.KumoIcons.Document,
                null, 30.dp,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(m.body, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                Text(
                    Formatter.formatShortFileSize(context, m.fileSize) + " · " +
                        (m.fileMime?.substringAfter('/')?.substringAfterLast('.')?.uppercase()?.take(12) ?: "FILE") +
                        " · " + dayLabel(m.timestamp),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
        }
    }
}
