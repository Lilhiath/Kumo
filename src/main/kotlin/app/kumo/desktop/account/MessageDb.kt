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
        private const val VERSION = 4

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
