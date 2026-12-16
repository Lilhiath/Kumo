package com.example.tuio.data

import android.content.ContentValues
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A computer linked to this phone (Kumo desktop). */
class LinkedDevice(
    val id: Long,
    val publicKey: ByteArray,
    val name: String,
    val platform: String?,
    val pairedAt: Long,
    val lastSeen: Long?,
)

/** One line of the access log. */
data class DeviceLogEntry(val id: Long, val deviceId: Long?, val deviceName: String, val event: DeviceEvent, val at: Long)

enum class DeviceEvent { PAIRED, CONNECTED, DISCONNECTED, REMOVED }

/**
 * Linked computers and their access log, in the encrypted database (never in backups: a restored
 * phone must be linked again). Few rows: lists are kept in memory and published as flows.
 * NB: SQLCipher stringifies update()/delete() arguments, so rows are always addressed by id,
 * never by the BLOB key.
 */
class LinkedDeviceStore(private val database: SecureDatabase) {
    private val db get() = database.db

    private val _devices = MutableStateFlow<List<LinkedDevice>>(emptyList())
    val devices: StateFlow<List<LinkedDevice>> = _devices.asStateFlow()

    private val _log = MutableStateFlow<List<DeviceLogEntry>>(emptyList())
    val log: StateFlow<List<DeviceLogEntry>> = _log.asStateFlow()

    @Volatile private var loaded = false

    @Synchronized
    fun load() {
        if (loaded) return
        reload()
        loaded = true
    }

    fun find(publicKey: ByteArray): LinkedDevice? {
        load()
        return _devices.value.firstOrNull { it.publicKey.contentEquals(publicKey) }
    }

    /** Adds (or renames, if already linked) a computer. Returns its id. */
    @Synchronized
    fun add(publicKey: ByteArray, name: String, platform: String?): Long {
        load()
        val now = System.currentTimeMillis()
        val existing = find(publicKey)
        val id = if (existing != null) {
            db.update("linked_devices", 0, ContentValues().apply { put("name", name); put("platform", platform) }, "id = ?", arrayOf(existing.id))
            existing.id
        } else {
            db.insert("linked_devices", 0, ContentValues().apply {
                put("public_key", publicKey); put("name", name); put("platform", platform); put("paired_at", now)
            })
        }
        logLocked(id, name, DeviceEvent.PAIRED, now)
        reload()
        return id
    }

    @Synchronized
    fun remove(id: Long) {
        load()
        val d = _devices.value.firstOrNull { it.id == id } ?: return
        db.delete("linked_devices", "id = ?", arrayOf(id))
        logLocked(id, d.name, DeviceEvent.REMOVED, System.currentTimeMillis())
        reload()
    }

    @Synchronized
    fun record(device: LinkedDevice, event: DeviceEvent) {
        val now = System.currentTimeMillis()
        if (event == DeviceEvent.CONNECTED || event == DeviceEvent.DISCONNECTED) {
            db.update("linked_devices", 0, ContentValues().apply { put("last_seen", now) }, "id = ?", arrayOf(device.id))
        }
        logLocked(device.id, device.name, event, now)
        reload()
    }

    @Synchronized
    fun clearLog() {
        db.delete("device_log", null, null)
        reload()
    }

    private fun logLocked(deviceId: Long?, name: String, event: DeviceEvent, at: Long) {
        db.insert("device_log", 0, ContentValues().apply {
            put("device_id", deviceId); put("device_name", name); put("event", event.name); put("at", at)
        })
        // Only the most recent entries are kept.
        db.execSQL("DELETE FROM device_log WHERE id NOT IN (SELECT id FROM device_log ORDER BY id DESC LIMIT $MAX_LOG)")
    }

    private fun reload() {
        _devices.value = db.query("SELECT id, public_key, name, platform, paired_at, last_seen FROM linked_devices ORDER BY paired_at").use { c ->
            buildList {
                while (c.moveToNext()) add(
                    LinkedDevice(
                        c.getLong(0), c.getBlob(1), c.getString(2), c.getString(3), c.getLong(4),
                        if (c.isNull(5)) null else c.getLong(5),
                    )
                )
            }
        }
        _log.value = db.query("SELECT id, device_id, device_name, event, at FROM device_log ORDER BY id DESC").use { c ->
            buildList {
                while (c.moveToNext()) {
                    val event = runCatching { DeviceEvent.valueOf(c.getString(3)) }.getOrNull() ?: continue
                    add(DeviceLogEntry(c.getLong(0), if (c.isNull(1)) null else c.getLong(1), c.getString(2), event, c.getLong(4)))
                }
            }
        }
    }

    companion object {
        const val MAX_LOG = 200
    }
}
