package com.example.tuio.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.example.tuio.R
import com.example.tuio.diag.CrashLog
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings → Report a problem: the app's error log, WITHOUT personal data.
 * Everything that would be sent is shown in full; the attachment is encrypted for the developer.
 */
@Composable
internal fun ReportSection() {
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val container = appContainer()
    val scope = rememberCoroutineScope()
    var count by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<String?>(null) }
    var confirmSend by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { count = withContext(Dispatchers.IO) { CrashLog.count(container.vault) } }

    // Clearly visible statement: never personal data.
    Text(
        stringResource(R.string.report_privacy),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding4(),
    )
    InfoBox(stringResource(R.string.report_intro))
    Text(
        if (count == 0) stringResource(R.string.report_none) else stringResource(R.string.report_count, count),
        style = MaterialTheme.typography.bodyMedium,
        color = TextSecondary,
        modifier = Modifier.padding4(),
    )
    SettingsActionRow(
        SettingsIcons.Legal, stringResource(R.string.report_preview), null,
        onClick = if (count == 0) null else ({
            scope.launch { preview = withContext(Dispatchers.IO) { CrashLog.fullText(container.vault) } }
        }),
    )
    SettingsActionRow(
        SettingsIcons.Report, stringResource(R.string.report_send), stringResource(R.string.report_send_sub),
        // First ask for confirmation (with the guarantee: no personal data), then open the mail app.
        onClick = if (count == 0) null else ({ confirmSend = true }),
    )
    if (confirmSend) {
        CrashReportDialog(
            afterCrash = false,
            onSend = {
                confirmSend = false
                scope.launch { sendCrashLog(context, res) }
            },
            onDismiss = { confirmSend = false },
        )
    }
    SettingsActionRow(
        SettingsIcons.Block, stringResource(R.string.report_clear), null,
        onClick = if (count == 0) null else ({
            scope.launch {
                withContext(Dispatchers.IO) {
                    CrashLog.clear(container.vault)
                    File(context.cacheDir, "report").deleteRecursively()
                }
                count = 0
                Toast.makeText(context, R.string.report_cleared, Toast.LENGTH_SHORT).show()
            }
        }),
    )

    // DEBUG ONLY: test error to check the log (does not exist in release).
    if (com.example.tuio.BuildConfig.DEBUG) {
        TextButton(onClick = { throw IllegalStateException("crash di prova con dati finti: Bea +39 333") }) {
            Text("Test crash (debug only)")
        }
    }

    preview?.let { text ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(stringResource(R.string.report_preview)) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Text(
                            text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { preview = null }) { Text(stringResource(R.string.action_close)) } },
        )
    }
}

private fun Modifier.padding4(): Modifier = this.padding(horizontal = 4.dp, vertical = 4.dp)

/**
 * After an error (at the next launch, with Kumo unlocked): ask ONCE whether to send the log, with
 * the guarantee that it contains no personal data. Cancel = nothing is sent; the log stays
 * (encrypted) and can be sent later from Settings → Report a problem.
 */
@Composable
internal fun CrashReportPrompt() {
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val container = appContainer()
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        ask = withContext(Dispatchers.IO) { runCatching { CrashLog.unprompted(container.vault) > 0 }.getOrDefault(false) }
    }
    if (!ask) return
    val answered = {
        ask = false
        scope.launch(Dispatchers.IO) { runCatching { CrashLog.markPrompted(container.vault) } }
    }
    CrashReportDialog(
        afterCrash = true,
        onSend = {
            answered()
            scope.launch { sendCrashLog(context, res) }
        },
        onDismiss = { answered() },
    )
}

/** Confirmation before sending: explanation, personal-data guarantee, Send / Cancel. */
@Composable
private fun CrashReportDialog(afterCrash: Boolean, onSend: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (afterCrash) R.string.report_ask_title_crash else R.string.report_ask_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.report_ask_text), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.report_privacy),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 12.dp),
                )
                if (afterCrash) {
                    Text(
                        stringResource(R.string.report_ask_later),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onSend) { Text(stringResource(R.string.report_ask_send)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/**
 * Encrypts the log with the developer's public key and opens the mail app with the file
 * attached: the user sees the email and decides whether to send it.
 */
private suspend fun sendCrashLog(context: android.content.Context, res: android.content.res.Resources) {
    val container = (context.applicationContext as com.example.tuio.TuIoApp).container
    val uri = withContext(Dispatchers.IO) {
        val text = CrashLog.fullText(container.vault)
        val dir = File(context.cacheDir, "report").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "kumo-errors.kumolog")
        file.writeBytes(CrashLog.encryptForDeveloper(context, text))
        FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/octet-stream"
        putExtra(Intent.EXTRA_EMAIL, arrayOf(CrashLog.EMAIL))
        putExtra(Intent.EXTRA_SUBJECT, res.getString(R.string.report_subject))
        putExtra(Intent.EXTRA_TEXT, res.getString(R.string.report_body))
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Mail apps only (not chat, cloud or Kumo itself).
        selector = Intent(Intent.ACTION_SENDTO, "mailto:".toUri())
    }
    try {
        context.startActivity(Intent.createChooser(send, res.getString(R.string.report_send)))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.report_no_app, Toast.LENGTH_LONG).show()
    }
}
