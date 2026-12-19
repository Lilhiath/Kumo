package app.kumo.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.kumo.desktop.tor.BridgeMode
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.tor.Bridges

/**
 * Tor bridges, for networks that block Tor (an office firewall, some countries). Saving restarts
 * Tor with the new choice; once bridges are chosen Kumo never connects to Tor without them.
 */
@Composable
fun BridgesDialog(settings: BridgeSettings, onSave: (BridgeMode, String?) -> Unit, onClose: () -> Unit) {
    var mode by remember { mutableStateOf(settings.mode) }
    // null = sealed custom bridges, not readable now (portable version still locked).
    val stored = remember { settings.customText() }
    var custom by remember { mutableStateOf(stored.orEmpty()) }
    val valid = Bridges.parse(custom)
    val transportMissing = remember { Bridges.lyrebird() == null }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Bridge di Tor") },
        text = {
            Column(Modifier.width(540.dp).heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "Se la rete (per esempio quella dell'ufficio) blocca Tor, i bridge permettono di entrare lo stesso: " +
                        "sono ingressi non elencati pubblicamente e fanno sembrare il traffico un'altra cosa. " +
                        "Senza blocchi lasciali spenti: Tor diretto è più veloce.",
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(10.dp))
                Choice(mode == BridgeMode.OFF, "Nessuno (Tor diretto)", "Consigliato se Tor si collega senza problemi.") { mode = BridgeMode.OFF }
                Choice(mode == BridgeMode.SNOWFLAKE, "Snowflake", "Funziona quasi ovunque, anche con filtri severi; più lento.") { mode = BridgeMode.SNOWFLAKE }
                Choice(mode == BridgeMode.OBFS4, "obfs4 integrati", "Gli stessi di Tor Browser: veloci, ma in alcuni paesi sono già bloccati.") { mode = BridgeMode.OBFS4 }
                Choice(mode == BridgeMode.CUSTOM, "Bridge personalizzati", "Chiedili a bridges.torproject.org (o scrivi a bridges@torproject.org) e incollali qui.") { mode = BridgeMode.CUSTOM }
                if (mode == BridgeMode.CUSTOM) {
                    if (stored == null) Text(
                        "Sblocca Kumo per vedere o cambiare i bridge personalizzati.", color = Danger,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 40.dp),
                    ) else {
                        OutlinedTextField(
                            custom, { custom = it.take(20_000) }, minLines = 4, maxLines = 8,
                            placeholder = { Text("obfs4 1.2.3.4:443 FINGERPRINT cert=… iat-mode=0", color = TextSecondary) },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth().padding(start = 40.dp),
                        )
                        Text(
                            if (valid.isEmpty()) "Nessun bridge valido." else "${valid.size} bridge validi (le righe non valide vengono ignorate).",
                            color = if (valid.isEmpty()) Danger else TextSecondary, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 40.dp, top = 4.dp),
                        )
                    }
                }
                if (transportMissing && mode != BridgeMode.OFF) Text(
                    "Questa versione di Kumo non contiene lyrebird, il programma per i bridge: funzionano solo bridge senza trasporto.",
                    color = Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "Una volta scelti, Kumo non si collega mai a Tor senza bridge: se non funzionano resta scollegato. " +
                        "I bridge personalizzati sono cifrati su questo computer e passano a Tor solo in memoria.",
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                { onSave(mode, if (stored == null) null else custom) },
                enabled = mode != BridgeMode.CUSTOM || (stored != null && valid.isNotEmpty()),
            ) { Text("Salva e riconnetti", color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text("Annulla") } },
    )
}

@Composable
private fun Choice(selected: Boolean, title: String, detail: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick, colors = RadioButtonDefaults.colors(selectedColor = Accent))
        Spacer(Modifier.width(4.dp))
        Column {
            Text(title, color = TextPrimary)
            Text(detail, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}
