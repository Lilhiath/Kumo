package app.kumo.desktop.account

import app.kumo.desktop.SecretVault
import java.io.File
import java.security.SecureRandom
import java.sql.Connection

/**
 * Contacts and messages of the desktop account: SQLite encrypted with SQLCipher 4 (AES-256, HMAC
 * per page), as on the phone. Its random 256-bit key is sealed in the [SecretVault] (so it is
 * protected by the OS key store or the portable passphrase) and given to SQLCipher as a raw key.
 *
 * Temporary data stays in memory and deleted rows are overwritten: nothing readable ends up in
 * journal, temp or free pages.
 */
class MessageDb private constructor(private val conn: Connection) : AutoCloseable {

    val schemaVersion: Int get() = conn.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { it.next(); it.getInt(1) } }

    @Synchronized
    fun <T> tx(block: (Connection) -> T): T {
        conn.autoCommit = false
        try {
            return block(conn).also { conn.commit() }
        } catch (e: Throwable) {
            runCatching { conn.rollback() }
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    override fun close() = conn.close()

    companion object {
        const val FILE = "kumo.db"
        private const val KEY_FILE = "db.key"
        private const val VERSION = 12

        /** Opens (or creates) the account's database in [dir], with its key from [vault]. */
        fun open(dir: File, vault: SecretVault): MessageDb {
            val dbFile = File(dir, FILE)
            val key = vault.read(KEY_FILE) ?: run {
                // A database without its key can't be opened anyway: never pair a new key with old data.
                check(!dbFile.exists()) { "database key missing" }
                ByteArray(32).also { SecureRandom().nextBytes(it); vault.write(KEY_FILE, it) }
            }
            val conn = try {
                org.sqlite.mc.SQLiteMCSqlCipherConfig.getV4Defaults().withRawUnsaltedKey(key).build()
                    .createConnection("jdbc:sqlite:file:" + dbFile.absolutePath.replace('\\', '/'))
            } finally {
                key.fill(0)
            }
            conn.createStatement().use { s ->
                // Fails here (not later) if the key is wrong or the file is damaged.
                s.executeQuery("SELECT count(*) FROM sqlite_master").use { it.next() }
                s.execute("PRAGMA secure_delete = ON")
                s.execute("PRAGMA temp_store = MEMORY")
                s.execute("PRAGMA foreign_keys = ON")
            }
            SecretVault.ownerOnly(dbFile)
            return MessageDb(conn).also { it.migrate() }
        }
    }

    private fun migrate() {
        if (schemaVersion < 1) createV1()
        if (schemaVersion < 2) migrateV2()
        if (schemaVersion < 3) migrateV3()
        if (schemaVersion < 4) migrateV4()
        if (schemaVersion < 5) migrateV5()
        if (schemaVersion < 6) migrateV6()
        if (schemaVersion < 7) migrateV7()
        if (schemaVersion < 8) migrateV8()
        if (schemaVersion < 9) migrateV9()
        if (schemaVersion < 10) migrateV10()
        if (schemaVersion < 11) migrateV11()
        if (schemaVersion < 12) migrateV12()
    }

    /** Calls switched off for one contact (as the phone's calls_disabled): they hear "busy". */
    private fun migrateV12() = tx { c ->
        c.createStatement().use { s ->
            s.execute("ALTER TABLE contacts ADD COLUMN calls_off INTEGER NOT NULL DEFAULT 0")
            s.execute("PRAGMA user_version = 12")
        }
    }

    /**
     * Message features as on the phone: "view once" (1 = not opened yet, 2 = opened by me,
     * 3 = opened by them), my edits still to send, scheduled messages (state SCHEDULED until
     * scheduled_at), the chat's draft and its pinned message (pin_sync = mine still to send).
     */
    private fun migrateV11() = tx { c ->
        c.createStatement().use { s ->
            s.execute("ALTER TABLE messages ADD COLUMN view_once INTEGER NOT NULL DEFAULT 0")
            s.execute("ALTER TABLE messages ADD COLUMN edit_sync INTEGER NOT NULL DEFAULT 0")
            s.execute("ALTER TABLE messages ADD COLUMN scheduled_at INTEGER")
            s.execute("ALTER TABLE contacts ADD COLUMN draft TEXT")
            s.execute("ALTER TABLE contacts ADD COLUMN pinned_msg TEXT")
            s.execute("ALTER TABLE contacts ADD COLUMN pin_sync INTEGER NOT NULL DEFAULT 0")
            s.execute("PRAGMA user_version = 11")
        }
    }

    /** Hidden chats (shown only after the Kumo PIN), as on the phone. */
    private fun migrateV10() = tx { c ->
        c.createStatement().use { s ->
            s.execute("ALTER TABLE contacts ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0")
            s.execute("PRAGMA user_version = 10")
        }
    }

    /**
     * Chat organisation, local only as on the phone (never sent): archived chats (back in the list
     * when a message arrives), up to 4 pinned at the top, muted until a time (Long.MAX = always),
     * private notes about a contact, starred messages.
     */
    private fun migrateV9() = tx { c ->
        c.createStatement().use { s ->
            s.execute("ALTER TABLE contacts ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
            s.execute("ALTER TABLE contacts ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            s.execute("ALTER TABLE contacts ADD COLUMN muted_until INTEGER NOT NULL DEFAULT 0")
            s.execute("ALTER TABLE contacts ADD COLUMN notes TEXT")
            s.execute("ALTER TABLE messages ADD COLUMN starred INTEGER NOT NULL DEFAULT 0")
            s.execute("PRAGMA user_version = 9")
        }
    }

    /**
     * Step 4f-3B, same tables as the phone. poll_votes: one row per voter (options = indexes, "" =
     * vote removed). peer_requests: "let's add each other" between group members who are not
     * contacts (outgoing 0 = theirs, 1 = mine, 2 = theirs that I declined: kept a while so it can't
     * be repeated at will).
     */
    private fun migrateV8() = tx { c ->
        c.createStatement().use { s ->
            s.execute(
                "CREATE TABLE poll_votes (message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE, voter_key BLOB NOT NULL, " +
                    "options TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(message_id, voter_key))"
            )
            s.execute(
                "CREATE TABLE peer_requests (contact_id INTEGER PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE, " +
                    "outgoing INTEGER NOT NULL, group_name TEXT, created_at INTEGER NOT NULL)"
            )
            s.execute("PRAGMA user_version = 8")
        }
    }

    /**
     * Step 4f-3: groups created and managed here. group_pending = contacts I invited (as admin)
     * who have not answered: only they can join. The group photo uses contacts.photo/photo_ts of
     * the group row (photo_ts = the admin's version, 0 = never set).
     */
    private fun migrateV7() = tx { c ->
        c.createStatement().use { s ->
            s.execute(
                "CREATE TABLE group_pending (group_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE, " +
                    "contact_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE, created_at INTEGER NOT NULL, PRIMARY KEY(group_id, contact_id))"
            )
            s.execute("PRAGMA user_version = 7")
        }
    }

    /**
     * Step 4f-2: profile photos, wire-compatible with the phones (PROFILE frame). The contact's
     * photo is stored re-encoded by us (never the received bytes), with its version; profile_push
     * = my photo changed and this contact has not been told yet. My own photo is in settings.
     */
    private fun migrateV6() = tx { c ->
        c.createStatement().use { s ->
            s.execute("ALTER TABLE contacts ADD COLUMN photo BLOB")
            s.execute("ALTER TABLE contacts ADD COLUMN photo_ts INTEGER NOT NULL DEFAULT 0")
            s.execute("ALTER TABLE contacts ADD COLUMN profile_push INTEGER NOT NULL DEFAULT 0")
            s.execute("PRAGMA user_version = 6")
        }
    }

    /**
     * Step 4f: groups, wire-compatible with the phones (see peer/GroupStore). A group is a chat row in
     * contacts (kind GROUP, random unusable keys); members who are not my contacts are hidden rows
     * (kind GROUP_PEER) used only to connect for the group. Group messages carry the author
     * (sender_id/sender_name), the chain counter (lamport) and the author's signed metadata (g_meta).
     */
    private fun migrateV5() = tx { c ->
        c.createStatement().use { s ->
            s.execute("ALTER TABLE contacts ADD COLUMN kind TEXT NOT NULL DEFAULT 'CONTACT'")
            for (col in listOf("sender_id INTEGER", "sender_name TEXT", "lamport INTEGER", "g_meta TEXT")) {
                s.execute("ALTER TABLE messages ADD COLUMN $col")
            }
            s.execute(
                """
                CREATE TABLE chat_groups (
                    contact_id INTEGER PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE,
                    gid BLOB NOT NULL UNIQUE,
                    epoch INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    name_ts INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            s.execute(
                """
                CREATE TABLE group_members (
                    group_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    member_key BLOB NOT NULL,
                    onion_key BLOB NOT NULL,
                    name TEXT NOT NULL,
                    admin INTEGER NOT NULL,
                    joined_at INTEGER NOT NULL,
                    sign_key BLOB,
                    PRIMARY KEY (group_id, member_key)
                )
                """.trimIndent()
            )
            s.execute(
                """
                CREATE TABLE group_invites (
                    id INTEGER PRIMARY KEY,
                    gid BLOB NOT NULL,
                    from_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    name TEXT NOT NULL,
                    members INTEGER NOT NULL,
                    received_at INTEGER NOT NULL,
                    accepted INTEGER NOT NULL DEFAULT 0,
                    UNIQUE (gid, from_id)
                )
                """.trimIndent()
            )
            // My messages, one row per member to deliver them to.
            s.execute(
                """
                CREATE TABLE group_deliveries (
                    message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                    peer_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    state TEXT NOT NULL,
                    PRIMARY KEY (message_id, peer_id)
                )
                """.trimIndent()
            )
            // Others' messages I pass on (tree branch, delegation, sync).
            s.execute(
                """
                CREATE TABLE group_relays (
                    message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                    peer_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    state TEXT NOT NULL,
                    PRIMARY KEY (message_id, peer_id)
                )
                """.trimIndent()
            )
            // Control frames (join, leave, reactions, edits, read receipts...) waiting for a connection.
            s.execute(
                """
                CREATE TABLE group_outbox (
                    id INTEGER PRIMARY KEY,
                    peer_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    type INTEGER NOT NULL,
                    payload TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            s.execute(
                """
                CREATE TABLE group_reactions (
                    message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                    peer_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    emoji TEXT NOT NULL,
                    PRIMARY KEY (message_id, peer_id)
                )
                """.trimIndent()
            )
            s.execute("CREATE INDEX group_outbox_by_peer ON group_outbox(peer_id)")
            s.execute("CREATE INDEX group_deliveries_by_peer ON group_deliveries(peer_id, state)")
            s.execute("CREATE INDEX group_relays_by_peer ON group_relays(peer_id, state)")
            s.execute("PRAGMA user_version = 5")
        }
    }

    /**
     * Step 4e: replies (reply_to = quoted message id), reactions (one per side: mine and the
     * contact's; reaction_sync = mine still to send), read receipts (read_sent: 0 nothing to send,
     * 1 to send, 2 sent) and local settings (read receipts are opt-in).
     */
    private fun migrateV4() = tx { c ->
        c.createStatement().use { s ->
            for (col in listOf("reply_to TEXT", "my_reaction TEXT", "peer_reaction TEXT", "reaction_sync INTEGER NOT NULL DEFAULT 0", "read_sent INTEGER NOT NULL DEFAULT 0")) {
                s.execute("ALTER TABLE messages ADD COLUMN $col")
            }
            s.execute("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            s.execute("PRAGMA user_version = 4")
        }
    }

    /**
     * Step 4d: files. Name, MIME (inferred locally), size and SHA-256 as announced; file_ref and
     * file_key point to the encrypted copy in AttachmentStore (the key exists only here).
     * file_state: OFFERED (to download), REQUESTED, DONE, FAILED; READY for our own files.
     */
    private fun migrateV3() = tx { c ->
        c.createStatement().use { s ->
            for (col in listOf("file_name TEXT", "file_mime TEXT", "file_size INTEGER", "file_sha BLOB", "file_ref TEXT", "file_key BLOB", "file_state TEXT", "caption TEXT")) {
                s.execute("ALTER TABLE messages ADD COLUMN $col")
            }
            s.execute("PRAGMA user_version = 3")
        }
    }

    /** Step 4c: invites, contacts waiting for their first connection, disappearing messages. */
    private fun migrateV2() = tx { c ->
        c.createStatement().use { s ->
            // PENDING: added from their invite, not connected yet. ACTIVE: handshake done.
            s.execute("ALTER TABLE contacts ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE'")
            s.execute("ALTER TABLE contacts ADD COLUMN invite_token BLOB")
            s.execute("ALTER TABLE contacts ADD COLUMN blocked INTEGER NOT NULL DEFAULT 0")
            s.execute("ALTER TABLE messages ADD COLUMN expire_ms INTEGER")
            s.execute("ALTER TABLE messages ADD COLUMN expires_at INTEGER")
            s.execute("ALTER TABLE messages ADD COLUMN edited INTEGER NOT NULL DEFAULT 0")
            s.execute(
                """
                CREATE TABLE invites (
                    id INTEGER PRIMARY KEY,
                    token BLOB NOT NULL UNIQUE,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    used INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            // Deleted "for everyone" before arriving: must not appear later.
            s.execute(
                """
                CREATE TABLE tombstones (
                    contact_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                    uuid TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY (contact_id, uuid)
                )
                """.trimIndent()
            )
            s.execute("CREATE INDEX messages_by_state ON messages(state)")
            s.execute("PRAGMA user_version = 2")
        }
    }

    private fun createV1() {
        tx { c ->
            c.createStatement().use { s ->
                s.execute(
                    """
                    CREATE TABLE contacts (
                        id INTEGER PRIMARY KEY,
                        name TEXT NOT NULL,
                        noise_key BLOB NOT NULL UNIQUE,
                        onion_key BLOB NOT NULL,
                        verified TEXT NOT NULL DEFAULT 'NONE',
                        pq INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL,
                        last_seen INTEGER
                    )
                    """.trimIndent()
                )
                s.execute(
                    """
                    CREATE TABLE messages (
                        id INTEGER PRIMARY KEY,
                        uuid TEXT NOT NULL,
                        contact_id INTEGER NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                        outgoing INTEGER NOT NULL,
                        kind TEXT NOT NULL,
                        body TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        state TEXT NOT NULL,
                        UNIQUE (contact_id, uuid)
                    )
                    """.trimIndent()
                )
                s.execute("CREATE INDEX messages_by_chat ON messages(contact_id, timestamp)")
                s.execute("PRAGMA user_version = 1")
            }
        }
    }
}
