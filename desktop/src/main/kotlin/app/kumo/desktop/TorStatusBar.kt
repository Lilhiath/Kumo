package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.tor.OnionSelfCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import kotlinx.coroutines.launch

/** Bottom bar with Tor's state; once connected, checks once that onion services are reachable. */
@Composable
fun TorStatusBar(tor: TorRuntime, bridges: BridgeSettings, modifier: Modifier = Modifier) {
    val state by tor.state.collectAsState()
    val scope = rememberCoroutineScope()
    var check by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var proxyEditing by remember { mutableStateOf(false) }
    LaunchedEffect(state == TorState.Online) {
        if (state != TorState.Online) { check = null; return@LaunchedEffect }
        if (check != null) return@LaunchedEffect
        check = t("Verifica raggiungibilità…")
        check = runCatching { OnionSelfCheck.run(tor) }
            .fold({ t("raggiungibile ({0} s)", it / 1000) }, { t("non raggiungibile: {0}", it.message) })
    }
    Row(
        modifier.fillMaxWidth().background(Bar).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val (dot, text) = when (val s = state) {
            TorState.Off -> TextSecondary to t("Tor spento")
            is TorState.Starting -> Color(0xFFE0A030) to "Tor: ${s.progress}% · ${s.summary}"
            TorState.Online -> Color(0xFF4CAF50) to ((if (tor.usingBridges) t("Tor connesso con bridge") else t("Tor connesso")) +
                (tor.usingProxy?.let { " · " + t("tramite proxy") } ?: "") + (check?.let { " · $it" } ?: ""))
            is TorState.Error -> Color(0xFFE05050) to "Tor: ${s.message}"
        }
        Box(Modifier.size(10.dp).background(dot, CircleShape))
        Text(text, color = TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        (state as? TorState.Starting)?.let {
            LinearProgressIndicator(progress = { it.progress / 100f }, modifier = Modifier.width(160.dp), color = Accent)
        }
        if (state is TorState.Error || state == TorState.Off) {
            TextButton({ scope.launch { tor.start() } }) { Text(t("Riprova"), color = Accent) }
        }
        TextButton({ proxyEditing = true }) { Text(t("Proxy"), color = Accent) }
        TextButton({ editing = true }) { Text(t("Bridge"), color = Accent) }
    }
    if (proxyEditing) ProxyDialog(
        bridges,
        onSave = { mode, server, creds, pac -> proxyEditing = false; saveProxy(scope, tor, bridges, mode, server, creds, pac) },
        onClose = { proxyEditing = false },
    )
    if (editing) BridgesDialog(
        bridges,
        onSave = { mode, custom ->
            editing = false
            scope.launch {
                val saved = withContext(Dispatchers.IO) { runCatching { bridges.save(mode, custom) }.isSuccess }
                if (saved) tor.restart()
            }
        },
        onClose = { editing = false },
    )
}
