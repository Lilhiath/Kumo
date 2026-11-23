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
 * Impostazioni → Segnala un problema: registro degli errori dell'app, SENZA dati personali.
 * Si vede per intero ciò che verrebbe inviato; l'allegato è cifrato per lo sviluppatore.
 */
@Composable
internal fun ReportSection() {
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val container = appContainer()
    val scope = rememberCoroutineScope()
    var count by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { count = withContext(Dispatchers.IO) { CrashLog.count(container.vault) } }

    // Dichiarazione ben visibile: mai dati personali.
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
        onClick = if (count == 0) null else ({
            scope.launch {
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
                    // Solo le app di posta (non chat, cloud o Kumo stessa).
                    selector = Intent(Intent.ACTION_SENDTO, "mailto:".toUri())
                }
                try {
                    context.startActivity(Intent.createChooser(send, res.getString(R.string.report_send)))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, R.string.report_no_app, Toast.LENGTH_LONG).show()
                }
            }
        }),
    )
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

    // SOLO DEBUG: errore di prova per verificare il registro (non esiste nella release).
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
