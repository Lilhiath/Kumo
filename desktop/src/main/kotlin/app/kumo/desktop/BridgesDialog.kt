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
    val storedWeb = remember { settings.pastedText(BridgeMode.WEBTUNNEL) }
    var web by remember { mutableStateOf(storedWeb.orEmpty()) }
    val validWeb = Bridges.webTunnel(web)
    val proxied = remember { settings.proxy.mode != app.kumo.desktop.tor.ProxyMode.OFF }
    val transportMissing = remember { Bridges.lyrebird() == null }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Bridge di Tor")) },
        text = {
            Column(Modifier.width(540.dp).heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                Text(
                    t("Se la rete (per esempio quella dell'ufficio) blocca Tor, i bridge permettono di entrare lo stesso: sono ingressi non elencati pubblicamente e fanno sembrare il traffico un'altra cosa. Senza blocchi lasciali spenti: Tor diretto è più veloce."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(10.dp))
                Choice(mode == BridgeMode.OFF, t("Nessuno (Tor diretto)"), t("Consigliato se Tor si collega senza problemi.")) { mode = BridgeMode.OFF }
                Choice(mode == BridgeMode.SNOWFLAKE, t("Snowflake"), t("Funziona quasi ovunque, anche con filtri severi; più lento.")) { mode = BridgeMode.SNOWFLAKE }
                Choice(mode == BridgeMode.OBFS4, t("obfs4 integrati"), t("Gli stessi di Tor Browser: veloci, ma in alcuni paesi sono già bloccati.")) { mode = BridgeMode.OBFS4 }
                Choice(mode == BridgeMode.MEEK, t("meek integrato"), t("Sembra una normale visita a un sito web (HTTPS, porta 443): adatto alle reti aziendali e funziona anche attraverso un proxy. Lento.")) { mode = BridgeMode.MEEK }
                Choice(mode == BridgeMode.WEBTUNNEL, t("WebTunnel"), t("Ogni bridge è un sito web qualunque in HTTPS: difficile da riconoscere e bloccare, anche attraverso un proxy. Vanno chiesti e incollati qui.")) { mode = BridgeMode.WEBTUNNEL }
                if (mode == BridgeMode.WEBTUNNEL) Column(Modifier.padding(start = 40.dp)) {
                    Text(
                        t("Chiedili su bridges.torproject.org scegliendo WebTunnel, al bot Telegram @GetBridgesBot o scrivendo a bridges@torproject.org: anche dal telefono, se questo computer non arriva al sito."),
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(Bridges.WEBTUNNEL_URL, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    }
                    if (storedWeb == null) Text(
                        t("Sblocca Kumo per vedere o cambiare i bridge personalizzati."), color = Danger,
                        style = MaterialTheme.typography.bodySmall,
                    ) else {
                        OutlinedTextField(
                            web, { web = it.take(20_000) }, minLines = 3, maxLines = 6,
                            placeholder = { Text("webtunnel [2001:db8::1]:443 FINGERPRINT url=https://… ver=0.0.1", color = TextSecondary) },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        )
                        Text(
                            if (validWeb.isEmpty()) t("Nessun bridge WebTunnel valido.") else t("{0} bridge validi (le righe non valide vengono ignorate).", validWeb.size),
                            color = if (validWeb.isEmpty()) Danger else TextSecondary, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                Choice(mode == BridgeMode.CUSTOM, t("Bridge personalizzati"), t("Chiedili a bridges.torproject.org (o scrivi a bridges@torproject.org) e incollali qui.")) { mode = BridgeMode.CUSTOM }
                if (mode == BridgeMode.CUSTOM) {
                    if (stored == null) Text(
                        t("Sblocca Kumo per vedere o cambiare i bridge personalizzati."), color = Danger,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 40.dp),
                    ) else {
                        OutlinedTextField(
                            custom, { custom = it.take(20_000) }, minLines = 4, maxLines = 8,
                            placeholder = { Text(t("obfs4 1.2.3.4:443 FINGERPRINT cert=… iat-mode=0"), color = TextSecondary) },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth().padding(start = 40.dp),
                        )
                        Text(
                            if (valid.isEmpty()) t("Nessun bridge valido.") else t("{0} bridge validi (le righe non valide vengono ignorate).", valid.size),
                            color = if (valid.isEmpty()) Danger else TextSecondary, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 40.dp, top = 4.dp),
                        )
                    }
                }
                if (proxied && mode == BridgeMode.SNOWFLAKE) Text(
                    t("Snowflake non passa da un proxy: con un proxy scegli tra i bridge meek o WebTunnel."),
                    color = Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp),
                )
                if (transportMissing && mode != BridgeMode.OFF) Text(
                    t("Questa versione di Kumo non contiene lyrebird, il programma per i bridge: funzionano solo bridge senza trasporto."),
                    color = Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    t("Una volta scelti, Kumo non si collega mai a Tor senza bridge: se non funzionano resta scollegato. I bridge personalizzati sono cifrati su questo computer e passano a Tor solo in memoria."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                {
                    when (mode) {
                        BridgeMode.WEBTUNNEL -> onSave(mode, if (storedWeb == null) null else web)
                        else -> onSave(mode, if (stored == null) null else custom)
                    }
                },
                enabled = when (mode) {
                    BridgeMode.CUSTOM -> stored != null && valid.isNotEmpty()
                    BridgeMode.WEBTUNNEL -> storedWeb != null && validWeb.isNotEmpty()
                    else -> true
                },
            ) { Text(t("Salva e riconnetti"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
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
