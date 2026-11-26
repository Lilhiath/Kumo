package com.example.tuio.data

/** Come due utenti si collegano tra loro. Scelto da chi crea l'invito, per ogni contatto. */
enum class ConnectionMode {
    /** Collegamento diretto quando possibile (stessa rete / IPv6), altrimenti Tor. Il contatto può vedere il tuo IP. */
    FAST,

    /** Sempre e solo Tor. Nessuno vede il tuo IP. */
    HIDDEN,
}

/** Come è stata (eventualmente) verificata l'identità del contatto. */
enum class VerificationMethod {
    NONE,

    /** QR code scansionato di persona. */
    QR_IN_PERSON,

    /** Codice di sicurezza confrontato a voce. */
    SAFETY_CODE,
}

enum class ContactStatus {
    /** Chiave ricevuta, in attesa del primo collegamento cifrato. */
    PENDING_HANDSHAKE,
    ACTIVE,

    /**
     * Abbiamo inviato un invito a distanza (SMS / altra app) e la chat esiste già con il nome
     * scelto da noi, ma l'altro non l'ha ancora accettato: le sue chiavi non sono ancora note
     * (public_key/onion_key sono segnaposto casuali). Nessuna connessione in uscita.
     */
    INVITED,

    /**
     * La Cassaforte: "chat" con se stessi per note e file privati. Una sola, creata al primo uso.
     * Non è un vero contatto (chiavi segnaposto): nessuna connessione, nessun invio, mai in lista.
     */
    VAULT,

    /**
     * Un gruppo: la "chat" del gruppo (chiavi segnaposto, come la Cassaforte). I membri e lo stato
     * sono nella tabella chat_groups / group_members; i messaggi partono verso ogni membro.
     */
    GROUP,

    /**
     * Membro di un mio gruppo che NON è un mio contatto: serve solo per il traffico del gruppo
     * (sempre via Tor). Mai mostrato in lista, nessuna chat privata. Sparisce quando non è più
     * in nessun gruppo attivo con me.
     */
    GROUP_PEER,
}

class Contact(
    val id: Long,
    val name: String,
    val phone: String?,
    val publicKey: ByteArray,
    val onionKey: ByteArray,
    val mode: ConnectionMode,
    val verification: VerificationMethod,
    val autoAccept: Boolean,
    val status: ContactStatus,
    val createdAt: Long,
    /** Token dell'invito del contatto, da presentare al primo collegamento. */
    val inviteToken: ByteArray?,
    /** Ultimi indirizzi diretti noti (solo modalità Veloce), es. "192.168.1.5:41234". */
    val directEndpoints: List<String>,
    val lastSeen: Long?,
    /** Quando il suo telefono, pur raggiungibile, ha rifiutato la connessione (ci ha eliminato). */
    val refusedAt: Long?,
    /** Bloccato: nessuna connessione in entrata o in uscita, nessun messaggio ricevuto. */
    val blocked: Boolean = false,
    /** Archiviata: la chat non compare nell'elenco principale. */
    val archived: Boolean = false,
    /** Fissata in cima alla lista (quando): null = non fissata. */
    val pinnedAt: Long? = null,
    /** Foto scelta da me per questo contatto (chiave nell'archivio cifrato); mai inviata. */
    val avatarKey: String? = null,
    /** Info personali che aggiungo io (compleanno, note...): restano solo su questo telefono. */
    val extraInfo: List<ContactField> = emptyList(),
    /** Messaggi a tempo: durata (null = spenti) e chi li ha impostati (null = io). */
    val disappearMs: Long? = null,
    val disappearBy: String? = null,
    /** Notifiche silenziate fino a quando (null = no; [Long.MAX_VALUE] = sempre). */
    val mutedUntil: Long? = null,
    /** Messaggio fissato in cima alla chat (id del messaggio), null = nessuno. */
    val pinnedMessage: String? = null,
    /** Chiamate disattivate per questo contatto: niente pulsante e le sue chiamate vengono rifiutate. */
    val callsDisabled: Boolean = false,
    /** Versione (ora di modifica) della foto profilo che il contatto mi ha condiviso; 0 = nessuna. */
    val peerPhotoTs: Long = 0,
    /**
     * Chat "gemella" con la stessa persona: per una chat Veloce, la sua chat sicura (Invisibile)
     * creata da qui senza SMS; per quella sicura, la Veloce da cui è nata. null = nessuna.
     */
    val twinId: Long? = null,
    /** Il contatto Veloce mi propone la chat sicura (invito in attesa del mio sì). */
    val twinOffer: String? = null,
) {
    /** Si può chiamare: contatto vero, attivo, non bloccato e con le chiamate non disattivate. */
    val canCall get() = status == ContactStatus.ACTIVE && !blocked && !isGroup && !isVault && !isGroupPeer && !callsDisabled
    val isPinned get() = pinnedAt != null

    fun isMuted(now: Long = System.currentTimeMillis()) = mutedUntil != null && mutedUntil > now

    /** La Cassaforte personale (non un contatto vero). */
    val isVault get() = status == ContactStatus.VAULT

    val isVerified get() = verification != VerificationMethod.NONE

    /** Invito inviato e non ancora accettato. */
    val isInvited get() = status == ContactStatus.INVITED

    /** La chat di un gruppo. */
    val isGroup get() = status == ContactStatus.GROUP

    /** Membro di un gruppo che non è tra i miei contatti (solo traffico del gruppo). */
    val isGroupPeer get() = status == ContactStatus.GROUP_PEER

    /** Si può invitare in un gruppo: contatto vero, già collegato almeno una volta, non bloccato. */
    val canJoinGroups get() = status == ContactStatus.ACTIVE && !blocked

    /** Invito inviato e scaduto senza essere usato. */
    fun inviteExpired(now: Long = System.currentTimeMillis()) =
        isInvited && now - createdAt > (if (twinId != null) TuIoRepository.TWIN_INVITE_VALIDITY_MS else INVITE_VALIDITY_MS)

    override fun equals(other: Any?) = other is Contact && other.id == id &&
        other.name == name && other.mode == mode && other.verification == verification &&
        other.autoAccept == autoAccept && other.status == status && other.phone == phone &&
        other.lastSeen == lastSeen && other.refusedAt == refusedAt &&
        other.blocked == blocked && other.archived == archived && other.pinnedAt == pinnedAt &&
        other.avatarKey == avatarKey && other.extraInfo == extraInfo &&
        other.disappearMs == disappearMs && other.disappearBy == disappearBy &&
        other.mutedUntil == mutedUntil && other.pinnedMessage == pinnedMessage &&
        // Ogni campo mostrato nella UI deve stare qui: se manca, lo StateFlow considera il contatto
        // "uguale" e la schermata non si aggiorna (era il bug dell'interruttore delle chiamate).
        other.callsDisabled == callsDisabled && other.twinId == twinId && other.twinOffer == twinOffer

    override fun hashCode() = id.hashCode()
}

/**
 * [EVENT] = avviso di sistema nella chat di un gruppo ("Ivan ha cambiato la foto del gruppo"):
 * creato da ogni telefono per conto suo, mai inviato, sincronizzato o inoltrato. Vedi [GroupEvent].
 */
enum class MessageKind { TEXT, FILE, EVENT }

/** Contenuto di un avviso di sistema del gruppo (JSON nel corpo del messaggio). */
class GroupEvent(val type: String, val actor: String, val extra: String) {
    /** L'ho fatto io (nome vuoto). */
    val byMe get() = actor.isEmpty()

    companion object {
        const val PHOTO = "photo"
        const val PHOTO_REMOVED = "photo_off"
        const val NAME = "name"
        const val JOINED = "join"
        const val LEFT = "leave"
        // x = nome del membro tolto; a vuoto = l'ho tolto io, "?" = non si sa chi, altrimenti l'admin.
        const val REMOVED = "removed"
        // Un admin mi ha tolto dal gruppo (a = il suo nome, "?" = non si sa).
        const val REMOVED_YOU = "removed_you"
        // x = nome del membro diventato amministratore (a vuoto = l'ho nominato io).
        const val ADMIN = "admin"
        // Sono diventato io amministratore.
        const val ADMIN_YOU = "admin_you"
        // x = nome della persona che ho invitato (solo sul telefono di chi invita).
        const val INVITED = "invited"
        // Chiamate 1:1 (anche nelle chat singole): x = durata ("2:31").
        const val CALL_DONE = "call"
        const val CALL_OUT_NO_ANSWER = "call_noanswer"
        const val CALL_MISSED = "call_missed"
        // Messaggi eliminati (anche nelle chat singole), al posto del messaggio:
        // x = quanti messaggi a tempo ricevuti sono spariti;
        const val TIMER_DELETED = "timer_del"
        // eliminato "per tutti" dal suo autore (a = nome dell'autore, vuoto = io).
        const val DELETED = "deleted"
        // Chat sicura creata dalla chat Veloce (a = chi l'ha creata, vuoto = io).
        const val SECURE_TWIN = "secure_twin"

        fun encode(type: String, actor: String?, extra: String?): String =
            org.json.JSONObject().put("t", type).put("a", actor.orEmpty()).put("x", extra.orEmpty()).toString()

        fun parse(body: String): GroupEvent? = runCatching {
            val j = org.json.JSONObject(body)
            GroupEvent(j.getString("t"), j.optString("a"), j.optString("x"))
        }.getOrNull()
    }
}

enum class MessageState {
    /** In uscita: in coda sul dispositivo, in attesa che il contatto sia raggiungibile. */
    QUEUED,

    /** In uscita: trasmesso al telefono del contatto. */
    SENT,

    /** In uscita: il contatto ha confermato la ricezione (ma non l'ha ancora letto). */
    DELIVERED,

    /** In uscita: il contatto ha aperto la chat e visto il messaggio. */
    READ,

    /** In arrivo: file annunciato ma non scaricato (download automatico disattivato). */
    OFFERED,

    /** In arrivo: download richiesto, in attesa che il mittente sia raggiungibile. */
    REQUESTED,

    /** In arrivo: non scaricato per mancanza di spazio sul telefono (si riprova solo a mano). */
    NO_SPACE,

    /** In arrivo: file in fase di ricezione. */
    RECEIVING,

    /** In arrivo: da un contatto per cui non è attiva la ricezione automatica. */
    PENDING_APPROVAL,
    RECEIVED,
    REJECTED,
}

data class Message(
    val id: Long,
    val uuid: String,
    val contactId: Long,
    val outgoing: Boolean,
    val kind: MessageKind,
    /** Testo del messaggio, oppure nome del file. */
    val body: String,
    val fileMime: String?,
    val fileSize: Long,
    val transferred: Long,
    val timestamp: Long,
    val state: MessageState,
    /** La mia reazione (emoji) a questo messaggio, null = nessuna. */
    val myReaction: String? = null,
    /** La reazione del contatto, null = nessuna. */
    val theirReaction: String? = null,
    /** Ultima modifica del testo (null = mai modificato). */
    val editedAt: Long? = null,
    /** Versioni precedenti del testo, dalla più vecchia: resta traccia su entrambi i telefoni. */
    val editHistory: List<EditedVersion> = emptyList(),
    /** Gruppi: chi l'ha scritto (contatto locale del membro) e il nome mostrato. null = 1:1 o mio. */
    val senderId: Long? = null,
    val senderName: String? = null,
    /** Gruppi: reazioni di tutti i membri già riassunte (es. "👍 2  ❤️"), null = nessuna. */
    val groupReactions: String? = null,
    /** Gruppi, messaggi miei: a quanti membri è stato consegnato, su quanti. */
    val groupDelivered: Int = 0,
    val groupTotal: Int = 0,
    /** Risposta: id del messaggio citato (null = non è una risposta). */
    val replyTo: String? = null,
    /** Il messaggio citato, se è ancora in questa chat (null = eliminato o mai ricevuto). */
    val quoted: Message? = null,
    /** In arrivo e non ancora visto (per la linea "messaggi non letti" riaprendo la chat). */
    val unread: Boolean = false,
    /** Messaggio a tempo: durata e quando sparirà (null = resta). */
    val expireMs: Long? = null,
    val expiresAt: Long? = null,
    /**
     * "Visualizza una volta": 0 = no, 1 = da aprire, 2 = rimosso dalla chat (aperto da me, oppure
     * mio e scaduto), 3 = mio e aperto da chi l'ha ricevuto (rimosso dalla chat).
     */
    val viewOnce: Int = 0,
    /** Messaggio importante (⭐), solo su questo telefono. */
    val starred: Boolean = false,
    /** File ricevuto in scaricamento automatico, non ancora arrivato: non si mostra e non si notifica. */
    val hidden: Boolean = false,
    /** Gruppi: sondaggio con i voti di tutti (null = non è un sondaggio). */
    val poll: PollView? = null,
    /** Didascalia di una foto, un video o un file (null = nessuna). */
    val caption: String? = null,
    /**
     * Messaggio a tempo con più foto/video inviati insieme: stesso id per tutti. Si mostrano
     * raggruppati e condividono un solo timer (parte alla lettura del primo).
     */
    val timedGroup: String? = null,
) {
    val isReply get() = replyTo != null
    val isViewOnce get() = viewOnce != 0

    val isEdited get() = editedAt != null
    val isImage get() = kind == MessageKind.FILE && fileMime?.startsWith("image/") == true
    val isGif get() = isImage && fileMime == "image/gif"
    /** GIF o WebP (gli sticker della tastiera sono spesso WebP animate): mostrate animate. */
    val isAnimatable get() = isGif || (isImage && fileMime == "image/webp")
    val isVideo get() = kind == MessageKind.FILE && fileMime?.startsWith("video/") == true
    val isAudio get() = kind == MessageKind.FILE && fileMime?.startsWith("audio/") == true

    /** Chiave dell'allegato nell'archivio cifrato (vedi [storageKey]). */
    val storageKey get() = storageKey(uuid, contactId, outgoing)
}

/** Stato della mia partecipazione a un gruppo. */
enum class GroupState {
    ACTIVE,

    /** Sono uscito io: la chat resta (sola lettura) finché non la elimino. */
    LEFT,

    /** Un amministratore mi ha rimosso. */
    REMOVED,
}

/** Un membro di un gruppo, come appare nella lista ricevuta dagli amministratori. */
class GroupMember(
    /** Chiave X25519 (identità Invisibile) del membro: lo identifica nel gruppo. */
    val key: ByteArray,
    val onionKey: ByteArray,
    /** Nome scelto dal membro stesso (quello che vedono tutti). */
    val rosterName: String,
    /** Nome mostrato a me: quello della mia rubrica se è un mio contatto, altrimenti [rosterName]. */
    val name: String,
    val admin: Boolean,
    val joinedAt: Long,
    /** Contatto locale usato per collegarsi a lui (null = sono io). */
    val contactId: Long?,
    val isMe: Boolean,
    /** È anche un mio contatto (non solo un membro del gruppo). */
    val isContact: Boolean,
    val blocked: Boolean = false,
    /** Chiave Ed25519 con cui firma i suoi messaggi (null = gruppo creato prima della catena). */
    val signKey: ByteArray? = null,
    /** Gli ho chiesto di aggiungerci ai contatti e non ha ancora risposto. */
    val contactRequested: Boolean = false,
)

/** Un membro di un mio gruppo chiede di aggiungerci ai contatti. */
class PeerRequest(val contactId: Long, val name: String, val groupName: String?, val receivedAt: Long)

class GroupInfo(
    val contactId: Long,
    val gid: ByteArray,
    val name: String,
    val epoch: Long,
    val state: GroupState,
    val members: List<GroupMember>,
    /** Contatti invitati che non hanno ancora accettato. */
    val pending: List<Contact>,
) {
    val isActive get() = state == GroupState.ACTIVE
    val iAmAdmin get() = isActive && members.any { it.isMe && it.admin }
    val freeSlots get() = MAX_GROUP_MEMBERS - members.size - pending.size
}

/** Invito a un gruppo ricevuto da un mio contatto. */
class GroupInvite(
    val id: Long,
    val gid: ByteArray,
    val fromId: Long,
    val fromName: String,
    val groupName: String,
    val memberCount: Int,
    val receivedAt: Long,
    /** Ho accettato: aspetto che chi mi ha invitato mi aggiunga. */
    val accepted: Boolean,
)

/** Persone in un gruppo, me compreso. */
const val MAX_GROUP_MEMBERS = 20

/** Sondaggio con i voti: per ogni opzione chi l'ha scelta (nomi come li vedo io) e le mie scelte. */
class PollView(val poll: Polls.Poll, val voters: List<List<String>>, val mine: Set<Int>, val totalVoters: Int)

/** Durate dei messaggi a tempo proposte (come nelle altre app). */
val DISAPPEAR_OPTIONS = listOf(
    60L * 1000,                 // 1 minuto (dalla lettura: messaggi "da leggere e sparire")
    5L * 60 * 1000,             // 5 minuti
    60L * 60 * 1000,            // 1 ora
    24L * 60 * 60 * 1000,       // 1 giorno
    7L * 24 * 60 * 60 * 1000,   // 1 settimana
    28L * 24 * 60 * 60 * 1000,  // 4 settimane
)

/** Limiti accettati per una durata ricevuta da un altro telefono. */
const val MIN_DISAPPEAR_MS = 60_000L
const val MAX_DISAPPEAR_MS = 366L * 24 * 60 * 60 * 1000

/** Un'informazione personale su un contatto (es. "Compleanno" → "12 maggio"). */
data class ContactField(val label: String, val value: String)

/** Un testo sostituito da una modifica: com'era e fino a quando è rimasto così. */
data class EditedVersion(val text: String, val replacedAt: Long)

/**
 * Chiave locale di un allegato. Per i file in arrivo include l'id del contatto: un contatto non
 * può mai sovrascrivere i file di un altro contatto o i nostri, anche conoscendone l'id.
 */
fun storageKey(uuid: String, contactId: Long, outgoing: Boolean) =
    if (outgoing) uuid else "in${contactId}_$uuid"

data class ChatSummary(
    val contact: Contact,
    val lastMessage: Message?,
    val pendingCount: Int,
    /** Messaggi ricevuti non ancora visti (badge verde nella lista chat). */
    val unreadCount: Int,
    /** Momento del messaggio in uscita più vecchio ancora in coda (null = nessuno). */
    val oldestQueuedAt: Long?,
) {
    val delivery get() = deliveryProblem(contact, oldestQueuedAt)
}

/** Categorie di allegati per la gestione dello spazio. */
enum class MediaCategory(@androidx.annotation.StringRes val label: Int) {
    PHOTO(com.example.tuio.R.string.media_photos),
    VIDEO(com.example.tuio.R.string.media_videos),
    VOICE(com.example.tuio.R.string.media_voice),
    FILE(com.example.tuio.R.string.media_files);

    companion object {
        fun of(mime: String?): MediaCategory = when {
            mime?.startsWith("image/") == true -> PHOTO
            mime?.startsWith("video/") == true -> VIDEO
            mime?.startsWith("audio/") == true -> VOICE
            else -> FILE
        }
    }
}

/** Spazio occupato dagli allegati di una chat, per categoria. */
/** [name] = null se il contatto è stato eliminato. */
class ChatStorage(val contactId: Long, val name: String?, val bytes: Map<MediaCategory, Long>) {
    val total get() = bytes.values.sum()
}

class StorageStats(
    val mediaBytes: Long,
    val databaseBytes: Long,
    val freeBytes: Long,
    val totalBytes: Long,
    val perCategory: Map<MediaCategory, Long>,
    val perChat: List<ChatStorage>,
)

/** Problemi di consegna verso un contatto, mostrati in chat e nella lista. */
enum class DeliveryProblem {
    /** Il suo telefono è raggiungibile ma rifiuta la connessione: probabilmente ci ha eliminato. */
    REFUSED,

    /** Messaggi in coda da oltre [UNREACHABLE_AFTER_MS] senza alcun collegamento. */
    UNREACHABLE,
}

const val UNREACHABLE_AFTER_MS = 48L * 60 * 60 * 1000

/** Validità di un invito a distanza (vedi TuIoRepository.INVITE_VALIDITY_HOURS). */
const val INVITE_VALIDITY_MS = 48L * 60 * 60 * 1000

fun deliveryProblem(contact: Contact, oldestQueuedAt: Long?, now: Long = System.currentTimeMillis()): DeliveryProblem? = when {
    // Gruppi: un membro offline non rende "irraggiungibile" tutto il gruppo. Cassaforte: i messaggi
    // restano solo su questo telefono, non c'è nessuno a cui consegnarli.
    oldestQueuedAt == null || contact.blocked || contact.isGroup || contact.isVault -> null
    contact.refusedAt != null -> DeliveryProblem.REFUSED
    now - oldestQueuedAt > UNREACHABLE_AFTER_MS &&
        (contact.lastSeen == null || contact.lastSeen < oldestQueuedAt) -> DeliveryProblem.UNREACHABLE
    else -> null
}
