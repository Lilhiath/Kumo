package app.kumo.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.kumo.desktop.lock.AppLock
import app.kumo.desktop.lock.KumoPin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Kumo is locked: the Kumo PIN (or the anti-coercion one). Nothing else is drawn behind it. */
@Composable
fun LockScreen(lock: AppLock) {
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var wait by remember { mutableStateOf(lock.pin.waitSeconds()) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // Countdown of the wait after too many attempts.
    LaunchedEffect(wait > 0) {
        while (wait > 0) { delay(1000); wait = lock.pin.waitSeconds() }
        // The wait is over: its message goes ("wrong PIN" stays).
        if (message != null && message != t("PIN errato")) message = null
    }
    val submit = {
        if (KumoPin.isValid(value) && !busy && wait == 0) {
            val typed = value
            value = ""
            busy = true
            scope.launch {
                val r = lock.unlockWithPin(typed)
                wait = lock.pin.waitSeconds()
                message = when (r) {
                    KumoPin.Result.WRONG -> if (wait > 0) t("Troppi tentativi. Riprova tra {0} s", wait) else t("PIN errato")
                    KumoPin.Result.WAIT -> t("Troppi tentativi. Riprova tra {0} s", wait.coerceAtLeast(1))
                    else -> null
                }
                busy = false
                runCatching { focus.requestFocus() }
            }
        }
    }
    Column(Modifier.width(380.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(t("Kumo è bloccato"), color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(t("I messaggi continuano ad arrivare. Inserisci il PIN di Kumo per vederli."), color = TextSecondary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = value,
            onValueChange = { v -> value = v.filter { it in '0'..'9' }.take(KumoPin.MAX_LENGTH); if (wait == 0) message = null },
            label = { Text(t("PIN di Kumo")) },
            singleLine = true,
            enabled = !busy,
            isError = message != null,
            supportingText = { Text(if (wait > 0) t("Troppi tentativi. Riprova tra {0} s", wait) else message.orEmpty()) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
        Spacer(Modifier.height(12.dp))
        Button(
            submit, enabled = KumoPin.isValid(value) && !busy && wait == 0,
            colors = ButtonDefaults.buttonColors(containerColor = Accent), modifier = Modifier.fillMaxWidth(),
        ) { Text(t("Sblocca")) }
    }
}

/**
 * First start (and any Kumo still without a PIN): the Kumo PIN is chosen before anything else,
 * whether the computer gets its own account or links the phone. It opens Kumo on this computer and
 * decides what calls and notifications may show. The automatic lock is the user's choice, "never"
 * unless they pick a time.
 */
@Composable
fun PinSetupScreen(lock: AppLock) {
    val scope = rememberCoroutineScope()
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var autoLock by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val submit: () -> Unit = {
        when {
            busy -> Unit
            !KumoPin.isValid(first) -> error = t("Usa da 4 a 12 cifre")
            first != second -> { error = t("I due PIN non coincidono. Ricomincia."); first = ""; second = ""; runCatching { focus.requestFocus() } }
            else -> {
                busy = true
                val chosen = first
                scope.launch {
                    // The PIN first: the lock settings are stored with it (none without a PIN).
                    if (lock.pin.setMain(chosen)) {
                        lock.pin.setAutoLock(autoLock)
                        lock.touched()
                    } else error = t("Usa da 4 a 12 cifre")
                    busy = false
                }
            }
        }
    }
    Column(Modifier.width(440.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(t("Scegli il PIN di Kumo"), color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            t("Il PIN apre Kumo su questo computer: senza, nessuno vede le chat, i nomi di chi chiama o le chat nascoste. Da 4 a 12 cifre, solo per questo computer."),
            color = TextSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(
            value = first,
            onValueChange = { v -> first = v.filter { it in '0'..'9' }.take(KumoPin.MAX_LENGTH); error = null },
            label = { Text(t("Nuovo PIN (4–12 cifre)")) },
            singleLine = true, enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = second,
            onValueChange = { v -> second = v.filter { it in '0'..'9' }.take(KumoPin.MAX_LENGTH); error = null },
            label = { Text(t("Inseriscilo di nuovo")) },
            singleLine = true, enabled = !busy,
            isError = error != null,
            supportingText = error?.let { e -> { Text(e) } },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
        Text(t("Blocco automatico dopo"), color = TextPrimary, modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            listOf(0, 1, 5, 15, 60).forEach { m ->
                Row(Modifier.clickable { autoLock = m }.padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = autoLock == m, onClick = { autoLock = m })
                    Text(when (m) { 0 -> t("Mai"); 60 -> t("1 ora"); 1 -> t("1 minuto"); else -> t("{0} minuti", m) }, color = TextSecondary)
                }
            }
        }
        Text(
            t("Senza usare Kumo per quel tempo. In ogni caso si blocca all'avvio, con «Blocca» e quando lo lasci nell'area di notifica. Puoi cambiarlo in Impostazioni → Sicurezza."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(20.dp))
        Button(
            submit, enabled = !busy && first.isNotEmpty() && second.isNotEmpty(),
            colors = ButtonDefaults.buttonColors(containerColor = Accent), modifier = Modifier.fillMaxWidth(),
        ) { Text(t("Avanti")) }
    }
}

/** The empty Kumo of the anti-coercion PIN: no chats, nothing real reachable. */
@Composable
fun DecoyHome() {
    Column(Modifier.width(520.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(t("Nessuna chat"), color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(t("Quando qualcuno ti scrive, le chat compaiono qui."), color = TextSecondary, textAlign = TextAlign.Center)
    }
}

/** Steps of the Settings dialogs for the Kumo PIN and the anti-coercion PIN (as on the phone). */
private sealed interface PinStep {
    data class Verify(val next: PinStep?, val then: Then) : PinStep
    data class NewMain(val first: String? = null) : PinStep
    data object DuressChoice : PinStep
    data class NewDuress(val action: KumoPin.DuressAction, val first: String? = null) : PinStep
}

private enum class Then { NEXT, DURESS_OFF }

/**
 * Settings → Sicurezza: Kumo PIN (changed, never removed: it is chosen at the first start and
 * decides what calls and notifications may show), anti-coercion PIN, automatic lock, hidden chats.
 */
@Composable
fun PinSettings(lock: AppLock, onDone: (String) -> Unit) {
    val pin = lock.pin
    val scope = rememberCoroutineScope()
    val pinSet by pin.isSet.collectAsState()
    val duressSet by pin.duressSet.collectAsState()
    val autoLock by pin.autoLockMinutes.collectAsState()
    var step by remember { mutableStateOf<PinStep?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun go(next: PinStep?) { error = null; step = next }

    SettingRow(
        t("PIN di Kumo"),
        if (pinSet) t("Attivo · Kumo si blocca all'avvio, con «Blocca» e quando nascondi la finestra") else t("Disattivato · un PIN solo per Kumo su questo computer"),
        if (pinSet) t("Cambia") else t("Imposta"),
    ) { go(if (pinSet) PinStep.Verify(PinStep.NewMain(), Then.NEXT) else PinStep.NewMain()) }
    if (pinSet) {
        val action = remember(duressSet) { pin.duressAction }
        SettingRow(
            t("PIN anti-coercizione"),
            when {
                !duressSet -> t("Disattivato · un secondo PIN per quando qualcuno ti costringe ad aprire Kumo")
                action == KumoPin.DuressAction.WIPE -> t("Attivo · cancella tutto")
                else -> t("Attivo · apre un Kumo vuoto")
            },
            if (duressSet) t("Disattiva") else t("Attiva"),
        ) { go(PinStep.Verify(if (duressSet) null else PinStep.DuressChoice, if (duressSet) Then.DURESS_OFF else Then.NEXT)) }
        Spacer(Modifier.height(8.dp))
        Text(t("Blocco automatico dopo"), color = TextPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            KumoPin.AUTO_LOCK_CHOICES.forEach { m ->
                Row(Modifier.clickable { pin.setAutoLock(m) }.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = autoLock == m, onClick = { pin.setAutoLock(m) })
                    Text(
                        when (m) { 0 -> t("Mai"); 60 -> t("1 ora"); 1 -> t("1 minuto"); else -> t("{0} minuti", m) },
                        color = TextSecondary,
                    )
                }
            }
        }
        Text(
            t("Chat nascoste: clic destro su una chat → «Nascondi chat». Per vederle, scrivi il PIN di Kumo nella ricerca delle chat."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
    }

    when (val s = step) {
        null -> Unit
        is PinStep.Verify -> PinFieldDialog(t("PIN di Kumo"), t("PIN di Kumo attuale"), error, onDismiss = { go(null) }) { typed ->
            scope.launch {
                if (!pin.isMain(typed)) { error = t("PIN errato"); return@launch }
                when (s.then) {
                    Then.NEXT -> go(s.next)
                    Then.DURESS_OFF -> { pin.clearDuress(); go(null); onDone(t("PIN anti-coercizione disattivato")) }
                }
            }
        }
        is PinStep.NewMain -> PinFieldDialog(
            t("PIN di Kumo"), if (s.first == null) t("Nuovo PIN (4–12 cifre)") else t("Inseriscilo di nuovo"), error, onDismiss = { go(null) },
        ) { typed ->
            when {
                s.first == null -> go(PinStep.NewMain(typed))
                s.first != typed -> { go(PinStep.NewMain()); error = t("I due PIN non coincidono. Ricomincia.") }
                else -> scope.launch {
                    val wasSet = pin.isSet.value
                    if (!pin.setMain(typed)) { go(PinStep.NewMain()); error = t("Deve essere diverso dal PIN anti-coercizione") }
                    else { go(null); onDone(if (wasSet) t("PIN di Kumo cambiato") else t("PIN di Kumo impostato")) }
                }
            }
        }
        PinStep.DuressChoice -> DuressChoiceDialog(onDismiss = { go(null) }) { action -> go(PinStep.NewDuress(action)) }
        is PinStep.NewDuress -> PinFieldDialog(
            t("PIN anti-coercizione"), if (s.first == null) t("PIN anti-coercizione (4–12 cifre)") else t("Inseriscilo di nuovo"), error,
            onDismiss = { go(null) },
        ) { typed ->
            when {
                s.first == null -> go(s.copy(first = typed))
                s.first != typed -> { go(s.copy(first = null)); error = t("I due PIN non coincidono. Ricomincia.") }
                else -> scope.launch {
                    if (!pin.setDuress(typed, s.action)) { go(s.copy(first = null)); error = t("Deve essere diverso dal PIN di Kumo") }
                    else { go(null); onDone(t("PIN anti-coercizione attivato")) }
                }
            }
        }
    }
}

@Composable
private fun SettingRow(title: String, subtitle: String, action: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = TextPrimary)
            Text(subtitle, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(12.dp))
        OutlinedButton(onClick) { Text(action, color = Accent) }
    }
}

/** A PIN field (digits only, hidden) in a dialog: empty again at every step. */
@Composable
private fun PinFieldDialog(title: String, label: String, error: String?, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember(label) { mutableStateOf("") }
    var localError by remember(label) { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(label) { runCatching { focus.requestFocus() } }
    val submit = { if (KumoPin.isValid(value)) onConfirm(value) else localError = t("Usa da 4 a 12 cifre") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { v -> value = v.filter { it in '0'..'9' }.take(KumoPin.MAX_LENGTH); localError = null },
                label = { Text(label) },
                singleLine = true,
                isError = (localError ?: error) != null,
                supportingText = (localError ?: error)?.let { e -> { Text(e) } },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { TextButton(submit) { Text(t("Avanti")) } },
        dismissButton = { TextButton(onDismiss) { Text(t("Annulla")) } },
    )
}

/** What the anti-coercion PIN does: the empty Kumo (recommended) or erasing everything. */
@Composable
private fun DuressChoiceDialog(onDismiss: () -> Unit, onPick: (KumoPin.DuressAction) -> Unit) {
    var choice by remember { mutableStateOf(KumoPin.DuressAction.EMPTY) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("PIN anti-coercizione")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t("Se qualcuno ti costringe ad aprire Kumo, scrivi questo PIN al posto di quello vero. Cosa deve fare?"), color = TextSecondary)
                listOf(
                    Triple(
                        KumoPin.DuressAction.EMPTY, t("Aprire un Kumo vuoto (consigliato)"),
                        t("Kumo si apre senza chat, le notifiche tacciono e le impostazioni non si possono cambiare. Nascondi o riduci la finestra e sblocca con il PIN vero per ritrovare tutto."),
                    ),
                    Triple(KumoPin.DuressAction.WIPE, t("Cancellare tutto"), null),
                ).forEach { (action, title, desc) ->
                    Row(Modifier.fillMaxWidth().clickable { choice = action }.padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
                        RadioButton(selected = choice == action, onClick = { choice = action })
                        Column(Modifier.padding(top = 12.dp)) {
                            Text(title, fontWeight = FontWeight.SemiBold, color = if (action == KumoPin.DuressAction.WIPE) Danger else TextPrimary)
                            if (desc != null) Text(desc, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }
                Text(
                    t("Attenzione: se scegli di cancellare tutto, TUTTE le chat, i contatti, i file e le chiavi di questo computer andranno persi PER SEMPRE, senza modo di recuperarli. Il collegamento al telefono verrà rimosso (sul telefono non si cancella nulla). Ti consigliamo il Kumo vuoto."),
                    color = Danger,
                    fontWeight = if (choice == KumoPin.DuressAction.WIPE) FontWeight.Bold else FontWeight.Normal,
                )
            }
        },
        confirmButton = { TextButton({ onPick(choice) }) { Text(t("Avanti")) } },
        dismissButton = { TextButton(onDismiss) { Text(t("Annulla")) } },
    )
}
