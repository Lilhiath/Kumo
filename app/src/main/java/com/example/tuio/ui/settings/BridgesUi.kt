package com.example.tuio.ui.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.tuio.R
import com.example.tuio.net.BridgeMode
import com.example.tuio.net.Bridges
import com.example.tuio.ui.theme.TextSecondary

/**
 * Settings → Privacy and security → Tor bridges. Off by default; needed where Tor is blocked.
 * Changing them requires restarting Tor, i.e. Kumo (it reopens by itself).
 */
@Composable
internal fun BridgesRow() {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(Bridges.mode(context)) }
    var open by remember { mutableStateOf(false) }
    SettingsActionRow(
        SettingsIcons.Bridge, stringResource(R.string.bridges_title),
        stringResource(modeLabel(mode)) + "\n" + stringResource(R.string.bridges_row_sub),
        onClick = { open = true },
    )
    if (open) BridgesDialog(
        initial = mode,
        initialCustom = Bridges.customText(context),
        onDismiss = { open = false },
        onSave = { m, custom ->
            open = false
            if (m != mode || (m == BridgeMode.CUSTOM && custom.trim() != Bridges.customText(context))) {
                Bridges.save(context, m, custom)
                mode = m
                restartApp(context)
            }
        },
    )
}

private fun modeLabel(mode: BridgeMode) = when (mode) {
    BridgeMode.OFF -> R.string.bridges_off
    BridgeMode.SNOWFLAKE -> R.string.bridges_snowflake
    BridgeMode.OBFS4 -> R.string.bridges_obfs4
    BridgeMode.CUSTOM -> R.string.bridges_custom
}

@Composable
private fun BridgesDialog(initial: BridgeMode, initialCustom: String, onDismiss: () -> Unit, onSave: (BridgeMode, String) -> Unit) {
    var mode by remember { mutableStateOf(initial) }
    var custom by remember { mutableStateOf(initialCustom) }
    val valid = Bridges.parse(custom).size
    val canSave = mode != BridgeMode.CUSTOM || valid > 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bridges_title)) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.bridges_text), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Spacer(Modifier.padding(top = 4.dp))
                BridgeMode.entries.forEach { m ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { mode = m }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = mode == m, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(stringResource(modeLabel(m)))
                            val sub = when (m) {
                                BridgeMode.OFF -> R.string.bridges_off_sub
                                BridgeMode.SNOWFLAKE -> R.string.bridges_snowflake_sub
                                BridgeMode.OBFS4 -> R.string.bridges_obfs4_sub
                                BridgeMode.CUSTOM -> R.string.bridges_custom_sub
                            }
                            Text(stringResource(sub), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }
                if (mode == BridgeMode.CUSTOM) {
                    OutlinedTextField(
                        value = custom,
                        onValueChange = { custom = it.take(20_000) },
                        label = { Text(stringResource(R.string.bridges_custom_hint)) },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(R.string.bridges_custom_count, valid),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (valid > 0) TextSecondary else MaterialTheme.colorScheme.error,
                    )
                }
                Text(stringResource(R.string.bridges_restart_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        },
        confirmButton = { TextButton(enabled = canSave, onClick = { onSave(mode, custom) }) { Text(stringResource(R.string.bridges_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Reopens Kumo from scratch: Tor restarts with the new configuration (it cannot restart in the same process). */
private fun restartApp(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    Runtime.getRuntime().exit(0)
}
