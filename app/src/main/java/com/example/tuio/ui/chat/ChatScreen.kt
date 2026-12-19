package com.example.tuio.ui.chat

import android.Manifest
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.text.input.placeCursorAtEnd
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.pm.PackageManager
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.mutableStateListOf
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.tuio.data.AttachmentStore
import com.example.tuio.data.Contact
import com.example.tuio.data.GroupInfo
import com.example.tuio.data.Mentions
import com.example.tuio.data.DeliveryProblem
import com.example.tuio.data.deliveryProblem
import com.example.tuio.data.ContactStatus
import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.data.TuIoRepository
import com.example.tuio.net.ConnectionManager
import com.example.tuio.net.Notifier
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.viewinterop.AndroidView
import androidx.emoji2.emojipicker.EmojiPickerView
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import com.example.tuio.ui.components.Avatar
import com.example.tuio.ui.components.TuIoIcons
import com.example.tuio.ui.components.ChatAction
import com.example.tuio.ui.components.ChatActionMenuItems
import com.example.tuio.ui.components.rememberChatActionHandler
import com.example.tuio.ui.components.ContactAvatar
import com.example.tuio.ui.components.appContainer
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.filled.MoreVert
import com.example.tuio.ui.components.StatusTicks
import com.example.tuio.ui.components.KumoIcon
import com.example.tuio.ui.components.BarIcons
import com.example.tuio.ui.components.SecureBadge
import com.example.tuio.ui.components.isTorOnly
import com.example.tuio.ui.settings.noEmoji
import com.example.tuio.ui.components.KumoIcons
import com.example.tuio.ui.components.KumoMenuItem
import com.example.tuio.ui.components.dayLabel
import com.example.tuio.ui.components.sameDay
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.AccentDark
import com.example.tuio.ui.theme.Bar
import com.example.tuio.ui.theme.ChatBackground
import com.example.tuio.ui.theme.SecurityBanner
import com.example.tuio.ui.theme.SecurityText
import com.example.tuio.ui.theme.TextPrimary
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Pause in typing after which the draft is saved. */
private const val DRAFT_SAVE_DELAY_MS = 1_000L

class ChatViewModel(
    private val repository: TuIoRepository,
    private val store: AttachmentStore,
    private val connections: ConnectionManager,
    private val notifier: Notifier,
    private val readReceipts: StateFlow<Boolean>,
    private val autoDownload: (String?) -> Boolean,
    private val contactId: Long,
) : ViewModel() {
    @Volatile private var visible = false
    val contact: StateFlow<Contact?> = repository.observeContact(contactId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val messages: StateFlow<List<Message>> = repository.observeMessages(contactId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val online: StateFlow<Boolean> = connections.connected.map { contactId in it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    /** Groups only: members and state (null for 1:1 chats). */
    val group: StateFlow<GroupInfo?> = repository.groups.observeGroup(contactId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Chat visible: no notifications for this contact and existing ones disappear (read). */
    fun onVisible() {
        visible = true
        notifier.activeChatId = contactId
        notifier.clearForContact(contactId)
        markSeen()
        startWarmUp()
    }

    fun onHidden() {
        visible = false
        warmJob?.cancel()
        if (notifier.activeChatId == contactId) notifier.activeChatId = null
    }

    private var warmJob: kotlinx.coroutines.Job? = null

    /**
     * 1:1 chat open: connect to the contact right away (while reading or typing), so the message
     * goes out as soon as send is pressed. While the chat stays open the connection is kept ready;
     * closing it goes back to normal timings (battery).
     */
    private fun startWarmUp() {
        warmJob?.cancel()
        warmJob = viewModelScope.launch {
            val c = repository.getContact(contactId) ?: return@launch
            if (c.isVault || c.isGroup || c.isGroupPeer || c.isInvited || c.blocked) return@launch
            connections.warmUp(contactId, urgent = true)
            while (true) {
                kotlinx.coroutines.delay(WARM_INTERVAL_MS)
                connections.warmUp(contactId, urgent = false)
            }
        }
    }

    /** Messages received while the chat is on screen (or just accepted) = read. */
    private fun markSeen() {
        if (visible) viewModelScope.launch { repository.markChatSeen(contactId, readReceipts.value) }
    }

    init {
        // Every time the list changes (new message, accepted message) with the chat open.
        viewModelScope.launch { messages.collect { markSeen() } }
        // Timed messages: with the chat open they disappear (and the notice appears) as soon as
        // they expire, without waiting for the periodic cleanup.
        viewModelScope.launch {
            messages.collectLatest { list ->
                val next = list.mapNotNull { it.expiresAt }.minOrNull() ?: return@collectLatest
                kotlinx.coroutines.delay((next - System.currentTimeMillis()).coerceAtLeast(0L) + 300L)
                repository.purgeExpired()
            }
        }
        // Group: opening the chat immediately recovers missed messages from reachable members.
        viewModelScope.launch {
            if (repository.groups.group(contactId)?.isActive == true) connections.requestGroupSync(contactId, now = true)
        }
    }

    override fun onCleared() = onHidden()

    suspend fun loadDraft(): String? = repository.draft(contactId)

    suspend fun saveDraft(text: String) = runCatching { repository.saveDraft(contactId, text) }

    fun saveTranscript(messageId: Long, text: String) {
        viewModelScope.launch { runCatching { repository.saveTranscript(messageId, text) } }
    }

    fun saveWaveform(messageId: Long, waveform: String) {
        viewModelScope.launch { runCatching { repository.saveWaveform(messageId, waveform) } }
    }

    /** [replyTo] = id of the message replied to; [expireMs] = timed message (from reading). */
    fun send(text: String, replyTo: String? = null, expireMs: Long? = null, scheduledAt: Long? = null) = viewModelScope.launch {
        runCatching { repository.sendText(contactId, text, replyTo, expireMs, scheduledAt) }
    }

    fun sendScheduledNow(messageId: Long) {
        viewModelScope.launch { runCatching { repository.sendScheduledNow(messageId) } }
    }

    fun reschedule(messageId: Long, at: Long) {
        viewModelScope.launch { runCatching { repository.reschedule(messageId, at) } }
    }

    /**
     * Errors are returned as resource ids: the text is translated by the UI.
     * [caption] = caption; [expireMs] = timed message with attachment.
     */
    fun sendFile(
        uri: Uri, onError: (Int) -> Unit, replyTo: String? = null, viewOnce: Boolean = false, hd: Boolean = true,
        caption: String? = null, expireMs: Long? = null,
    ) = viewModelScope.launch {
        // NonCancellable: downscaling a video or encrypting a large file takes time; leaving the
        // chat meanwhile, the send must continue, not silently disappear.
        withContext(NonCancellable) {
            runCatching { repository.sendFile(contactId, uri, replyTo, viewOnce, hd, caption, expireMs) }
                .onFailure { android.util.Log.w("ChatViewModel", "Invio file non riuscito: ${it.javaClass.simpleName}") } // never the message: it can hold the file name
                .onFailure { onError(if (it.message == "File troppo grande") R.string.chat_error_file_too_big else R.string.chat_error_file_read) }
        }
    }

    /**
     * Several files together (photos/videos from the gallery or documents): one after another, in
     * the chosen order, so they appear in sequence in the chat (and photos/videos group into an
     * album). The reply, if any, goes on the first; the caption on the last (it closes the series,
     * shows under the album and in the chat list preview).
     */
    fun sendFiles(uris: List<Uri>, onError: (Int) -> Unit, replyTo: String? = null, hd: Boolean = true, caption: String? = null) = viewModelScope.launch {
        withContext(NonCancellable) {
            uris.forEachIndexed { i, uri ->
                runCatching { repository.sendFile(contactId, uri, replyTo.takeIf { i == 0 }, false, hd, caption.takeIf { i == uris.lastIndex }) }
                    .onFailure { android.util.Log.w("ChatViewModel", "Invio file non riuscito: ${it.javaClass.simpleName}") }
                    .onFailure { onError(if (it.message == "File troppo grande") R.string.chat_error_file_too_big else R.string.chat_error_file_read) }
            }
        }
    }

    /** Temporary file for the camera (see [sendCaptured]). */
    fun newCameraFile(video: Boolean): Pair<File, Uri> = store.newCameraFile(video)

    /** Encrypted storage, used by the chat video player for decrypted streaming. */
    val attachments: AttachmentStore get() = store

    /** Photo/video just taken: encrypted into storage, queued, and the plaintext copy deleted. */
    fun newVoiceFile(): File = store.newVoiceFile()

    /** Voice note just recorded: encrypted, queued; the plaintext recording is deleted. */
    fun sendVoice(file: File, onError: (Int) -> Unit, replyTo: String? = null, waveform: String? = null) = viewModelScope.launch {
        withContext(NonCancellable) {
            runCatching { repository.sendVoice(contactId, file, replyTo, waveform) }.onFailure { onError(R.string.chat_error_voice_send) }
        }
    }

    fun sendCaptured(file: File, uri: Uri, onError: (Int) -> Unit, replyTo: String? = null, hd: Boolean = true, caption: String? = null) = viewModelScope.launch {
        withContext(NonCancellable) {
            runCatching { repository.sendFile(contactId, uri, replyTo, hd = hd, caption = caption) }
                .onFailure { onError(if (it.message == "File troppo grande") R.string.chat_error_video_too_big else R.string.chat_error_capture_send) }
            withContext(Dispatchers.IO) { file.delete() }
        }
    }

    fun discardCapture(file: File) = viewModelScope.launch(Dispatchers.IO) { file.delete() }

    /**
     * Image from the keyboard or pasted: copied right away into a private file (the keyboard's
     * permission is temporary and would expire while writing the caption). null = unreadable.
     */
    suspend fun stagePasted(uri: Uri): Pair<File, Uri>? = withContext(Dispatchers.IO) {
        runCatching { store.stagePasted(uri, PASTE_MAX_BYTES) }
            .onFailure { android.util.Log.w("ChatViewModel", "Immagine incollata non leggibile: ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    fun accept(id: Long) = viewModelScope.launch { repository.approveMessage(id, autoDownload) }
    fun download(id: Long) = viewModelScope.launch { repository.requestDownload(id) }
    fun delete(ids: Collection<Long>) = viewModelScope.launch { repository.deleteMessages(contactId, ids) }
    /** My messages only: they disappear from the others' phones too (a notice remains). */
    fun deleteForEveryone(ids: Collection<Long>) = viewModelScope.launch { repository.deleteForEveryone(contactId, ids) }
    fun acceptSecureTwin(opened: (Long) -> Unit) = viewModelScope.launch {
        runCatching { repository.acceptSecureTwinOffer(contactId) }.getOrNull()?.let(opened)
    }
    fun ignoreSecureTwin() = viewModelScope.launch { repository.declineSecureTwinOffer(contactId) }

    /** Secure (Invisible) chat with the same person, without SMS: [opened] receives the chat id. */
    fun createSecureTwin(opened: (Long) -> Unit) = viewModelScope.launch {
        runCatching { repository.createSecureTwin(contactId) }.getOrNull()?.let(opened)
    }
    fun reject(id: Long) = viewModelScope.launch { repository.rejectMessage(id) }
    fun acceptAlways() = viewModelScope.launch { repository.approveAllAndTrust(contactId, autoDownload) }

    /** Edits one of my text messages or captions (the previous version stays in the history). */
    fun edit(m: Message, text: String) = viewModelScope.launch {
        runCatching { repository.editMyMessage(m.id, text) }
    }

    /** Forward recipients: the other chats and the Vault (created if it does not exist yet). */
    suspend fun forwardTargets(vaultName: String): List<Contact> {
        repository.ensureVault(vaultName)
        return repository.forwardTargets(contactId)
    }

    /** Images and documents already in Kumo, to attach them again ("From Kumo"). */
    /**
     * Timed message with photos/videos (from the phone or from Kumo), in the chosen order. If more
     * than one, they share a batch id: shown grouped with a single timer, which starts when the
     * first is read. The caption goes on the last (under the group, as in albums).
     */
    fun sendTimedMedia(items: List<TimedItem>, caption: String, expireMs: Long, hd: Boolean, onError: (Int) -> Unit) =
        viewModelScope.launch {
            val group = if (items.size > 1) java.util.UUID.randomUUID().toString() else null
            val cap = caption.trim().takeIf { it.isNotEmpty() }
            withContext(NonCancellable) {
                items.forEachIndexed { i, item ->
                    val itemCaption = cap.takeIf { i == items.lastIndex }
                    val ok = runCatching {
                        when (item) {
                            is TimedItem.Phone -> {
                                repository.sendFile(contactId, item.uri, null, false, hd, itemCaption, expireMs, timedGroup = group)
                                true
                            }
                            is TimedItem.Kumo -> repository.sendExistingFile(
                                item.message.id, contactId, expireMs = expireMs, caption = itemCaption, timedGroup = group,
                            )
                        }
                    }.onFailure { android.util.Log.w("ChatViewModel", "Invio a tempo non riuscito: ${it.javaClass.simpleName}") }
                        .getOrDefault(false)
                    if (!ok) onError(R.string.chat_error_file_read)
                }
            }
        }

    /** Photos and videos already in Kumo (never "once" or timed), for "From Kumo". */
    suspend fun kumoMedia(): List<Message> = repository.allMedia()

    /**
     * A file already in Kumo sent as "view once" or timed: an independent copy is sent (the
     * original stays where it was).
     */
    fun sendExistingAs(m: Message, onError: (Int) -> Unit, viewOnce: Boolean = false, expireMs: Long? = null, caption: String? = null) =
        viewModelScope.launch {
            val ok = withContext(NonCancellable) {
                runCatching { repository.sendExistingFile(m.id, contactId, viewOnce, expireMs, caption) }.getOrDefault(false)
            }
            if (!ok) onError(R.string.chat_error_file_read)
        }
    suspend fun kumoDocuments(): List<Message> = repository.allDocuments()

    /** A file already in Kumo, sent in this chat (copied inside the encrypted storage). */
    fun sendExisting(m: Message) = viewModelScope.launch {
        withContext(NonCancellable) { repository.forwardMessages(listOf(m.id), contactId) }
    }

    /** Several photos/videos already in Kumo picked together: sent in pick order, caption on the last. */
    fun sendExistingMany(list: List<Message>, caption: String?) = viewModelScope.launch {
        withContext(NonCancellable) { repository.forwardMessages(list.map { it.id }, contactId, newCaption = caption ?: "") }
    }

    /** Forwards the chosen messages; [done] receives how many were forwarded. */
    fun forward(ids: List<Long>, targetId: Long, done: (Int) -> Unit) = viewModelScope.launch {
        done(repository.forwardMessages(ids, targetId))
    }

    /** My reaction to a message: the same emoji a second time removes it. */
    fun react(m: Message, emoji: String?) = viewModelScope.launch {
        repository.setMyReaction(m.id, emoji?.takeIf { it != m.myReaction })
    }

    /** Who reacted to a message (by tapping the reactions under the bubble). */
    suspend fun reactionDetails(m: Message) = repository.reactionDetails(m.id)

    // ------------------------------------------------ Funzioni 1.5
    fun setMuted(until: Long?) = viewModelScope.launch { repository.setMuted(contactId, until) }
    fun star(ids: Collection<Long>, starred: Boolean) = viewModelScope.launch { repository.setStarred(ids, starred) }
    fun pinMessage(uuid: String?) = viewModelScope.launch { repository.setPinnedMessage(contactId, uuid) }
    fun vote(m: Message, choices: Set<Int>) = viewModelScope.launch { repository.groups.vote(m.id, choices) }
    fun sendPoll(question: String, options: List<String>, multi: Boolean) {
        com.example.tuio.data.Polls.encode(question, options, multi)?.let { send(it) }
    }
    /** Info about one of my messages: times and, in groups, the state for each member. */
    suspend fun messageInfo(m: Message, group: Boolean): MessageInfoData {
        val t = repository.messageTimes(m.id)
        return MessageInfoData(
            sent = t?.sent,
            delivered = t?.delivered,
            read = t?.read,
            members = if (group) repository.groups.deliveryInfo(m.id) else null,
        )
    }
    /** "View once" closed: the file is deleted. */
    fun viewOnceOpened(messageId: Long) = viewModelScope.launch { repository.markViewOnceOpened(messageId, readReceipts.value) }

    suspend fun thumbnail(m: Message): Bitmap? = withContext(Dispatchers.IO) { store.thumbnail(m.storageKey, 720) }

    /** Small preview for albums: downscaled photo or a video frame (memory only). */
    suspend fun albumThumb(m: Message): Bitmap? = withContext(Dispatchers.IO) {
        if (!m.isVideo) store.thumbnail(m.storageKey, ALBUM_THUMB_PX)
        else runCatching {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(EncryptedMediaDataSource(store, m.storageKey))
                r.getScaledFrameAtTime(500_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, ALBUM_THUMB_PX, ALBUM_THUMB_PX)
            } finally {
                r.release()
            }
        }.getOrNull()
    }

    /** Full-resolution photo for the full-screen viewer (memory only). */
    suspend fun fullImage(m: Message): Bitmap? = withContext(Dispatchers.IO) { store.thumbnail(m.storageKey, FULL_IMAGE_PX) }
    suspend fun animated(m: Message): android.graphics.drawable.Drawable? =
        withContext(Dispatchers.IO) { store.animatedDrawable(m.storageKey) }
    /**
     * Plaintext copy for another app. Never for "once" and for timed photos/videos (they are viewed
     * only inside Kumo: another app could keep a copy forever); timed documents yes, otherwise they
     * could not be read.
     */
    suspend fun exportForViewing(m: Message): Uri = withContext(Dispatchers.IO) {
        check(canOpenExternally(m)) { "Non esportabile" }
        store.exportForViewing(m.storageKey, m.body)
    }

    /** Save to the phone: never for timed or "once" messages (they would become permanent). */
    fun exportTo(m: Message, target: Uri, done: (Boolean) -> Unit) = viewModelScope.launch {
        if (!canSave(m)) { done(false); return@launch }
        done(withContext(Dispatchers.IO) { runCatching { store.exportTo(m.storageKey, target) }.isSuccess })
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    onBack: () -> Unit,
    onOpenContact: () -> Unit,
    onReconnect: () -> Unit,
    onOpenMedia: () -> Unit,
    /** Opened from "Delete messages": message selection is already active. */
    startInSelection: Boolean = false,
    /** Opened from starred or search: go to this message (id), highlighted. */
    focusMessageId: Long? = null,
    /** Opens another chat with text already in the input field ("reply privately"). */
    onOpenChat: (Long, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val contact by viewModel.contact.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val online by viewModel.online.collectAsStateWithLifecycle()
    val group by viewModel.group.collectAsStateWithLifecycle()
    val draft = androidx.compose.foundation.text.input.rememberTextFieldState()
    // "Reply": the quoted message above the next send (text, photo, file or voice note).
    var replyingTo by remember { mutableStateOf<Message?>(null) }
    val takeReply: () -> String? = { replyingTo?.uuid.also { replyingTo = null } }
    var firstRequestDialog by rememberSaveable { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    // Gallery or document: first choose from the phone or from Kumo (see AttachSourceFlow).
    var attachKind by remember { mutableStateOf<AttachKind?>(null) }
    var toSave by remember { mutableStateOf<Message?>(null) }
    var confirmSave by remember { mutableStateOf<Message?>(null) }
    val listState = rememberLazyListState()
    // Height (px) of what sits above each bubble in its list item (day chip, unread divider, spacing).
    val headerPx = remember { androidx.compose.runtime.mutableStateMapOf<Long, Int>() }
    val video = rememberChatVideoController(viewModel.attachments)
    val audio = rememberChatAudioController(viewModel.attachments)
    // Voice note transcribed on this phone: kept with the message (blank = removed).
    audio.onTranscript = viewModel::saveTranscript
    audio.onWaveform = viewModel::saveWaveform
    // Voice notes in a row: when one ends the next starts, only if adjacent (no other message in
    // between) and already on the phone; otherwise stop.
    audio.nextAfter = { key ->
        val i = messages.indexOfFirst { it.storageKey == key }
        messages.getOrNull(i + 1)?.takeIf { i >= 0 && it.isAudio && it.state !in NOT_PLAYABLE && it.viewOnce != 2 }?.storageKey
    }
    // One audio at a time: a voice note pauses the video and vice versa.
    LaunchedEffect(audio.isPlaying) { if (audio.isPlaying) video.pause() }
    LaunchedEffect(video.isPlaying) { if (video.isPlaying) audio.pause() }

    // ------------------------------------------------ Messaggi vocali
    val recorder = remember { VoiceRecorder(context.applicationContext, viewModel::newVoiceFile) }
    val startRecording: () -> Unit = {
        audio.pause()
        video.pause()
        if (!recorder.start()) Toast.makeText(context, R.string.chat_error_mic, Toast.LENGTH_LONG).show()
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else Toast.makeText(context, R.string.chat_error_mic_permission, Toast.LENGTH_LONG).show()
    }
    val onMic: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    // Voice note stopped to be listened to before sending (null = none).
    var voiceDraft by remember { mutableStateOf<VoiceDraft?>(null) }
    val voiceError: (Int) -> Unit = { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
    val finishRecording: () -> Unit = {
        val waveform = recorder.waveform()
        val file = recorder.stop()
        if (file != null) viewModel.sendVoice(file, voiceError, takeReply(), waveform)
        else Toast.makeText(context, R.string.chat_voice_too_short, Toast.LENGTH_SHORT).show()
    }
    val reviewRecording: () -> Unit = {
        val waveform = recorder.waveform()
        val duration = recorder.elapsedMs
        val file = recorder.stop()
        if (file != null) voiceDraft = VoiceDraft(file, duration, waveform)
        else Toast.makeText(context, R.string.chat_voice_too_short, Toast.LENGTH_SHORT).show()
    }
    val sendVoiceDraft: () -> Unit = {
        voiceDraft?.let { d ->
            d.release()
            voiceDraft = null
            viewModel.sendVoice(d.file, voiceError, takeReply(), d.waveform)
        }
    }
    val deleteVoiceDraft: () -> Unit = {
        voiceDraft?.let { d ->
            d.release()
            voiceDraft = null
            viewModel.discardCapture(d.file)
        }
    }
    LaunchedEffect(recorder.recording) {
        while (recorder.recording) {
            recorder.tick()
            // Maximum duration reached: the recorder stops, the voice note is sent.
            if (recorder.elapsedMs >= VoiceRecorder.MAX_DURATION_MS) finishRecording()
            kotlinx.coroutines.delay(VoiceRecorder.TICK_MS)
        }
    }
    // Another audio started: the preview pauses.
    LaunchedEffect(audio.isPlaying) { if (audio.isPlaying) voiceDraft?.pause() }
    // Leaving the chat during a recording (or with a voice note not sent) discards it.
    val currentVoiceDraft by androidx.compose.runtime.rememberUpdatedState(voiceDraft)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            if (recorder.recording) recorder.cancel()
            currentVoiceDraft?.let { it.release(); it.file.delete() }
        }
    }
    val scope = rememberCoroutineScope()
    val toast: (Int) -> Unit = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }

    // Photos and videos: before sending, a dialog with the preview and the HD checkbox (unchecked =
    // downscaled copy, much faster over Tor). "HD by default" in Settings sets the initial state.
    val sendHd by appContainer().sendHd.collectAsStateWithLifecycle()
    // Voice calls: 📞 button unless disabled for this chat (contact sheet).
    val callManager = appContainer().calls
    val callMicPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) contact?.let { callManager.start(it.id) } else toast(R.string.call_mic_needed)
    }
    val startCall: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            contact?.let { callManager.start(it.id) }
        } else {
            callMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    // Video call: microphone required; without the camera it starts voice only (camera off).
    val videoCallPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val mic = res[Manifest.permission.RECORD_AUDIO] ?: (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val cam = res[Manifest.permission.CAMERA] ?: (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        if (!mic) toast(R.string.call_mic_needed)
        else {
            if (!cam) toast(R.string.call_camera_needed)
            contact?.let { callManager.start(it.id, video = cam) }
        }
    }
    val startVideoCall: () -> Unit = {
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
            .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) contact?.let { callManager.start(it.id, video = true) }
        else videoCallPermissions.launch(missing.toTypedArray())
    }
    var pendingMedia by rememberSaveable(stateSaver = PendingMediaSaver) { mutableStateOf<PendingMedia?>(null) }
    val isVideo: (Uri) -> Boolean = { context.contentResolver.getType(it)?.startsWith("video/") == true }
    // Always the send dialog (preview, caption, HD), even in the Vault (where HD is already on).
    val sendMedia: (Uri, Boolean) -> Unit = { uri, once -> pendingMedia = PendingMedia(uri, isVideo(uri), once) }
    // Gallery: several photos and videos can be picked together (in the chat they become an album).
    var pendingAlbum by rememberSaveable(stateSaver = UriListSaver) { mutableStateOf<List<Uri>?>(null) }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_MEDIA_PICK)) { picked ->
        // The system picker already respects the limit; just in case (old pickers) we truncate.
        if (picked.size > MAX_MEDIA_PICK) {
            Toast.makeText(context, context.resources.getString(R.string.pick_limit, MAX_MEDIA_PICK), Toast.LENGTH_SHORT).show()
        }
        val uris = picked.take(MAX_MEDIA_PICK)
        when {
            uris.isEmpty() -> Unit
            uris.size == 1 -> sendMedia(uris.first(), false)
            else -> pendingAlbum = uris
        }
    }
    // Documents: more than one at a time too, sent in sequence.
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val list = uris.take(MAX_PICK)
        if (list.size > 1) Toast.makeText(context, context.resources.getQuantityString(R.plurals.send_files_toast, list.size, list.size), Toast.LENGTH_SHORT).show()
        if (list.isNotEmpty()) viewModel.sendFiles(list, toast, takeReply())
    }

    // ------------------------------------------------ Camera (photos and videos)
    // The system camera app writes to a temporary Kumo file; as soon as it returns, Kumo encrypts
    // it into storage and deletes the plaintext copy. Nothing ends up in the gallery.
    // Saved state: if Android kills Kumo while the camera is open, the shot is not lost on return.
    var pendingCapture by rememberSaveable(stateSaver = CaptureSaver) { mutableStateOf<Pair<File, Uri>?>(null) }
    var pendingVideo by rememberSaveable { mutableStateOf(false) }
    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val capture = pendingCapture ?: return@rememberLauncherForActivityResult
        pendingCapture = null
        if (result.resultCode == Activity.RESULT_OK && capture.first.length() > 0) {
            pendingMedia = PendingMedia(capture.second, pendingVideo, viewOnce = false, captureFile = capture.first)
        } else {
            viewModel.discardCapture(capture.first)
        }
    }
    val launchCamera: (Boolean) -> Unit = { video ->
        val capture = viewModel.newCameraFile(video)
        val intent = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(MediaStore.EXTRA_OUTPUT, capture.second)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply {
                clipData = ClipData.newRawUri("", capture.second)
                if (video) putExtra(MediaStore.EXTRA_SIZE_LIMIT, TuIoRepository.MAX_FILE_SIZE)
            }
        try {
            pendingCapture = capture
            captureLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingCapture = null
            viewModel.discardCapture(capture.first)
            toast(R.string.chat_error_no_camera_app)
        }
    }
    // The camera permission is declared (also needed for QR), so Android requires it even
    // to use the system camera app.
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera(pendingVideo) else toast(R.string.chat_error_camera_permission)
    }
    val openCamera: (Boolean) -> Unit = { video ->
        pendingVideo = video
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCamera(video)
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val m = toSave
        if (uri != null && m != null) viewModel.exportTo(m, uri) { ok -> toast(if (ok) R.string.chat_file_saved else R.string.chat_error_save) }
        toSave = null
    }
    // Opening a file with another app creates an UNENCRYPTED copy: the warning first (if enabled).
    val open = rememberExternalOpener<Message> { m ->
        scope.launch {
            runCatching {
                val uri = viewModel.exportForViewing(m)
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, m.fileMime ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(intent)
            }.onFailure { toast(if (it is ActivityNotFoundException) R.string.chat_error_no_app else R.string.chat_error_open) }
        }
    }
    // Links in messages: clickable, with a warning before opening the browser.
    val openLink = rememberLinkOpener()
    var reactionPickerFor by remember { mutableStateOf<Message?>(null) }

    // ------------------------------------------------ Search, timed messages, polls, "once"
    var searching by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchPos by remember { mutableStateOf(0) }
    // Paperclip → Timed message (saved: the box stays open while picking the attachment).
    var timedDialog by rememberSaveable { mutableStateOf(false) }
    var muteDialog by remember { mutableStateOf(false) }
    var pollDialog by remember { mutableStateOf(false) }
    // Shared location: picker (sending) and full-screen view (received or sent).
    var locationDialog by rememberSaveable { mutableStateOf(false) }
    var viewPlace by remember { mutableStateOf<com.example.tuio.data.Locations.Place?>(null) }
    var infoFor by remember { mutableStateOf<Message?>(null) }
    // Scheduled messages: picker for the text being written, or for an existing scheduled message.
    var scheduleDialog by remember { mutableStateOf(false) }
    var rescheduleFor by remember { mutableStateOf<Message?>(null) }
    var onceImage by remember { mutableStateOf<Message?>(null) }
    // "View once" video: separate player, full screen only and without "open with".
    val onceVideo = rememberChatVideoController(viewModel.attachments, fullscreenOnly = true)
    var onceVideoId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(onceVideo.playingKey) {
        if (onceVideo.playingKey == null) onceVideoId?.let { viewModel.viewOnceOpened(it); onceVideoId = null }
    }
    val pickOnce = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { sendMedia(it, true) }
    }
    // Full-screen photo/GIF inside Kumo; from the viewer it can be opened in another app.
    var viewerFor by remember { mutableStateOf<Message?>(null) }
    // Album: photos/videos sent in a row grouped into one bubble (see ChatAlbum.kt).
    val albums = remember(messages) { buildAlbums(messages) }
    var albumOpen by rememberSaveable { mutableStateOf<Long?>(null) }
    val openAlbumItem: (Message) -> Unit = { m ->
        if (m.isVideo) {
            audio.pause()
            video.playFullscreen(m.storageKey)
        } else {
            viewerFor = m
        }
    }
    // Editing one of my messages and edit history.
    var editing by remember { mutableStateOf<Message?>(null) }
    var historyFor by remember { mutableStateOf<Message?>(null) }
    // Who reacted to a message (by tapping the reactions under the bubble).
    var reactionsFor by remember { mutableStateOf<Message?>(null) }
    // Full-screen video: "Play in another app" (same warning as files).
    video.onOpenExternal = { key -> messages.firstOrNull { it.storageKey == key }?.takeIf(::canOpenExternally)?.let(open) }

    LifecycleResumeEffect(viewModel) {
        viewModel.onVisible()
        onPauseOrDispose { viewModel.onHidden() }
    }

    // "Unread messages" line (as in other apps): computed only once on opening, before the chat
    // marks them as seen, and shown while staying in the chat.
    var unreadMarker by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    var markerChecked by remember { mutableStateOf(false) }
    // +1 for the security banner at the top of the list.
    LaunchedEffect(messages.size) {
        if (messages.isEmpty()) return@LaunchedEffect
        if (!markerChecked) {
            markerChecked = true
            // Opened from "starred" or search: scrolling to that message takes care of it.
            if (focusMessageId != null) return@LaunchedEffect
            val unread = messages.filter { it.unread && it.state != MessageState.REJECTED }
            val first = unread.firstOrNull()
            if (first != null) {
                unreadMarker = first.id to unread.size
                // The "new messages" row as high as possible: you see right away where to resume.
                // List item = index + 1 (the security banner is item 0).
                val index = messages.indexOfFirst { it.id == first.id }
                listState.scrollToItem(index.coerceAtLeast(0) + 1)
                return@LaunchedEffect
            }
            // No new messages: straight to the last one, no animation. For a couple of seconds it stays
            // pinned to the bottom while photos and previews load (they change height and would push
            // it off screen), unless the user scrolls.
            pinToBottom(listState, 2_000)
            return@LaunchedEffect
        }
        listState.animateScrollToItem(messages.size)
        // animateScrollToItem stops at the TOP of the new message: a tall bubble (voice note with
        // its bottom row, photo, caption) stayed partly below the screen, also because it grows
        // after its first layout (duration, thumbnail). Down to its bottom edge, and kept there a
        // moment while it settles.
        pinToBottom(listState, 1_000)
    }

    val c = contact ?: return

    // "Reply privately" from a group: the quoted message is already in the input field.
    // Otherwise the text left here last time (draft, kept in the encrypted database).
    val draftHolder = appContainer().pendingDraft
    val draftScope = appContainer().appScope
    var draftLoaded by remember(c.id) { mutableStateOf(false) }
    LaunchedEffect(c.id) {
        val forwarded = draftHolder.value?.takeIf { it.first == c.id }?.second
        if (forwarded != null) {
            draft.edit { replace(0, length, forwarded) }
            draftHolder.value = null
        } else if (draft.text.isEmpty()) {
            viewModel.loadDraft()?.let { saved -> draft.edit { replace(0, length, saved); placeCursorAtEnd() } }
        }
        draftLoaded = true
    }
    // Saved shortly after typing stops, and when leaving the chat (also if Android closes Kumo).
    LaunchedEffect(draftLoaded) {
        if (!draftLoaded) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { draft.text.toString() }.collectLatest { text ->
            kotlinx.coroutines.delay(DRAFT_SAVE_DELAY_MS)
            viewModel.saveDraft(text)
        }
    }
    androidx.compose.runtime.DisposableEffect(c.id) {
        onDispose { if (draftLoaded) { val text = draft.text.toString(); draftScope.launch { viewModel.saveDraft(text) } } }
    }

    // ------------------------------------------------ Wallpaper: the chat's own or, if none, the common one
    val settingsStore = appContainer().settings
    val defaultWall by settingsStore.wallpaper.collectAsStateWithLifecycle(initialValue = "")
    val chatWallFlow = remember(c.id) { settingsStore.chatWallpaper(c.id) }
    val chatWall by chatWallFlow.collectAsStateWithLifecycle(initialValue = null)
    var wallPicker by remember { mutableStateOf(false) }

    // ------------------------------------------------ Message selection and deletion
    // Long press on a message (or "Delete messages" from the menu) → selection mode;
    // further taps add/remove, "All" selects them all.
    val selected = remember { mutableStateListOf<Long>() }
    var selectMode by rememberSaveable { mutableStateOf(startInSelection) }
    val selectionMode = selectMode || selected.isNotEmpty()
    val exitSelection: () -> Unit = { selected.clear(); selectMode = false }
    // Writing (and so replying) is possible: contact not blocked and, in groups, still a member.
    val canWrite = !c.blocked && !(c.isGroup && group?.isActive != true)
    // Group mentions: the names everyone chose for themselves (the same on all phones).
    // The message carries the reference to the member; here it is shown with the name I gave that
    // person (address book, otherwise the name they chose). See Mentions.
    val mentionNameOf: (String) -> String? = remember(group) {
        val names = group?.members?.associate { Mentions.id(it.key) to it.name }.orEmpty()
        val lookup: (String) -> String? = { id -> names[id] }
        lookup
    }
    val myMentionId = remember(group) { group?.members?.firstOrNull { it.isMe }?.let { Mentions.id(it.key) } }
    // Before sending: "@Name" (as I see it, or their own name) → member reference.
    val mentionTokens = remember(group) {
        group?.members?.filter { !it.isMe }?.flatMap { m -> val id = Mentions.id(m.key); listOf(m.name to id, m.rosterName to id) }.orEmpty()
    }
    val withMentions: (String) -> String = { text -> if (c.isGroup) Mentions.tokenize(text, mentionTokens) else text }
    // Name of who wrote the quoted message: "You" for mine.
    val you = stringResource(R.string.group_you)
    val authorOf: (Message) -> String = { q -> if (q.outgoing || c.isVault) you else q.senderName ?: c.name }
    // Tap on the quote: go back to the original message, briefly highlighted.
    var flashId by remember { mutableStateOf<Long?>(null) }
    val jumpTo: (Message) -> Unit = { q ->
        val index = messages.indexOfFirst { it.id == q.id }
        if (index >= 0) scope.launch {
            listState.animateScrollToItem(index + 1) // +1: the banner at the top
            flashId = q.id
            kotlinx.coroutines.delay(1_200)
            flashId = null
        }
    }
    // Opened from "starred" or search: go straight to that message.
    var focusDone by remember { mutableStateOf(false) }
    LaunchedEffect(messages.size) {
        val id = focusMessageId ?: return@LaunchedEffect
        if (focusDone) return@LaunchedEffect
        messages.firstOrNull { it.id == id }?.let {
            focusDone = true
            kotlinx.coroutines.delay(150) // after the initial scroll to the bottom
            jumpTo(it)
        }
    }
    // Search in the chat: results newest first; ▲ goes back in time, ▼ forward.
    val searchHits = remember(messages, searchQuery, searching) {
        val q = searchQuery.trim()
        if (!searching || q.isEmpty()) emptyList()
        else messages.filter { searchText(it, mentionNameOf).contains(q, ignoreCase = true) }.map { it.id }.reversed()
    }
    val showHit: (Int) -> Unit = { i ->
        searchPos = i
        searchHits.getOrNull(i)?.let { id -> messages.firstOrNull { it.id == id }?.let(jumpTo) }
    }
    LaunchedEffect(searchHits) { showHit(0) }
    BackHandler(enabled = searching) { searching = false; searchQuery = "" }

    var confirmDelete by remember { mutableStateOf(false) }
    var secureTwinDialog by remember { mutableStateOf(false) }
    var forwardIds by remember { mutableStateOf<List<Long>?>(null) }
    val toggle: (Message) -> Unit = { m ->
        // Files being received cannot be deleted while the transfer is in progress.
        if (m.state != MessageState.RECEIVING) {
            if (m.id in selected) selected.remove(m.id) else selected.add(m.id)
        }
    }
    BackHandler(enabled = selectionMode) { exitSelection() }
    LaunchedEffect(messages) { selected.retainAll(messages.map { it.id }.toSet()) }

    ChatPart {
    // Warning before saving: the copy on the phone is NOT encrypted.
    confirmSave?.let { m ->
        AlertDialog(
            onDismissRequest = { confirmSave = null },
            title = { Text(stringResource(R.string.chat_save_title)) },
            text = { Text(stringResource(R.string.chat_save_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSave = null
                    toSave = m
                    saveFile.launch(m.body)
                }) { Text(stringResource(R.string.chat_save_anyway)) }
            },
            dismissButton = { TextButton(onClick = { confirmSave = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    if (secureTwinDialog) {
        AlertDialog(
            onDismissRequest = { secureTwinDialog = false },
            title = { Text(stringResource(R.string.secure_twin_title)) },
            text = { Text(stringResource(R.string.secure_twin_text, c.name)) },
            confirmButton = {
                TextButton(onClick = {
                    secureTwinDialog = false
                    viewModel.createSecureTwin { id -> onOpenChat(id, "") }
                }) { Text(stringResource(R.string.secure_twin_create)) }
            },
            dismissButton = { TextButton(onClick = { secureTwinDialog = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    if (confirmDelete) {
        // "For everyone" only if they are all my messages, in a chat with others I can write to.
        val chosen = messages.filter { it.id in selected }
        val forEveryone = chosen.isNotEmpty() && chosen.all { it.outgoing && it.kind != MessageKind.EVENT } &&
            !c.isVault && !c.isInvited && !c.blocked && (!c.isGroup || group?.isActive == true)
        val doDelete: (Boolean) -> Unit = { everyone ->
            // If the playing video is among the deleted ones, close it first.
            val keys = chosen.map { it.storageKey }
            if (video.playingKey in keys) video.stop()
            if (audio.playingKey in keys) audio.stop()
            if (everyone) viewModel.deleteForEveryone(selected.toList()) else viewModel.delete(selected.toList())
            exitSelection()
            confirmDelete = false
        }
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(pluralStringResource(R.plurals.chat_delete_title, selected.size, selected.size)) },
            text = {
                Text(
                    when {
                        !forEveryone -> stringResource(R.string.chat_delete_text, c.name)
                        c.isGroup -> stringResource(R.string.chat_delete_everyone_group_text)
                        else -> stringResource(R.string.chat_delete_everyone_text, c.name)
                    }
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    if (forEveryone) {
                        TextButton(onClick = { doDelete(true) }) {
                            Text(stringResource(R.string.chat_delete_for_everyone), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(onClick = { doDelete(false) }) {
                        Text(
                            stringResource(if (forEveryone) R.string.chat_delete_for_me else R.string.action_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.action_cancel)) }
                }
            },
        )
    }
    }

    // ⋮ menu: info, archive, block, clear, delete (same actions as long press in the list).
    val onAction = rememberChatActionHandler(
        onOpenInfo = { onOpenContact() },
        onDeleted = onBack,
        onSelectMessages = { selectMode = true },
    )

    // Forwarding the chosen messages to another chat (or to the Vault).
    val vaultName = stringResource(R.string.vault_name)
    val res = androidx.compose.ui.platform.LocalResources.current
    ChatPart {
    forwardIds?.let { ids ->
        ForwardDialog(
            loadTargets = { viewModel.forwardTargets(vaultName) },
            onDismiss = { forwardIds = null },
            onPick = { target ->
                forwardIds = null
                exitSelection()
                viewModel.forward(ids, target.id) { n ->
                    val name = if (target.isVault) res.getString(R.string.vault_title) else target.name
                    Toast.makeText(
                        context,
                        if (n > 0) res.getString(R.string.forward_done, name) else res.getString(R.string.forward_nothing),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
    }
    }

    // Emoji panel (as on WhatsApp): takes the keyboard's place and alternates with it.
    var emojiPanel by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }
    val imeVisible = WindowInsets.isImeVisible
    LaunchedEffect(imeVisible) { if (imeVisible) emojiPanel = false } // tastiera aperta = pannello chiuso
    // While the keyboard opens the chat stays "pinned" to the bottom: the latest messages
    // move above the keyboard instead of ending up under it.
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(imeBottom) {
        if (imeBottom > 0 && messages.isNotEmpty() && !selectionMode) listState.scrollToItem(messages.size)
    }
    BackHandler(enabled = emojiPanel) { emojiPanel = false }
    // "Reply": the message goes above the input field and the keyboard opens.
    val startReply: (Message) -> Unit = { m ->
        replyingTo = m
        exitSelection()
        emojiPanel = false
        runCatching { inputFocus.requestFocus() }
        keyboard?.show()
    }
    BackHandler(enabled = replyingTo != null && !selectionMode && !emojiPanel) { replyingTo = null }

    ChatColumn(
        Modifier
            .fillMaxSize()
            .background(ChatBackground)
            .imePadding(),
    ) {
        // A single message selected: you can react with an emoji (as in other chats)
        // and, if it is my text, edit it.
        val target = if (selectionMode) selected.singleOrNull()?.let { id -> messages.firstOrNull { it.id == id } } else null
        if (selectionMode) {
            // What "Edit" changes: my text, or the caption of my photo/video/file. A whole album
            // selected counts as its captioned item.
            val editTarget = target ?: albums.anchors.values
                .firstOrNull { a -> a.size == selected.size && a.all { it.id in selected } }
                ?.singleOrNull { it.caption != null }
            val editable = editTarget != null && editTarget.outgoing && editTarget.state != MessageState.REJECTED && !c.blocked && when (editTarget.kind) {
                MessageKind.TEXT -> com.example.tuio.data.Polls.parse(editTarget.body) == null &&
                    com.example.tuio.data.Locations.parse(editTarget.body) == null
                MessageKind.FILE -> editTarget.caption != null && !editTarget.isViewOnce
                MessageKind.EVENT -> false
            }
            val chosen = messages.filter { it.id in selected }
            val forwardable = chosen.any { it.state !in NOT_FORWARDABLE && !it.isViewOnce && it.expireMs == null }
            val allStarred = chosen.isNotEmpty() && chosen.all { it.starred }
            // Selection ⋮ menu: pin to top, message info (groups). Icon null = taken from the
            // label's leading emoji.
            val more = buildList<Triple<String, ImageVector?, () -> Unit>> {
                fun add(item: Pair<String, () -> Unit>) = add(Triple(item.first, null, item.second))
                if (target != null && target.state !in NOT_REPLYABLE && (canWrite || c.isVault)) {
                    val isPinned = c.pinnedMessage == target.uuid
                    add(stringResource(if (isPinned) R.string.action_unpin_message else R.string.action_pin_message) to {
                        viewModel.pinMessage(if (isPinned) null else target.uuid)
                        exitSelection()
                    })
                }
                // Info (when sent, delivered, read; in groups by whom): any of my messages,
                // of any type. Not in the Vault (there is no recipient).
                if (target != null && target.outgoing && !c.isVault && !target.isScheduled) {
                    add(stringResource(R.string.action_message_info) to { infoFor = target; exitSelection() })
                }
                // Scheduled message: send it right away, or pick another time.
                if (target != null && target.isScheduled && canWrite) {
                    // No emoji in these labels (also used as dialog titles): explicit icons.
                    add(Triple(stringResource(R.string.schedule_send_now), KumoIcons.Send, { viewModel.sendScheduledNow(target.id); exitSelection() }))
                    add(Triple(stringResource(R.string.schedule_change_time), KumoIcons.Scheduled, { rescheduleFor = target; exitSelection() }))
                }
                // Copy the text (mentions with names, readable polls). Not for timed messages:
                // once copied they would stay forever (as with forwarding).
                if (target != null && target.kind == MessageKind.TEXT && target.state !in NOT_FORWARDABLE && target.expireMs == null) {
                    val copiedText = stringResource(R.string.message_copied)
                    add(stringResource(R.string.action_copy_message) to {
                        val text = com.example.tuio.data.Polls.plain(Mentions.plain(target.body, mentionNameOf))
                        copySensitive(context, "message", text)
                        Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                        exitSelection()
                    })
                }
                // Groups: reply privately to the author (only if they are my contact).
                val author = if (target != null && c.isGroup && !target.outgoing) {
                    group?.members?.firstOrNull { it.contactId == target.senderId && it.isContact && !it.blocked }
                } else null
                if (target != null && author != null) {
                    add(stringResource(R.string.action_reply_private, author.name) to {
                        val snippet = com.example.tuio.data.Polls.plain(Mentions.plain(target.body, mentionNameOf)).replace('\n', ' ').take(200)
                        val quote = if (target.kind == MessageKind.TEXT) "❝ $snippet ❞\n" else ""
                        exitSelection()
                        onOpenChat(author.contactId!!, quote)
                    })
                }
            }
            SelectionTopBar(
                secure = c.isTorOnly,
                starred = allStarred,
                onStar = if (chosen.isNotEmpty()) ({ viewModel.star(chosen.map { it.id }, !allStarred); exitSelection() }) else null,
                more = more,
                count = selected.size,
                onCancel = exitSelection,
                onSelectAll = {
                    // All except files still being received (they cannot be deleted during the transfer).
                    val all = messages.filter { it.state != MessageState.RECEIVING }.map { it.id }
                    if (selected.size == all.size) selected.clear() else { selected.clear(); selected.addAll(all) }
                },
                onForward = if (forwardable) ({ forwardIds = chosen.map { it.id } }) else null,
                onDelete = if (selected.isNotEmpty()) ({ confirmDelete = true }) else null,
                onEdit = if (editable) ({ editing = editTarget }) else null,
                onReply = if (target != null && canWrite && target.state !in NOT_REPLYABLE) ({ startReply(target) }) else null,
            )
        } else if (searching) {
            ChatSearchBar(
                query = searchQuery,
                onQuery = { searchQuery = it },
                position = searchPos,
                total = searchHits.size,
                onPrev = { if (searchHits.isNotEmpty()) showHit((searchPos + 1) % searchHits.size) },
                onNext = { if (searchHits.isNotEmpty()) showHit((searchPos - 1 + searchHits.size) % searchHits.size) },
                onClose = { searching = false; searchQuery = "" },
            )
        } else {
            ChatTopBar(
                c, online, group, onBack, onOpenContact, onOpenMedia,
                onSearch = { searching = true },
                onMute = { if (c.isMuted()) viewModel.setMuted(null) else muteDialog = true },
                onWallpaper = { wallPicker = true },
                onCall = if (c.canCall) startCall else null,
            onVideoCall = if (c.canCall && com.example.tuio.net.CallVideo.supported) startVideoCall else null,
                // Fast chat: the secure chat with the same person (created without SMS) or, if it exists, open it.
                onSecureTwin = if (c.mode == com.example.tuio.data.ConnectionMode.FAST && c.status == ContactStatus.ACTIVE && !c.blocked && !c.isVault && !c.isGroup) ({
                    val twin = c.twinId
                    if (twin != null) onOpenChat(twin, "") else secureTwinDialog = true
                }) else null,
            ) { onAction(it, c) }
        }
        // Under the bar: secure chat offer and pinned message (tap to go there).
        if (!selectionMode && !searching) {
            // The Fast contact offers the secure chat: it is created only if I accept.
            if (c.twinOffer != null) {
                SecureTwinOfferBar(
                    name = c.name,
                    onAccept = { viewModel.acceptSecureTwin { id -> onOpenChat(id, "") } },
                    onIgnore = { viewModel.ignoreSecureTwin() },
                )
            }
            val pinned = c.pinnedMessage?.let { u -> messages.firstOrNull { it.uuid == u } }
            if (pinned != null) {
                PinnedBar(
                    text = quoteSnippet(pinned, mentionNameOf),
                    onClick = { jumpTo(pinned) },
                    onRemove = if (canWrite || c.isVault) ({ viewModel.pinMessage(null) }) else null,
                )
            }
        }
        // Messages that cannot be delivered: warning and prompt to reconnect.
        val oldestQueued = messages.filter { it.outgoing && it.state == MessageState.QUEUED }.minOfOrNull { it.timestamp }
        if (!c.isInvited) deliveryProblem(c, oldestQueued)?.let { problem -> DeliveryWarning(c.name, problem, onReconnect) }

        // The reaction bar floats ABOVE the chat: it does not move the messages (it used to push the
        // selected one down, ending up hidden under the input field).
        Box(Modifier.weight(1f).fillMaxWidth()) {
        ChatBackdrop(chatWall ?: defaultWall, Modifier.matchParentSize())
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            // A bit of extra space at the bottom: reactions under the last message stay visible.
            contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 22.dp),
        ) {
            item(key = "security") { SecurityNotice(c, group, onOpenContact) }
            itemsIndexed(messages, key = { _, m -> m.id }) { index, m ->
                // Album: items after the first are drawn inside its bubble.
                if (m.id in albums.hidden) return@itemsIndexed
                val prev = messages.getOrNull(index - 1)
                // Consecutive bubbles from the same sender: no "tail" and less spacing.
                val grouped = prev != null && prev.outgoing == m.outgoing && prev.senderId == m.senderId &&
                    sameDay(prev.timestamp, m.timestamp)
                // Day chip, unread divider and spacing above the bubble: measured, so the reaction
                // bar goes right above the bubble and not above "Today" / "1 unread message".
                Column(Modifier.fillMaxWidth().onSizeChanged { headerPx[m.id] = it.height }) {
                    if (prev == null || !sameDay(prev.timestamp, m.timestamp)) DayChip(dayLabel(m.timestamp))
                    unreadMarker?.takeIf { it.first == m.id }?.let { UnreadDivider(it.second) }
                    Spacer(Modifier.size(if (grouped) 2.dp else 8.dp))
                }
                val album = albums.anchors[m.id]
                // Group notices ("Ivan changed the group photo"): centered, without a bubble.
                if (album != null) {
                    val ids = album.map { it.id }
                    val toggleAll: () -> Unit = {
                        if (ids.all { it in selected }) selected.removeAll(ids)
                        else ids.forEach { if (it !in selected) selected.add(it) }
                    }
                    AlbumBubble(
                        items = album,
                        tail = !grouped,
                        selected = ids.all { it in selected },
                        selectionMode = selectionMode,
                        showTicks = !c.isVault,
                        senderName = if (c.isGroup && !m.outgoing && !grouped) m.senderName else null,
                        senderColor = senderColor(m.senderId ?: 0L),
                        thumbnail = { viewModel.albumThumb(it) },
                        onSelectAll = toggleAll,
                        onOpenItem = openAlbumItem,
                        onOpenAll = { albumOpen = m.id },
                        onDownload = { viewModel.download(it.id) },
                        onShowHistory = { historyFor = it },
                    )
                } else if (m.kind == MessageKind.EVENT) GroupEventRow(m) else when (m.state) {
                    MessageState.PENDING_APPROVAL -> PendingMessage(
                        senderName = c.name,
                        message = m,
                        onAccept = {
                            viewModel.accept(m.id)
                            // On the first accepted message we suggest auto-accept.
                            if (!c.autoAccept) firstRequestDialog = true
                        },
                        onReject = { viewModel.reject(m.id) },
                    )
                    else -> Bubble(
                        m = m,
                        tail = !grouped,
                        video = video,
                        audio = audio,
                        mentionNameOf = mentionNameOf,
                        myMentionId = myMentionId,
                        senderName = m.senderName ?: c.name,
                        // Groups: the author's name above the first bubble of each series.
                        showSender = c.isGroup && !m.outgoing && !grouped && m.senderName != null,
                        selected = m.id in selected,
                        selectionMode = selectionMode,
                        onSelect = { toggle(m) },
                        thumbnail = { viewModel.thumbnail(m) },
                        animated = { viewModel.animated(m) },
                        onVote = { choices -> viewModel.vote(m, choices) },
                        canVote = canWrite && c.isGroup,
                        you = you,
                        onOpen = {
                            when {
                                selectionMode -> toggle(m)
                                // "View once": opens only once, inside Kumo, then the file disappears.
                                m.isViewOnce -> if (!m.outgoing && m.viewOnce == 1) {
                                    if (m.isVideo) {
                                        video.pause()
                                        audio.pause()
                                        onceVideoId = m.id
                                        onceVideo.playFullscreen(m.storageKey)
                                    } else {
                                        onceImage = m
                                    }
                                }
                                m.isImage -> viewerFor = m // dentro Kumo, a schermo intero
                                else -> open(m)            // documents: with another app (with warning)
                            }
                        },
                        onSave = { confirmSave = m },
                        onDownload = { viewModel.download(m.id) },
                        onLink = openLink,
                        onShowReactions = { reactionsFor = m },
                        onShowHistory = { historyFor = m },
                        onOpenPlace = { viewPlace = it },
                        // Vault: no recipient, so no delivery ticks.
                        showTicks = !c.isVault,
                        quoteAuthor = m.quoted?.let(authorOf),
                        onQuoteClick = { m.quoted?.let(jumpTo) },
                        // Drag the bubble to the right to reply (as in other apps).
                        onSwipeReply = if (canWrite && m.state !in NOT_REPLYABLE) ({ startReply(m) }) else null,
                        highlighted = m.id == flashId,
                    )
                }
            }
        }
        if (target != null && target.state !in NOT_REACTABLE && !c.blocked && !c.isVault) {
            // As in other apps: the reaction bar just above the chosen message (or below, if the
            // message is at the top of the screen). It follows the message if the chat scrolls.
            val barPx = with(LocalDensity.current) { 64.dp.roundToPx() }
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.firstOrNull { it.key == target.id }
            // Top of the bubble itself: below the day chip / unread divider of its list item.
            val bubbleTop = item?.let { it.offset + (headerPx[target.id] ?: 0) }
            val barY = when {
                item == null || bubbleTop == null -> 0
                bubbleTop - barPx >= 0 -> bubbleTop - barPx
                else -> item.offset + item.size
            }.coerceIn(0, (layout.viewportEndOffset - barPx).coerceAtLeast(0))
            Box(Modifier.align(Alignment.TopCenter).offset { androidx.compose.ui.unit.IntOffset(0, barY) }) {
                ReactionBar(
                    current = target.myReaction,
                    onPick = { emoji -> viewModel.react(target, emoji); selected.clear() },
                    onMore = { reactionPickerFor = target },
                )
            }
        }
        }

        // ------------------------------------------------ Input bar (absent if the contact is blocked)
        val groupClosed = c.isGroup && group?.isActive != true
        replyingTo?.takeIf { canWrite }?.let { r ->
            ReplyComposerBar(author = authorOf(r), quoted = r, color = quoteColor(r), nameOf = mentionNameOf) { replyingTo = null }
        }
        // "@" in groups: the members matching what is being typed, to tap.
        val mentionQuery = if (c.isGroup && canWrite) mentionQueryAt(draft.text.toString(), draft.selection.start) else null
        if (mentionQuery != null) {
            val matches = group?.members.orEmpty().filter { !it.isMe }.filter {
                mentionQuery.isEmpty() || it.rosterName.contains(mentionQuery, ignoreCase = true) || it.name.contains(mentionQuery, ignoreCase = true)
            }.take(5)
            if (matches.isNotEmpty()) {
                MentionSuggestions(matches) { member ->
                    draft.edit {
                        val cursor = selection.start
                        val at = toString().lastIndexOf('@', (cursor - 1).coerceAtLeast(0))
                        if (at >= 0) {
                            // The name as I see it: on send it becomes the member reference.
                            val inserted = "@${member.name} "
                            replace(at, cursor, inserted)
                            placeCursorBeforeCharAt(at + inserted.length)
                        }
                    }
                }
            }
        }
        if (c.blocked) {
            BlockedBar(c.name) { onAction(ChatAction.UNBLOCK, c) }
        } else if (groupClosed) {
            GroupClosedBar(group?.state == com.example.tuio.data.GroupState.REMOVED) { onAction(ChatAction.DELETE, c) }
        } else Row(
            Modifier
                .fillMaxWidth()
                // With the emoji panel open, the system bar space goes below the panel.
                .then(if (emojiPanel) Modifier else Modifier.navigationBarsPadding())
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (voiceDraft != null) {
                // Listening before sending: delete, ▶, waveform, duration (send = round button).
                Surface(color = Bar, shape = RoundedCornerShape(26.dp), modifier = Modifier.weight(1f).heightIn(min = 50.dp)) {
                    VoiceDraftBar(voiceDraft!!, onDelete = deleteVoiceDraft, modifier = Modifier.heightIn(min = 50.dp))
                }
            } else if (recorder.recording) {
                // Recording: ● time, live waveform, delete, stop-and-listen, send.
                Surface(color = Bar, shape = RoundedCornerShape(26.dp), modifier = Modifier.weight(1f).heightIn(min = 50.dp)) {
                    Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { recorder.cancel() }) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.chat_voice_cancel), tint = MaterialTheme.colorScheme.error)
                        }
                        Text("●", color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(8.dp))
                        Text(formatClock(recorder.elapsedMs), color = TextPrimary)
                        Spacer(Modifier.width(10.dp))
                        LiveWaveform(recorder.levels, Modifier.weight(1f))
                        val reviewLabel = stringResource(R.string.chat_voice_review)
                        IconButton(onClick = reviewRecording, modifier = Modifier.semantics { contentDescription = reviewLabel }) {
                            // Stop square: the recording stops and can be listened to.
                            Box(Modifier.size(26.dp).border(2.dp, MaterialTheme.colorScheme.error, CircleShape), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.error))
                            }
                        }
                    }
                }
            } else Surface(color = Bar, shape = RoundedCornerShape(26.dp), modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 😊 opens the emoji instead of the keyboard; ⌨️ returns to the keyboard.
                    val emojiLabel = stringResource(if (emojiPanel) R.string.chat_keyboard else R.string.chat_emoji)
                    IconButton(
                        onClick = {
                            if (emojiPanel) {
                                emojiPanel = false
                                inputFocus.requestFocus()
                                keyboard?.show()
                            } else {
                                keyboard?.hide()
                                emojiPanel = true
                            }
                        },
                        modifier = Modifier.semantics { contentDescription = emojiLabel },
                    ) {
                        KumoIcon(if (emojiPanel) KumoIcons.Keyboard else KumoIcons.Emoji, null, 26.dp)
                    }
                    TextField(
                        state = draft,
                        inputTransformation = androidx.compose.foundation.text.input.InputTransformation
                            .maxLength(TuIoRepository.MAX_TEXT_CHARS),
                        placeholder = { Text(stringResource(R.string.chat_input_hint), color = TextSecondary) },
                        lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.MultiLine(1, 6),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            cursorColor = Accent,
                        ),
                        // GIFs, stickers and images inserted from the keyboard (e.g. Gboard) or pasted:
                        // sent as encrypted attachments, like those from the gallery.
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(inputFocus)
                            .receiveImages { uri ->
                                // Copy right away (see stagePasted), then the usual dialog with caption.
                                scope.launch {
                                    val staged = viewModel.stagePasted(uri)
                                    if (staged == null) toast(R.string.chat_error_file_read)
                                    else {
                                        // A previous one still pending (never sent): its copy is deleted.
                                        pendingMedia?.captureFile?.let(viewModel::discardCapture)
                                        pendingMedia = PendingMedia(staged.second, false, viewOnce = false, captureFile = staged.first)
                                    }
                                }
                            },
                    )
                    Box {
                        val attachLabel = stringResource(R.string.chat_attach)
                        IconButton(onClick = { attachMenu = true }, modifier = Modifier.semantics { contentDescription = attachLabel }) {
                            KumoIcon(KumoIcons.Attach, null, 26.dp)
                        }
                        DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                            KumoMenuItem(stringResource(R.string.chat_attach_photo), { attachMenu = false; openCamera(false) })
                            KumoMenuItem(stringResource(R.string.chat_attach_video), { attachMenu = false; openCamera(true) })
                            KumoMenuItem(stringResource(R.string.chat_attach_gallery), { attachMenu = false; attachKind = AttachKind.IMAGE })
                            KumoMenuItem(stringResource(R.string.chat_attach_document), { attachMenu = false; attachKind = AttachKind.DOCUMENT })
                            if (!c.isVault) {
                                KumoMenuItem(stringResource(R.string.chat_attach_view_once), { attachMenu = false; attachKind = AttachKind.ONCE })
                                // Timed message: text (and attachment) that disappears after reading.
                                KumoMenuItem(stringResource(R.string.chat_attach_timed), { attachMenu = false; timedDialog = true })
                            }
                            KumoMenuItem(stringResource(R.string.chat_attach_location), { attachMenu = false; locationDialog = true })
                            if (c.isGroup) {
                                KumoMenuItem(stringResource(R.string.poll_create), { attachMenu = false; pollDialog = true })
                            }
                        }
                        AttachSourceFlow(
                            kind = attachKind,
                            onClose = { attachKind = null },
                            onFromPhone = { kind ->
                                when (kind) {
                                    AttachKind.IMAGE -> pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                                    AttachKind.ONCE -> pickOnce.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                                    AttachKind.DOCUMENT -> pickFile.launch(arrayOf("*/*"))
                                }
                            },
                            loadImages = { viewModel.kumoMedia() },
                            loadDocuments = { viewModel.kumoDocuments() },
                            thumbnail = { viewModel.albumThumb(it) },
                            onPick = { m -> viewModel.sendExisting(m) },
                            onPickMany = { list, caption ->
                                if (attachKind == AttachKind.ONCE) {
                                    list.firstOrNull()?.let { viewModel.sendExistingAs(it, toast, viewOnce = true) }
                                } else {
                                    viewModel.sendExistingMany(list, caption)
                                }
                            },
                        )
                        pendingAlbum?.let { uris ->
                            SendAlbumDialog(
                                uris = uris,
                                // Vault: usually the original is kept.
                                defaultHd = sendHd || c.isVault,
                                onSend = { hd, caption ->
                                    pendingAlbum = null
                                    if (!hd && uris.any(isVideo)) toast(R.string.chat_preparing_video)
                                    viewModel.sendFiles(uris, toast, takeReply(), hd = hd, caption = caption)
                                },
                                onCancel = { pendingAlbum = null },
                            )
                        }
                        if (timedDialog) {
                            TimedMessageDialog(
                                onSend = { text, items, ms ->
                                    timedDialog = false
                                    if (items.isEmpty()) {
                                        viewModel.send(text, takeReply(), expireMs = ms)
                                    } else {
                                        if (!sendHd && items.any { it.isVideo }) toast(R.string.chat_preparing_video)
                                        viewModel.sendTimedMedia(items, text, ms, sendHd, toast)
                                    }
                                },
                                onDismiss = { timedDialog = false },
                                loadMedia = { viewModel.kumoMedia() },
                                thumbnail = { viewModel.albumThumb(it) },
                            )
                        }
                        pendingMedia?.let { media ->
                            SendMediaDialog(
                                media = media,
                                defaultHd = sendHd || c.isVault,
                                onSend = { hd, caption ->
                                    pendingMedia = null
                                    // Downscaling a video takes a few seconds: the message appears when ready.
                                    if (!hd && media.video) toast(R.string.chat_preparing_video)
                                    val capture = media.captureFile
                                    if (capture != null) viewModel.sendCaptured(capture, media.uri, toast, takeReply(), hd = hd, caption = caption)
                                    else viewModel.sendFile(media.uri, toast, takeReply(), viewOnce = media.viewOnce, hd = hd, caption = caption)
                                },
                                onCancel = {
                                    pendingMedia = null
                                    // Camera photo/video not sent: the plaintext copy is deleted.
                                    media.captureFile?.let(viewModel::discardCapture)
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(6.dp))
            // Round button: sends the text; with an empty field it becomes a microphone (as in other apps).
            val hasText = draft.text.isNotBlank()
            Box(
                Modifier
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(KumoIcons.ActionGradient)
                    .combinedClickable(
                        // Hold on send with some text: schedule it for later (not in the Vault).
                        onLongClickLabel = if (hasText && !c.isVault) stringResource(R.string.schedule_title) else null,
                        onLongClick = if (hasText && !c.isVault && voiceDraft == null && !recorder.recording) ({ scheduleDialog = true }) else null,
                    ) {
                        when {
                            voiceDraft != null -> sendVoiceDraft()
                            recorder.recording -> finishRecording()
                            hasText -> {
                                viewModel.send(withMentions(draft.text.toString().trim()), takeReply())
                                draft.edit { replace(0, length, "") }
                            }
                            else -> onMic()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (hasText || recorder.recording || voiceDraft != null) {
                    KumoIcon(KumoIcons.SendPlane, stringResource(R.string.chat_send), 26.dp)
                } else {
                    KumoIcon(KumoIcons.MicWhite, stringResource(R.string.chat_mic), 26.dp)
                }
            }
        }

        // ------------------------------------------------ Emoji panel
        // Official Android picker: all emoji, recents and skin tones.
        if (emojiPanel && !c.blocked && !groupClosed) {
            AndroidView(
                factory = { ctx ->
                    EmojiPickerView(ctx).apply {
                        setBackgroundColor(Bar.toArgb())
                        setOnEmojiPickedListener { item -> draft.insertAtCursor(item.emoji) }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Bar)
                    .navigationBarsPadding()
                    .height(300.dp),
            )
        }
    }

    ChatPart {
    editing?.let { m ->
        val isCaption = m.kind == MessageKind.FILE
        EditMessageDialog(
            original = if (isCaption) m.caption.orEmpty() else Mentions.plain(m.body, mentionNameOf),
            isCaption = isCaption,
            onDismiss = { editing = null },
            onSave = { text ->
                viewModel.edit(m, if (isCaption) text else withMentions(text))
                editing = null
                selected.clear()
            },
        )
    }
    historyFor?.let { m ->
        // Always the up-to-date version of the message (it may be edited while open).
        EditHistoryDialog(messages.firstOrNull { it.id == m.id } ?: m, mentionNameOf) { historyFor = null }
    }
    reactionsFor?.let { m ->
        // Reloaded on every chat change: whoever adds or removes a reaction shows up right away.
        val current = messages.firstOrNull { it.id == m.id }
        val entries by produceState<List<TuIoRepository.ReactionEntry>?>(null, current) {
            value = current?.let { viewModel.reactionDetails(it) }.orEmpty()
        }
        ReactionsDialog(entries, onDismiss = { reactionsFor = null })
    }

    albumOpen?.let { anchor ->
        val items = albums.anchors[anchor]
        if (items == null) {
            // The album is gone (messages deleted): the grid closes.
            LaunchedEffect(anchor) { albumOpen = null }
        } else {
            AlbumGridDialog(
                items = items,
                thumbnail = { viewModel.albumThumb(it) },
                onOpenItem = openAlbumItem,
                onDownload = { viewModel.download(it.id) },
                onClose = { albumOpen = null },
            )
        }
    }
    viewerFor?.let { m ->
        FullscreenImage(
            title = m.body,
            animated = m.isAnimatable,
            loadBitmap = { viewModel.fullImage(m) },
            loadAnimated = { viewModel.animated(m) },
            onClose = { viewerFor = null },
            // Timed: only inside Kumo (no "open with" nor save).
            onOpenExternal = if (canOpenExternally(m)) ({ open(m) }) else null,
            onSave = if (canSave(m)) ({ confirmSave = m }) else null,
        )
    }

    onceImage?.let { m ->
        FullscreenImage(
            title = stringResource(R.string.view_once_photo),
            animated = m.isAnimatable,
            loadBitmap = { viewModel.fullImage(m) },
            loadAnimated = { viewModel.animated(m) },
            onClose = { onceImage = null; viewModel.viewOnceOpened(m.id) },
            onOpenExternal = null,
            onSave = null,
        )
    }
    if (wallPicker) {
        WallpaperPicker(com.example.tuio.data.WallSlot.Chat(c.id), current = chatWall, onDismiss = { wallPicker = false })
    }
    if (scheduleDialog) {
        val doneText = stringResource(R.string.schedule_done, "%s")
        val locale = scheduleLocale()
        ScheduleDialog(
            current = null,
            onPick = { at ->
                val text = draft.text.toString().trim()
                if (text.isNotEmpty()) {
                    viewModel.send(withMentions(text), takeReply(), scheduledAt = at)
                    draft.edit { replace(0, length, "") }
                    Toast.makeText(context, doneText.replace("%s", formatSchedule(at, locale)), Toast.LENGTH_SHORT).show()
                }
                scheduleDialog = false
            },
            onDismiss = { scheduleDialog = false },
        )
    }
    rescheduleFor?.let { m ->
        ScheduleDialog(
            current = m.scheduledAt,
            onPick = { at -> viewModel.reschedule(m.id, at); rescheduleFor = null },
            onDismiss = { rescheduleFor = null },
        )
    }
    if (muteDialog) {
        MuteDialog(onPick = { viewModel.setMuted(it); muteDialog = false }, onDismiss = { muteDialog = false })
    }
    if (pollDialog) {
        PollDialog(
            onSend = { q, options, multi -> viewModel.sendPoll(q, options, multi); pollDialog = false },
            onDismiss = { pollDialog = false },
        )
    }
    if (locationDialog) {
        LocationPickerDialog(
            onSend = { lat, lon, label ->
                com.example.tuio.data.Locations.encode(lat, lon, label)?.let { viewModel.send(it, takeReply()) }
                locationDialog = false
            },
            onDismiss = { locationDialog = false },
        )
    }
    viewPlace?.let { p -> LocationViewerDialog(p, onDismiss = { viewPlace = null }) }
    infoFor?.let { m ->
        MessageInfoDialog(
            contactName = if (c.isGroup) null else c.name,
            load = { viewModel.messageInfo(m, c.isGroup) },
            onDismiss = { infoFor = null },
        )
    }

    reactionPickerFor?.let { target ->
        ReactionPickerDialog(
            onPick = { emoji ->
                viewModel.react(target, emoji)
                reactionPickerFor = null
                selected.clear()
            },
            onDismiss = { reactionPickerFor = null },
        )
    }

    if (firstRequestDialog) {
        AlertDialog(
            onDismissRequest = { firstRequestDialog = false },
            title = { Text(stringResource(R.string.chat_auto_title)) },
            text = { Text(stringResource(R.string.chat_auto_text, c.name)) },
            confirmButton = {
                TextButton(onClick = { viewModel.acceptAlways(); firstRequestDialog = false }) { Text(stringResource(R.string.chat_auto_always)) }
            },
            dismissButton = {
                TextButton(onClick = { firstRequestDialog = false }) { Text(stringResource(R.string.chat_auto_ask)) }
            },
        )
    }
    }
}

/**
 * NON-inline containers for [ChatScreen]: Column and the dialog blocks would be copied into a
 * single huge method, which Android cannot optimize ("exceeds compiler instruction limit") and
 * which would therefore always run in slow mode. This way each part is its own method.
 */
@Composable
private fun ChatColumn(modifier: Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    Column(modifier, content = content)

@Composable
private fun ChatPart(content: @Composable () -> Unit) = content()

/** Warning when messages don't get through: red if the contact refuses us, orange if unreachable. */
@Composable
private fun DeliveryWarning(name: String, problem: DeliveryProblem, onReconnect: () -> Unit) {
    val refused = problem == DeliveryProblem.REFUSED
    Surface(color = if (refused) Color(0xFF4A1D24) else Color(0xFF4A3410)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                if (refused) stringResource(R.string.chat_refused_title, name) else stringResource(R.string.chat_unreachable_title),
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
            )
            Text(
                if (refused) stringResource(R.string.chat_refused_text) else stringResource(R.string.chat_unreachable_text, name),
                style = MaterialTheme.typography.bodySmall,
                color = TextPrimary.copy(alpha = 0.85f),
            )
            OutlinedButton(onClick = onReconnect) { Text(stringResource(R.string.chat_reconnect).noEmoji()) }
        }
    }
}

/**
 * Bar shown during selection: back, how many messages, reply, ⭐, delete, forward and ⋮ menu
 * (edit, pin, info, copy, …, select all). Buttons without an action (null) are hidden or
 * disabled.
 */
@Composable
private fun SelectionTopBar(
    count: Int,
    onCancel: () -> Unit,
    onSelectAll: () -> Unit,
    onForward: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onEdit: (() -> Unit)?,
    onReply: (() -> Unit)? = null,
    /** ⭐ starred: [starred] = all selected ones already are (a tap unstars them). */
    starred: Boolean = false,
    onStar: (() -> Unit)? = null,
    /** ⋮ menu items (pin to top, message info): text, explicit icon or null (from the leading emoji), action. */
    more: List<Triple<String, ImageVector?, () -> Unit>> = emptyList(),
    /** Secure chat (Tor only): same dark red bar as the header. */
    secure: Boolean = false,
) {
    var moreMenu by remember { mutableStateOf(false) }
    // Only the main actions in the bar (as in other apps); the rest goes in the ⋮ menu:
    // edit at the top, "select all" at the bottom (only needed to clear a chat).
    val editLabel = stringResource(R.string.chat_edit)
    val selectAllLabel = stringResource(R.string.select_all)
    // (testo, icona esplicita o null = ricavata dall'emoji iniziale, azione)
    val menu = buildList<Triple<String, ImageVector?, () -> Unit>> {
        if (onEdit != null) add(Triple(editLabel, KumoIcons.Edit, onEdit))
        addAll(more)
        add(Triple(selectAllLabel, KumoIcons.Select, onSelectAll))
    }
    val iconSize = 26.dp
    @Composable
    fun BarButton(icon: ImageVector, label: String, onClick: (() -> Unit)?) {
        IconButton(onClick = { onClick?.invoke() }, enabled = onClick != null) {
            Icon(
                icon,
                contentDescription = label,
                tint = TextPrimary.copy(alpha = if (onClick != null) 1f else 0.35f),
                modifier = Modifier.size(iconSize),
            )
        }
    }
    Surface(color = if (secure) com.example.tuio.ui.theme.SecureBar else Bar) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BarButton(BarIcons.Back, stringResource(R.string.chat_cancel_selection), onCancel)
            Text(
                if (count == 0) stringResource(R.string.select_messages_hint) else "$count",
                style = if (count == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge,
                color = if (count == 0) TextSecondary else TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 12.dp),
            )
            if (onReply != null) BarButton(BarIcons.Reply, stringResource(R.string.chat_reply), onReply)
            if (onStar != null) {
                BarButton(
                    if (starred) BarIcons.StarFilled else BarIcons.Star,
                    stringResource(if (starred) R.string.action_unstar else R.string.action_star),
                    onStar,
                )
            }
            BarButton(BarIcons.Delete, stringResource(R.string.action_delete), onDelete)
            BarButton(BarIcons.Forward, stringResource(R.string.forward), onForward)
            Box {
                BarButton(BarIcons.More, stringResource(R.string.action_more)) { moreMenu = true }
                DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                    menu.forEach { (label, icon, action) ->
                        KumoMenuItem(label, { moreMenu = false; action() }, icon = icon)
                    }
                }
            }
        }
    }
}

/** Text to search in: message (mentions with names, readable polls) or file name. */
private fun searchText(m: Message, nameOf: (String) -> String?): String = when {
    m.state == MessageState.PENDING_APPROVAL -> ""
    m.kind == MessageKind.TEXT -> com.example.tuio.data.Polls.plain(Mentions.plain(m.body, nameOf))
    m.isViewOnce -> ""
    else -> m.body
}

/** Choosing the chat to forward to: the Vault at the top, then pinned and the others. */
@Composable
private fun ForwardDialog(
    loadTargets: suspend () -> List<Contact>,
    onDismiss: () -> Unit,
    onPick: (Contact) -> Unit,
) {
    val targets by produceState<List<Contact>?>(null) { value = loadTargets() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.forward_title)) },
        text = {
            val list = targets
            if (list == null) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
            } else if (list.isEmpty()) {
                Text(
                    stringResource(R.string.forward_no_contacts),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(list.size) { i ->
                        val t = list[i]
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onPick(t) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (t.isVault) {
                                Box(Modifier.size(40.dp).clip(CircleShape).background(AccentDark), contentAlignment = Alignment.Center) {
                                    KumoIcon(KumoIcons.Lock, null, 24.dp)
                                }
                            } else {
                                ContactAvatar(t, 40.dp)
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                if (t.isVault) stringResource(R.string.vault_title) else t.name,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (t.isPinned) KumoIcon(KumoIcons.Pin, null, 14.dp)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Messages not on the phone (to accept, to download...): cannot be forwarded. */
private val NOT_FORWARDABLE = setOf(
    MessageState.PENDING_APPROVAL, MessageState.REJECTED, MessageState.OFFERED,
    MessageState.REQUESTED, MessageState.RECEIVING, MessageState.NO_SPACE,
)

/** In place of the input bar when I am no longer part of the group. */
@Composable
private fun GroupClosedBar(removed: Boolean, onDelete: () -> Unit) {
    Surface(color = Bar) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                stringResource(if (removed) R.string.group_removed_banner else R.string.group_left_banner),
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
            OutlinedButton(onClick = onDelete) { Text(stringResource(R.string.group_delete_chat), color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** In place of the input bar when the contact is blocked. */
@Composable
private fun BlockedBar(name: String, onUnblock: () -> Unit) {
    Surface(color = Bar) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                stringResource(R.string.chat_blocked_banner, name),
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
            OutlinedButton(onClick = onUnblock) { Text(stringResource(R.string.unblock_confirm)) }
        }
    }
}

@Composable
private fun ChatTopBar(
    c: Contact,
    online: Boolean,
    group: GroupInfo?,
    onBack: () -> Unit,
    onOpenContact: () -> Unit,
    onOpenMedia: () -> Unit,
    onSearch: () -> Unit = {},
    onMute: () -> Unit = {},
    onWallpaper: () -> Unit = {},
    /** Voice call (null = unavailable: groups, Vault, calls not enabled). */
    onCall: (() -> Unit)? = null,
    /** Video call (null = unavailable). */
    onVideoCall: (() -> Unit)? = null,
    /** Secure chat with the same person (only from Fast chats). */
    onSecureTwin: (() -> Unit)? = null,
    onAction: (ChatAction) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    // Secure chat (Tor only): dark red bar, recognizable at a glance.
    Surface(color = if (c.isTorOnly) com.example.tuio.ui.theme.SecureBar else Bar) {
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back)) }
            if (c.isVault) {
                // Vault: not a contact, no sheet nor connection state.
                Row(Modifier.weight(1f).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(AccentDark), contentAlignment = Alignment.Center) {
                        KumoIcon(KumoIcons.Lock, null, 24.dp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(stringResource(R.string.vault_title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.vault_subtitle), style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                    }
                }
            } else Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .clickable(onClick = onOpenContact)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ContactAvatar(c, 40.dp)
                Spacer(Modifier.width(10.dp))
                if (c.isGroup) Column {
                    // Group: name and members ("online" makes no sense: everyone connects on their own).
                    // Groups always go through Tor only: green shield after the name.
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            c.name,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(6.dp))
                        SecureBadge(16.dp, tint = TextPrimary)
                    }
                    val you = stringResource(R.string.group_you)
                    Text(
                        when {
                            group == null -> ""
                            !group.isActive -> stringResource(R.string.group_status_closed)
                            else -> group.members.joinToString(", ") { if (it.isMe) you else it.name }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TextPrimary.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            c.name + if (c.isVerified) " ✓" else "",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (c.isTorOnly) {
                            Spacer(Modifier.width(6.dp))
                            SecureBadge(16.dp, tint = TextPrimary)
                        }
                    }
                    Text(
                        when {
                            c.blocked -> stringResource(R.string.home_blocked_preview)
                            c.inviteExpired() -> stringResource(R.string.chat_status_invite_expired)
                            c.isInvited -> stringResource(R.string.chat_status_invited)
                            online -> stringResource(R.string.chat_online)
                            c.status == ContactStatus.PENDING_HANDSHAKE -> stringResource(R.string.chat_waiting_first)
                            else -> lastSeenText(c.lastSeen)
                        } + if (c.isTorOnly) "  ·  " + stringResource(R.string.secure_chat_subtitle) else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            // On the red bar green would be hard to read.
                            c.isTorOnly -> TextPrimary.copy(alpha = if (online && !c.blocked) 1f else 0.75f)
                            online && !c.blocked -> Accent
                            else -> TextSecondary
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onVideoCall != null) {
                val videoLabel = stringResource(R.string.call_video_action)
                IconButton(onClick = onVideoCall, modifier = Modifier.semantics { contentDescription = videoLabel }) {
                    KumoIcon(KumoIcons.Video, null, 24.dp)
                }
            }
            if (onCall != null) {
                val callLabel = stringResource(R.string.call_action)
                IconButton(onClick = onCall, modifier = Modifier.semantics { contentDescription = callLabel }) {
                    KumoIcon(KumoIcons.Phone, null, 24.dp)
                }
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.chat_more))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    KumoMenuItem(stringResource(R.string.chat_media), { menu = false; onOpenMedia() })
                    KumoMenuItem(stringResource(R.string.chat_action_search), { menu = false; onSearch() })
                    KumoMenuItem(stringResource(R.string.chat_action_wallpaper), { menu = false; onWallpaper() })
                    if (onSecureTwin != null) {
                        KumoMenuItem(
                            stringResource(if (c.twinId != null) R.string.chat_action_open_secure_twin else R.string.chat_action_secure_twin),
                            { menu = false; onSecureTwin() },
                        )
                    }
                    if (!c.isVault) {
                        KumoMenuItem(stringResource(if (c.isMuted()) R.string.chat_action_unmute else R.string.chat_action_mute), { menu = false; onMute() })
                    }
                    if (c.isVault) {
                        // In the Vault nobody is blocked, archived or pinned: it can only be cleared.
                        KumoMenuItem(stringResource(R.string.chat_action_clear), { menu = false; onAction(ChatAction.SELECT_MESSAGES) })
                    } else {
                        ChatActionMenuItems(c, withInfo = true) { menu = false; onAction(it) }
                    }
                }
            }
        }
    }
}

/** Secure chat offer from the Fast contact: accepting it also reveals my Invisible identity to them. */
@Composable
private fun SecureTwinOfferBar(name: String, onAccept: () -> Unit, onIgnore: () -> Unit) {
    Surface(color = com.example.tuio.ui.theme.SecureBar) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(stringResource(R.string.secure_twin_offer, name), style = MaterialTheme.typography.bodySmall, color = TextPrimary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onIgnore) { Text(stringResource(R.string.secure_twin_ignore), color = TextPrimary.copy(alpha = 0.8f)) }
                TextButton(onClick = onAccept) { Text(stringResource(R.string.secure_twin_accept), color = TextPrimary, fontWeight = FontWeight.Bold) }
            }
        }
    }
}

@Composable
private fun SecurityNotice(c: Contact, group: GroupInfo?, onOpenContact: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            color = SecurityBanner,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.widthIn(max = 340.dp).clickable(enabled = !c.isVault, onClick = onOpenContact),
        ) {
            Text(
                when {
                    c.isVault -> stringResource(R.string.vault_banner)
                    c.isGroup -> stringResource(R.string.group_banner) + (
                        group?.pending?.takeIf { it.isNotEmpty() && group.isActive }
                            ?.let { p -> "\n\n" + stringResource(R.string.group_banner_pending, p.joinToString(", ") { it.name }) }
                            .orEmpty()
                        )
                    // Invite sent and not yet accepted: no key, nothing to verify.
                    c.inviteExpired() -> stringResource(R.string.chat_invite_expired_banner, c.name)
                    c.isInvited -> stringResource(R.string.chat_invited_banner, c.name)
                    else -> stringResource(R.string.chat_security_notice) + " " +
                        stringResource(if (c.isVerified) R.string.chat_security_verified else R.string.chat_security_tap_verify)
                },
                color = SecurityText,
                style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/** Line between already-read and new messages, when reopening the chat. */
@Composable
private fun UnreadDivider(count: Int) {
    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Accent.copy(alpha = 0.5f)))
        Surface(color = Bar, shape = RoundedCornerShape(12.dp)) {
            Text(
                pluralStringResource(R.plurals.chat_unread_divider, count, count),
                color = Accent,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun DayChip(text: String) {
    Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), contentAlignment = Alignment.Center) {
        Surface(color = Bar, shape = RoundedCornerShape(8.dp)) {
            Text(
                text,
                color = TextSecondary,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun PendingMessage(senderName: String, message: Message, onAccept: () -> Unit, onReject: () -> Unit) {
    val context = LocalContext.current
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Surface(
            color = Bar,
            shape = RoundedCornerShape(topStart = 2.dp, topEnd = 12.dp, bottomEnd = 12.dp, bottomStart = 12.dp),
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (message.kind == MessageKind.FILE) stringResource(R.string.chat_pending_file, senderName)
                    else stringResource(R.string.chat_pending_message, senderName),
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    if (message.kind == MessageKind.FILE)
                        stringResource(R.string.chat_pending_file_hidden, Formatter.formatShortFileSize(context, message.fileSize))
                    else stringResource(R.string.chat_pending_hidden),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onAccept) { Text(stringResource(R.string.action_accept)) }
                    OutlinedButton(onClick = onReject) { Text(stringResource(R.string.action_reject)) }
                }
            }
        }
    }
}

@Composable
private fun Bubble(
    m: Message,
    tail: Boolean,
    video: ChatVideoController,
    audio: ChatAudioController,
    senderName: String,
    selected: Boolean,
    selectionMode: Boolean,
    onSelect: () -> Unit,
    thumbnail: suspend () -> Bitmap?,
    animated: suspend () -> android.graphics.drawable.Drawable?,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onDownload: () -> Unit,
    onLink: (String) -> Unit,
    onShowReactions: () -> Unit,
    onShowHistory: () -> Unit,
    showTicks: Boolean = true,
    showSender: Boolean = false,
    /** Groups: reference → name I chose for that member; [myMentionId] = me (highlighted more). */
    mentionNameOf: (String) -> String? = { null },
    myMentionId: String? = null,
    /** Reply: name of who wrote the quoted message (null if it is gone). */
    quoteAuthor: String? = null,
    onQuoteClick: () -> Unit = {},
    /** Dragging the bubble to the right replies (null = not allowed). */
    onSwipeReply: (() -> Unit)? = null,
    /** Message just reached by tapping a quote: briefly highlighted. */
    highlighted: Boolean = false,
    /** Polls (groups): my vote and whether I can vote. */
    onVote: (Set<Int>) -> Unit = {},
    canVote: Boolean = false,
    you: String = "",
    /** Shared location: open it full screen. */
    onOpenPlace: (com.example.tuio.data.Locations.Place) -> Unit = {},
) {
    val context = LocalContext.current
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(m.timestamp))
    val big = 12.dp
    val small = if (tail) 2.dp else big
    val shape = if (m.outgoing) RoundedCornerShape(topStart = big, topEnd = small, bottomEnd = big, bottomStart = big)
    else RoundedCornerShape(topStart = small, topEnd = big, bottomEnd = big, bottomStart = big)

    // Drag right to reply: the bubble follows the finger and springs back.
    val dragX = remember { androidx.compose.animation.core.Animatable(0f) }
    val dragScope = rememberCoroutineScope()
    val swipeMax = with(LocalDensity.current) { SWIPE_MAX.toPx() }
    val swipeAt = with(LocalDensity.current) { SWIPE_TRIGGER.toPx() }
    val linkHit = remember { LinkHit() }
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box(
        Modifier
            .fillMaxWidth()
            .background(
                when {
                    selected -> Accent.copy(alpha = 0.25f)
                    highlighted -> Accent.copy(alpha = 0.15f)
                    else -> Color.Transparent
                },
                RoundedCornerShape(6.dp),
            )
            // Long press = select (as in other apps); in selection mode a tap selects too.
            // Long press on a link (outside selection) = copy the link.
            .onGloballyPositioned { linkHit.box = it }
            // The link handles the tap itself and "grabs" the finger: the long press must therefore be
            // intercepted BEFORE it reaches it (initial pass), otherwise it never gets here.
            .pointerInput(m.id, selectionMode) {
                if (selectionMode) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    val url = linkHit.urlAt(down.position) ?: return@awaitEachGesture
                    var held = true
                    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        waitForUpOrCancellation(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        held = false // finger lifted (tap: opens the link) or dragged away
                    }
                    if (!held) return@awaitEachGesture
                    haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    copyLink(context, url)
                    // The rest of the gesture does not reach the link: lifting the finger does not open the browser.
                    do {
                        val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(m.id, selectionMode) {
                detectTapGestures(
                    onLongPress = { pos ->
                        val url = if (selectionMode) null else linkHit.urlAt(pos)
                        if (url != null) {
                            haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                            copyLink(context, url)
                        } else onSelect()
                    },
                    onTap = { if (selectionMode) onSelect() },
                )
            }
            .padding(start = if (m.outgoing) 48.dp else 0.dp, end = if (m.outgoing) 0.dp else 48.dp),
        contentAlignment = if (m.outgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
      // Arrow that appears while dragging: releasing past the threshold replies.
      if (dragX.value > 0f) {
          Text(
              "↩️",
              style = MaterialTheme.typography.titleLarge,
              modifier = Modifier
                  .align(Alignment.CenterStart)
                  .padding(start = 4.dp)
                  .graphicsLayer { alpha = (dragX.value / swipeAt).coerceIn(0f, 1f) },
          )
      }
      // Bubble and, below, any reactions (slightly overlapping, as in other chats).
      Column(
          horizontalAlignment = if (m.outgoing) Alignment.End else Alignment.Start,
          modifier = Modifier
              .offset { androidx.compose.ui.unit.IntOffset(dragX.value.toInt(), 0) }
              .pointerInput(m.id, onSwipeReply != null && !selectionMode) {
                  if (onSwipeReply == null || selectionMode) return@pointerInput
                  detectHorizontalDragGestures(
                      onDragEnd = {
                          if (dragX.value >= swipeAt) onSwipeReply()
                          dragScope.launch { dragX.animateTo(0f) }
                      },
                      onDragCancel = { dragScope.launch { dragX.animateTo(0f) } },
                  ) { change, amount ->
                      change.consume()
                      dragScope.launch { dragX.snapTo((dragX.value + amount).coerceIn(0f, swipeMax)) }
                  }
              },
      ) {
        Surface(shape = shape, color = if (m.outgoing) AccentDark else Bar) {
            Column(Modifier.padding(start = 9.dp, end = 9.dp, top = 6.dp, bottom = 4.dp)) {
                if (showSender) {
                    Text(
                        senderName,
                        color = senderColor(m.senderId ?: 0L),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }
                // Reply: the quoted message above (tap to go back to the original).
                if (m.replyTo != null) {
                    QuoteBox(author = quoteAuthor, quoted = m.quoted, color = m.quoted?.let(::quoteColor) ?: TextSecondary, nameOf = mentionNameOf, onClick = onQuoteClick)
                }
                when (m.kind) {
                    MessageKind.TEXT -> {
                        // Clickable links (with a warning before opening the browser).
                        val poll = m.poll
                        val place = remember(m.body) { com.example.tuio.data.Locations.parse(m.body) }
                        if (poll != null) {
                            PollContent(poll, you, canVote, onVote)
                        } else if (place != null) {
                            LocationContent(place, selectionMode, onSelect, onOpen = { onOpenPlace(place) })
                        } else {
                            val text = remember(m.body, onLink, mentionNameOf) {
                                val rendered = Mentions.render(m.body, mentionNameOf)
                                highlightMentions(linkify(rendered.text, LinkBlue, onLink), rendered.spans, myMentionId, LinkBlue, MentionMe)
                            }
                            Text(
                                text,
                                color = TextPrimary,
                                style = MaterialTheme.typography.bodyLarge,
                                onTextLayout = { linkHit.layout = it },
                                modifier = Modifier.onGloballyPositioned { linkHit.text = it },
                            )
                        }
                        Row(
                            Modifier.align(Alignment.End).padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            // "edited": tapping it shows the previous versions.
                            if (m.isEdited) EditedLabel(onShowHistory)
                            MessageMarks(m)
                            // Groups: how many members it reached (e.g. 3/5).
                            if (m.outgoing && m.groupTotal > 0 && m.groupDelivered < m.groupTotal) {
                                Text("${m.groupDelivered}/${m.groupTotal}", style = MaterialTheme.typography.labelSmall, color = TextPrimary.copy(alpha = 0.6f))
                            }
                            // Scheduled: when it will be sent instead of the time.
                            val timeLabel = m.scheduledAt?.takeIf { m.isScheduled }?.let { stringResource(R.string.schedule_for, scheduleLabel(it)) } ?: time
                            Text(timeLabel, style = MaterialTheme.typography.labelSmall, color = TextPrimary.copy(alpha = 0.6f))
                            if (m.outgoing && showTicks) StatusTicks(m.state, group = m.groupTotal > 0)
                        }
                    }
                    MessageKind.FILE -> FileContent(m, time, video, audio, senderName, thumbnail, animated, onOpen, onSave, onDownload, onSelect, context, showTicks, onShowHistory)
                    MessageKind.EVENT -> Unit // disegnati a parte (GroupEventRow)
                }
            }
        }
        ReactionChips(
            mine = m.myReaction,
            theirs = m.theirReaction,
            groupLabel = m.groupReactions,
            onClick = onShowReactions,
            modifier = Modifier.offset(y = (-4).dp).padding(horizontal = 8.dp),
        )
      }
    }
}

/** "edited" next to the time: tapping it shows the previous versions. */
@Composable
internal fun EditedLabel(onClick: () -> Unit) {
    Text(
        stringResource(R.string.chat_edited),
        style = MaterialTheme.typography.labelSmall,
        color = TextPrimary.copy(alpha = 0.75f),
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 2.dp),
    )
}

/**
 * Editing one of my messages (or a caption): the contact will see it was edited (and the
 * previous version). A caption can't be emptied: see TuIoRepository.editMyMessage.
 */
@Composable
private fun EditMessageDialog(original: String, isCaption: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(original) }
    val max = if (isCaption) TuIoRepository.MAX_CAPTION_CHARS else TuIoRepository.MAX_TEXT_CHARS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (isCaption) R.string.chat_edit_caption_title else R.string.chat_edit_title)) },
        text = {
            SecureDialogWindow() // separate window: no screenshots nor fake accessibility services
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.length <= max) text = it },
                    minLines = 2,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.chat_edit_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank() && text.trim() != original,
                onClick = { onSave(text.trim()) },
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Edit history: all previous versions, with date and time, and the current one. */
@Composable
private fun EditHistoryDialog(m: Message, nameOf: (String) -> String?, onDismiss: () -> Unit) {
    val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_edit_history_title)) },
        text = {
            SecureDialogWindow()
            Column(
                Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.chat_edit_history_info), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                m.editHistory.forEachIndexed { i, v ->
                    HistoryEntry(
                        label = stringResource(
                            if (i == 0) R.string.chat_edit_original else R.string.chat_edit_version,
                            format.format(Date(v.replacedAt)),
                        ),
                        text = Mentions.plain(v.text, nameOf),
                        current = false,
                    )
                }
                val current = if (m.kind == MessageKind.FILE) m.caption.orEmpty() else Mentions.plain(m.body, nameOf)
                HistoryEntry(stringResource(R.string.chat_edit_current), current, current = true)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun HistoryEntry(label: String, text: String, current: Boolean) {
    Surface(
        color = if (current) AccentDark else Bar,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = TextSecondary, fontWeight = FontWeight.Bold)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
        }
    }
}

/** Number of times a GIF animates in the bubble before stopping. */
private const val GIF_PLAYS_IN_CHAT = 4

/** With the chat open, how often to check the connection with the contact is ready. */
private const val WARM_INTERVAL_MS = 60_000L

/** File not yet (or no longer) on the phone: such a voice note cannot be played. */
private val NOT_PLAYABLE = setOf(
    MessageState.OFFERED, MessageState.REQUESTED, MessageState.NO_SPACE, MessageState.RECEIVING,
    MessageState.PENDING_APPROVAL, MessageState.REJECTED,
)

/** Longest side of photos in the viewer: sharp even zoomed, without exhausting memory. */
internal const val FULL_IMAGE_PX = 2560
/** Album previews (small tiles). */
private const val ALBUM_THUMB_PX = 360
/** Max photos/videos or documents picked together. */
private const val MAX_PICK = 30

/** Images/GIFs from the keyboard: not accepted beyond this size. */
private const val PASTE_MAX_BYTES = 25L * 1024 * 1024

/** Can be saved to the phone: not "once" and not timed (they are meant to disappear). */
internal fun canSave(m: Message): Boolean = !m.isViewOnce && m.expireMs == null

/** Can be opened with another app: not "once"; if timed, only documents (photos and videos are viewed in Kumo). */
internal fun canOpenExternally(m: Message): Boolean =
    !m.isViewOnce && (m.expireMs == null || !(m.isImage || m.isVideo))

/** Color of my mention ("@me") in bubbles: noticeable right away. */
private val MentionMe = Color(0xFFFFD166)

/** List of members to mention, above the input field. */
@Composable
private fun MentionSuggestions(members: List<com.example.tuio.data.GroupMember>, onPick: (com.example.tuio.data.GroupMember) -> Unit) {
    Surface(color = Bar, shape = RoundedCornerShape(14.dp), modifier = Modifier.padding(horizontal = 6.dp).padding(top = 4.dp)) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            members.forEach { m ->
                Row(
                    Modifier.fillMaxWidth().clickable { onPick(m) }.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(m.name, 32.dp)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(m.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (m.rosterName != m.name) {
                            Text("@${m.rosterName}", style = MaterialTheme.typography.labelSmall, color = TextSecondary, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** How far the bubble can be dragged and where the reply triggers. */
private val SWIPE_MAX = 90.dp
private val SWIPE_TRIGGER = 60.dp

/** Messages that cannot be replied to (nor pinned): still to accept, incoming, rejected or scheduled. */
private val NOT_REPLYABLE = setOf(MessageState.PENDING_APPROVAL, MessageState.RECEIVING, MessageState.REJECTED, MessageState.SCHEDULED)

/** Color of the quote bar: my green, or the author's color. */
private fun quoteColor(q: Message): Color = when {
    q.outgoing -> Accent
    q.senderId != null -> senderColor(q.senderId)
    else -> LinkBlue
}

/** Preview of the quoted message: the text, or the attachment type. */
@Composable
private fun quoteSnippet(m: Message, nameOf: (String) -> String? = { null }): String = when {
    m.kind == MessageKind.TEXT -> com.example.tuio.data.Polls.plain(Mentions.plain(m.body, nameOf)).replace('\n', ' ')
    m.isViewOnce -> stringResource(if (m.isVideo) R.string.view_once_video else R.string.view_once_photo)
    m.isGif -> "GIF"
    m.isImage -> m.caption ?: stringResource(R.string.home_preview_photo)
    m.isVideo -> m.caption ?: stringResource(R.string.home_preview_video)
    m.isAudio -> stringResource(R.string.home_preview_voice)
    else -> m.caption ?: m.body
}

/**
 * Quote inside a reply bubble, as in other apps: colored bar, author name and start of the
 * message. If the original is gone (deleted) it says so.
 */
@Composable
private fun QuoteBox(author: String?, quoted: Message?, color: Color, nameOf: (String) -> String?, onClick: () -> Unit) {
    Row(
        Modifier
            .padding(bottom = 4.dp)
            .widthIn(min = 140.dp, max = 300.dp)
            .height(androidx.compose.foundation.layout.IntrinsicSize.Min)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.22f))
            .clickable(enabled = quoted != null, onClick = onClick),
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(color))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            if (quoted == null) {
                Text(
                    stringResource(R.string.reply_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                )
            } else {
                Text(author.orEmpty(), color = color, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(quoteSnippet(quoted, nameOf), color = TextPrimary.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Above the input field: which message is being replied to (✕ to cancel). */
@Composable
private fun ReplyComposerBar(author: String, quoted: Message, color: Color, nameOf: (String) -> String?, onCancel: () -> Unit) {
    Surface(color = Bar, shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp), modifier = Modifier.padding(horizontal = 6.dp).padding(top = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(4.dp).height(38.dp).clip(RoundedCornerShape(2.dp)).background(color))
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(
                    stringResource(R.string.reply_to, author),
                    color = color,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(quoteSnippet(quoted, nameOf), color = TextSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onCancel) {
                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.reply_cancel), tint = TextSecondary)
            }
        }
    }
}

/** Color of the author's name in a group: always the same for the same person. */
private val SenderColors = listOf(
    Color(0xFF53BDEB), Color(0xFFF7A35C), Color(0xFFA5D86E), Color(0xFFE88BD3),
    Color(0xFFFFD166), Color(0xFF7FD1C7), Color(0xFFB39DDB), Color(0xFFFF8A80),
)

private fun senderColor(id: Long) = SenderColors[((id % SenderColors.size) + SenderColors.size).toInt() % SenderColors.size]

/** Link color in messages: readable on both sent and received bubbles. */
private val LinkBlue = Color(0xFF8AC7FF)

/** Messages that cannot be reacted to: still to accept, incoming, rejected or scheduled (not sent yet). */
private val NOT_REACTABLE = setOf(MessageState.PENDING_APPROVAL, MessageState.RECEIVING, MessageState.REJECTED, MessageState.SCHEDULED)

@Composable
private fun FileContent(
    m: Message,
    time: String,
    video: ChatVideoController,
    audio: ChatAudioController,
    senderName: String,
    thumbnail: suspend () -> Bitmap?,
    animated: suspend () -> android.graphics.drawable.Drawable?,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onDownload: () -> Unit,
    onLongPress: () -> Unit,
    context: android.content.Context,
    showTicks: Boolean = true,
    onShowHistory: () -> Unit = {},
) {
    val transferring = m.state == MessageState.RECEIVING ||
        (m.outgoing && m.transferred > 0 && m.transferred < m.fileSize)
    val notDownloaded = m.state == MessageState.OFFERED || m.state == MessageState.REQUESTED ||
        m.state == MessageState.NO_SPACE
    val available = m.state != MessageState.RECEIVING && !notDownloaded
    val isVideo = m.fileMime?.startsWith("video/") == true
    val size = Formatter.formatShortFileSize(context, m.fileSize)
    if (m.isViewOnce && !notDownloaded) {
        // No preview: opens only once (the sender cannot reopen it).
        ViewOnceCard(
            video = isVideo,
            outgoing = m.outgoing,
            state = m.viewOnce,
            ready = available,
            onOpen = onOpen,
        )
    } else if (notDownloaded) {
        // Auto-download disabled for this type: downloaded only if the user wants.
        Surface(color = Color.Black.copy(alpha = 0.25f), shape = RoundedCornerShape(8.dp), modifier = Modifier.width(250.dp)) {
            Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    when {
                        m.isGif -> "GIF"
                        m.isImage -> stringResource(R.string.chat_kind_photo)
                        isVideo -> stringResource(R.string.chat_kind_video)
                        m.isAudio -> stringResource(R.string.chat_kind_voice)
                        else -> m.body
                    } + " · $size",
                    color = TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.size(8.dp))
                if (m.state == MessageState.OFFERED) {
                    Button(onClick = onDownload) { Text(stringResource(R.string.chat_download).noEmoji()) }
                } else if (m.state == MessageState.NO_SPACE) {
                    Text(
                        stringResource(R.string.chat_no_space),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.size(6.dp))
                    Button(onClick = onDownload) { Text(stringResource(R.string.chat_retry).noEmoji()) }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(color = Accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.chat_waiting_for, senderName), style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                    }
                }
            }
        }
    } else if (m.isAnimatable && available) {
        // Animated GIF / WebP: animates by itself, looping, directly in the bubble.
        AnimatedImage(m.uuid, m.body, animated, onOpen, onLongPress)
    } else if (m.isImage && available) {
        val bmp by produceState<Bitmap?>(null, m.uuid) { value = thumbnail() }
        val b = bmp
        // Fixed width, height per the photo's real aspect ratio (portrait/landscape).
        val width = 250.dp
        val height = if (b == null || b.width == 0) 250.dp else (width * (b.height.toFloat() / b.width)).coerceIn(120.dp, 360.dp)
        Box(
            Modifier
                .size(width = width, height = height)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.2f))
                .combinedClickable(onClick = onOpen, onLongClick = onLongPress),
            contentAlignment = Alignment.Center,
        ) {
            if (b == null) CircularProgressIndicator(color = Accent)
            else Image(b.asImageBitmap(), contentDescription = m.body, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    } else if (isVideo && available) {
        // Video played directly in the bubble (decrypted on the fly, never saved in plaintext).
        InlineVideo(video, m.storageKey, size, onLongPress = onLongPress)
    } else if (m.isAudio && available) {
        // Voice note played in the chat, decrypted on the fly, at 1x / 1.5x / 2x speed.
        VoiceMessage(audio, m.storageKey, m.waveform, m.id, m.transcript, transcribable = !m.isViewOnce)
    } else {
        Surface(
            color = Color.Black.copy(alpha = 0.15f),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.widthIn(min = 220.dp).combinedClickable(enabled = available, onClick = onOpen, onLongClick = onLongPress),
        ) {
            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                KumoIcon(KumoIcons.Document, null, 36.dp)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(m.body, maxLines = 2, overflow = TextOverflow.Ellipsis, color = TextPrimary, fontWeight = FontWeight.Medium)
                    Text(
                        Formatter.formatShortFileSize(context, m.fileSize) + " · " + (m.fileMime?.substringAfter('/')?.uppercase() ?: "FILE"),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                }
            }
        }
    }
    if (transferring && m.fileSize > 0) {
        LinearProgressIndicator(
            progress = { (m.transferred.toFloat() / m.fileSize).coerceIn(0f, 1f) },
            color = Accent,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(min = 4.dp),
        )
    }
    // Bottom row: ⬇ icon to save to the phone (left), time and ticks (right).
    val width = when {
        notDownloaded -> 250.dp
        m.isAudio -> VOICE_WIDTH
        m.isImage || isVideo -> 250.dp
        else -> DOC_WIDTH
    }
    // Caption under the photo/video/file (not for "view once": it would remain visible).
    if (!m.isViewOnce) m.caption?.let { cap ->
        Text(
            cap,
            color = TextPrimary,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.width(width).padding(top = 6.dp, start = 2.dp, end = 2.dp),
        )
    }
    Row(Modifier.width(width).padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        // "View once": no save nor open with. Timed: no save (it would stay forever).
        if (available && !m.isViewOnce) {
            if (canSave(m)) KumoIcon(
                KumoIcons.Download,
                stringResource(R.string.action_save),
                26.dp,
                Modifier.clip(CircleShape).clickable(onClick = onSave).padding(2.dp),
            )
            // Voice note: "Transcribe" / "Hide text" right after ⬇, on the same row.
            if (m.isAudio) {
                if (canSave(m)) Spacer(Modifier.width(8.dp))
                VoiceTranscriptAction(audio, m.storageKey, m.id, m.transcript, transcribable = true)
            }
            if (!m.isImage && !isVideo && !m.isAudio) {
                Text(
                    stringResource(R.string.action_open),
                    color = Accent,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onOpen)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        Spacer(Modifier.weight(1f))
        // Edited caption: tapping "edited" shows the previous versions.
        if (m.isEdited && !m.isViewOnce) {
            EditedLabel(onShowHistory)
            Spacer(Modifier.width(4.dp))
        }
        MessageMarks(m)
        Spacer(Modifier.width(4.dp))
        Text(time, style = MaterialTheme.typography.labelSmall, color = TextPrimary.copy(alpha = 0.6f))
        if (m.outgoing && showTicks) {
            Spacer(Modifier.width(4.dp))
            StatusTicks(m.state, group = m.groupTotal > 0)
        }
    }
}

/**
 * Keeps the list at the bottom edge of the last message for [ms] (bubbles that grow after their
 * first layout would otherwise push it below the screen), unless the user drags the list.
 */
private suspend fun pinToBottom(listState: androidx.compose.foundation.lazy.LazyListState, ms: Long) =
    kotlinx.coroutines.coroutineScope {
        var userScrolled = false
        val watch = launch {
            listState.interactionSource.interactions.collect {
                if (it is androidx.compose.foundation.interaction.DragInteraction.Start) userScrolled = true
            }
        }
        val start = System.currentTimeMillis()
        while (!userScrolled && System.currentTimeMillis() - start < ms) {
            listState.scrollToItem(listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1)
            listState.scrollBy(1_000_000f) // to the bottom of the last message
            kotlinx.coroutines.delay(120)
        }
        watch.cancel()
    }

/** Marks next to the time: ⭐ starred, ⏱ timed message. */
@Composable
private fun MessageMarks(m: Message) {
    if (m.starred) KumoIcon(KumoIcons.Star, null, 13.dp)
    // Timed message: the mark is there right away (the countdown starts on reading).
    if (m.expireMs != null) KumoIcon(KumoIcons.Timer, null, 13.dp)
}

private val DOC_WIDTH = 240.dp

/** Animated GIF or WebP decrypted in memory and looped in the bubble. */
@Composable
private fun AnimatedImage(
    key: String,
    name: String,
    load: suspend () -> android.graphics.drawable.Drawable?,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
) {
    val drawable by produceState<android.graphics.drawable.Drawable?>(null, key) { value = load() }
    val d = drawable
    val width = 250.dp
    val height = if (d == null || d.intrinsicWidth <= 0) 200.dp
    else (width * (d.intrinsicHeight.toFloat() / d.intrinsicWidth)).coerceIn(100.dp, 360.dp)
    androidx.compose.runtime.DisposableEffect(d) {
        (d as? android.graphics.drawable.AnimatedImageDrawable)?.let {
            // In the chat the GIF repeats 4 times and then stops (not distracting forever);
            // tapping it opens full screen, where it keeps going.
            it.repeatCount = GIF_PLAYS_IN_CHAT - 1
            it.start()
        }
        onDispose { (d as? android.graphics.drawable.Animatable)?.stop() }
    }
    Box(
        Modifier
            .size(width = width, height = height)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.2f))
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress),
        contentAlignment = Alignment.Center,
    ) {
        if (d == null) {
            CircularProgressIndicator(color = Accent)
        } else {
            androidx.compose.ui.viewinterop.AndroidView(
                factory = { ctx ->
                    android.widget.ImageView(ctx).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        contentDescription = name
                        // Touches pass to the bubble (open / long press to select).
                        isClickable = false
                        isLongClickable = false
                    }
                },
                update = { iv ->
                    if (iv.drawable !== d) {
                        iv.setImageDrawable(d)
                        // GIF prepared in the isolated process (frames): same 4 loops and then stop.
                        (d as? android.graphics.drawable.AnimationDrawable)?.let { a ->
                            a.start()
                            val loop = (0 until a.numberOfFrames).sumOf { a.getDuration(it) }.toLong()
                            iv.postDelayed({ a.stop() }, loop * GIF_PLAYS_IN_CHAT)
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            Text(
                "GIF",
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

/**
 * Accepts images (GIFs, stickers, photos) inserted from the keyboard or pasted into the text field
 * and passes them to [onImage]; the rest (normal text) continues to the field.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.receiveImages(onImage: (Uri) -> Unit): Modifier =
    contentReceiver { content ->
        if (!content.hasMediaType(MediaType.Image)) return@contentReceiver content
        content.consume { item ->
            val uri = item.uri ?: return@consume false
            onImage(uri)
            true
        }
    }

/** Inserts [text] at the cursor (or replacing the selected text), within the limit. */
private fun TextFieldState.insertAtCursor(text: String) = edit {
    val start = selection.min
    val end = selection.max
    if (length - (end - start) + text.length > TuIoRepository.MAX_TEXT_CHARS) return@edit
    replace(start, end, text)
    selection = TextRange(start + text.length)
}

/** "last seen 5 minutes ago" and similar, in the app's language. */
@Composable
fun lastSeenText(lastSeen: Long?): String {
    if (lastSeen == null) return stringResource(R.string.last_seen_never)
    val minutes = ((System.currentTimeMillis() - lastSeen) / 60_000).toInt().coerceAtLeast(0)
    return when {
        minutes < 1 -> stringResource(R.string.last_seen_now)
        minutes < 60 -> pluralStringResource(R.plurals.last_seen_minutes, minutes, minutes)
        minutes < 24 * 60 -> (minutes / 60).let { pluralStringResource(R.plurals.last_seen_hours, it, it) }
        else -> (minutes / (24 * 60)).let { pluralStringResource(R.plurals.last_seen_days, it, it) }
    }
}
