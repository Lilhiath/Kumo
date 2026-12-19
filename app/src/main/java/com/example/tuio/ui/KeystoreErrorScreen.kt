package com.example.tuio.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
 * Shown instead of the app when this phone's Android Keystore can't protect a new key
 * (KeystoreUnavailableException): Kumo doesn't create an account whose keys would be stored
 * unprotected. Says clearly that the phone is the problem, and what the user can try.
 */
@Composable
fun KeystoreErrorScreen(onRetry: () -> Unit, onScreenLock: () -> Unit) =
    KeystoreErrorContent(onRetry, onScreenLock) { LanguageButton() }

@Composable
private fun KeystoreErrorContent(onRetry: () -> Unit, onScreenLock: () -> Unit, language: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                language()
            }
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    Icons.Filled.Warning, contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp).size(48.dp),
                )
                Text(
                    stringResource(R.string.keystore_error_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.keystore_error_text), style = MaterialTheme.typography.bodyMedium)
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.keystore_error_steps_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        listOf(
                            R.string.keystore_error_step1, R.string.keystore_error_step2, R.string.keystore_error_step3,
                            R.string.keystore_error_step4, R.string.keystore_error_step5,
                        ).forEachIndexed { i, id ->
                            Text("${i + 1}. ${stringResource(id)}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Text(stringResource(R.string.keystore_error_safe), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.keystore_error_retry)) }
                OutlinedButton(onClick = onScreenLock, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.keystore_error_screen_lock)) }
            }
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(locale = "it", heightDp = 900)
@Composable
private fun KeystoreErrorPreview() {
    com.example.tuio.ui.theme.TuIoTheme { KeystoreErrorContent(onRetry = {}, onScreenLock = {}) { Text("🌐 Italiano") } }
}
