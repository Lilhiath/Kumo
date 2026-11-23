package com.example.tuio.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import com.example.tuio.R
import com.example.tuio.crypto.BackupCrypto
import com.example.tuio.ui.settings.AppLanguage
import com.example.tuio.crypto.KeyVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backup completo e cifrato: identità (chiavi private e indirizzi .onion), contatti, messaggi e
 * allegati, in un unico file protetto da password (vedi [BackupCrypto]).
 *
 * Contenuto (uno ZIP dentro lo stream cifrato):
 * - manifest.json  versione dello schema
 * - identity.json  segreti dell'identità (MAI la passphrase del database: è legata al telefono)
 * - <tabella>.jsonl  una riga JSON per record (contacts, messages, invites)
 * - files/<chiave>  allegati in chiaro (protetti dalla cifratura del backup)
 */
class BackupManager(
    private val context: Context,
    private val database: SecureDatabase,
    private val vault: KeyVault,
    private val attachments: AttachmentStore,
) {
    /** Errore con un messaggio già tradotto, da mostrare all'utente. */
    class BackupException(message: String) : IOException(message)

    private val db get() = database.db

    private fun str(id: Int): String = AppLanguage.localized(context).getString(id)
    private fun fail(id: Int): Nothing = throw BackupException(str(id))

    /**
     * Crea il backup cifrato in [target]. [progress] riceve messaggi da mostrare all'utente.
     * La password viene cancellata dalla memoria alla fine, anche in caso di errore.
     */
    suspend fun export(target: Uri, password: CharArray, progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        try {
            writeBackup(target, password, progress)
        } finally {
            password.fill(' ')
        }
    }

    private fun writeBackup(target: Uri, password: CharArray, progress: (String) -> Unit) {
        // "wt" = scrittura con troncamento: se il file esisteva, il contenuto vecchio sparisce del tutto.
        val out = context.contentResolver.openOutputStream(target, "wt") ?: fail(R.string.backup_err_write)
        progress(str(R.string.backup_progress_password))
        BackupCrypto.encrypt(out, password).use { encrypted ->
            ZipOutputStream(encrypted).use { zip ->
                zip.entry("manifest.json") {
                    JSONObject().put("app", APP_TAG).put("schema", SecureDatabase.SCHEMA_VERSION)
                        .put("created", System.currentTimeMillis()).toString().toByteArray()
                }
                progress(str(R.string.backup_progress_identity))
                zip.entry("identity.json") {
                    val json = JSONObject()
                    vault.entries(IDENTITY_PREFIX).forEach { (k, v) -> json.put(k, b64(v)) }
                    json.toString().toByteArray()
                }
                for (table in TABLES) {
                    progress(str(if (table == "messages") R.string.backup_progress_messages else R.string.backup_progress_contacts))
                    zip.putNextEntry(ZipEntry("$table.jsonl"))
                    db.query(exportQuery(table), emptyArray()).use { c ->
                        while (c.moveToNext()) {
                            zip.write(rowToJson(c).toString().toByteArray())
                            zip.write('\n'.code)
                        }
                    }
                    if (table == "msg_tombstones") {
                        // Messaggi effimeri dei gruppi rimasti fuori: dopo un ripristino la
                        // sincronizzazione con gli altri membri non deve riportarli indietro.
                        val now = System.currentTimeMillis()
                        db.query(
                            "SELECT contact_id, uuid FROM messages WHERE $EPHEMERAL AND contact_id IN (SELECT contact_id FROM chat_groups)",
                            emptyArray(),
                        ).use { c ->
                            while (c.moveToNext()) {
                                val row = JSONObject().put("contact_id", c.getLong(0)).put("uuid", c.getString(1)).put("created_at", now)
                                zip.write(row.toString().toByteArray())
                                zip.write('\n'.code)
                            }
                        }
                    }
                    zip.closeEntry()
                }
                progress(str(R.string.backup_progress_files))
                val keys = db.query("SELECT uuid, contact_id, outgoing FROM messages WHERE kind = 'FILE' AND NOT $EPHEMERAL", emptyArray())
                    .use { c -> buildList { while (c.moveToNext()) add(storageKey(c.getString(0), c.getLong(1), c.getLong(2) == 1L)) } } +
                    // Foto dei contatti scelte da me (anche loro cifrate nell'archivio).
                    db.query("SELECT avatar_key FROM contacts WHERE avatar_key IS NOT NULL", emptyArray())
                        .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                for (key in keys.filter(attachments::exists)) {
                    zip.putNextEntry(ZipEntry("files/$key"))
                    attachments.openInput(key).use { it.copyTo(zip, 256 * 1024) }
                    zip.closeEntry()
                }
            }
        }
    }

    /**
     * Ripristina un backup sostituendo TUTTI i dati attuali di questo telefono. Al termine l'app
     * va riavviata (le connessioni ripartono con l'identità ripristinata).
     */
    suspend fun restore(source: Uri, password: CharArray, progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        try {
            readBackup(source, password, progress)
        } finally {
            password.fill(' ')
        }
    }

    private fun readBackup(source: Uri, password: CharArray, progress: (String) -> Unit) {
        // 1) Verifica COMPLETA prima di toccare qualsiasi dato: password giusta, file integro e
        //    completo. Se qualcosa non va, i dati attuali restano intatti.
        progress(str(R.string.backup_progress_verify))
        val copy = password.copyOf()
        try {
            verify(source, copy)
        } finally {
            copy.fill(' ')
        }
        // 2) Ripristino vero e proprio.
        val input = context.contentResolver.openInputStream(source) ?: fail(R.string.backup_err_read)
        var identity: JSONObject? = null
        var sawManifest = false
        var started = false
        BackupCrypto.decrypt(input, password).use { decrypted ->
            ZipInputStream(decrypted).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    when {
                        name == "manifest.json" -> {
                            val m = JSONObject(String(zip.readBytes()))
                            if (m.optString("app") !in KNOWN_APP_TAGS) fail(R.string.backup_err_invalid)
                            if (!isRestorable(m.optInt("schema"))) fail(R.string.backup_err_version)
                            sawManifest = true
                        }
                        !sawManifest -> fail(R.string.backup_err_invalid)
                        name == "identity.json" -> identity = JSONObject(String(zip.readBytes()))
                        name.endsWith(".jsonl") && name.removeSuffix(".jsonl") in TABLES -> {
                            if (!started) {
                                // Da qui in poi i dati attuali vengono sostituiti.
                                progress(str(R.string.backup_progress_restore_messages))
                                wipeCurrentData()
                                started = true
                            }
                            importTable(name.removeSuffix(".jsonl"), zip)
                        }
                        name.startsWith("files/") -> {
                            val key = name.removePrefix("files/")
                            progress(str(R.string.backup_progress_restore_files))
                            attachments.openOutput(key).use { zip.copyTo(it, 256 * 1024) }
                        }
                    }
                    zip.closeEntry()
                }
            }
        }
        val id = identity ?: fail(R.string.backup_err_invalid)
        id.keys().forEach { k -> if (k.startsWith(IDENTITY_PREFIX)) vault.put(k, unb64(id.getString(k))) }
        // Trasferimenti interrotti al momento del backup: il file verrà chiesto di nuovo.
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.REQUESTED.name)
            put("transferred", 0)
        }, "state = ?", arrayOf(MessageState.RECEIVING.name))
    }

    /**
     * Cancella un file di backup (dopo un ripristino, o il backup precedente quando se ne crea uno
     * nuovo). Restituisce false se non è stato possibile (spostato, rinominato, permesso revocato).
     */
    suspend fun deleteBackupFile(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)
    }

    /** Mantiene l'accesso al file appena creato, per poterlo cancellare al backup successivo. */
    fun rememberAccess(uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    /** Decifra tutto il file senza scrivere nulla: ogni blocco viene autenticato. */
    private fun verify(source: Uri, password: CharArray) {
        val input = context.contentResolver.openInputStream(source) ?: fail(R.string.backup_err_read)
        var manifestOk = false
        var hasIdentity = false
        BackupCrypto.decrypt(input, password).use { decrypted ->
            ZipInputStream(decrypted).use { zip ->
                val sink = ByteArray(256 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    when (entry.name) {
                        "manifest.json" -> {
                            val m = JSONObject(String(zip.readBytes()))
                            if (m.optString("app") !in KNOWN_APP_TAGS) fail(R.string.backup_err_invalid)
                            if (!isRestorable(m.optInt("schema"))) fail(R.string.backup_err_version)
                            manifestOk = true
                        }
                        "identity.json" -> hasIdentity = JSONObject(String(zip.readBytes())).length() > 0
                        else -> while (zip.read(sink) >= 0) { /* solo verifica */ }
                    }
                    zip.closeEntry()
                }
            }
        }
        password.fill(' ')
        if (!manifestOk || !hasIdentity) fail(R.string.backup_err_invalid)
    }

    private fun wipeCurrentData() {
        GROUP_TABLES.forEach { db.execSQL("DELETE FROM $it") }
        db.execSQL("DELETE FROM messages")
        db.execSQL("DELETE FROM contacts")
        db.execSQL("DELETE FROM invites")
        attachments.wipeAll()
    }

    /** Backup della stessa versione o di una precedente compatibile (non di una futura). */
    private fun isRestorable(schema: Int) =
        schema in SecureDatabase.MIN_RESTORABLE_SCHEMA..SecureDatabase.SCHEMA_VERSION

    /**
     * Cosa esportare di una tabella. I messaggi effimeri ("visualizza una volta" e messaggi a tempo)
     * NON entrano mai nel backup, né i loro file: un backup dura per sempre, loro no. Fuori anche
     * le righe che dipendono da loro (reazioni, consegne, voti), così il ripristino resta coerente.
     */
    private fun exportQuery(table: String): String = when {
        table == "messages" -> "SELECT * FROM messages WHERE NOT $EPHEMERAL"
        "message_id" in columnsOf(table) -> "SELECT * FROM $table WHERE message_id NOT IN (SELECT id FROM messages WHERE $EPHEMERAL)"
        else -> "SELECT * FROM $table"
    }

    /** Colonne reali di una tabella: solo queste vengono lette dal backup. */
    private fun columnsOf(table: String): Set<String> =
        db.query("PRAGMA table_info($table)", emptyArray()).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) }
        }

    private fun importTable(table: String, zip: ZipInputStream) {
        require(table in TABLES)
        val reader = BufferedReader(InputStreamReader(zip))
        // I nomi delle colonne arrivano dal file: si accettano solo quelli esistenti, così un
        // backup alterato non può iniettare nulla nella query.
        val columns = columnsOf(table)
        db.beginTransaction()
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                db.insert(table, SQLiteDatabase.CONFLICT_REPLACE, jsonToValues(JSONObject(line), columns))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun ZipOutputStream.entry(name: String, bytes: () -> ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes())
        closeEntry()
    }

    /** Riga del database → JSON, conservando i tipi (i BLOB come {"b": base64}). */
    private fun rowToJson(c: Cursor): JSONObject = JSONObject().apply {
        for (i in 0 until c.columnCount) {
            val name = c.getColumnName(i)
            when (c.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> put(name, JSONObject.NULL)
                Cursor.FIELD_TYPE_INTEGER -> put(name, c.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> put(name, c.getDouble(i))
                Cursor.FIELD_TYPE_BLOB -> put(name, JSONObject().put("b", b64(c.getBlob(i))))
                else -> put(name, c.getString(i))
            }
        }
    }

    private fun jsonToValues(j: JSONObject, columns: Set<String>): ContentValues = ContentValues().apply {
        j.keys().forEach { k ->
            if (k !in columns) return@forEach
            when (val v = j.get(k)) {
                JSONObject.NULL -> putNull(k)
                is JSONObject -> put(k, unb64(v.getString("b")))
                is Int -> put(k, v.toLong())
                is Long -> put(k, v)
                is Double -> put(k, v)
                is Boolean -> put(k, if (v) 1L else 0L)
                else -> put(k, v.toString())
            }
        }
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private companion object {
        const val IDENTITY_PREFIX = "id."
        /** Messaggi effimeri, esclusi dal backup: "visualizza una volta" (anche già aperti) e a tempo. */
        const val EPHEMERAL = "(view_once != 0 OR expire_ms IS NOT NULL)"
        const val APP_TAG = "Kumo"
        /** Anche i backup creati quando l'app si chiamava ancora "Tu-Io" restano ripristinabili. */
        val KNOWN_APP_TAGS = setOf(APP_TAG, "Tu-Io")
        /** Tabelle dei gruppi (dalla versione 11 dello schema): dopo contatti e messaggi, a cui fanno riferimento. */
        val GROUP_TABLES = listOf(
            "chat_groups", "group_members", "group_deliveries", "group_outbox", "group_invites", "group_pending", "group_reactions", "group_links", "peer_requests", "group_relays",
            // Versione 16: voti dei sondaggi e id dei messaggi di gruppo eliminati.
            "poll_votes", "msg_tombstones",
        )
        val TABLES = listOf("contacts", "messages", "invites") + GROUP_TABLES
    }
}
