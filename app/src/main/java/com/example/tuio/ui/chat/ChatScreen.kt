package com.example.tuio.ui.chat

import android.Manifest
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
    /** Solo per i gruppi: membri e stato (null per le chat 1:1). */
    val group: StateFlow<GroupInfo?> = repository.groups.observeGroup(contactId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Chat visibile: niente notifiche per questo contatto e quelle presenti spariscono (letti). */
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
     * Chat 1:1 aperta: ci si collega subito al contatto (mentre si legge o si scrive), così il
     * messaggio parte appena si preme invio. Finché la chat resta aperta il collegamento si tiene
     * pronto; chiudendola si torna ai tempi normali (batteria).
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

    /** Messaggi ricevuti mentre la chat è sullo schermo (o appena accettati) = letti. */
    private fun markSeen() {
        if (visible) viewModelScope.launch { repository.markChatSeen(contactId, readReceipts.value) }
    }

    init {
        // Ogni volta che la lista cambia (nuovo messaggio, messaggio accettato) con la chat aperta.
        viewModelScope.launch { messages.collect { markSeen() } }
        // Messaggi a tempo: con la chat aperta spariscono (e compare l'avviso) appena scadono,
        // senza aspettare la pulizia periodica.
        viewModelScope.launch {
            messages.collectLatest { list ->
                val next = list.mapNotNull { it.expiresAt }.minOrNull() ?: return@collectLatest
                kotlinx.coroutines.delay((next - System.currentTimeMillis()).coerceAtLeast(0L) + 300L)
                repository.purgeExpired()
            }
        }
        // Gruppo: aprendo la chat si recuperano subito i messaggi persi dai membri raggiungibili.
        viewModelScope.launch {
            if (repository.groups.group(contactId)?.isActive == true) connections.requestGroupSync(contactId, now = true)
        }
    }

    override fun onCleared() = onHidden()

    /** [replyTo] = id del messaggio a cui si risponde; [expireMs] = messaggio a tempo (dalla lettura). */
    fun send(text: String, replyTo: String? = null, expireMs: Long? = null) = viewModelScope.launch {
        runCatching { repository.sendText(contactId, text, replyTo, expireMs) }
    }

    /**
     * Gli errori sono restituiti come id di risorsa: il testo viene tradotto dalla UI.
     * [caption] = didascalia; [expireMs] = messaggio a tempo con allegato.
     */
    fun sendFile(
        uri: Uri, onError: (Int) -> Unit, replyTo: String? = null, viewOnce: Boolean = false, hd: Boolean = true,
        caption: String? = null, expireMs: Long? = null,
    ) = viewModelScope.launch {
        // NonCancellable: ridurre un video o cifrare un file grande richiede tempo; uscendo dalla
        // chat nel frattempo l'invio deve continuare, non sparire in silenzio.
        withContext(NonCancellable) {
            runCatching { repository.sendFile(contactId, uri, replyTo, viewOnce, hd, caption, expireMs) }
                .onFailure { android.util.Log.w("ChatViewModel", "Invio file non riuscito: ${it.javaClass.simpleName}: ${it.message}") }
                .onFailure { onError(if (it.message == "File troppo grande") R.string.chat_error_file_too_big else R.string.chat_error_file_read) }
        }
    }

    /**
     * Più file insieme (foto/video dalla galleria o documenti): uno dopo l'altro, nell'ordine
     * scelto, così in chat compaiono in fila (e foto/video si raggruppano in un album).
     * La risposta, se c'è, va al primo; la didascalia all'ultimo (chiude la serie, compare sotto
     * l'album e nell'anteprima dell'elenco chat).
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

    /** File temporaneo per la fotocamera (vedi [sendCaptured]). */
    fun newCameraFile(video: Boolean): Pair<File, Uri> = store.newCameraFile(video)

    /** Archivio cifrato, usato dal lettore video della chat per lo streaming decifrato. */
    val attachments: AttachmentStore get() = store

    /** Foto/video appena scattato: cifrato nell'archivio, messo in coda e la copia in chiaro cancellata. */
    fun newVoiceFile(): File = store.newVoiceFile()

    /** Vocale appena registrato: cifrato, messo in coda; la registrazione in chiaro viene cancellata. */
    fun sendVoice(file: File, onError: (Int) -> Unit, replyTo: String? = null) = viewModelScope.launch {
        withContext(NonCancellable) {
            runCatching { repository.sendVoice(contactId, file, replyTo) }.onFailure { onError(R.string.chat_error_voice_send) }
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
     * Immagine dalla tastiera o incollata: copiata subito in un file privato (il permesso della
     * tastiera è temporaneo e scadrebbe mentre si scrive la didascalia). null = non leggibile.
     */
    suspend fun stagePasted(uri: Uri): Pair<File, Uri>? = withContext(Dispatchers.IO) {
        runCatching { store.stagePasted(uri, PASTE_MAX_BYTES) }
            .onFailure { android.util.Log.w("ChatViewModel", "Immagine incollata non leggibile: ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    fun accept(id: Long) = viewModelScope.launch { repository.approveMessage(id, autoDownload) }
    fun download(id: Long) = viewModelScope.launch { repository.requestDownload(id) }
    fun delete(ids: Collection<Long>) = viewModelScope.launch { repository.deleteMessages(contactId, ids) }
    /** Solo miei messaggi: spariscono anche dai telefoni degli altri (resta un avviso). */
    fun deleteForEveryone(ids: Collection<Long>) = viewModelScope.launch { repository.deleteForEveryone(contactId, ids) }
    fun acceptSecureTwin(opened: (Long) -> Unit) = viewModelScope.launch {
        runCatching { repository.acceptSecureTwinOffer(contactId) }.getOrNull()?.let(opened)
    }
    fun ignoreSecureTwin() = viewModelScope.launch { repository.declineSecureTwinOffer(contactId) }

    /** Chat sicura (Invisibile) con la stessa persona, senza SMS: [opened] riceve l'id della chat. */
    fun createSecureTwin(opened: (Long) -> Unit) = viewModelScope.launch {
        runCatching { repository.createSecureTwin(contactId) }.getOrNull()?.let(opened)
    }
    fun reject(id: Long) = viewModelScope.launch { repository.rejectMessage(id) }
    fun acceptAlways() = viewModelScope.launch { repository.approveAllAndTrust(contactId, autoDownload) }

    /** Modifica un mio messaggio di testo (il testo precedente resta nella cronologia). */
    fun edit(m: Message, text: String) = viewModelScope.launch {
        runCatching { repository.editMyMessage(m.id, text) }
    }

    /** Destinatari dell'inoltro: le altre chat e la Cassaforte (creata se non c'è ancora). */
    suspend fun forwardTargets(vaultName: String): List<Contact> {
        repository.ensureVault(vaultName)
        return repository.forwardTargets(contactId)
    }

    /** Immagini e documenti già in Kumo, per allegarli di nuovo ("Da Kumo"). */
    /**
     * Messaggio a tempo con foto/video (dal telefono o da Kumo), nell'ordine scelto. Se sono più di
     * uno condividono un id di gruppo: si vedono raggruppati e hanno un solo timer, che parte quando
     * si legge il primo. La didascalia va sull'ultimo (sotto il gruppo, come negli album).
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

    /** Foto e video già in Kumo (mai "una volta" o a tempo), per "Da Kumo". */
    suspend fun kumoMedia(): List<Message> = repository.allMedia()

    /**
     * Un file già in Kumo inviato come "visualizza una volta" o a tempo: si invia una copia
     * indipendente (l'originale resta dov'era).
     */
    fun sendExistingAs(m: Message, onError: (Int) -> Unit, viewOnce: Boolean = false, expireMs: Long? = null, caption: String? = null) =
        viewModelScope.launch {
            val ok = withContext(NonCancellable) {
                runCatching { repository.sendExistingFile(m.id, contactId, viewOnce, expireMs, caption) }.getOrDefault(false)
            }
            if (!ok) onError(R.string.chat_error_file_read)
        }
    suspend fun kumoDocuments(): List<Message> = repository.allDocuments()

    /** Un file già in Kumo, inviato in questa chat (copiato dentro l'archivio cifrato). */
    fun sendExisting(m: Message) = viewModelScope.launch {
        withContext(NonCancellable) { repository.forwardMessages(listOf(m.id), contactId) }
    }

    /** Più foto/video già in Kumo scelti insieme: inviati nell'ordine di scelta, didascalia sull'ultimo. */
    fun sendExistingMany(list: List<Message>, caption: String?) = viewModelScope.launch {
        withContext(NonCancellable) { repository.forwardMessages(list.map { it.id }, contactId, newCaption = caption ?: "") }
    }

    /** Inoltra i messaggi scelti; [done] riceve quanti sono stati inoltrati. */
    fun forward(ids: List<Long>, targetId: Long, done: (Int) -> Unit) = viewModelScope.launch {
        done(repository.forwardMessages(ids, targetId))
    }

    /** Mia reazione a un messaggio: la stessa emoji una seconda volta la toglie. */
    fun react(m: Message, emoji: String?) = viewModelScope.launch {
        repository.setMyReaction(m.id, emoji?.takeIf { it != m.myReaction })
    }

    /** Chi ha reagito a un messaggio (toccando le reazioni sotto la bolla). */
    suspend fun reactionDetails(m: Message) = repository.reactionDetails(m.id)

    // ------------------------------------------------ Funzioni 1.5
    fun setMuted(until: Long?) = viewModelScope.launch { repository.setMuted(contactId, until) }
    fun star(ids: Collection<Long>, starred: Boolean) = viewModelScope.launch { repository.setStarred(ids, starred) }
    fun pinMessage(uuid: String?) = viewModelScope.launch { repository.setPinnedMessage(contactId, uuid) }
    fun vote(m: Message, choices: Set<Int>) = viewModelScope.launch { repository.groups.vote(m.id, choices) }
    fun sendPoll(question: String, options: List<String>, multi: Boolean) {
        com.example.tuio.data.Polls.encode(question, options, multi)?.let { send(it) }
    }
    /** Info di un mio messaggio: orari e, nei gruppi, lo stato per ogni membro. */
    suspend fun messageInfo(m: Message, group: Boolean): MessageInfoData {
        val t = repository.messageTimes(m.id)
        return MessageInfoData(
            sent = t?.sent,
            delivered = t?.delivered,
            read = t?.read,
            members = if (group) repository.groups.deliveryInfo(m.id) else null,
        )
    }
    /** "Visualizza una volta" chiuso: il file viene cancellato. */
    fun viewOnceOpened(messageId: Long) = viewModelScope.launch { repository.markViewOnceOpened(messageId, readReceipts.value) }

    suspend fun thumbnail(m: Message): Bitmap? = withContext(Dispatchers.IO) { store.thumbnail(m.storageKey, 720) }

    /** Anteprima piccola per gli album: foto ridotta o un fotogramma del video (solo in memoria). */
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

    /** Foto a piena risoluzione per il visualizzatore a schermo intero (solo in memoria). */
    suspend fun fullImage(m: Message): Bitmap? = withContext(Dispatchers.IO) { store.thumbnail(m.storageKey, FULL_IMAGE_PX) }
    suspend fun animated(m: Message): android.graphics.drawable.Drawable? =
        withContext(Dispatchers.IO) { store.animatedDrawable(m.storageKey) }
    /**
     * Copia in chiaro per un'altra app. Mai per "una volta" e per foto/video a tempo (si vedono solo
     * dentro Kumo: un'altra app potrebbe tenerne una copia per sempre); i documenti a tempo sì,
     * altrimenti non si potrebbero leggere.
     */
    suspend fun exportForViewing(m: Message): Uri = withContext(Dispatchers.IO) {
        check(canOpenExternally(m)) { "Non esportabile" }
        store.exportForViewing(m.storageKey, m.body)
    }

    /** Salva nel telefono: mai per i messaggi a tempo o "una volta" (diventerebbero permanenti). */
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
    /** Aperta da "Elimina messaggi": la selezione dei messaggi è già attiva. */
    startInSelection: Boolean = false,
    /** Aperta da importanti o ricerca: si va a questo messaggio (id), evidenziato. */
    focusMessageId: Long? = null,
    /** Apre un'altra chat con un testo già pronto nel campo di scrittura ("rispondi in privato"). */
    onOpenChat: (Long, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val contact by viewModel.contact.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val online by viewModel.online.collectAsStateWithLifecycle()
    val group by viewModel.group.collectAsStateWithLifecycle()
    val draft = androidx.compose.foundation.text.input.rememberTextFieldState()
    // "Rispondi": il messaggio citato sopra il prossimo invio (testo, foto, file o vocale).
    var replyingTo by remember { mutableStateOf<Message?>(null) }
    val takeReply: () -> String? = { replyingTo?.uuid.also { replyingTo = null } }
    var firstRequestDialog by rememberSaveable { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    // Galleria o documento: prima si sceglie se dal telefono o da Kumo (vedi AttachSourceFlow).
    var attachKind by remember { mutableStateOf<AttachKind?>(null) }
    var toSave by remember { mutableStateOf<Message?>(null) }
    var confirmSave by remember { mutableStateOf<Message?>(null) }
    val listState = rememberLazyListState()
    val video = rememberChatVideoController(viewModel.attachments)
    val audio = rememberChatAudioController(viewModel.attachments)
    // Vocali di fila: alla fine di uno parte il successivo, solo se è attaccato (nessun altro
    // messaggio in mezzo) ed è già sul telefono; altrimenti ci si ferma.
    audio.nextAfter = { key ->
        val i = messages.indexOfFirst { it.storageKey == key }
        messages.getOrNull(i + 1)?.takeIf { i >= 0 && it.isAudio && it.state !in NOT_PLAYABLE && it.viewOnce != 2 }?.storageKey
    }
    // Un solo audio alla volta: un vocale mette in pausa il video e viceversa.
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
    val finishRecording: () -> Unit = {
        val file = recorder.stop()
        if (file != null) viewModel.sendVoice(file, { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }, takeReply())
        else Toast.makeText(context, R.string.chat_voice_too_short, Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(recorder.recording) {
        while (recorder.recording) {
            recorder.tick()
            // Raggiunta la durata massima: il registratore si ferma, il vocale viene inviato.
            if (recorder.elapsedMs >= VoiceRecorder.MAX_DURATION_MS) finishRecording()
            kotlinx.coroutines.delay(200)
        }
    }
    // Uscendo dalla chat durante una registrazione, la registrazione viene scartata.
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { if (recorder.recording) recorder.cancel() } }
    val scope = rememberCoroutineScope()
    val toast: (Int) -> Unit = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }

    // Foto e video: prima dell'invio una finestra con l'anteprima e la spunta HD (senza = copia
    // ridotta, molto più veloce via Tor). "HD di default" nelle Impostazioni decide la spunta iniziale.
    val sendHd by appContainer().sendHd.collectAsStateWithLifecycle()
    // Chiamate vocali: pulsante 📞 salvo quando sono disattivate per questa chat (scheda del contatto).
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
    var pendingMedia by rememberSaveable(stateSaver = PendingMediaSaver) { mutableStateOf<PendingMedia?>(null) }
    val isVideo: (Uri) -> Boolean = { context.contentResolver.getType(it)?.startsWith("video/") == true }
    // Sempre la finestra di invio (anteprima, didascalia, HD), anche nella Cassaforte (dove l'HD è già attivo).
    val sendMedia: (Uri, Boolean) -> Unit = { uri, once -> pendingMedia = PendingMedia(uri, isVideo(uri), once) }
    // Galleria: si possono scegliere più foto e video insieme (in chat diventano un album).
    var pendingAlbum by rememberSaveable(stateSaver = UriListSaver) { mutableStateOf<List<Uri>?>(null) }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_MEDIA_PICK)) { picked ->
        // Il selettore di sistema rispetta già il limite; per sicurezza (selettori vecchi) si tronca.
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
    // Documenti: anche più di uno alla volta, inviati in fila.
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val list = uris.take(MAX_PICK)
        if (list.size > 1) Toast.makeText(context, context.resources.getQuantityString(R.plurals.send_files_toast, list.size, list.size), Toast.LENGTH_SHORT).show()
        if (list.isNotEmpty()) viewModel.sendFiles(list, toast, takeReply())
    }

    // ------------------------------------------------ Fotocamera (foto e video)
    // L'app fotocamera di sistema scrive in un file temporaneo di TuIo; appena torna, TuIo lo
    // cifra nell'archivio e cancella la copia in chiaro. Nulla finisce nella galleria.
    // Salvati: se Android chiude Kumo mentre è aperta la fotocamera, al ritorno lo scatto non si perde.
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
    // Il permesso fotocamera è dichiarato (serve anche per il QR), quindi Android lo esige anche
    // per usare l'app fotocamera di sistema.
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
    // Aprire un file con un'altra app crea una copia NON cifrata: prima l'avviso (se attivo).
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
    // Link nei messaggi: cliccabili, con avviso prima di aprire il browser.
    val openLink = rememberLinkOpener()
    var reactionPickerFor by remember { mutableStateOf<Message?>(null) }

    // ------------------------------------------------ Ricerca, messaggi a tempo, sondaggi, "una volta"
    var searching by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchPos by remember { mutableStateOf(0) }
    // Graffetta → Messaggio a tempo (salvato: il riquadro resta aperto mentre si sceglie l'allegato).
    var timedDialog by rememberSaveable { mutableStateOf(false) }
    var muteDialog by remember { mutableStateOf(false) }
    var pollDialog by remember { mutableStateOf(false) }
    var infoFor by remember { mutableStateOf<Message?>(null) }
    var onceImage by remember { mutableStateOf<Message?>(null) }
    // Video "visualizza una volta": lettore a parte, solo a schermo intero e senza "apri con".
    val onceVideo = rememberChatVideoController(viewModel.attachments, fullscreenOnly = true)
    var onceVideoId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(onceVideo.playingKey) {
        if (onceVideo.playingKey == null) onceVideoId?.let { viewModel.viewOnceOpened(it); onceVideoId = null }
    }
    val pickOnce = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { sendMedia(it, true) }
    }
    // Foto/GIF a schermo intero dentro Kumo; dal visualizzatore si può aprire in un'altra app.
    var viewerFor by remember { mutableStateOf<Message?>(null) }
    // Album: foto/video inviati di seguito raggruppati in una bolla (vedi ChatAlbum.kt).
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
    // Modifica di un mio messaggio e cronologia delle modifiche.
    var editing by remember { mutableStateOf<Message?>(null) }
    var historyFor by remember { mutableStateOf<Message?>(null) }
    // Chi ha reagito a un messaggio (toccando le reazioni sotto la bolla).
    var reactionsFor by remember { mutableStateOf<Message?>(null) }
    // Video a schermo intero: "Riproduci in un'altra app" (stesso avviso dei file).
    video.onOpenExternal = { key -> messages.firstOrNull { it.storageKey == key }?.takeIf(::canOpenExternally)?.let(open) }

    LifecycleResumeEffect(viewModel) {
        viewModel.onVisible()
        onPauseOrDispose { viewModel.onHidden() }
    }

    // Linea "messaggi non letti" (come nelle altre app): calcolata una volta sola all'apertura, prima
    // che la chat li segni come visti, e mostrata finché si resta nella chat.
    var unreadMarker by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    var markerChecked by remember { mutableStateOf(false) }
    // +1 per il banner di sicurezza in cima alla lista.
    LaunchedEffect(messages.size) {
        if (messages.isEmpty()) return@LaunchedEffect
        if (!markerChecked) {
            markerChecked = true
            // Aperta da "importanti" o dalla ricerca: ci pensa lo scorrimento verso quel messaggio.
            if (focusMessageId != null) return@LaunchedEffect
            val unread = messages.filter { it.unread && it.state != MessageState.REJECTED }
            val first = unread.firstOrNull()
            if (first != null) {
                unreadMarker = first.id to unread.size
                // La riga "nuovi messaggi" il più in alto possibile: si vede subito da dove riprendere.
                // Voce della lista = indice + 1 (il banner di sicurezza è la voce 0).
                val index = messages.indexOfFirst { it.id == first.id }
                listState.scrollToItem(index.coerceAtLeast(0) + 1)
                return@LaunchedEffect
            }
            // Nessun messaggio nuovo: subito sull'ultimo, senza animazione. Per un paio di secondi resta
            // agganciato in fondo mentre foto e anteprime si caricano (cambiano altezza e lo
            // spingerebbero fuori dallo schermo), a meno che l'utente non scorra.
            var userScrolled = false
            val watch = launch {
                listState.interactionSource.interactions.collect {
                    if (it is androidx.compose.foundation.interaction.DragInteraction.Start) userScrolled = true
                }
            }
            val start = System.currentTimeMillis()
            while (!userScrolled && System.currentTimeMillis() - start < 2_000) {
                listState.scrollToItem(listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1)
                listState.scrollBy(1_000_000f) // fino al fondo dell'ultimo messaggio
                kotlinx.coroutines.delay(120)
            }
            watch.cancel()
            return@LaunchedEffect
        }
        listState.animateScrollToItem(messages.size)
    }

    val c = contact ?: return

    // "Rispondi in privato" da un gruppo: il messaggio citato è già nel campo di scrittura.
    val draftHolder = appContainer().pendingDraft
    LaunchedEffect(c.id) {
        draftHolder.value?.takeIf { it.first == c.id }?.let { (_, text) ->
            draft.edit { replace(0, length, text) }
            draftHolder.value = null
        }
    }

    // ------------------------------------------------ Sfondo: quello della chat o, se non scelto, quello di tutte
    val settingsStore = appContainer().settings
    val defaultWall by settingsStore.wallpaper.collectAsStateWithLifecycle(initialValue = "")
    val chatWallFlow = remember(c.id) { settingsStore.chatWallpaper(c.id) }
    val chatWall by chatWallFlow.collectAsStateWithLifecycle(initialValue = null)
    var wallPicker by remember { mutableStateOf(false) }

    // ------------------------------------------------ Selezione ed eliminazione messaggi
    // Pressione lunga su un messaggio (o "Elimina messaggi" dal menu) → modalità selezione;
    // i tocchi successivi aggiungono/tolgono, "Tutti" li seleziona tutti.
    val selected = remember { mutableStateListOf<Long>() }
    var selectMode by rememberSaveable { mutableStateOf(startInSelection) }
    val selectionMode = selectMode || selected.isNotEmpty()
    val exitSelection: () -> Unit = { selected.clear(); selectMode = false }
    // Si può scrivere (e quindi rispondere): contatto non bloccato e, nei gruppi, ancora membro.
    val canWrite = !c.blocked && !(c.isGroup && group?.isActive != true)
    // Menzioni nei gruppi: i nomi che ognuno ha scelto per sé (uguali su tutti i telefoni).
    // Nel messaggio viaggia il riferimento al membro; qui lo si mostra con il nome che IO ho dato a
    // quella persona (rubrica, altrimenti il nome che si è scelto). Vedi Mentions.
    val mentionNameOf: (String) -> String? = remember(group) {
        val names = group?.members?.associate { Mentions.id(it.key) to it.name }.orEmpty()
        val lookup: (String) -> String? = { id -> names[id] }
        lookup
    }
    val myMentionId = remember(group) { group?.members?.firstOrNull { it.isMe }?.let { Mentions.id(it.key) } }
    // Prima di inviare: "@Nome" (come lo vedo io, o come si chiama lui) → riferimento al membro.
    val mentionTokens = remember(group) {
        group?.members?.filter { !it.isMe }?.flatMap { m -> val id = Mentions.id(m.key); listOf(m.name to id, m.rosterName to id) }.orEmpty()
    }
    val withMentions: (String) -> String = { text -> if (c.isGroup) Mentions.tokenize(text, mentionTokens) else text }
    // Nome di chi ha scritto il messaggio citato: "Tu" per i miei.
    val you = stringResource(R.string.group_you)
    val authorOf: (Message) -> String = { q -> if (q.outgoing || c.isVault) you else q.senderName ?: c.name }
    // Tocco sulla citazione: si torna al messaggio originale, evidenziato per un attimo.
    var flashId by remember { mutableStateOf<Long?>(null) }
    val jumpTo: (Message) -> Unit = { q ->
        val index = messages.indexOfFirst { it.id == q.id }
        if (index >= 0) scope.launch {
            listState.animateScrollToItem(index + 1) // +1: il banner in cima
            flashId = q.id
            kotlinx.coroutines.delay(1_200)
            flashId = null
        }
    }
    // Aperta da "importanti" o dalla ricerca: si va subito a quel messaggio.
    var focusDone by remember { mutableStateOf(false) }
    LaunchedEffect(messages.size) {
        val id = focusMessageId ?: return@LaunchedEffect
        if (focusDone) return@LaunchedEffect
        messages.firstOrNull { it.id == id }?.let {
            focusDone = true
            kotlinx.coroutines.delay(150) // dopo lo scorrimento iniziale verso il fondo
            jumpTo(it)
        }
    }
    // Ricerca nella chat: risultati dal più recente; ▲ va indietro nel tempo, ▼ avanti.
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
        // I file in fase di ricezione non si possono eliminare finché il trasferimento è in corso.
        if (m.state != MessageState.RECEIVING) {
            if (m.id in selected) selected.remove(m.id) else selected.add(m.id)
        }
    }
    BackHandler(enabled = selectionMode) { exitSelection() }
    LaunchedEffect(messages) { selected.retainAll(messages.map { it.id }.toSet()) }

    ChatPart {
    // Avviso prima di salvare: la copia sul telefono NON è cifrata.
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
        // "Per tutti" solo se sono tutti messaggi miei, in una chat con altri a cui posso scrivere.
        val chosen = messages.filter { it.id in selected }
        val forEveryone = chosen.isNotEmpty() && chosen.all { it.outgoing && it.kind != MessageKind.EVENT } &&
            !c.isVault && !c.isInvited && !c.blocked && (!c.isGroup || group?.isActive == true)
        val doDelete: (Boolean) -> Unit = { everyone ->
            // Se il video in riproduzione è tra quelli eliminati, prima lo si chiude.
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

    // Menu ⋮: info, archivia, blocca, svuota, elimina (stesse azioni della pressione lunga in elenco).
    val onAction = rememberChatActionHandler(
        onOpenInfo = { onOpenContact() },
        onDeleted = onBack,
        onSelectMessages = { selectMode = true },
    )

    // Inoltro dei messaggi scelti a un'altra chat (o alla Cassaforte).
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

    // Pannello emoji (come su WhatsApp): prende il posto della tastiera e si alterna con lei.
    var emojiPanel by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }
    val imeVisible = WindowInsets.isImeVisible
    LaunchedEffect(imeVisible) { if (imeVisible) emojiPanel = false } // tastiera aperta = pannello chiuso
    // Mentre la tastiera si apre la chat resta "agganciata" in fondo: gli ultimi messaggi
    // salgono sopra la tastiera invece di finirci sotto.
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(imeBottom) {
        if (imeBottom > 0 && messages.isNotEmpty() && !selectionMode) listState.scrollToItem(messages.size)
    }
    BackHandler(enabled = emojiPanel) { emojiPanel = false }
    // "Rispondi": il messaggio va sopra il campo di scrittura e la tastiera si apre.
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
        // Un solo messaggio selezionato: si può reagire con un'emoji (come nelle altre chat)
        // e, se è un mio testo, modificarlo.
        val target = if (selectionMode) selected.singleOrNull()?.let { id -> messages.firstOrNull { it.id == id } } else null
        if (selectionMode) {
            val editable = target != null && target.outgoing && target.kind == MessageKind.TEXT &&
                target.state != MessageState.REJECTED && !c.blocked && com.example.tuio.data.Polls.parse(target.body) == null
            val chosen = messages.filter { it.id in selected }
            val forwardable = chosen.any { it.state !in NOT_FORWARDABLE && !it.isViewOnce && it.expireMs == null }
            val allStarred = chosen.isNotEmpty() && chosen.all { it.starred }
            // Menu ⋮ della selezione: fissa in cima, info messaggio (gruppi).
            val more = buildList<Pair<String, () -> Unit>> {
                if (target != null && target.state !in NOT_REPLYABLE && (canWrite || c.isVault)) {
                    val isPinned = c.pinnedMessage == target.uuid
                    add(stringResource(if (isPinned) R.string.action_unpin_message else R.string.action_pin_message) to {
                        viewModel.pinMessage(if (isPinned) null else target.uuid)
                        exitSelection()
                    })
                }
                // Info (quando è partito, consegnato, letto; nei gruppi da chi): ogni mio messaggio,
                // di qualunque tipo. Non nella Cassaforte (non c'è nessun destinatario).
                if (target != null && target.outgoing && !c.isVault) {
                    add(stringResource(R.string.action_message_info) to { infoFor = target; exitSelection() })
                }
                // Copia il testo (le menzioni con i nomi, i sondaggi leggibili). Non per i messaggi a
                // tempo: copiati resterebbero per sempre (come per l'inoltro).
                if (target != null && target.kind == MessageKind.TEXT && target.state !in NOT_FORWARDABLE && target.expireMs == null) {
                    val copiedText = stringResource(R.string.message_copied)
                    add(stringResource(R.string.action_copy_message) to {
                        val text = com.example.tuio.data.Polls.plain(Mentions.plain(target.body, mentionNameOf))
                        copySensitive(context, "message", text)
                        Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                        exitSelection()
                    })
                }
                // Gruppi: rispondere in privato a chi l'ha scritto (solo se è un mio contatto).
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
                    // Tutti tranne i file ancora in ricezione (non si possono eliminare durante il trasferimento).
                    val all = messages.filter { it.state != MessageState.RECEIVING }.map { it.id }
                    if (selected.size == all.size) selected.clear() else { selected.clear(); selected.addAll(all) }
                },
                onForward = if (forwardable) ({ forwardIds = chosen.map { it.id } }) else null,
                onDelete = if (selected.isNotEmpty()) ({ confirmDelete = true }) else null,
                onEdit = if (editable) ({ editing = target }) else null,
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
                // Chat Veloce: la chat sicura con la stessa persona (creata senza SMS) o, se c'è già, aprirla.
                onSecureTwin = if (c.mode == com.example.tuio.data.ConnectionMode.FAST && c.status == ContactStatus.ACTIVE && !c.blocked && !c.isVault && !c.isGroup) ({
                    val twin = c.twinId
                    if (twin != null) onOpenChat(twin, "") else secureTwinDialog = true
                }) else null,
            ) { onAction(it, c) }
        }
        // Sotto la barra: proposta di chat sicura e messaggio fissato (tocca per andarci).
        if (!selectionMode && !searching) {
            // Il contatto Veloce propone la chat sicura: si crea solo se accetto io.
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
        // Messaggi che non si riescono a consegnare: avviso e invito a ricollegarsi.
        val oldestQueued = messages.filter { it.outgoing && it.state == MessageState.QUEUED }.minOfOrNull { it.timestamp }
        if (!c.isInvited) deliveryProblem(c, oldestQueued)?.let { problem -> DeliveryWarning(c.name, problem, onReconnect) }

        // La barra delle reazioni galleggia SOPRA la chat: non sposta i messaggi (prima spingeva
        // in basso quello selezionato, che finiva nascosto sotto il campo di scrittura).
        Box(Modifier.weight(1f).fillMaxWidth()) {
        ChatBackdrop(chatWall ?: defaultWall, Modifier.matchParentSize())
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            // In basso un po' di spazio in più: le reazioni sotto l'ultimo messaggio restano visibili.
            contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 22.dp),
        ) {
            item(key = "security") { SecurityNotice(c, group, onOpenContact) }
            itemsIndexed(messages, key = { _, m -> m.id }) { index, m ->
                // Album: gli elementi dopo il primo sono disegnati dentro la sua bolla.
                if (m.id in albums.hidden) return@itemsIndexed
                val prev = messages.getOrNull(index - 1)
                if (prev == null || !sameDay(prev.timestamp, m.timestamp)) DayChip(dayLabel(m.timestamp))
                unreadMarker?.takeIf { it.first == m.id }?.let { UnreadDivider(it.second) }
                // Bolle consecutive dello stesso mittente: niente "coda" e meno spazio.
                val grouped = prev != null && prev.outgoing == m.outgoing && prev.senderId == m.senderId &&
                    sameDay(prev.timestamp, m.timestamp)
                Spacer(Modifier.size(if (grouped) 2.dp else 8.dp))
                val album = albums.anchors[m.id]
                // Avvisi del gruppo ("Ivan ha cambiato la foto del gruppo"): al centro, senza bolla.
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
                    )
                } else if (m.kind == MessageKind.EVENT) GroupEventRow(m) else when (m.state) {
                    MessageState.PENDING_APPROVAL -> PendingMessage(
                        senderName = c.name,
                        message = m,
                        onAccept = {
                            viewModel.accept(m.id)
                            // Al primo messaggio accettato proponiamo la ricezione automatica.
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
                        // Gruppi: il nome di chi scrive sopra la prima bolla di ogni serie.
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
                                // "Visualizza una volta": si apre una sola volta, dentro Kumo, poi il file sparisce.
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
                                else -> open(m)            // documenti: con un'altra app (con avviso)
                            }
                        },
                        onSave = { confirmSave = m },
                        onDownload = { viewModel.download(m.id) },
                        onLink = openLink,
                        onShowReactions = { reactionsFor = m },
                        onShowHistory = { historyFor = m },
                        // Cassaforte: nessun destinatario, quindi niente spunte di consegna.
                        showTicks = !c.isVault,
                        quoteAuthor = m.quoted?.let(authorOf),
                        onQuoteClick = { m.quoted?.let(jumpTo) },
                        // Trascina la bolla verso destra per rispondere (come nelle altre app).
                        onSwipeReply = if (canWrite && m.state !in NOT_REPLYABLE) ({ startReply(m) }) else null,
                        highlighted = m.id == flashId,
                    )
                }
            }
        }
        if (target != null && target.state !in NOT_REACTABLE && !c.blocked && !c.isVault) {
            // Come nelle altre app: la barra delle reazioni appena sopra il messaggio scelto (o sotto,
            // se il messaggio è in cima allo schermo). Segue il messaggio se la chat scorre.
            val barPx = with(LocalDensity.current) { 64.dp.roundToPx() }
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.firstOrNull { it.key == target.id }
            val barY = when {
                item == null -> 0
                item.offset - barPx >= 0 -> item.offset - barPx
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

        // ------------------------------------------------ Barra di scrittura (non c'è se il contatto è bloccato)
        val groupClosed = c.isGroup && group?.isActive != true
        replyingTo?.takeIf { canWrite }?.let { r ->
            ReplyComposerBar(author = authorOf(r), quoted = r, color = quoteColor(r), nameOf = mentionNameOf) { replyingTo = null }
        }
        // "@" nei gruppi: i membri che corrispondono a ciò che si sta scrivendo, da toccare.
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
                            // Il nome come lo vedo io: all'invio diventa il riferimento al membro.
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
                // Con il pannello emoji aperto lo spazio per la barra di sistema va sotto il pannello.
                .then(if (emojiPanel) Modifier else Modifier.navigationBarsPadding())
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (recorder.recording) {
                // Registrazione in corso: ● tempo, annulla, invia.
                Surface(color = Bar, shape = RoundedCornerShape(26.dp), modifier = Modifier.weight(1f).heightIn(min = 50.dp)) {
                    Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { recorder.cancel() }) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.chat_voice_cancel), tint = MaterialTheme.colorScheme.error)
                        }
                        Text("●", color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(8.dp))
                        Text(formatClock(recorder.elapsedMs), color = TextPrimary, modifier = Modifier.weight(1f))
                        Text(stringResource(R.string.chat_recording), color = TextSecondary, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.width(8.dp))
                    }
                }
            } else Surface(color = Bar, shape = RoundedCornerShape(26.dp), modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 😊 apre le emoji al posto della tastiera; ⌨️ torna alla tastiera.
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
                        // GIF, sticker e immagini inseriti dalla tastiera (es. Gboard) o incollati:
                        // vengono inviati come allegati cifrati, come quelli della galleria.
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(inputFocus)
                            .receiveImages { uri ->
                                // Copia subito (vedi stagePasted), poi la solita finestra con didascalia.
                                scope.launch {
                                    val staged = viewModel.stagePasted(uri)
                                    if (staged == null) toast(R.string.chat_error_file_read)
                                    else {
                                        // Una precedente ancora in attesa (mai inviata): la sua copia si cancella.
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
                                // Messaggio a tempo: testo (e allegato) che sparisce dopo la lettura.
                                KumoMenuItem(stringResource(R.string.chat_attach_timed), { attachMenu = false; timedDialog = true })
                            }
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
                                // Cassaforte: di solito si conserva l'originale.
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
                                    // Ridurre un video richiede qualche secondo: il messaggio compare quando è pronto.
                                    if (!hd && media.video) toast(R.string.chat_preparing_video)
                                    val capture = media.captureFile
                                    if (capture != null) viewModel.sendCaptured(capture, media.uri, toast, takeReply(), hd = hd, caption = caption)
                                    else viewModel.sendFile(media.uri, toast, takeReply(), viewOnce = media.viewOnce, hd = hd, caption = caption)
                                },
                                onCancel = {
                                    pendingMedia = null
                                    // Foto/video della fotocamera non inviato: la copia in chiaro si cancella.
                                    media.captureFile?.let(viewModel::discardCapture)
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(6.dp))
            // Pulsante tondo: invia il testo; con il campo vuoto diventa microfono (come nelle altre app).
            val hasText = draft.text.isNotBlank()
            Box(
                Modifier
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(KumoIcons.ActionGradient)
                    .clickable {
                        when {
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
                if (hasText || recorder.recording) {
                    KumoIcon(KumoIcons.SendPlane, stringResource(R.string.chat_send), 26.dp)
                } else {
                    KumoIcon(KumoIcons.MicWhite, stringResource(R.string.chat_mic), 26.dp)
                }
            }
        }

        // ------------------------------------------------ Pannello emoji
        // Selettore ufficiale di Android: tutte le emoji, le recenti e le tonalità della pelle.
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
        EditMessageDialog(
            original = Mentions.plain(m.body, mentionNameOf),
            onDismiss = { editing = null },
            onSave = { text ->
                viewModel.edit(m, withMentions(text))
                editing = null
                selected.clear()
            },
        )
    }
    historyFor?.let { m ->
        // Sempre la versione aggiornata del messaggio (può essere modificato mentre è aperta).
        EditHistoryDialog(messages.firstOrNull { it.id == m.id } ?: m, mentionNameOf) { historyFor = null }
    }
    reactionsFor?.let { m ->
        // Ricaricato a ogni cambiamento della chat: chi aggiunge o toglie una reazione si vede subito.
        val current = messages.firstOrNull { it.id == m.id }
        val entries by produceState<List<TuIoRepository.ReactionEntry>?>(null, current) {
            value = current?.let { viewModel.reactionDetails(it) }.orEmpty()
        }
        ReactionsDialog(entries, onDismiss = { reactionsFor = null })
    }

    albumOpen?.let { anchor ->
        val items = albums.anchors[anchor]
        if (items == null) {
            // L'album non c'è più (messaggi eliminati): la griglia si chiude.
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
            // A tempo: solo dentro Kumo (niente "apri con" né salva).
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
    if (muteDialog) {
        MuteDialog(onPick = { viewModel.setMuted(it); muteDialog = false }, onDismiss = { muteDialog = false })
    }
    if (pollDialog) {
        PollDialog(
            onSend = { q, options, multi -> viewModel.sendPoll(q, options, multi); pollDialog = false },
            onDismiss = { pollDialog = false },
        )
    }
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
 * Contenitori NON inline per [ChatScreen]: Column e i blocchi dei dialoghi verrebbero copiati dentro
 * un unico metodo enorme, che Android non riesce a ottimizzare ("exceeds compiler instruction
 * limit") e che quindi girerebbe sempre in modalità lenta. Così ogni parte è un metodo a sé.
 */
@Composable
private fun ChatColumn(modifier: Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    Column(modifier, content = content)

@Composable
private fun ChatPart(content: @Composable () -> Unit) = content()

/** Avviso quando i messaggi non arrivano: rosso se il contatto ci rifiuta, arancione se irraggiungibile. */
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
 * Barra mostrata durante la selezione: indietro, quanti messaggi, rispondi, ⭐, elimina, inoltra
 * e menu ⋮ (modifica, fissa, info, copia, …, seleziona tutto). I pulsanti senza azione (null)
 * non compaiono o restano disattivati.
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
    /** ⭐ importanti: [starred] = tutti i selezionati lo sono già (il tocco li toglie). */
    starred: Boolean = false,
    onStar: (() -> Unit)? = null,
    /** Voci del menu ⋮ (fissa in cima, info messaggio). */
    more: List<Pair<String, () -> Unit>> = emptyList(),
    /** Chat sicura (solo Tor): stessa barra rosso scuro dell'intestazione. */
    secure: Boolean = false,
) {
    var moreMenu by remember { mutableStateOf(false) }
    // Nella barra solo le azioni principali (come nelle altre app); il resto va nel menu ⋮:
    // modifica in cima, "seleziona tutto" in fondo (serve solo per svuotare una chat).
    val editLabel = stringResource(R.string.chat_edit)
    val selectAllLabel = stringResource(R.string.select_all)
    // (testo, icona esplicita o null = ricavata dall'emoji iniziale, azione)
    val menu = buildList<Triple<String, ImageVector?, () -> Unit>> {
        if (onEdit != null) add(Triple(editLabel, KumoIcons.Edit, onEdit))
        more.forEach { (label, action) -> add(Triple(label, null, action)) }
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

/** Testo in cui cercare: messaggio (menzioni coi nomi, sondaggi leggibili) o nome del file. */
private fun searchText(m: Message, nameOf: (String) -> String?): String = when {
    m.state == MessageState.PENDING_APPROVAL -> ""
    m.kind == MessageKind.TEXT -> com.example.tuio.data.Polls.plain(Mentions.plain(m.body, nameOf))
    m.isViewOnce -> ""
    else -> m.body
}

/** Scelta della chat a cui inoltrare: la Cassaforte in cima, poi le fissate e le altre. */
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

/** Messaggi non presenti sul telefono (da accettare, da scaricare...): non si possono inoltrare. */
private val NOT_FORWARDABLE = setOf(
    MessageState.PENDING_APPROVAL, MessageState.REJECTED, MessageState.OFFERED,
    MessageState.REQUESTED, MessageState.RECEIVING, MessageState.NO_SPACE,
)

/** Al posto della barra di scrittura quando non faccio più parte del gruppo. */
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

/** Al posto della barra di scrittura quando il contatto è bloccato. */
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
    /** Chiamata vocale (null = non disponibile: gruppi, Cassaforte, chiamate non attivate). */
    onCall: (() -> Unit)? = null,
    /** Chat sicura con la stessa persona (solo dalle chat Veloci). */
    onSecureTwin: (() -> Unit)? = null,
    onAction: (ChatAction) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    // Chat sicura (solo Tor): barra rosso scuro, si riconosce a colpo d'occhio.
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
                // Cassaforte: non è un contatto, niente scheda né stato di collegamento.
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
                    // Gruppo: nome e membri (chi è "online" non ha senso: ognuno si collega per conto suo).
                    // I gruppi passano sempre e solo da Tor: scudo verde dopo il nome.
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
                            // Sulla barra rossa il verde si leggerebbe male.
                            c.isTorOnly -> TextPrimary.copy(alpha = if (online && !c.blocked) 1f else 0.75f)
                            online && !c.blocked -> Accent
                            else -> TextSecondary
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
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
                        // Nella Cassaforte non si blocca, archivia o fissa nessuno: si può solo svuotare.
                        KumoMenuItem(stringResource(R.string.chat_action_clear), { menu = false; onAction(ChatAction.SELECT_MESSAGES) })
                    } else {
                        ChatActionMenuItems(c, withInfo = true) { menu = false; onAction(it) }
                    }
                }
            }
        }
    }
}

/** Proposta di chat sicura dal contatto Veloce: accettarla rivela a lui anche la mia identità Invisibile. */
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
                    // Invito inviato e non ancora accettato: nessuna chiave, niente da verificare.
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

/** Linea tra i messaggi già letti e quelli nuovi, riaprendo la chat. */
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
    /** Gruppi: riferimento → nome che ho scelto io per quel membro; [myMentionId] = io (evidenziato di più). */
    mentionNameOf: (String) -> String? = { null },
    myMentionId: String? = null,
    /** Risposta: nome di chi ha scritto il messaggio citato (null se non c'è più). */
    quoteAuthor: String? = null,
    onQuoteClick: () -> Unit = {},
    /** Trascinando la bolla verso destra si risponde (null = non si può). */
    onSwipeReply: (() -> Unit)? = null,
    /** Messaggio appena raggiunto toccando una citazione: evidenziato per un attimo. */
    highlighted: Boolean = false,
    /** Sondaggi (gruppi): il mio voto e se posso votare. */
    onVote: (Set<Int>) -> Unit = {},
    canVote: Boolean = false,
    you: String = "",
) {
    val context = LocalContext.current
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(m.timestamp))
    val big = 12.dp
    val small = if (tail) 2.dp else big
    val shape = if (m.outgoing) RoundedCornerShape(topStart = big, topEnd = small, bottomEnd = big, bottomStart = big)
    else RoundedCornerShape(topStart = small, topEnd = big, bottomEnd = big, bottomStart = big)

    // Trascinamento verso destra per rispondere: la bolla segue il dito e torna al suo posto.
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
            // Pressione lunga = seleziona (come nelle altre app); in selezione anche il tocco seleziona.
            // Pressione lunga su un link (fuori dalla selezione) = copia il link.
            .onGloballyPositioned { linkHit.box = it }
            // Il link gestisce da sé il tocco e "si prende" il dito: la pressione lunga va quindi
            // intercettata PRIMA che arrivi a lui (passaggio iniziale), altrimenti non arriva mai qui.
            .pointerInput(m.id, selectionMode) {
                if (selectionMode) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    val url = linkHit.urlAt(down.position) ?: return@awaitEachGesture
                    var held = true
                    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        waitForUpOrCancellation(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        held = false // dito alzato (tocco: apre il link) o trascinato via
                    }
                    if (!held) return@awaitEachGesture
                    haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    copyLink(context, url)
                    // Il resto del gesto non arriva al link: alzando il dito non si apre il browser.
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
      // Freccia che compare trascinando: rilasciando oltre la soglia si risponde.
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
      // Bolla e, sotto, le eventuali reazioni (leggermente sovrapposte, come nelle altre chat).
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
                // Risposta: il messaggio citato sopra (tocca per tornare all'originale).
                if (m.replyTo != null) {
                    QuoteBox(author = quoteAuthor, quoted = m.quoted, color = m.quoted?.let(::quoteColor) ?: TextSecondary, nameOf = mentionNameOf, onClick = onQuoteClick)
                }
                when (m.kind) {
                    MessageKind.TEXT -> {
                        // Link cliccabili (con avviso prima di aprire il browser).
                        val poll = m.poll
                        if (poll != null) {
                            PollContent(poll, you, canVote, onVote)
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
                            // "modificato": toccandolo si vedono le versioni precedenti.
                            if (m.isEdited) {
                                Text(
                                    stringResource(R.string.chat_edited),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextPrimary.copy(alpha = 0.75f),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable(onClick = onShowHistory)
                                        .padding(horizontal = 2.dp),
                                )
                            }
                            MessageMarks(m)
                            // Gruppi: a quanti membri è arrivato (es. 3/5).
                            if (m.outgoing && m.groupTotal > 0 && m.groupDelivered < m.groupTotal) {
                                Text("${m.groupDelivered}/${m.groupTotal}", style = MaterialTheme.typography.labelSmall, color = TextPrimary.copy(alpha = 0.6f))
                            }
                            Text(time, style = MaterialTheme.typography.labelSmall, color = TextPrimary.copy(alpha = 0.6f))
                            if (m.outgoing && showTicks) StatusTicks(m.state, group = m.groupTotal > 0)
                        }
                    }
                    MessageKind.FILE -> FileContent(m, time, video, audio, senderName, thumbnail, animated, onOpen, onSave, onDownload, onSelect, context, showTicks)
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

/** Modifica di un mio messaggio: il contatto vedrà che è stato modificato (e la versione precedente). */
@Composable
private fun EditMessageDialog(original: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(original) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_edit_title)) },
        text = {
            SecureDialogWindow() // finestra separata: niente screenshot né finti servizi di accessibilità
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.length <= TuIoRepository.MAX_TEXT_CHARS) text = it },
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

/** Cronologia delle modifiche: tutte le versioni precedenti, con data e ora, e quella attuale. */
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
                HistoryEntry(stringResource(R.string.chat_edit_current), Mentions.plain(m.body, nameOf), current = true)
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

/** Volte in cui una GIF si anima nella bolla prima di fermarsi. */
private const val GIF_PLAYS_IN_CHAT = 4

/** Con la chat aperta, ogni quanto si controlla che il collegamento col contatto sia pronto. */
private const val WARM_INTERVAL_MS = 60_000L

/** File non ancora (o non più) sul telefono: un vocale così non si può riprodurre. */
private val NOT_PLAYABLE = setOf(
    MessageState.OFFERED, MessageState.REQUESTED, MessageState.NO_SPACE, MessageState.RECEIVING,
    MessageState.PENDING_APPROVAL, MessageState.REJECTED,
)

/** Lato più lungo delle foto nel visualizzatore: nitide anche ingrandite, senza esaurire la memoria. */
internal const val FULL_IMAGE_PX = 2560
/** Anteprime degli album (riquadri piccoli). */
private const val ALBUM_THUMB_PX = 360
/** Foto/video o documenti scelti insieme al massimo. */
private const val MAX_PICK = 30

/** Immagini/GIF dalla tastiera: oltre questa dimensione non si accettano. */
private const val PASTE_MAX_BYTES = 25L * 1024 * 1024

/** Si può salvare nel telefono: non "una volta" e non a tempo (sono fatti per sparire). */
internal fun canSave(m: Message): Boolean = !m.isViewOnce && m.expireMs == null

/** Si può aprire con un'altra app: non "una volta"; se a tempo, solo i documenti (foto e video si vedono in Kumo). */
internal fun canOpenExternally(m: Message): Boolean =
    !m.isViewOnce && (m.expireMs == null || !(m.isImage || m.isVideo))

/** Colore della mia menzione ("@io") nelle bolle: si nota subito. */
private val MentionMe = Color(0xFFFFD166)

/** Elenco dei membri da menzionare, sopra il campo di scrittura. */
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

/** Fin dove si trascina la bolla e da dove scatta la risposta. */
private val SWIPE_MAX = 90.dp
private val SWIPE_TRIGGER = 60.dp

/** Messaggi a cui non si risponde: ancora da accettare, in arrivo o rifiutati. */
private val NOT_REPLYABLE = setOf(MessageState.PENDING_APPROVAL, MessageState.RECEIVING, MessageState.REJECTED)

/** Colore della barretta della citazione: il mio verde, oppure il colore di chi l'ha scritto. */
private fun quoteColor(q: Message): Color = when {
    q.outgoing -> Accent
    q.senderId != null -> senderColor(q.senderId)
    else -> LinkBlue
}

/** Anteprima del messaggio citato: il testo, oppure il tipo di allegato. */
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
 * Citazione dentro la bolla di una risposta, come nelle altre app: barretta colorata, nome di chi
 * l'ha scritto e inizio del messaggio. Se l'originale non c'è più (eliminato) lo si dice.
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

/** Sopra il campo di scrittura: a quale messaggio si sta rispondendo (✕ per annullare). */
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

/** Colore del nome di chi scrive in un gruppo: sempre lo stesso per la stessa persona. */
private val SenderColors = listOf(
    Color(0xFF53BDEB), Color(0xFFF7A35C), Color(0xFFA5D86E), Color(0xFFE88BD3),
    Color(0xFFFFD166), Color(0xFF7FD1C7), Color(0xFFB39DDB), Color(0xFFFF8A80),
)

private fun senderColor(id: Long) = SenderColors[((id % SenderColors.size) + SenderColors.size).toInt() % SenderColors.size]

/** Colore dei link nei messaggi: leggibile sia sulle bolle inviate sia su quelle ricevute. */
private val LinkBlue = Color(0xFF8AC7FF)

/** Messaggi a cui non si può reagire: ancora da accettare, in arrivo o rifiutati. */
private val NOT_REACTABLE = setOf(MessageState.PENDING_APPROVAL, MessageState.RECEIVING, MessageState.REJECTED)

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
) {
    val transferring = m.state == MessageState.RECEIVING ||
        (m.outgoing && m.transferred > 0 && m.transferred < m.fileSize)
    val notDownloaded = m.state == MessageState.OFFERED || m.state == MessageState.REQUESTED ||
        m.state == MessageState.NO_SPACE
    val available = m.state != MessageState.RECEIVING && !notDownloaded
    val isVideo = m.fileMime?.startsWith("video/") == true
    val size = Formatter.formatShortFileSize(context, m.fileSize)
    if (m.isViewOnce && !notDownloaded) {
        // Nessuna anteprima: si apre una volta sola (chi l'ha inviato non può riaprirlo).
        ViewOnceCard(
            video = isVideo,
            outgoing = m.outgoing,
            state = m.viewOnce,
            ready = available,
            onOpen = onOpen,
        )
    } else if (notDownloaded) {
        // Download automatico disattivato per questo tipo: si scarica solo se l'utente vuole.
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
        // GIF / WebP animata: si anima da sola, in loop, direttamente nella bolla.
        AnimatedImage(m.uuid, m.body, animated, onOpen, onLongPress)
    } else if (m.isImage && available) {
        val bmp by produceState<Bitmap?>(null, m.uuid) { value = thumbnail() }
        val b = bmp
        // Larghezza fissa, altezza secondo le proporzioni reali della foto (verticale/orizzontale).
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
        // Video riprodotto direttamente nella bolla (decifrato al volo, mai salvato in chiaro).
        InlineVideo(video, m.storageKey, size, onLongPress = onLongPress)
    } else if (m.isAudio && available) {
        // Vocale riprodotto in chat, decifrato al volo, con velocità 1x / 1.5x / 2x.
        VoiceMessage(audio, m.storageKey)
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
    // Riga finale: icona ⬇ per salvare sul telefono (a sinistra), ora e spunte (a destra).
    val width = when {
        notDownloaded -> 250.dp
        m.isAudio -> VOICE_WIDTH
        m.isImage || isVideo -> 250.dp
        else -> DOC_WIDTH
    }
    // Didascalia sotto la foto/video/file (non per "visualizza una volta": resterebbe visibile).
    if (!m.isViewOnce) m.caption?.let { cap ->
        Text(
            cap,
            color = TextPrimary,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.width(width).padding(top = 6.dp, start = 2.dp, end = 2.dp),
        )
    }
    Row(Modifier.width(width).padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        // "Visualizza una volta": niente salva né apri con. A tempo: niente salva (resterebbe per sempre).
        if (available && !m.isViewOnce) {
            if (canSave(m)) KumoIcon(
                KumoIcons.Download,
                stringResource(R.string.action_save),
                26.dp,
                Modifier.clip(CircleShape).clickable(onClick = onSave).padding(2.dp),
            )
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
        MessageMarks(m)
        Spacer(Modifier.width(4.dp))
        Text(time, style = MaterialTheme.typography.labelSmall, color = TextPrimary.copy(alpha = 0.6f))
        if (m.outgoing && showTicks) {
            Spacer(Modifier.width(4.dp))
            StatusTicks(m.state, group = m.groupTotal > 0)
        }
    }
}

/** Segni accanto all'ora: ⭐ importante, ⏱ messaggio a tempo. */
@Composable
private fun MessageMarks(m: Message) {
    if (m.starred) KumoIcon(KumoIcons.Star, null, 13.dp)
    // Messaggio a tempo: il segno c'è da subito (il conto alla rovescia parte alla lettura).
    if (m.expireMs != null) KumoIcon(KumoIcons.Timer, null, 13.dp)
}

private val DOC_WIDTH = 240.dp

/** GIF o WebP animata decifrata in memoria e animata in loop nella bolla. */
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
            // In chat la GIF si ripete 4 volte e poi si ferma (non distrae all'infinito);
            // toccandola si apre a schermo intero, dove continua.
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
                        // I tocchi passano alla bolla (apri / pressione lunga per selezionare).
                        isClickable = false
                        isLongClickable = false
                    }
                },
                update = { iv ->
                    if (iv.drawable !== d) {
                        iv.setImageDrawable(d)
                        // GIF preparata nel processo isolato (fotogrammi): stessi 4 giri e poi ferma.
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
 * Accetta immagini (GIF, sticker, foto) inserite dalla tastiera o incollate nel campo di testo e
 * le passa a [onImage]; il resto (testo normale) prosegue verso il campo.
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

/** Inserisce [text] dove si trova il cursore (o al posto del testo selezionato), entro il limite. */
private fun TextFieldState.insertAtCursor(text: String) = edit {
    val start = selection.min
    val end = selection.max
    if (length - (end - start) + text.length > TuIoRepository.MAX_TEXT_CHARS) return@edit
    replace(start, end, text)
    selection = TextRange(start + text.length)
}

/** "ultimo collegamento 5 minuti fa" e simili, nella lingua dell'app. */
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
