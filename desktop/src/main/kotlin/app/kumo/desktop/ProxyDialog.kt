package app.kumo.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.kumo.desktop.tor.BridgeMode
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.tor.Proxies
import app.kumo.desktop.tor.ProxyMode
import app.kumo.desktop.tor.ProxyServer
import app.kumo.desktop.tor.ProxyType
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Saves the proxy choice and restarts Tor with it, in [scope] (which outlives the dialog). */
fun saveProxy(scope: CoroutineScope, tor: TorRuntime, bridges: BridgeSettings, mode: ProxyMode, server: ProxyServer?, creds: Pair<String, String>?) {
    scope.launch {
        val ok = withContext(Dispatchers.IO) { runCatching { bridges.proxy.save(mode, server, creds) }.isSuccess }
        if (ok) tor.restart()
    }
}

/** Short description of a proxy server ("HTTP proxy.example:8080"). */
fun ProxyServer.label(): String = when (type) {
    ProxyType.HTTP -> "HTTP"
    ProxyType.SOCKS5 -> "SOCKS5"
    ProxyType.SOCKS4 -> "SOCKS4"
} + " " + address

/**
 * The proxy in front of Tor (offices where the only way out is the organisation's proxy). Saving
 * restarts Tor with it; once chosen, Tor never goes around it.
 */
@Composable
fun ProxyDialog(bridges: BridgeSettings, onSave: (ProxyMode, ProxyServer?, Pair<String, String>?) -> Unit, onClose: () -> Unit) {
    val settings = bridges.proxy
    val saved = remember { settings.saved() }
    // null = sealed credentials, not readable now (portable version still locked).
    val storedCreds = remember { settings.credentials() }
    var mode by remember { mutableStateOf(saved.mode) }
    var type by remember { mutableStateOf(saved.server?.type ?: ProxyType.HTTP) }
    var host by remember { mutableStateOf(saved.server?.host.orEmpty()) }
    var port by remember { mutableStateOf(saved.server?.port?.toString().orEmpty()) }
    var user by remember { mutableStateOf(storedCreds?.first.orEmpty()) }
    var password by remember { mutableStateOf(storedCreds?.second.orEmpty()) }
    var detected by remember { mutableStateOf<Proxies.Detected?>(null) }
    LaunchedEffect(Unit) { detected = withContext(Dispatchers.IO) { runCatching { Proxies.detect() }.getOrNull() ?: Proxies.Detected(null, null) } }

    val validHost = Proxies.host(host)
    val validPort = Proxies.port(port)
    val manualOk = validHost != null && validPort != null
    val credsOk = user.isEmpty() || (Proxies.credential(user) && ':' !in user && (password.isEmpty() || Proxies.credential(password)))
    val canAuth = type != ProxyType.SOCKS4 || mode == ProxyMode.SYSTEM
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Proxy")) },
        text = {
            Column(Modifier.width(540.dp).heightIn(max = 600.dp).verticalScroll(rememberScrollState())) {
                Text(
                    t("Se nella tua rete (per esempio in ufficio) si esce su Internet solo attraverso un proxy, Tor deve passare da lì. Il proxy vede solo una connessione cifrata verso Tor, non cosa scrivi né a chi."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(10.dp))
                Option(mode == ProxyMode.OFF, t("Nessun proxy"), t("Tor si collega direttamente (o tramite i bridge).")) { mode = ProxyMode.OFF }
                val found = detected
                Option(
                    mode == ProxyMode.SYSTEM, t("Proxy del sistema"),
                    when {
                        found == null -> t("Ricerca del proxy del sistema…")
                        found.server != null -> t("Trovato: {0}", found.server.label())
                        found.pacUrl != null -> t("Windows usa uno script di configurazione, ma non ci ho trovato un proxy: inseriscilo a mano.")
                        else -> t("Questo computer non usa un proxy adesso: Tor si collegherà direttamente.")
                    },
                ) { mode = ProxyMode.SYSTEM }
                Option(mode == ProxyMode.MANUAL, t("Proxy manuale"), t("Indirizzo e porta che ti dà il reparto IT (o che trovi nelle impostazioni proxy di Windows).")) {
                    mode = ProxyMode.MANUAL
                    if (host.isEmpty()) found?.server?.let { host = it.host; port = it.port.toString(); type = it.type }
                }
                if (mode == ProxyMode.MANUAL) Column(Modifier.padding(start = 40.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf(ProxyType.HTTP to "HTTP / HTTPS", ProxyType.SOCKS5 to "SOCKS5", ProxyType.SOCKS4 to "SOCKS4").forEach { (k, label) ->
                            Row(Modifier.clickable { type = k }, verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(type == k, { type = k }, colors = RadioButtonDefaults.colors(selectedColor = Accent))
                                Text(label, color = TextPrimary, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            host, { v -> host = v.trim().take(260) }, singleLine = true, label = { Text(t("Indirizzo")) },
                            placeholder = { Text("proxy.azienda.it", color = TextSecondary) },
                            isError = host.isNotEmpty() && validHost == null, modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            port, { v -> port = v.filter(Char::isDigit).take(5) }, singleLine = true, label = { Text(t("Porta")) },
                            placeholder = { Text("8080", color = TextSecondary) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            isError = port.isNotEmpty() && validPort == null, modifier = Modifier.width(110.dp),
                        )
                    }
                }
                if (mode != ProxyMode.OFF && canAuth) Column(Modifier.padding(start = 40.dp, top = 6.dp)) {
                    if (storedCreds == null) Text(
                        t("Sblocca Kumo per vedere o cambiare nome utente e password del proxy."),
                        color = Danger, style = MaterialTheme.typography.bodySmall,
                    ) else {
                        Text(t("Nome utente e password, solo se il proxy li chiede:"), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(user, { v -> user = v.take(255) }, singleLine = true, label = { Text(t("Nome utente")) }, isError = !credsOk, modifier = Modifier.weight(1f))
                            OutlinedTextField(
                                password, { v -> password = v.take(255) }, singleLine = true, label = { Text(t("Password")) },
                                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f),
                            )
                        }
                        if (!credsOk) Text(
                            t("Usa solo lettere, numeri e simboli senza accenti; il nome utente non può contenere i due punti."),
                            color = Danger, style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (mode != ProxyMode.OFF && bridges.mode == BridgeMode.SNOWFLAKE) Text(
                    t("Snowflake non passa da un proxy: con un proxy scegli tra i bridge meek o WebTunnel."),
                    color = Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    t("Funzionano i proxy senza password o con nome utente e password. I proxy che chiedono l'accesso di Windows (NTLM o Kerberos) non sono supportati da Tor. Con un proxy web Tor usa solo la porta 443; se resta bloccato, aggiungi i bridge meek o WebTunnel. Nome utente e password sono cifrati su questo computer e passano a Tor solo in memoria."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("Usa Kumo in ufficio solo se le regole della tua organizzazione lo permettono: nel dubbio chiedi al reparto IT."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                {
                    val server = if (mode == ProxyMode.MANUAL) ProxyServer(type, validHost!!, validPort!!) else saved.server
                    val creds = when {
                        storedCreds == null -> null
                        mode == ProxyMode.OFF || !canAuth -> "" to ""
                        else -> user to password
                    }
                    onSave(mode, server, creds)
                },
                enabled = (mode != ProxyMode.MANUAL || manualOk) && (storedCreds == null || credsOk),
            ) { Text(t("Salva e riconnetti"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

@Composable
private fun Option(selected: Boolean, title: String, detail: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick, colors = RadioButtonDefaults.colors(selectedColor = Accent))
        Spacer(Modifier.width(4.dp))
        Column {
            Text(title, color = TextPrimary)
            Text(detail, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}
