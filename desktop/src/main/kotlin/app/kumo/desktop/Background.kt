package app.kumo.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * What closing the window does: quit Kumo, or keep it running in the notification area (messages
 * keep arriving, notifications keep showing). Not a secret: a plain file in the data folder.
 * Until the user decides, closing asks.
 */
class ClosePreference(dir: File) {
    enum class Choice { QUIT, BACKGROUND }

    private val file = File(dir, "window.close")
    private var state by mutableStateOf(load())

    var value: Choice?
        get() = state
        set(v) {
            state = v
            runCatching {
                if (v == null) file.delete() else file.writeText(v.name.lowercase())
            }
        }

    private fun load(): Choice? = runCatching {
        when (file.takeIf { it.isFile }?.readText()?.trim()) {
            "background" -> Choice.BACKGROUND
            "quit" -> Choice.QUIT
            else -> null
        }
    }.getOrNull()
}

/** Asked when the window is closed and the user has not chosen yet. */
@Composable
fun CloseDialog(onBackground: (remember: Boolean) -> Unit, onQuit: (remember: Boolean) -> Unit, onCancel: () -> Unit) {
    var keep by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Chiudere Kumo?") },
        text = {
            Column {
                Text(
                    "Kumo può restare attivo nell'area di notifica, vicino all'orologio: i messaggi continuano " +
                        "ad arrivare e ricevi le notifiche. Se lo chiudi del tutto, i contatti non ti raggiungono " +
                        "finché non lo riapri.",
                    color = TextSecondary,
                )
                Spacer(Modifier.height(12.dp))
                Row(Modifier.clickable { keep = !keep }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keep, { keep = it }, colors = CheckboxDefaults.colors(checkedColor = Accent))
                    Text("Ricorda la scelta (si cambia dal menu dell'icona di Kumo)", color = TextSecondary)
                }
            }
        },
        confirmButton = {
            Button({ onBackground(keep) }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text("Lascia attivo") }
        },
        dismissButton = {
            TextButton({ onQuit(keep) }) { Text("Chiudi del tutto", color = Danger) }
        },
    )
}
