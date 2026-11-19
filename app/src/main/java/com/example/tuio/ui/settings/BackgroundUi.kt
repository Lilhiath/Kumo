package com.example.tuio.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.net.BackgroundHealth
import com.example.tuio.net.BackgroundHealth.Check
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.launch

private val OkColor = Color(0xFF4FA98A)
private val WarnColor = Color(0xFFE0A84A)

/** Stato dei controlli, ricalcolato ogni volta che si torna nell'app (es. dalle impostazioni di sistema). */
@Composable
fun rememberBackgroundStatus(): List<BackgroundHealth.Status> {
    val context = LocalContext.current
    val makerDone by appContainer().settings.backgroundMakerDone.collectAsStateWithLifecycle(initialValue = true)
    var tick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    return remember(tick, makerDone) { BackgroundHealth.checks(context, makerDone) }
}

/** Elenco dei controlli con, per ognuno che non va, il pulsante che apre l'impostazione giusta. */
@Composable
fun BackgroundChecklist(statuses: List<BackgroundHealth.Status>) {
    val context = LocalContext.current
    val container = appContainer()
    val maker = remember { BackgroundHealth.makerName() }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (statuses.all { it.ok }) {
            Text(stringResource(R.string.bg_ok_all), style = MaterialTheme.typography.bodyMedium, color = OkColor)
        }
        statuses.forEach { s ->
            val (title, body) = when (s.check) {
                Check.BATTERY -> stringResource(R.string.bg_battery_title) to
                    stringResource(if (s.ok) R.string.bg_battery_ok else R.string.bg_battery_bad)
                Check.RESTRICTED -> stringResource(R.string.bg_restricted_title) to
                    stringResource(if (s.ok) R.string.bg_restricted_ok else R.string.bg_restricted_bad)
                Check.NOTIFICATIONS -> stringResource(R.string.bg_notif_title) to
                    stringResource(if (s.ok) R.string.bg_notif_ok else R.string.bg_notif_bad)
                Check.MAKER -> stringResource(R.string.bg_maker_title, maker.orEmpty()) to
                    (if (s.ok) stringResource(R.string.bg_maker_ok, maker.orEmpty()) else stringResource(R.string.bg_maker_body, maker.orEmpty()))
            }
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    if (s.ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                    contentDescription = null,
                    tint = if (s.ok) OkColor else WarnColor,
                    modifier = Modifier.padding(top = 2.dp).size(22.dp),
                )
                Spacer(Modifier.size(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(body, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                    if (!s.ok || s.check == Check.MAKER) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { BackgroundHealth.open(context, s.check) }) {
                                Text(stringResource(if (s.ok) R.string.bg_open else R.string.bg_fix))
                            }
                            // Il risparmio del produttore non si può verificare: lo conferma l'utente.
                            if (s.check == Check.MAKER && !s.ok) {
                                TextButton(onClick = { container.appScope.launch { container.settings.setBackgroundMakerDone(true) } }) {
                                    Text(stringResource(R.string.bg_done))
                                }
                            }
                        }
                    }
                }
            }
        }
        Text(stringResource(R.string.bg_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
    }
}

/** Avviso in cima all'elenco chat quando qualcosa può impedire la ricezione in background. */
@Composable
fun BackgroundBanner(modifier: Modifier = Modifier) {
    val statuses = rememberBackgroundStatus()
    // Le notifiche spente hanno già il loro avviso in home: qui il resto.
    if (statuses.all { it.ok || it.check == Check.NOTIFICATIONS }) return
    var open by remember { mutableStateOf(false) }
    Surface(
        color = WarnColor.copy(alpha = 0.16f),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { open = true },
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, contentDescription = null, tint = WarnColor, modifier = Modifier.size(22.dp))
            Spacer(Modifier.size(12.dp))
            Text(stringResource(R.string.bg_banner), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.bg_title)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { BackgroundChecklist(statuses) } },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.action_close)) } },
        )
    }
}
