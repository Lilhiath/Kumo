package com.example.tuio.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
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
fun SecureBadge(size: Dp = 15.dp, modifier: Modifier = Modifier) {
    Icon(
        KumoIcons.Shield,
        contentDescription = stringResource(R.string.secure_badge_desc),
        tint = Accent,
        modifier = modifier.size(size),
    )
}
