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
import app.kumo.desktop.account.AccountSlot
import app.kumo.desktop.account.AccountSlots
import app.kumo.desktop.account.AccountState
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharedFlow
import app.kumo.desktop.link.Notice

/**
 * A new desktop account: the name contacts will see, then the keys are created in a free slot.
 * [another] = this computer already has an account: the user is told what links the two.
 */
@Composable
fun CreateAccountScreen(slots: AccountSlots, another: Boolean, onCreated: (AccountSlot) -> Unit, onBack: () -> Unit) {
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
        if (another) {
            Spacer(Modifier.height(12.dp))
            Text(
                "Gli account di questo computer hanno indirizzi e chiavi diversi, ma sono online e offline " +
                    "negli stessi momenti: chi è contatto di due tuoi account potrebbe intuire che sono della " +
                    "stessa persona.",
                color = TextSecondary, style = MaterialTheme.typography.bodySmall,
            )
        }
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
                                val slot = slots.newSlot()
                                DesktopIdentity.create(slot.vault, clean)
                                slot.openDb().close()
                                slot
                            }
                        }
                        busy = false
                        result.onSuccess { onCreated(it) }.onFailure { error = "Creazione non riuscita" }
                    }
                },
                enabled = clean.isNotEmpty() && !busy,
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text("Crea account") }
            if (busy) CircularProgressIndicator(Modifier.size(24.dp), color = Accent, strokeWidth = 2.dp)
        }
    }
}

