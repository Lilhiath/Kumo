package com.example.tuio.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.example.tuio.crypto.KeyVault
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.security.SecureRandom

/**
 * Database locale cifrato per intero con SQLCipher (AES-256).
 *
 * La passphrase è casuale (256 bit), generata al primo avvio e salvata solo in forma cifrata
 * nel [KeyVault], quindi protetta dall'Android Keystore. Senza questo telefono il file del
 * database è illeggibile.
 */
class SecureDatabase(private val context: Context, vault: KeyVault) {

    /** Spazio occupato dal database cifrato (testi, contatti), file temporanei inclusi. */
    fun sizeOnDisk(): Long {
        val main = context.getDatabasePath(DB_NAME)
        return listOf("", "-wal", "-shm", "-journal").sumOf { java.io.File(main.path + it).length() }
    }

    private val helper: SupportSQLiteOpenHelper

    init {
        System.loadLibrary("sqlcipher")
        val passphrase = vault.get(K_DB_PASS) ?: ByteArray(32).also {
            SecureRandom().nextBytes(it)
            vault.put(K_DB_PASS, it)
        }
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(DB_NAME)
            .callback(Schema)
            .build()
        helper = SupportOpenHelperFactory(passphrase).create(config)
    }

    val db: SupportSQLiteDatabase get() = helper.writableDatabase

    private object Schema : SupportSQLiteOpenHelper.Callback(VERSION) {
        override fun onConfigure(db: SupportSQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
            // Le righe cancellate vengono sovrascritte con zeri, non solo marcate come libere.
            db.query("PRAGMA secure_delete = ON").close()
        }

        override fun onCreate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE contacts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    phone TEXT,
                    public_key BLOB NOT NULL UNIQUE,
                    onion_key BLOB NOT NULL,
                    mode TEXT NOT NULL,
                    verification TEXT NOT NULL,
                    auto_accept INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    invite_token BLOB,
                    direct_endpoints TEXT,
                    last_seen INTEGER,
                    refused_at INTEGER,
                    blocked INTEGER NOT NULL DEFAULT 0,
                    archived INTEGER NOT NULL DEFAULT 0,
                    pinned_at INTEGER,
                    avatar_key TEXT,
                    extra_info TEXT,
                    disappear_ms INTEGER,
                    disappear_by TEXT,
                    muted_until INTEGER,
                    pinned_msg TEXT,
                    calls_disabled INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    uuid TEXT NOT NULL,
                    contact_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    outgoing INTEGER NOT NULL,
                    kind TEXT NOT NULL,
                    body TEXT NOT NULL,
                    file_mime TEXT,
                    file_size INTEGER NOT NULL DEFAULT 0,
                    file_sha256 BLOB,
                    transferred INTEGER NOT NULL DEFAULT 0,
                    timestamp INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    seen INTEGER NOT NULL DEFAULT 0,
                    my_reaction TEXT,
                    their_reaction TEXT,
                    reaction_sync INTEGER NOT NULL DEFAULT 0,
                    edited_at INTEGER,
                    edit_history TEXT,
                    edit_sync INTEGER NOT NULL DEFAULT 0,
                    sender_id INTEGER,
                    sender_name TEXT,
                    reply_to TEXT,
                    lamport INTEGER,
                    g_meta TEXT,
                    expire_ms INTEGER,
                    expires_at INTEGER,
                    view_once INTEGER NOT NULL DEFAULT 0,
                    starred INTEGER NOT NULL DEFAULT 0,
                    hidden INTEGER NOT NULL DEFAULT 0,
                    UNIQUE(contact_id, uuid)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_messages_contact ON messages(contact_id, timestamp)")
            createV16Tables(db)
            db.execSQL(
                """
                CREATE TABLE invites (
                    token BLOB PRIMARY KEY,
                    mode TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    used INTEGER NOT NULL DEFAULT 0,
                    label TEXT,
                    phone TEXT
                )
                """.trimIndent()
            )
            createRequestsTable(db)
            createGroupTables(db)
            ensureV20Columns(db)
        }

        /**
         * Versione 20 (aggiunte in coda, controllando che la colonna non ci sia già: funziona da
         * qualunque versione si parta e anche su un database appena creato):
         * - quando un messaggio è partito, è stato consegnato e letto (anche per ogni membro di un
         *   gruppo), per la finestra "Info";
         * - consegne di gruppo affidate ad altri membri ("delega") quando chi scrive non riesce a
         *   raggiungere qualcuno per molto tempo.
         */
        private fun ensureV20Columns(db: SupportSQLiteDatabase) {
            addColumn(db, "messages", "sent_at", "INTEGER")
            addColumn(db, "messages", "delivered_at", "INTEGER")
            addColumn(db, "messages", "read_at", "INTEGER")
            addColumn(db, "group_deliveries", "delivered_at", "INTEGER")
            addColumn(db, "group_deliveries", "read_at", "INTEGER")
            addColumn(db, "group_deliveries", "delegated_at", "INTEGER")
            addColumn(db, "group_deliveries", "helpers", "TEXT")
            // Versione 21: foto profilo condivisa dal contatto (versione che ho) e mia foto da mandargli.
            addColumn(db, "contacts", "peer_photo_ts", "INTEGER NOT NULL DEFAULT 0")
            addColumn(db, "contacts", "profile_push", "INTEGER NOT NULL DEFAULT 0")
            // Versione 22: chat sicura creata da una chat Veloce (e viceversa), con la stessa persona.
            addColumn(db, "contacts", "twin_id", "INTEGER")
            // Proposta di chat sicura ricevuta dal contatto Veloce, in attesa che io la accetti.
            addColumn(db, "contacts", "twin_offer", "TEXT")
            // Versione 24: didascalia di foto, video e file (anche dei messaggi a tempo con allegato).
            addColumn(db, "messages", "caption", "TEXT")
        // Versione 25: più foto/video inviati insieme come messaggio a tempo condividono un solo timer.
        addColumn(db, "messages", "timed_group", "TEXT")
        // Solo le righe con un gruppo (poche): il timer condiviso non scorre tutta la tabella.
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_timed_group ON messages(contact_id, timed_group) WHERE timed_group IS NOT NULL")
            // "Elimina per tutti" arrivato prima del messaggio (gruppi): vale solo se il messaggio,
            // quando arriva, è davvero di chi ha chiesto di eliminarlo.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS pending_deletes (chat_id INTEGER NOT NULL, uuid TEXT NOT NULL, " +
                    "sender_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(chat_id, uuid, sender_id))"
            )
        }

        private fun addColumn(db: SupportSQLiteDatabase, table: String, column: String, type: String) {
            val exists = db.query("PRAGMA table_info($table)").use { c ->
                val name = c.getColumnIndex("name")
                var found = false
                while (c.moveToNext()) if (c.getString(name) == column) found = true
                found
            }
            if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $column $type")
        }

        /**
         * Gruppi. La "chat" del gruppo è una riga di contacts (status GROUP); qui ci sono l'id del
         * gruppo condiviso tra i membri, la lista dei membri, le consegne per membro, la coda dei
         * messaggi di controllo (inviti, lista membri, uscite) e gli inviti ricevuti.
         * NB: "groups" è una parola chiave di SQLite, da qui "chat_groups".
         */
        private fun createGroupTables(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE chat_groups (
                    contact_id INTEGER PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE,
                    gid BLOB NOT NULL UNIQUE,
                    epoch INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    name_ts INTEGER NOT NULL DEFAULT 0,
                    photo_ts INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE group_members (
                    group_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    member_key BLOB NOT NULL,
                    onion_key BLOB NOT NULL,
                    name TEXT NOT NULL,
                    admin INTEGER NOT NULL DEFAULT 0,
                    joined_at INTEGER NOT NULL,
                    sign_key BLOB,
                    PRIMARY KEY(group_id, member_key)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE group_deliveries (
                    message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                    peer_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    state TEXT NOT NULL,
                    not_before INTEGER NOT NULL DEFAULT 0,
                    role INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(message_id, peer_id)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_group_deliveries_peer ON group_deliveries(peer_id, state)")
            createGroupRelays(db)
            db.execSQL(
                """
                CREATE TABLE group_outbox (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    peer_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    type INTEGER NOT NULL,
                    payload TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE group_invites (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    gid BLOB NOT NULL,
                    from_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    name TEXT NOT NULL,
                    members INTEGER NOT NULL DEFAULT 1,
                    received_at INTEGER NOT NULL,
                    accepted INTEGER NOT NULL DEFAULT 0,
                    UNIQUE(gid, from_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE group_pending (
                    group_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    contact_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY(group_id, contact_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE group_reactions (
                    message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                    peer_id INTEGER NOT NULL,
                    emoji TEXT NOT NULL,
                    PRIMARY KEY(message_id, peer_id)
                )
                """.trimIndent()
            )
            createGroupLinks(db)
            createPeerRequests(db)
        }

        /**
         * Diffusione ad albero / nodi: messaggi di altri membri che devo passare a qualcuno (sono un
         * ramo dell'albero o un nodo). Tolti quando il destinatario conferma (e lo dico all'autore).
         */
        private fun createGroupRelays(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS group_relays (
                    message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                    peer_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    state TEXT NOT NULL,
                    PRIMARY KEY(message_id, peer_id)
                )
                """.trimIndent()
            )
        }

        /** Richieste "aggiungiamoci ai contatti" tra membri di un gruppo (in arrivo o inviate da me). */
        private fun createPeerRequests(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS peer_requests (
                    contact_id INTEGER PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE,
                    outgoing INTEGER NOT NULL,
                    group_name TEXT,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        /**
         * Solo locale: "questa identità di gruppo è il mio contatto X". Si sa con certezza solo per
         * chi ho invitato io (ha accettato sul canale 1:1) e per chi mi ha invitato.
         */
        private fun createGroupLinks(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS group_links (
                    member_key BLOB PRIMARY KEY,
                    contact_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
        }

        /**
         * Versione 16: voti dei sondaggi nei gruppi (chi ha votato cosa, visibile a tutti i membri) e
         * "lapidi" dei messaggi di gruppo eliminati (a tempo o a mano): la sincronizzazione con gli
         * altri membri non li riporta indietro.
         */
        private fun createV16Tables(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS poll_votes (
                    message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                    voter_key BLOB NOT NULL,
                    options TEXT NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY(message_id, voter_key)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS msg_tombstones (
                    contact_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    uuid TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY(contact_id, uuid)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_expires ON messages(expires_at) WHERE expires_at IS NOT NULL")
        }

        /** Tabella storica (inviti letti dagli SMS, funzione rimossa): resta per compatibilità. */
        private fun createRequestsTable(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE contact_requests (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    payload TEXT NOT NULL UNIQUE,
                    phone TEXT,
                    name TEXT,
                    received_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 19) {
                // Chiamate disattivabili per singolo contatto.
                db.execSQL("ALTER TABLE contacts ADD COLUMN calls_disabled INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion < 2) {
                // Prima versione di sviluppo (mai distribuita): si ricrea lo schema.
                db.execSQL("DROP TABLE IF EXISTS messages")
                db.execSQL("DROP TABLE IF EXISTS contacts")
                db.execSQL("DROP TABLE IF EXISTS invites")
                onCreate(db)
                return
            }
            if (oldVersion < 3) {
                db.execSQL("ALTER TABLE invites ADD COLUMN label TEXT")
                db.execSQL("ALTER TABLE invites ADD COLUMN phone TEXT")
                createRequestsTable(db)
            }
            if (oldVersion in 2..4) {
                // Rilevamento dei contatti che rifiutano la connessione (ci hanno eliminato).
                db.execSQL("ALTER TABLE contacts ADD COLUMN refused_at INTEGER")
            }
            if (oldVersion < 4) {
                // Conferme di lettura. I messaggi già ricevuti prima dell'aggiornamento non generano
                // conferme arretrate (seen = 2: "già gestito").
                db.execSQL("ALTER TABLE messages ADD COLUMN seen INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE messages SET seen = 2 WHERE outgoing = 0")
            }
            if (oldVersion < 6) {
                // Utenti bloccati e chat archiviate.
                db.execSQL("ALTER TABLE contacts ADD COLUMN blocked INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE contacts ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion in 2..17) {
                // File ricevuti in scaricamento automatico: nascosti (e senza notifica) finché non
                // sono davvero sul telefono.
                db.execSQL("ALTER TABLE messages ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion < 7) {
                // Reazioni con emoji: la mia, quella del contatto e se la mia va ancora inviata.
                db.execSQL("ALTER TABLE messages ADD COLUMN my_reaction TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN their_reaction TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN reaction_sync INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion in 11..16) {
                // Nome e foto del gruppo decisi dagli admin: quando sono stati cambiati l'ultima volta.
                db.execSQL("ALTER TABLE chat_groups ADD COLUMN name_ts INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE chat_groups ADD COLUMN photo_ts INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion in 2..15) {
                // Messaggi a tempo, "visualizza una volta", importanti; chat silenziate e messaggio fissato.
                db.execSQL("ALTER TABLE contacts ADD COLUMN disappear_ms INTEGER")
                db.execSQL("ALTER TABLE contacts ADD COLUMN disappear_by TEXT")
                db.execSQL("ALTER TABLE contacts ADD COLUMN muted_until INTEGER")
                db.execSQL("ALTER TABLE contacts ADD COLUMN pinned_msg TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN expire_ms INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN expires_at INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN view_once INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN starred INTEGER NOT NULL DEFAULT 0")
                createV16Tables(db)
            }
            if (oldVersion in 11..14) {
                // Diffusione ad albero e nodi: quando inviare e con che ruolo; coda delle ritrasmissioni.
                db.execSQL("ALTER TABLE group_deliveries ADD COLUMN not_before INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE group_deliveries ADD COLUMN role INTEGER NOT NULL DEFAULT 0")
                createGroupRelays(db)
            }
            if (oldVersion in 11..13) {
                // Gruppi: catena dei messaggi (contatore + firma dell'autore) e chiavi di firma.
                db.execSQL("ALTER TABLE group_members ADD COLUMN sign_key BLOB")
                createPeerRequests(db)
            }
            if (oldVersion < 14) {
                db.execSQL("ALTER TABLE messages ADD COLUMN lamport INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN g_meta TEXT")
            }
            if (oldVersion < 13) {
                // Risposte: id del messaggio a cui si risponde (citato sopra la risposta).
                db.execSQL("ALTER TABLE messages ADD COLUMN reply_to TEXT")
            }
            if (oldVersion == 11) createGroupLinks(db)
            if (oldVersion < 11) {
                // Gruppi: mittente dei messaggi di gruppo e tabelle dei gruppi.
                db.execSQL("ALTER TABLE messages ADD COLUMN sender_id INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN sender_name TEXT")
                createGroupTables(db)
            }
            if (oldVersion < 10) {
                // Foto del contatto scelta da me (file cifrato locale) e info personali (JSON):
                // restano solo su questo telefono, non vengono mai inviate al contatto.
                db.execSQL("ALTER TABLE contacts ADD COLUMN avatar_key TEXT")
                db.execSQL("ALTER TABLE contacts ADD COLUMN extra_info TEXT")
            }
            if (oldVersion < 9) {
                // Chat fissate in cima alla lista (massimo 4): momento in cui sono state fissate.
                db.execSQL("ALTER TABLE contacts ADD COLUMN pinned_at INTEGER")
            }
            if (oldVersion < 8) {
                // Messaggi modificati: quando, le versioni precedenti (JSON) e se la modifica va inviata.
                db.execSQL("ALTER TABLE messages ADD COLUMN edited_at INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN edit_history TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN edit_sync INTEGER NOT NULL DEFAULT 0")
            }
            // Per ultima: a questo punto tutte le tabelle esistono.
            ensureV20Columns(db)
        }
    }

    companion object {
        /** Versione dello schema (anche i backup sono legati a questa versione). */
        const val SCHEMA_VERSION = 25

        /** Backup più vecchi ripristinabili: le colonne aggiunte dopo prendono il valore predefinito. */
        const val MIN_RESTORABLE_SCHEMA = 5
        private const val VERSION = SCHEMA_VERSION
        private const val DB_NAME = "tuio.db"
        private const val K_DB_PASS = "db.passphrase"
    }
}
