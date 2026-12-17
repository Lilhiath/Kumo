package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.account.AccountState
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** First start in "new account" mode: the name contacts will see, then the keys are created. */
@Composable
fun CreateAccountScreen(onCreated: () -> Unit, onBack: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val clean = DesktopIdentity.cleanName(name)
    Column(Modifier.width(460.dp)) {
        Text("Crea un nuovo account", color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text(
            "Questo computer avrà un'identità tutta sua, separata da quella del telefono. È raggiungibile " +
                "solo attraverso Tor: l'indirizzo IP del computer non viene mai mostrato ai contatti.",
            color = TextSecondary,
        )
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = name,
            onValueChange = { if (it.length <= DesktopIdentity.MAX_NAME) name = it },
            label = { Text("Il tuo nome (lo vedono i contatti)") },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = Danger)
        }
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onBack, enabled = !busy) { Text("Indietro", color = Accent) }
            Button(
                onClick = {
                    busy = true; error = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                DesktopIdentity.create(Keys.vault, clean)
                                MessageDb.open(AppDirs.data, Keys.vault).close()
                            }
                        }
                        busy = false
                        result.onSuccess { onCreated() }.onFailure { error = "Creazione non riuscita" }
                    }
                },
                enabled = clean.isNotEmpty() && !busy,
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text("Crea account") }
            if (busy) CircularProgressIndicator(Modifier.size(24.dp), color = Accent, strokeWidth = 2.dp)
        }
    }
}

/** Home of the desktop account (chats and invites arrive with step 4c). */
@Composable
fun AccountScreen(tor: TorRuntime) {
    // Keys and database are opened off the UI thread (SQLCipher key derivation, disk).
    val service by produceState<Result<AccountService>?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val id = checkNotNull(DesktopIdentity.load(Keys.vault)) { "identity unreadable" }
                AccountService(tor, id, MessageDb.open(AppDirs.data, Keys.vault))
            }
        }
    }
    when (val r = service) {
        null -> CircularProgressIndicator(color = Accent)
        else -> r.fold(
            onSuccess = { AccountHome(it) },
            onFailure = {
                // No "reset" here: the data may only be locked by another copy of Kumo or a wrong key.
                Text(
                    "Impossibile aprire l'account su questo computer. I dati non sono stati modificati.",
                    color = Danger,
                )
            },
        )
    }
}

@Composable
private fun AccountHome(service: AccountService) {
    val scope = rememberCoroutineScope()
    DisposableEffect(service) {
        service.start(scope)
        onDispose { CoroutineScope(Dispatchers.IO).launch { service.stop() } }
    }
    val state by service.state.collectAsState()
    Column(Modifier.width(560.dp)) {
        Text(service.identity.name, color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(4.dp))
        Text("Account Kumo di questo computer", color = TextSecondary)
        Spacer(Modifier.height(24.dp))
        val (dot, text) = when (val s = state) {
            AccountState.WaitingTor -> TextSecondary to "In attesa di Tor…"
            AccountState.Publishing -> TextSecondary to "Pubblico il tuo indirizzo…"
            AccountState.Checking -> TextSecondary to "Verifico che il tuo indirizzo risponda…"
            AccountState.Reachable -> Accent to "Raggiungibile dai tuoi contatti"
            is AccountState.Error -> Danger to s.message
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(dot, CircleShape))
            Spacer(Modifier.width(10.dp))
            Text(text, color = TextPrimary)
        }
        Spacer(Modifier.height(24.dp))
        Text("Indirizzo onion", color = TextSecondary, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(6.dp))
        SelectionContainer {
            Text(
                service.identity.onionAddress,
                color = TextPrimary, fontFamily = FontFamily.Monospace,
                modifier = Modifier.background(Bar, RoundedCornerShape(8.dp)).padding(12.dp),
            )
        }
        Spacer(Modifier.height(24.dp))
        Text(
            "Inviti e chat arriveranno con il prossimo aggiornamento. Le chiavi e i messaggi di questo " +
                "account sono cifrati su disco.",
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
    }
}


