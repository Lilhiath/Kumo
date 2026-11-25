package com.example.tuio.ui.settings

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import com.example.tuio.crypto.BackupCrypto
import com.example.tuio.data.BackupManager
import com.example.tuio.ui.components.appContainer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Stato di un'operazione di backup/ripristino in corso o conclusa. */
private sealed interface BackupJob {
    data class Running(val message: String) : BackupJob
    /** [restoredFrom] = file appena ripristinato, da proporre di cancellare subito. */
    data class Done(val title: String, val message: String, val restoredFrom: android.net.Uri? = null) : BackupJob
    data class Failed(val message: String) : BackupJob
}

/** Pagina "Backup cifrato" delle Impostazioni (il titolo è già in alto): spiegazione e le due azioni. */
@Composable
fun BackupSection() {
    val backup = rememberBackupFlows()
    Text(stringResource(R.string.backup_body), style = MaterialTheme.typography.bodyMedium, color = com.example.tuio.ui.theme.TextSecondary)
    com.example.tuio.ui.components.InfoBox(stringResource(R.string.backup_warning), warning = true)
    SettingsActionRow(SettingsIcons.Backup, stringResource(R.string.backup_create), null, backup.startCreate)
    SettingsActionRow(SettingsIcons.Restore, stringResource(R.string.backup_restore), null, backup.startRestore)
}

/** Pulsante per il primo avvio: "Ho un backup". */
@Composable
fun RestoreFromBackupButton(modifier: Modifier = Modifier) {
    val backup = rememberBackupFlows(fromOnboarding = true)
    TextButton(onClick = backup.startRestore, modifier = modifier) { Text(stringResource(R.string.backup_restore_onboarding).noEmoji()) }
}

private class BackupFlows(val startCreate: () -> Unit, val startRestore: () -> Unit)

@Composable
private fun rememberBackupFlows(fromOnboarding: Boolean = false): BackupFlows {
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val container = appContainer()
    val scope = rememberCoroutineScope()

    var askCreatePassword by remember { mutableStateOf(false) }
    var createPassword by remember { mutableStateOf<CharArray?>(null) }
    var restoreUri by remember { mutableStateOf<android.net.Uri?>(null) }
    // Password sbagliate per il file scelto: dopo [MAX_RESTORE_ATTEMPTS] si deve sceglierlo di nuovo.
    var restoreFailures by remember { mutableStateOf(0) }
    var job by remember { mutableStateOf<BackupJob?>(null) }

    val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val password = createPassword ?: return@rememberLauncherForActivityResult
        createPassword = null
        if (uri == null) { password.fill(' '); return@rememberLauncherForActivityResult }
        job = BackupJob.Running(res.getString(R.string.backup_preparing))
        scope.launch {
            job = try {
                container.backup.export(uri, password) { msg -> job = BackupJob.Running(msg) }
                // Un solo backup alla volta: il nuovo è completo, ora si cancella il precedente.
                container.backup.rememberAccess(uri)
                val previous = container.settings.lastBackupUri.first()
                val note = when {
                    previous == null || previous == uri.toString() -> ""
                    container.backup.deleteBackupFile(android.net.Uri.parse(previous)) ->
                        "\n\n" + res.getString(R.string.backup_previous_deleted)
                    else -> "\n\n" + res.getString(R.string.backup_previous_not_deleted)
                }
                container.settings.setLastBackupUri(uri.toString())
                BackupJob.Done(
                    res.getString(R.string.backup_created_title),
                    res.getString(R.string.backup_created_text) + note,
                )
            } catch (e: Exception) {
                // File incompleto: meglio cancellarlo che lasciare un backup inutilizzabile.
                container.backup.deleteBackupFile(uri)
                BackupJob.Failed(errorText(res, e, R.string.backup_err_create))
            }
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        restoreFailures = 0
        restoreUri = uri
    }

    // ------------------------------------------------ Dialoghi
    if (askCreatePassword) {
        CreatePasswordDialog(
            onDismiss = { askCreatePassword = false },
            onConfirm = { pwd ->
                askCreatePassword = false
                createPassword = pwd
                // Nome fisso e riconoscibile: il backup precedente viene comunque cancellato.
                createFile.launch("Kumo-backup.kumobak")
            },
        )
    }
    restoreUri?.let { uri ->
        RestorePasswordDialog(
            replacesData = !fromOnboarding,
            attemptsLeft = (MAX_RESTORE_ATTEMPTS - restoreFailures).takeIf { restoreFailures > 0 },
            onDismiss = { restoreUri = null; restoreFailures = 0 },
            onConfirm = { pwd ->
                restoreUri = null
                job = BackupJob.Running(res.getString(R.string.backup_preparing))
                scope.launch {
                    job = runCatching {
                        container.backup.restore(uri, pwd) { msg -> job = BackupJob.Running(msg) }
                        BackupJob.Done(
                            res.getString(R.string.backup_restored_title),
                            res.getString(R.string.backup_restored_text),
                            restoredFrom = uri,
                        )
                    }.getOrElse { e ->
                        if (e is BackupCrypto.WrongPasswordException) {
                            restoreFailures++
                            if (restoreFailures < MAX_RESTORE_ATTEMPTS) {
                                // Password sbagliata: si riprova con lo stesso file.
                                restoreUri = uri
                                return@getOrElse null
                            }
                            restoreFailures = 0
                            return@getOrElse BackupJob.Failed(res.getString(R.string.backup_err_password_limit, MAX_RESTORE_ATTEMPTS))
                        }
                        restoreFailures = 0
                        BackupJob.Failed(errorText(res, e, R.string.backup_err_restore))
                    }
                }
            },
        )
    }
    when (val j = job) {
        is BackupJob.Running -> AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.backup_wait)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(j.message)
                    Text(stringResource(R.string.backup_dont_close), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {},
        )
        is BackupJob.Done -> {
            val restored = j.restoredFrom
            // Dopo il ripristino l'app va riavviata; l'identità ripristinata sostituisce la creazione
            // di una nuova (onboarding completato).
            val finishRestore: (Boolean) -> Unit = { deleteFile ->
                scope.launch {
                    if (deleteFile && restored != null) {
                        val deleted = container.backup.deleteBackupFile(restored)
                        if (deleted) {
                            container.settings.setLastBackupUri(null)
                        } else {
                            android.widget.Toast.makeText(
                                context, R.string.backup_delete_failed, android.widget.Toast.LENGTH_LONG,
                            ).show()
                            kotlinx.coroutines.delay(2500)
                        }
                    }
                    container.settings.setOnboardingDone()
                    restartApp(context)
                }
            }
            AlertDialog(
                onDismissRequest = { if (restored == null) job = null },
                properties = DialogProperties(dismissOnClickOutside = restored == null, dismissOnBackPress = restored == null),
                title = { Text(j.title) },
                text = { Text(j.message) },
                confirmButton = {
                    if (restored != null) {
                        TextButton(onClick = { finishRestore(true) }) { Text(stringResource(R.string.backup_delete_restart)) }
                    } else {
                        TextButton(onClick = { job = null }) { Text(stringResource(R.string.action_ok)) }
                    }
                },
                dismissButton = {
                    if (restored != null) {
                        TextButton(onClick = { finishRestore(false) }) { Text(stringResource(R.string.backup_restart_keep)) }
                    }
                },
            )
        }
        is BackupJob.Failed -> AlertDialog(
            onDismissRequest = { job = null },
            title = { Text(stringResource(R.string.backup_failed_title)) },
            text = { Text(j.message) },
            confirmButton = { TextButton(onClick = { job = null }) { Text(stringResource(R.string.action_ok)) } },
        )
        null -> Unit
    }

    return BackupFlows(
        startCreate = { askCreatePassword = true },
        startRestore = { openFile.launch(arrayOf("*/*")) },
    )
}

@Composable
private fun CreatePasswordDialog(onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit) {
    var pwd by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val strength = BackupCrypto.strength(pwd)
    val ok = strength >= 2 && pwd == confirm
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_password_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.backup_password_not_mandatory),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    stringResource(R.string.backup_password_risk),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    stringResource(R.string.backup_password_tips),
                    style = MaterialTheme.typography.bodySmall,
                )
                PasswordField(pwd, { pwd = it }, stringResource(R.string.backup_password))
                StrengthBar(strength)
                PasswordField(confirm, { confirm = it }, stringResource(R.string.backup_password_repeat))
                if (confirm.isNotEmpty() && confirm != pwd) {
                    Text(stringResource(R.string.backup_password_mismatch), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = ok, onClick = { onConfirm(pwd.toCharArray()); pwd = ""; confirm = "" }) { Text(stringResource(R.string.backup_choose_location)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun RestorePasswordDialog(replacesData: Boolean, attemptsLeft: Int?, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit) {
    var pwd by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_restore_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (replacesData) {
                    Text(
                        stringResource(R.string.backup_restore_replaces),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    stringResource(R.string.backup_restore_one_phone),
                    style = MaterialTheme.typography.bodySmall,
                )
                PasswordField(pwd, { pwd = it }, stringResource(R.string.backup_password_title))
                // Dopo una password sbagliata: quanti tentativi restano con questo file.
                attemptsLeft?.let { left ->
                    Text(
                        androidx.compose.ui.res.pluralStringResource(R.plurals.backup_err_password_retry, left, left),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = pwd.isNotEmpty(), onClick = { onConfirm(pwd.toCharArray()); pwd = "" }) { Text(stringResource(R.string.backup_restore)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        // Niente suggerimenti/autocompletamento della tastiera per la password.
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun StrengthBar(strength: Int) {
    val (labelRes, color) = when (strength) {
        0 -> R.string.backup_strength_short to MaterialTheme.colorScheme.error
        1 -> R.string.backup_strength_weak to Color(0xFFFF8A65)
        2 -> R.string.backup_strength_ok to Color(0xFFFFD54F)
        3 -> R.string.backup_strength_strong to Color(0xFF81C784)
        else -> R.string.backup_strength_great to Color(0xFF00A884)
    }
    val label = stringResource(labelRes)
    Row(verticalAlignment = Alignment.CenterVertically) {
        LinearProgressIndicator(
            progress = { strength / 4f },
            color = color,
            modifier = Modifier.width(100.dp),
        )
        Text("  $label", style = MaterialTheme.typography.labelSmall, color = color)
    }
}

/** Password sbagliate consentite per lo stesso file di backup, poi lo si deve scegliere di nuovo. */
private const val MAX_RESTORE_ATTEMPTS = 3

/** Messaggio d'errore tradotto per l'utente. */
private fun errorText(res: android.content.res.Resources, e: Throwable, @StringRes fallback: Int): String = when (e) {
    is BackupCrypto.WrongPasswordException -> res.getString(R.string.backup_err_password)
    is BackupCrypto.InvalidBackupException -> res.getString(R.string.backup_err_invalid)
    is BackupManager.BackupException -> e.message ?: res.getString(fallback)
    else -> res.getString(fallback) + (e.message?.let { "\n\n($it)" } ?: "")
}

/** Riavvia l'app dopo un ripristino: connessioni e servizio ripartono con l'identità ripristinata. */
private fun restartApp(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    context.startActivity(Intent.makeRestartActivityTask(launch.component))
    Runtime.getRuntime().exit(0)
}

