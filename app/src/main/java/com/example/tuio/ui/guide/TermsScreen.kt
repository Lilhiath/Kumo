package com.example.tuio.ui.guide

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.ui.settings.LanguageButton
import com.example.tuio.ui.theme.TextSecondary

/**
 * Condizioni d'uso, solo al primo avvio (prima della guida e del nome). Consenso "passivo": nessuna
 * casella da spuntare, si avvisa che continuando e usando Kumo le si accetta (altrimenti si
 * disinstalla). Restano consultabili in Impostazioni → Note legali.
 */
@Composable
fun TermsScreen(onContinue: () -> Unit) = TermsContent(onContinue) { LanguageButton() }

@Composable
private fun TermsContent(onContinue: () -> Unit, language: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            // La lingua si può scegliere già qui (le condizioni vanno lette nella propria lingua).
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                language()
            }
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                androidx.compose.material3.Icon(
                    com.example.tuio.ui.settings.SettingsIcons.Legal, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp).size(48.dp),
                )
                Text(
                    stringResource(R.string.terms_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.terms_intro), style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                Card(Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.legal_body), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
                }
                Spacer(Modifier.height(4.dp))
            }
            Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    stringResource(R.string.terms_notice),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.terms_continue)) }
            }
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(locale = "it", heightDp = 800)
@Composable
private fun TermsPreview() {
    com.example.tuio.ui.theme.TuIoTheme { TermsContent(onContinue = {}) { Text("🌐 Italiano") } }
}
