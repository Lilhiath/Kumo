package com.example.tuio.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.example.tuio.crypto.KeyVault
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.security.SecureRandom

/**
 * Local database, fully encrypted with SQLCipher (AES-256).
 *
 * The passphrase is random (256 bits), generated at first launch and stored only in encrypted
 * form in the [KeyVault], hence protected by the Android Keystore. Without this phone the database
 * file is unreadable.
 */
class SecureDatabase(private val context: Context, vault: KeyVault) {

    /** Space used by the encrypted database (texts, contacts), temporary files included. */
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
            // Deleted rows are overwritten with zeros, not just marked as free.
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
         * Version 20+ (appended, checking that the column doesn't exist yet: works whatever version
         * we start from and also on a freshly created database):
         * - when a message was sent, delivered and read (also per group member), for the "Info"
         *   dialog;
         * - group deliveries handed over to other members ("delegation") when the author cannot
         *   reach someone for a long time.
         */
        private fun ensureV20Columns(db: SupportSQLiteDatabase) {
            addColumn(db, "messages", "sent_at", "INTEGER")
            addColumn(db, "messages", "delivered_at", "INTEGER")
            addColumn(db, "messages", "read_at", "INTEGER")
            addColumn(db, "group_deliveries", "delivered_at", "INTEGER")
            addColumn(db, "group_deliveries", "read_at", "INTEGER")
            addColumn(db, "group_deliveries", "delegated_at", "INTEGER")
            addColumn(db, "group_deliveries", "helpers", "TEXT")
            // Version 21: profile photo shared by the contact (the version I have) and my photo to send them.
            addColumn(db, "contacts", "peer_photo_ts", "INTEGER NOT NULL DEFAULT 0")
            addColumn(db, "contacts", "profile_push", "INTEGER NOT NULL DEFAULT 0")
            // Version 22: secure chat created from a Fast chat (and vice versa), with the same person.
            addColumn(db, "contacts", "twin_id", "INTEGER")
            // Secure-chat offer received from the Fast contact, waiting for me to accept it.
            addColumn(db, "contacts", "twin_offer", "TEXT")
            // Version 24: caption of photos, videos and files (also disappearing messages with attachments).
            addColumn(db, "messages", "caption", "TEXT")
        // Version 25: several photos/videos sent together as a disappearing message share a single timer.
        addColumn(db, "messages", "timed_group", "TEXT")
        // Only rows with a group (few): the shared timer doesn't scan the whole table.
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_timed_group ON messages(contact_id, timed_group) WHERE timed_group IS NOT NULL")
            // Version 26: text left in the input field of a chat (draft), chats hidden behind a PIN,
            // messages scheduled for later (sent by this phone at that time; null = normal message).
            addColumn(db, "contacts", "draft", "TEXT")
            addColumn(db, "contacts", "hidden_chat", "INTEGER NOT NULL DEFAULT 0")
            addColumn(db, "messages", "scheduled_at", "INTEGER")
            // Waveform of voice notes (see Waveform), drawn in the bubble.
            addColumn(db, "messages", "waveform", "TEXT")
        // Voice note transcribed on this phone (local only).
        addColumn(db, "messages", "transcript", "TEXT")
            // Version 29: the contact's Kumo supports the hybrid post-quantum handshake (sticky).
            addColumn(db, "contacts", "pq", "INTEGER NOT NULL DEFAULT 0")
            // Version 30: computers linked to this phone (Kumo desktop) and the log of their accesses.
            // The log has no foreign key: it outlives the removed device.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS linked_devices (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "public_key BLOB NOT NULL UNIQUE, name TEXT NOT NULL, platform TEXT, " +
                    "paired_at INTEGER NOT NULL, last_seen INTEGER)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS device_log (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "device_id INTEGER, device_name TEXT NOT NULL, event TEXT NOT NULL, at INTEGER NOT NULL)"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_scheduled ON messages(scheduled_at) WHERE scheduled_at IS NOT NULL")
            // "Delete for everyone" received before the message (groups): applies only if the message,
            // when it arrives, really belongs to whoever asked to delete it.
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
         * Groups. The group's "chat" is a contacts row (status GROUP); here are the group id shared
         * among members, the member list, per-member deliveries, the queue of control messages
         * (invites, roster, leaves) and received invites.
         * NB: "groups" is an SQLite keyword, hence "chat_groups".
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
         * Tree / node fan-out: other members' messages I must pass on to someone (I am a branch of
         * the tree or a node). Removed when the recipient confirms (and I tell the author).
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

        /** "Let's add each other as contacts" requests between group members (incoming or sent by me). */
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
         * Local only: "this group identity is my contact X". Known for sure only for people I invited
         * (they accepted over the 1:1 channel) and for whoever invited me.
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
         * Version 16: poll votes in groups (who voted for what, visible to all members) and
         * "tombstones" of deleted group messages (timed or manual): syncing with other members
         * doesn't bring them back.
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

        /** Legacy table (invites read from SMS, feature removed): kept for compatibility. */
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
                // Calls can be disabled per contact.
                db.execSQL("ALTER TABLE contacts ADD COLUMN calls_disabled INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion < 2) {
                // First development version (never shipped): recreate the schema.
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
                // Detection of contacts that refuse the connection (they deleted us).
                db.execSQL("ALTER TABLE contacts ADD COLUMN refused_at INTEGER")
            }
            if (oldVersion < 4) {
                // Read receipts. Messages received before the update don't generate backlogged
                // receipts (seen = 2: "already handled").
                db.execSQL("ALTER TABLE messages ADD COLUMN seen INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE messages SET seen = 2 WHERE outgoing = 0")
            }
            if (oldVersion < 6) {
                // Blocked users and archived chats.
                db.execSQL("ALTER TABLE contacts ADD COLUMN blocked INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE contacts ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion in 2..17) {
                // Files being auto-downloaded: hidden (and not notified) until they are really on
                // the phone.
                db.execSQL("ALTER TABLE messages ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion < 7) {
                // Emoji reactions: mine, the contact's, and whether mine still needs to be sent.
                db.execSQL("ALTER TABLE messages ADD COLUMN my_reaction TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN their_reaction TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN reaction_sync INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion in 11..16) {
                // Group name and photo set by the admins: when they were last changed.
                db.execSQL("ALTER TABLE chat_groups ADD COLUMN name_ts INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE chat_groups ADD COLUMN photo_ts INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion in 2..15) {
                // Disappearing, "view once" and starred messages; muted chats and pinned message.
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
                // Tree fan-out and nodes: when to send and with which role; relay queue.
                db.execSQL("ALTER TABLE group_deliveries ADD COLUMN not_before INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE group_deliveries ADD COLUMN role INTEGER NOT NULL DEFAULT 0")
                createGroupRelays(db)
            }
            if (oldVersion in 11..13) {
                // Groups: message chain (counter + author signature) and signing keys.
                db.execSQL("ALTER TABLE group_members ADD COLUMN sign_key BLOB")
                createPeerRequests(db)
            }
            if (oldVersion < 14) {
                db.execSQL("ALTER TABLE messages ADD COLUMN lamport INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN g_meta TEXT")
            }
            if (oldVersion < 13) {
                // Replies: id of the message being replied to (quoted above the reply).
                db.execSQL("ALTER TABLE messages ADD COLUMN reply_to TEXT")
            }
            if (oldVersion == 11) createGroupLinks(db)
            if (oldVersion < 11) {
                // Groups: sender of group messages and the group tables.
                db.execSQL("ALTER TABLE messages ADD COLUMN sender_id INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN sender_name TEXT")
                createGroupTables(db)
            }
            if (oldVersion < 10) {
                // Contact photo chosen by me (local encrypted file) and personal info (JSON):
                // they stay on this phone only and are never sent to the contact.
                db.execSQL("ALTER TABLE contacts ADD COLUMN avatar_key TEXT")
                db.execSQL("ALTER TABLE contacts ADD COLUMN extra_info TEXT")
            }
            if (oldVersion < 9) {
                // Chats pinned at the top of the list (at most 4): when they were pinned.
                db.execSQL("ALTER TABLE contacts ADD COLUMN pinned_at INTEGER")
            }
            if (oldVersion < 8) {
                // Edited messages: when, previous versions (JSON) and whether the edit needs sending.
                db.execSQL("ALTER TABLE messages ADD COLUMN edited_at INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN edit_history TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN edit_sync INTEGER NOT NULL DEFAULT 0")
            }
            // Last: at this point all tables exist.
            ensureV20Columns(db)
        }
    }

    companion object {
        /** Schema version (backups are tied to this version too). */
        const val SCHEMA_VERSION = 30

        /** Oldest restorable backups: columns added later take their default value. */
        const val MIN_RESTORABLE_SCHEMA = 5
        private const val VERSION = SCHEMA_VERSION
        private const val DB_NAME = "tuio.db"
        private const val K_DB_PASS = "db.passphrase"
    }
}
