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
 * Chats where everything (messages, files, calls) goes ONLY through Tor: Invisible contacts and
 * groups (which always use the Invisible identity). The Vault never travels the network: no shield.
 */
val Contact.isTorOnly: Boolean get() = !isVault && (isGroup || mode == ConnectionMode.HIDDEN)

/** Green shield with padlock next to the name: "secure chat, Tor only". */
@Composable
fun SecureBadge(
    size: Dp = 15.dp,
    modifier: Modifier = Modifier,
    /** Green by default; white on the red bar of secure chats (contrast). */
    tint: androidx.compose.ui.graphics.Color = Accent,
) {
    Icon(
        KumoIcons.Shield,
        contentDescription = stringResource(R.string.secure_badge_desc),
        tint = tint,
        modifier = modifier.size(size),
    )
}

/** Camera dot on the avatar: "change photo" (profile, group). */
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
