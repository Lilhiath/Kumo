package com.example.tuio.ui.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.security.KumoPin
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.KumoIcons
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.launch

/**
 * Lock screen. With the phone's lock ([systemLock]) the fingerprint / face prompt opens by itself
 * and, if a Kumo PIN exists, a small button below switches to the keypad (there the main PIN or
 * the anti-coercion one can be typed). With the Kumo PIN only, the keypad is shown directly.
 */
@Composable
fun LockScreen(systemLock: Boolean, onBiometric: () -> Unit) {
    val appLock = appContainer().appLock
    val pinSet by appLock.pin.isSet.collectAsStateWithLifecycle()
    var usePin by remember { mutableStateOf(!systemLock) }
    if (!systemLock && !usePin) usePin = true
    if (usePin && pinSet) {
        PinUnlock(onBiometric = if (systemLock) ({ usePin = false; onBiometric() }) else null)
        return
    }
    LaunchedEffect(Unit) { onBiometric() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(KumoIcons.Lock, contentDescription = null, tint = Accent, modifier = Modifier.size(72.dp))
            Spacer(Modifier.size(16.dp))
            Text(stringResource(R.string.lock_title), style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.lock_text), textAlign = TextAlign.Center)
            Spacer(Modifier.size(24.dp))
            Button(onClick = onBiometric) { Text(stringResource(R.string.lock_unlock)) }
            if (pinSet) {
                Spacer(Modifier.size(4.dp))
                TextButton(onClick = { usePin = true }) {
                    Text(stringResource(R.string.lock_use_pin), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Kumo PIN keypad on the lock screen. [onBiometric] = back to fingerprint / face (if enabled). */
@Composable
private fun PinUnlock(onBiometric: (() -> Unit)?) {
    val appLock = appContainer().appLock
    val res = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(KumoIcons.Lock, contentDescription = null, tint = Accent, modifier = Modifier.size(48.dp))
            Spacer(Modifier.size(12.dp))
            Text(stringResource(R.string.pin_enter), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.size(20.dp))
            PinPad(
                message = message,
                enabled = !busy,
                onSubmit = { typed ->
                    busy = true
                    scope.launch {
                        val r = appLock.unlockWithPin(typed)
                        message = when (r) {
                            KumoPin.Result.WRONG -> res.getString(R.string.pin_wrong)
                            KumoPin.Result.WAIT -> res.getString(R.string.pin_wait, appLock.pin.waitSeconds().coerceAtLeast(1))
                            else -> null
                        }
                        busy = false
                    }
                },
            )
            if (onBiometric != null) {
                Spacer(Modifier.size(8.dp))
                TextButton(onClick = onBiometric) { Text(stringResource(R.string.lock_use_biometric)) }
            }
        }
    }
}

/** Dots + numeric keypad. The typed digits are cleared after each attempt. */
@Composable
private fun PinPad(message: String?, enabled: Boolean, onSubmit: (String) -> Unit) {
    var pin by remember { mutableStateOf("") }
    val submit = {
        if (KumoPin.isValid(pin)) {
            val p = pin
            pin = ""
            onSubmit(p)
        }
    }
    // Dots (at least 4, as many as typed up to 12).
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.height(16.dp)) {
        repeat(maxOf(KumoPin.MIN_LENGTH, pin.length)) { i ->
            val filled = i < pin.length
            Box(
                Modifier.size(14.dp).clip(CircleShape)
                    .then(if (filled) Modifier.background(Accent) else Modifier.border(1.5.dp, TextSecondary, CircleShape))
            )
        }
    }
    Text(
        message.orEmpty(),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(vertical = 12.dp).height(40.dp),
    )
    val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf(DEL, "0", OK))
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                row.forEach { key ->
                    val keyEnabled = enabled && when (key) {
                        DEL -> pin.isNotEmpty()
                        OK -> KumoPin.isValid(pin)
                        else -> pin.length < KumoPin.MAX_LENGTH
                    }
                    val label = when (key) {
                        DEL -> "⌫"
                        OK -> "OK"
                        else -> key
                    }
                    Box(
                        Modifier.size(72.dp).clip(CircleShape)
                            .background(if (key == OK && keyEnabled) Accent else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (key.length == 1) 0.6f else 0f))
                            .clickable(enabled = keyEnabled, role = Role.Button) {
                                when (key) {
                                    DEL -> pin = pin.dropLast(1)
                                    OK -> submit()
                                    else -> pin += key
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            fontSize = if (key.length == 1) 28.sp else 14.sp,
                            fontWeight = if (key.length == 1) FontWeight.Normal else FontWeight.SemiBold,
                            color = when {
                                key == OK && keyEnabled -> androidx.compose.ui.graphics.Color.White
                                keyEnabled -> MaterialTheme.colorScheme.onSurface
                                else -> TextSecondary.copy(alpha = 0.5f)
                            },
                        )
                    }
                }
            }
        }
    }
}

private const val DEL = "del"
private const val OK = "ok"

/** Steps of the Settings dialogs for the Kumo PIN and the anti-coercion PIN. */
private sealed interface PinStep {
    /** Current PIN, then [next]. */
    data class Verify(val next: PinStep?, val then: Then) : PinStep
    data class NewMain(val first: String? = null) : PinStep
    data object Manage : PinStep
    data object ConfirmRemove : PinStep
    data object DuressChoice : PinStep
    data class NewDuress(val action: KumoPin.DuressAction, val first: String? = null) : PinStep
}

private enum class Then { NEXT, REMOVE, DURESS_OFF }

/** Settings → Privacy: Kumo PIN, anti-coercion PIN and the note about hidden chats. */
@Composable
internal fun KumoPinSettings() {
    val container = appContainer()
    val pin = container.appLock.pin
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val pinSet by pin.isSet.collectAsStateWithLifecycle()
    val duressSet by pin.duressSet.collectAsStateWithLifecycle()
    var step by remember { mutableStateOf<PinStep?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val toast = { id: Int -> Toast.makeText(context, id, Toast.LENGTH_SHORT).show() }
    fun go(next: PinStep?) { error = null; step = next }

    SettingsActionRow(
        SettingsIcons.Key, stringResource(R.string.pin_title),
        stringResource(if (pinSet) R.string.pin_on_sub else R.string.pin_off_sub),
        onClick = { go(if (pinSet) PinStep.Manage else PinStep.NewMain()) },
    )
    if (pinSet) {
        val action = remember(duressSet) { pin.duressAction }
        SettingsActionRow(
            SettingsIcons.Shield, stringResource(R.string.duress_title),
            stringResource(
                when {
                    !duressSet -> R.string.duress_sub_off
                    action == KumoPin.DuressAction.WIPE -> R.string.duress_sub_wipe
                    else -> R.string.duress_sub_empty
                }
            ),
            onClick = {
                go(PinStep.Verify(if (duressSet) null else PinStep.DuressChoice, if (duressSet) Then.DURESS_OFF else Then.NEXT))
            },
            trailing = {
                Spacer(Modifier.size(12.dp))
                Switch(checked = duressSet, onCheckedChange = {
                    go(PinStep.Verify(if (duressSet) null else PinStep.DuressChoice, if (duressSet) Then.DURESS_OFF else Then.NEXT))
                })
            },
        )
        InfoBox(stringResource(R.string.hidden_info), modifier = Modifier.padding(vertical = 6.dp))
    }

    when (val s = step) {
        null -> Unit
        PinStep.Manage -> AlertDialog(
            onDismissRequest = { go(null) },
            title = { Text(stringResource(R.string.pin_title)) },
            text = { Text(stringResource(R.string.pin_manage_text)) },
            confirmButton = {
                TextButton(onClick = { go(PinStep.Verify(PinStep.NewMain(), Then.NEXT)) }) { Text(stringResource(R.string.pin_change)) }
            },
            dismissButton = {
                TextButton(onClick = { go(PinStep.Verify(null, Then.REMOVE)) }) {
                    Text(stringResource(R.string.pin_remove), color = MaterialTheme.colorScheme.error)
                }
            },
        )
        is PinStep.Verify -> PinFieldDialog(
            title = stringResource(R.string.pin_title),
            label = stringResource(R.string.pin_current),
            error = error,
            onDismiss = { go(null) },
        ) { typed ->
            scope.launch {
                if (!pin.isMain(typed)) { error = res.getString(R.string.pin_wrong); return@launch }
                when (s.then) {
                    Then.NEXT -> go(s.next)
                    Then.REMOVE -> go(PinStep.ConfirmRemove)
                    Then.DURESS_OFF -> {
                        pin.clearDuress()
                        go(null)
                        toast(R.string.duress_off_done)
                    }
                }
            }
        }
        PinStep.ConfirmRemove -> AlertDialog(
            onDismissRequest = { go(null) },
            title = { Text(stringResource(R.string.pin_remove)) },
            text = { Text(stringResource(R.string.pin_remove_text)) },
            confirmButton = {
                TextButton(onClick = {
                    pin.clearAll()
                    container.appLock.hideHidden()
                    scope.launch { container.repository.unhideAllChats() }
                    go(null)
                    toast(R.string.pin_removed)
                }) { Text(stringResource(R.string.pin_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { go(null) }) { Text(stringResource(R.string.action_cancel)) } },
        )
        is PinStep.NewMain -> PinFieldDialog(
            title = stringResource(R.string.pin_title),
            label = stringResource(if (s.first == null) R.string.pin_new else R.string.pin_repeat),
            error = error,
            onDismiss = { go(null) },
        ) { typed ->
            when {
                s.first == null -> go(PinStep.NewMain(typed))
                s.first != typed -> { go(PinStep.NewMain()); error = res.getString(R.string.pin_mismatch) }
                else -> scope.launch {
                    val wasSet = pin.isSet.value
                    if (!pin.setMain(typed)) {
                        go(PinStep.NewMain())
                        error = res.getString(R.string.pin_same_as_duress)
                    } else {
                        go(null)
                        toast(if (wasSet) R.string.pin_changed else R.string.pin_set_done)
                    }
                }
            }
        }
        PinStep.DuressChoice -> DuressChoiceDialog(onDismiss = { go(null) }) { action -> go(PinStep.NewDuress(action)) }
        is PinStep.NewDuress -> PinFieldDialog(
            title = stringResource(R.string.duress_title),
            label = stringResource(if (s.first == null) R.string.duress_new else R.string.pin_repeat),
            error = error,
            onDismiss = { go(null) },
        ) { typed ->
            when {
                s.first == null -> go(s.copy(first = typed))
                s.first != typed -> { go(s.copy(first = null)); error = res.getString(R.string.pin_mismatch) }
                else -> scope.launch {
                    if (!pin.setDuress(typed, s.action)) {
                        go(s.copy(first = null))
                        error = res.getString(R.string.duress_same_as_main)
                    } else {
                        go(null)
                        toast(R.string.duress_on_done)
                    }
                }
            }
        }
    }
}

/** A PIN field (digits only, hidden) in a dialog. */
@Composable
private fun PinFieldDialog(title: String, label: String, error: String?, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    // New text for every step (the key changes with the label): nothing typed stays in the field.
    var value by remember(label) { mutableStateOf("") }
    val res = androidx.compose.ui.platform.LocalResources.current
    var localError by remember(label) { mutableStateOf<String?>(null) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(label) { runCatching { focus.requestFocus() } }
    val submit = {
        if (KumoPin.isValid(value)) onConfirm(value) else localError = res.getString(R.string.pin_invalid)
    }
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
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { TextButton(onClick = submit) { Text(stringResource(R.string.pin_next)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** What the anti-coercion PIN does: the empty Kumo (recommended) or erasing everything. */
@Composable
private fun DuressChoiceDialog(onDismiss: () -> Unit, onPick: (KumoPin.DuressAction) -> Unit) {
    var choice by remember { mutableStateOf(KumoPin.DuressAction.EMPTY) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.duress_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.duress_choose))
                listOf(
                    Triple(KumoPin.DuressAction.EMPTY, R.string.duress_empty, R.string.duress_empty_desc),
                    Triple(KumoPin.DuressAction.WIPE, R.string.duress_wipe, null),
                ).forEach { (action, title, desc) ->
                    Row(
                        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                            .selectable(selected = choice == action, role = Role.RadioButton) { choice = action }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        RadioButton(selected = choice == action, onClick = null, modifier = Modifier.padding(top = 2.dp, end = 8.dp))
                        Column {
                            Text(
                                stringResource(title), fontWeight = FontWeight.SemiBold,
                                color = if (action == KumoPin.DuressAction.WIPE) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            )
                            if (desc != null) Text(stringResource(desc), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }
                // Fingerprint / face are suspended while the anti-coercion PIN exists (AppLock.enabled).
                Text(stringResource(R.string.duress_biometric_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                // Always visible, in red: erasing is final.
                Text(
                    stringResource(R.string.duress_wipe_warning),
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = if (choice == KumoPin.DuressAction.WIPE) FontWeight.Bold else FontWeight.Normal,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onPick(choice) }) { Text(stringResource(R.string.pin_next)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
