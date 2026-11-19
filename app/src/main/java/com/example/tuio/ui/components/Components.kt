package com.example.tuio.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.tuio.AppContainer
import com.example.tuio.TuIoApp
import com.example.tuio.crypto.SafetyEmoji
import com.example.tuio.data.ConnectionMode
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

@Composable
fun appContainer(): AppContainer =
    (LocalContext.current.applicationContext as TuIoApp).container

/** QR code nero su bianco (sempre, anche in tema scuro, per essere leggibile dagli scanner). */
@Composable
fun QrCode(content: String, size: Dp = 260.dp, modifier: Modifier = Modifier) {
    val bitmap = remember(content) {
        val matrix = QRCodeWriter().encode(
            content, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2)
        )
        val bmp = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
        for (x in 0 until matrix.width) for (y in 0 until matrix.height) {
            bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
        bmp.asImageBitmap()
    }
    Image(
        bitmap = bitmap,
        contentDescription = stringResource(R.string.qr_invite_description),
        filterQuality = FilterQuality.None,
        modifier = modifier
            .size(size)
            .background(androidx.compose.ui.graphics.Color.White, RoundedCornerShape(12.dp))
            .padding(8.dp),
    )
}

/** Scelta Veloce / Invisibile con spiegazione delle differenze. */
@Composable
fun ModeSelector(selected: ConnectionMode, onSelect: (ConnectionMode) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ModeOption(
            selected = selected == ConnectionMode.FAST,
            onClick = { onSelect(ConnectionMode.FAST) },
            title = stringResource(R.string.mode_fast_option_title),
            body = stringResource(R.string.mode_fast_option_body),
        )
        ModeOption(
            selected = selected == ConnectionMode.HIDDEN,
            onClick = { onSelect(ConnectionMode.HIDDEN) },
            title = stringResource(R.string.mode_hidden_option_title),
            body = stringResource(R.string.mode_hidden_option_body),
        )
    }
}

@Composable
private fun ModeOption(selected: Boolean, onClick: () -> Unit, title: String, body: String) {
    OutlinedCard(
        border = BorderStroke(
            if (selected) 2.dp else 1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(end = 8.dp, top = 2.dp))
            Column {
                Text(title, fontWeight = FontWeight.Bold)
                Text(body, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun ConnectionMode.label(): String = stringResource(
    when (this) {
        ConnectionMode.FAST -> R.string.mode_fast
        ConnectionMode.HIDDEN -> R.string.mode_hidden
    }
)

/** I 6 simboli del codice di sicurezza, con il nome da leggere a voce. */
@Composable
fun SafetyCodeView(code: List<SafetyEmoji>, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        val names = stringArrayResource(R.array.sas_names)
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            code.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    row.forEach { e ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(6.dp)) {
                            Text(e.emoji, fontSize = 34.sp)
                            Text(names.getOrElse(e.index) { "" }, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}

/** Riquadro informativo/di avviso usato in più schermate. */
@Composable
fun InfoBox(text: String, warning: Boolean = false, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (warning) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = if (warning) MaterialTheme.colorScheme.onErrorContainer
            else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
    }
}
