package com.example.tuio.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.Contact
import com.example.tuio.ui.theme.Accent

/**
 * Chat in cui tutto (messaggi, file, chiamate) passa SOLO da Tor: contatti Invisibili e gruppi
 * (che usano sempre l'identità Invisibile). La Cassaforte non viaggia in rete: niente scudo.
 */
val Contact.isTorOnly: Boolean get() = !isVault && (isGroup || mode == ConnectionMode.HIDDEN)

/** Scudo verde con lucchetto accanto al nome: "chat sicura, solo Tor". */
@Composable
fun SecureBadge(
    size: Dp = 15.dp,
    modifier: Modifier = Modifier,
    /** Verde di default; bianco sulla barra rossa delle chat sicure (contrasto). */
    tint: androidx.compose.ui.graphics.Color = Accent,
) {
    Icon(
        KumoIcons.Shield,
        contentDescription = stringResource(R.string.secure_badge_desc),
        tint = tint,
        modifier = modifier.size(size),
    )
}

/** Pallino con la fotocamera sull'avatar: "cambia foto" (profilo, gruppo). */
@Composable
fun CameraBadge(contentDescription: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClickLabel = contentDescription, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(KumoIcons.Camera, contentDescription = contentDescription, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp))
    }
}
