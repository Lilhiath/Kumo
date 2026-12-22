package app.kumo.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kumo.desktop.link.LinkStore
import app.kumo.desktop.link.Pairing
import app.kumo.desktop.link.PhoneLink
import app.kumo.desktop.link.PhoneSession
import app.kumo.desktop.link.PhoneState
import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import com.example.tuio.link.LinkProtocol
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** QR code drawn as squares (dark on white, with the quiet zone). */
@Composable
fun QrImage(text: String, size: Dp) {
    val matrix = remember(text) {
        QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0),
        )
    }
    Box(Modifier.size(size).background(Color.White, RoundedCornerShape(12.dp)).padding(16.dp)) {
        Canvas(Modifier.size(size - 32.dp)) {
            val cell = this.size.width / matrix.width
            for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
                if (matrix[x, y]) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
            }
        }
    }
}

/** Shows the QR the phone scans to link this computer. */
@Composable
fun PairScreen(tor: TorRuntime, store: LinkStore, onLinked: (PhoneLink) -> Unit, onBack: () -> Unit) {
    val torState by tor.state.collectAsState()
    var pairing by remember { mutableStateOf<Pairing?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(torState == TorState.Online, attempt) {
        if (torState != TorState.Online) return@LaunchedEffect
        error = null
        val p = runCatching { Pairing.start(tor, store) }.getOrElse { error = it.message; return@LaunchedEffect }
        pairing = p
        // Development: the QR text on the console, to pair with an emulator (no camera on the screen).
        // Never in the installed app (its launcher sets jpackage.app-path): the QR holds the pairing secret.
        if (System.getenv("KUMO_DEBUG") == "1" && System.getProperty("jpackage.app-path") == null) println("KUMO_QR " + p.qr.encode())
        runCatching { p.await() }
            .onSuccess { onLinked(it) }
            .onFailure { if (it !is kotlinx.coroutines.CancellationException) error = it.message }
    }
    DisposableEffect(Unit) { onDispose { pairing?.close() } }

    Row(horizontalArrangement = Arrangement.spacedBy(48.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(380.dp)) {
            Text(t("Collega il tuo telefono"), color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(20.dp))
            for ((i, step) in listOf(
                t("Apri Kumo sul telefono"),
                t("Impostazioni → Computer collegati"),
                t("Tocca \"Collega un computer\" e inquadra questo QR"),
                t("Controlla che il telefono mostri lo stesso codice"),
            ).withIndex()) {
                Text("${i + 1}.  $step", color = TextSecondary, modifier = Modifier.padding(vertical = 4.dp))
            }
            Text(
                t("Oppure inquadra il QR con la fotocamera del telefono: si apre Kumo (versione 1.20.2 o successiva)."),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp),
            )
            Spacer(Modifier.height(20.dp))
            Text(
                t("Codice di questo computer: {0}", LinkProtocol.shortCode(store.deviceKey.publicKey)),
                color = TextPrimary, style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(24.dp))
            OutlinedButton({ pairing?.close(); onBack() }) { Text(t("Indietro"), color = Accent) }
        }
        Box(Modifier.size(320.dp), contentAlignment = Alignment.Center) {
            val p = pairing
            when {
                error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(t("Collegamento non riuscito: {0}", error), color = Danger, textAlign = TextAlign.Center)
                    TextButton({ pairing?.close(); pairing = null; attempt++ }) { Text(t("Nuovo QR"), color = Accent) }
                }
                p != null -> QrImage(p.qr.encode(), 320.dp)
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent)
                    Spacer(Modifier.height(12.dp))
                    Text(if (torState == TorState.Online) t("Preparo il QR…") else t("In attesa di Tor…"), color = TextSecondary)
                }
            }
        }
    }
}

/** Linked mode: the phone this computer uses, and the live connection to it. */
@Composable
fun LinkedScreen(session: PhoneSession, phone: PhoneLink, onUnlink: () -> Unit) {
    val state by session.state.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        val (dot, text) = when (val s = state) {
            PhoneState.Connecting -> Color(0xFFE0A030) to t("Connessione a {0}…", phone.name)
            is PhoneState.Connected -> Color(0xFF4CAF50) to t("Collegato a {0}", s.phoneName)
            is PhoneState.Unreachable -> Color(0xFFE0A030) to t("{0} non raggiungibile, riprovo…", phone.name)
            PhoneState.Removed -> Danger to t("{0} ha rimosso questo computer", phone.name)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).background(dot, CircleShape))
            Spacer(Modifier.width(12.dp))
            Text(text, color = TextPrimary, style = MaterialTheme.typography.headlineSmall)
        }
        Spacer(Modifier.height(12.dp))
        Text(
            if (state is PhoneState.Removed) t("Per usarlo di nuovo, collegalo un'altra volta.")
            else t("Le chat arriveranno nel prossimo passo. Il telefono vede questo computer nei computer collegati, con il registro degli accessi."),
            color = TextSecondary, textAlign = TextAlign.Center, modifier = Modifier.width(520.dp),
        )
        Spacer(Modifier.height(28.dp))
        OutlinedButton({ if (state is PhoneState.Removed) onUnlink() else confirm = true }) {
            Text(if (state is PhoneState.Removed) t("Collega di nuovo") else t("Scollega questo computer"), color = Accent)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(t("Scollegare questo computer?")) },
        text = { Text(t("Il computer dimentica il telefono. Rimuovilo anche dal telefono (Impostazioni → Computer collegati).")) },
        confirmButton = { TextButton({ confirm = false; onUnlink() }) { Text(t("Scollega"), color = Danger) } },
        dismissButton = { TextButton({ confirm = false }) { Text(t("Annulla")) } },
    )
}
