package com.example.tuio.net

import android.util.Log
import com.example.tuio.crypto.IdentityManager
import com.example.tuio.crypto.Noise
import com.example.tuio.crypto.Onion
import com.example.tuio.crypto.SecureChannel
import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.DeviceEvent
import com.example.tuio.data.LinkedDevice
import com.example.tuio.data.LinkedDeviceStore
import com.example.tuio.link.LinkProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Computers linked to this phone (see [LinkProtocol]): pairing from the scanned QR, and the
 * sessions the computers open towards the phone's HIDDEN onion. Every access is logged, and while
 * a computer is connected the app shows it.
 */
class DeviceLinks(
    private val context: android.content.Context,
    private val store: LinkedDeviceStore,
    private val identity: IdentityManager,
    private val tor: TorRuntime,
    private val repo: com.example.tuio.data.TuIoRepository,
    private val attachments: com.example.tuio.data.AttachmentStore,
    /** Empty Kumo of the anti-coercion PIN on screen: computers see no chats either. */
    private val decoy: StateFlow<Boolean>,
    private val readReceipts: () -> Boolean,
    /** Contacts connected to this phone right now ("online" for the computer). */
    private val online: () -> StateFlow<Set<Long>>,
    /** Closes a contact's session (blocked from a computer, as on the phone). */
    private val disconnect: (Long) -> Unit = {},
    /** The phone's auto-download settings, for files accepted from a computer. */
    private val autoDownload: (String?) -> Boolean = { false },
    /** "Delete chat" from a computer, as on the phone. */
    private val deleteChat: (Long) -> Unit = {},
) {
    private val sessions = ConcurrentHashMap<Long, SecureChannel>()
    private val servers = ConcurrentHashMap<SecureChannel, LinkedChatServer>()
    private val _connected = MutableStateFlow<Set<Long>>(emptySet())
    /** Ids of the computers connected right now. */
    val connected: StateFlow<Set<Long>> = _connected.asStateFlow()
    val devices get() = store.devices
    val log get() = store.log

    fun load() = store.load()

    /**
     * Links the computer that shows [qr]: dials its temporary onion and introduces this phone.
     * Returns the computer's name.
     */
    suspend fun pair(qr: LinkProtocol.Qr): String = withContext(Dispatchers.IO) {
        val socks = tor.socksPort ?: throw IOException("Tor non pronto")
        socksConnect(socks, Onion.address(qr.onionKey), TorRuntime.VIRTUAL_PORT, PAIR_TIMEOUT).use { socket ->
            val hello = LinkProtocol.encode(
                mapOf(
                    "t" to LinkProtocol.T_PAIR,
                    "secret" to LinkProtocol.b64(qr.secret),
                    "name" to identity.displayName,
                    "onion" to LinkProtocol.b64(identity.onionPublicKey(ConnectionMode.HIDDEN)),
                )
            )
            val result = Noise.initiate(socket, identity.identity(ConnectionMode.HIDDEN), qr.deviceKey, hello, postQuantum = true)
            val reply = LinkProtocol.decode(result.remotePayload)
            if (reply["t"] != LinkProtocol.T_PAIRED) throw IOException("Risposta di collegamento non valida")
            val name = clean(reply["name"]) ?: "Computer"
            store.add(qr.deviceKey, name, clean(reply["platform"]))
            result.channel.send(LinkProtocol.encode(mapOf("t" to LinkProtocol.T_PAIR_OK)))
            name
        }
    }

    /** A message notification on the phone: also shown on the connected computers (see [Notifier.linked]). */
    fun notifyComputers(chatId: Long, title: String, text: String) {
        servers.values.forEach { it.notify(chatId, title, text) }
    }

    fun isLinked(remoteStatic: ByteArray) = store.find(remoteStatic) != null

    /** Handshake from a computer: the linked device and the reply payload, or null if unknown. */
    fun authorize(remoteStatic: ByteArray, payload: ByteArray): Pair<LinkedDevice, ByteArray>? {
        val device = store.find(remoteStatic) ?: return null
        if (LinkProtocol.decode(payload)["t"] != LinkProtocol.T_DEVICE) return null
        return device to LinkProtocol.encode(mapOf(
            "t" to LinkProtocol.T_DEVICE_OK, "name" to identity.displayName, "caps" to LinkProtocol.CAPS.joinToString(","),
        ))
    }

    /** Session with a linked computer: lasts until it disconnects, stops answering or is removed. */
    fun serve(device: LinkedDevice, socket: Socket, channel: SecureChannel) {
        socket.soTimeout = SESSION_TIMEOUT
        sessions.put(device.id, channel)?.close() // a reconnection replaces the old session
        _connected.value = sessions.keys.toSet()
        store.record(device, DeviceEvent.CONNECTED)
        Log.i(TAG, "Computer collegato connesso")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val chats = LinkedChatServer(context, repo, attachments, decoy, readReceipts, online(), channel, scope, disconnect, autoDownload, deleteChat)
        servers[channel] = chats
        try {
            while (true) {
                val msg = LinkProtocol.decode(channel.receive())
                when (msg["t"]) {
                    LinkProtocol.T_PING -> channel.send(LinkProtocol.encode(mapOf("t" to LinkProtocol.T_PONG)))
                    else -> chats.handle(msg)
                }
            }
        } catch (_: Exception) {
            // Closed by the computer, timeout or removal: the session simply ends.
        } finally {
            servers.remove(channel)
            chats.close()
            scope.cancel()
            channel.close()
            if (sessions.remove(device.id, channel)) {
                _connected.value = sessions.keys.toSet()
                // Not logged if the device was just removed (REMOVED is the last entry then).
                if (store.devices.value.any { it.id == device.id }) store.record(device, DeviceEvent.DISCONNECTED)
            }
            Log.i(TAG, "Computer collegato disconnesso")
        }
    }

    /** Unlinks a computer: it is disconnected right away and can no longer connect. */
    suspend fun remove(id: Long) = withContext(Dispatchers.IO) {
        store.remove(id)
        sessions.remove(id)?.close()
        _connected.value = sessions.keys.toSet()
    }

    suspend fun clearLog() = withContext(Dispatchers.IO) { store.clearLog() }

    private fun clean(s: String?): String? =
        s?.filter { !it.isISOControl() }?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() }

    private companion object {
        const val TAG = "DeviceLinks"
        const val PAIR_TIMEOUT = 90_000
        /** The computer pings every minute: no news for this long means it is gone. */
        const val SESSION_TIMEOUT = 150_000
        const val MAX_NAME = 40
    }
}
