package app.kumo.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Portable version: choose the passphrase at the first start, then type it at every start.
 * It protects everything in the KumoData folder; it can't be recovered.
 */
@Composable
fun UnlockScreen(guard: PassphraseGuard, onUnlocked: () -> Unit) {
    val creating = remember { !guard.exists }
    var pass by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val ready = !busy && pass.length >= PassphraseGuard.MIN_LEN && (!creating || again.isNotEmpty())

    val submit: () -> Unit = submit@{
        if (!ready) return@submit
        if (creating && pass != again) { error = t("Le due passphrase non coincidono."); return@submit }
        busy = true; error = null
        scope.launch {
            val chars = pass.toCharArray()
            // Argon2id takes about half a second: off the UI thread.
            val ok = withContext(Dispatchers.Default) {
                if (creating) { guard.create(chars); true } else guard.unlock(chars)
            }
            chars.fill(' ')
            busy = false
            if (ok) { pass = ""; again = ""; onUnlocked() } else error = t("Passphrase errata.")
        }
    }
    val enter = Modifier.fillMaxWidth().onPreviewKeyEvent { e ->
        if (e.key == Key.Enter && e.type == KeyEventType.KeyDown) { submit(); true } else false
    }
    val colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent)

    Column(Modifier.width(460.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(t("Kumo portable"), color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
        Text(
            if (creating) t("Scegli una passphrase. Protegge tutti i dati nella cartella KumoData: senza di lei nessuno può leggerli, nemmeno su un altro computer. Se la dimentichi non si recupera.")
            else t("Inserisci la passphrase per aprire i dati di questa cartella."),
            color = TextSecondary, textAlign = TextAlign.Center,
        )
        OutlinedTextField(
            pass, { pass = it; error = null }, label = { Text(t("Passphrase")) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), enabled = !busy, colors = colors, modifier = enter,
        )
        if (creating) OutlinedTextField(
            again, { again = it; error = null }, label = { Text(t("Ripeti la passphrase")) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), enabled = !busy, colors = colors, modifier = enter,
        )
        if (creating) Text(t("Almeno {0} caratteri; meglio qualche parola a caso.", PassphraseGuard.MIN_LEN), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        error?.let { Text(it, color = Danger) }
        if (busy) CircularProgressIndicator(color = Accent)
        else Button(submit, enabled = ready, colors = ButtonDefaults.buttonColors(containerColor = Accent), modifier = Modifier.fillMaxWidth()) {
            Text(if (creating) t("Crea e apri") else t("Sblocca"))
        }
    }
}
