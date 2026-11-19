package com.example.tuio.ui.contacts

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.example.tuio.R
import com.example.tuio.invite.Invite
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/**
 * Restituisce una funzione che apre lo scanner QR. La fotocamera viene richiesta solo ora,
 * e l'immagine non viene mai salvata: si legge solo il contenuto del codice.
 */
@Composable
fun rememberQrScanner(isOwn: (Invite) -> Boolean, onInvite: (Invite) -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@rememberLauncherForActivityResult
        val invite = Invite.parse(text)
        when {
            invite == null -> Toast.makeText(context, R.string.scan_not_tuio, Toast.LENGTH_LONG).show()
            isOwn(invite) -> Toast.makeText(context, R.string.scan_own, Toast.LENGTH_LONG).show()
            else -> onInvite(invite)
        }
    }
    val prompt = androidx.compose.ui.res.stringResource(R.string.scan_prompt)
    return {
        launcher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt(prompt)
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }
}
