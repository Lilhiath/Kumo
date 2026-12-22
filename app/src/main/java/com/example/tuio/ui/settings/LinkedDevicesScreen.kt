package com.example.tuio.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.BuildConfig
import com.example.tuio.R
import com.example.tuio.data.DeviceEvent
import com.example.tuio.data.LinkedDevice
import com.example.tuio.link.LinkProtocol
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.TextSecondary
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Linked computers (Kumo desktop): released with the desktop app 0.1.0. The QR text field stays debug-only. */
internal val LINKED_DEVICES_ENABLED = true

/** A computer's QR opened from the camera (App Link), waiting for Linked computers to confirm it. */
internal object PendingPairing {
    val qr = kotlinx.coroutines.flow.MutableStateFlow<LinkProtocol.Qr?>(null)
}

private sealed interface Pairing {
    data class Confirm(val qr: LinkProtocol.Qr) : Pairing
    data object Working : Pairing
    data class Failed(val reason: String?) : Pairing
}

/**
 * Computers linked to this phone: link a new one by scanning the QR it shows, see which ones are
 * connected right now, remove them, and read the access log.
 */
@Composable
fun LinkedDevicesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val links = appContainer().deviceLinks
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { links.load() } }
    val devices by links.devices.collectAsStateWithLifecycle()
    val connected by links.connected.collectAsStateWithLifecycle()
    val log by links.log.collectAsStateWithLifecycle()
    var pairing by remember { mutableStateOf<Pairing?>(null) }
    var removing by remember { mutableStateOf<LinkedDevice?>(null) }
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val fromCamera by PendingPairing.qr.collectAsStateWithLifecycle()
    LaunchedEffect(fromCamera) {
        val qr = fromCamera ?: return@LaunchedEffect
        PendingPairing.qr.value = null
        if (pairing !is Pairing.Working) pairing = Pairing.Confirm(qr)
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@rememberLauncherForActivityResult
        val qr = LinkProtocol.Qr.parse(text)
        if (qr == null) Toast.makeText(context, R.string.devices_scan_invalid, Toast.LENGTH_LONG).show()
        else pairing = Pairing.Confirm(qr)
    }
    val prompt = stringResource(R.string.devices_scan_prompt)

    ScrollScreen(stringResource(R.string.devices_title), onBack) {
        InfoBox(stringResource(R.string.devices_intro))
        Button(
            onClick = {
                scanner.launch(
                    ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(prompt)
                        .setBeepEnabled(false).setOrientationLocked(false)
                )
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.devices_link_new)) }
        // Development only: the emulator's camera cannot frame the computer's screen.
        if (BuildConfig.DEBUG) {
            var code by remember { mutableStateOf("") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.OutlinedTextField(
                    code, { code = it.trim() }, singleLine = true, label = { Text("QR text (debug)") },
                    modifier = Modifier.weight(1f).semantics { testTag = "debug_link_code" },
                )
                TextButton({ LinkProtocol.Qr.parse(code)?.let { pairing = Pairing.Confirm(it) } }) { Text("OK") }
            }
        }

        if (devices.isEmpty()) {
            Text(stringResource(R.string.devices_none), color = TextSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        for (d in devices) {
            val online = d.id in connected
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).background(if (online) Color(0xFF4CAF50) else TextSecondary.copy(alpha = 0.4f), CircleShape)
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        listOfNotNull(d.name, d.platform).joinToString(" · "),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        when {
                            online -> stringResource(R.string.devices_online)
                            d.lastSeen != null -> stringResource(R.string.devices_last_seen, fmt.format(Date(d.lastSeen)))
                            else -> stringResource(R.string.devices_linked_on, fmt.format(Date(d.pairedAt)))
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (online) Color(0xFF4CAF50) else TextSecondary,
                    )
                    Text(
                        stringResource(R.string.devices_code, LinkProtocol.shortCode(d.publicKey)),
                        style = MaterialTheme.typography.bodySmall, color = TextSecondary,
                    )
                }
                TextButton({ removing = d }) { Text(stringResource(R.string.devices_remove), color = MaterialTheme.colorScheme.error) }
            }
        }

        HorizontalDivider(color = TextSecondary.copy(alpha = 0.15f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.devices_log_title),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
            )
            if (log.isNotEmpty()) TextButton({ scope.launch { links.clearLog() } }) { Text(stringResource(R.string.devices_log_clear)) }
        }
        if (log.isEmpty()) Text(stringResource(R.string.devices_log_empty), color = TextSecondary, style = MaterialTheme.typography.bodyMedium)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (e in log.take(100)) {
                val what = when (e.event) {
                    DeviceEvent.PAIRED -> R.string.devices_ev_paired
                    DeviceEvent.CONNECTED -> R.string.devices_ev_connected
                    DeviceEvent.DISCONNECTED -> R.string.devices_ev_disconnected
                    DeviceEvent.REMOVED -> R.string.devices_ev_removed
                }
                Row {
                    Text(fmt.format(Date(e.at)), style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.width(120.dp))
                    Text("${e.deviceName} · ${stringResource(what)}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    when (val p = pairing) {
        is Pairing.Confirm -> AlertDialog(
            onDismissRequest = { pairing = null },
            title = { Text(stringResource(R.string.devices_confirm_title)) },
            text = { Text(stringResource(R.string.devices_confirm_text, LinkProtocol.shortCode(p.qr.deviceKey))) },
            confirmButton = {
                TextButton({
                    pairing = Pairing.Working
                    scope.launch {
                        pairing = runCatching { links.pair(p.qr) }.fold(
                            onSuccess = { name ->
                                Toast.makeText(context, res.getString(R.string.devices_paired, name), Toast.LENGTH_LONG).show()
                                null
                            },
                            onFailure = { Pairing.Failed(it.message) },
                        )
                    }
                }) { Text(stringResource(R.string.devices_confirm_ok)) }
            },
            dismissButton = { TextButton({ pairing = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
        Pairing.Working -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.devices_working)) },
            text = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() } },
            confirmButton = {},
        )
        is Pairing.Failed -> AlertDialog(
            onDismissRequest = { pairing = null },
            title = { Text(stringResource(R.string.devices_failed_title)) },
            text = { Text(stringResource(R.string.devices_failed_text)) },
            confirmButton = { TextButton({ pairing = null }) { Text(stringResource(R.string.action_ok)) } },
        )
        null -> Unit
    }

    removing?.let { d ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.devices_remove_title, d.name)) },
            text = { Text(stringResource(R.string.devices_remove_text)) },
            confirmButton = {
                TextButton({ removing = null; scope.launch { links.remove(d.id) } }) {
                    Text(stringResource(R.string.devices_remove), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ removing = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
