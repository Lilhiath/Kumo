package com.example.tuio.ui.components

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import com.example.tuio.data.Contact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Decrypted contact photos, kept in memory so they are not reread on every list scroll.
 * RAM only: gone when the app closes.
 */
private object AvatarCache {
    private val cache = LruCache<String, ImageBitmap>(64)
    fun get(key: String): ImageBitmap? = cache.get(key)
    fun put(key: String, bmp: ImageBitmap) { cache.put(key, bmp) }
}

/**
 * Full-screen profile photo (contact or group), view only: zoom with two fingers, close with ✕,
 * Back or a tap. Decrypted only in memory.
 */
@Composable
fun AvatarViewer(contact: Contact, onDismiss: () -> Unit) {
    val key = contact.avatarKey ?: return
    val store = appContainer().attachments
    val bmp by produceState(AvatarCache.get(key), key) {
        value = AvatarCache.get(key)
            ?: withContext(Dispatchers.IO) { store.loadAvatar(key) }?.asImageBitmap()?.also { AvatarCache.put(key, it) }
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        var scale by androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(1f) }
        var offset by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
        androidx.compose.foundation.layout.Box(
            Modifier
                .fillMaxSize()
                .background(androidx.compose.ui.graphics.Color.Black)
                .pointerInput(Unit) { detectTapGestures { onDismiss() } },
        ) {
            bmp?.let { image ->
                Image(
                    image,
                    contentDescription = contact.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .align(androidx.compose.ui.Alignment.Center)
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 4f)
                                offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
                            }
                        }
                        .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                )
            }
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                androidx.compose.material3.IconButton(onClick = onDismiss) {
                    androidx.compose.material3.Icon(
                        androidx.compose.material.icons.Icons.Default.Close,
                        contentDescription = androidx.compose.ui.res.stringResource(com.example.tuio.R.string.action_close),
                        tint = androidx.compose.ui.graphics.Color.White,
                    )
                }
                androidx.compose.material3.Text(
                    contact.name,
                    color = androidx.compose.ui.graphics.Color.White,
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Avatar of a group without a photo. */
@Composable
fun GroupAvatar(size: Dp = 48.dp, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(androidx.compose.ui.graphics.Color(0xFF2A3942)),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            KumoIcons.Group, contentDescription = null,
            tint = androidx.compose.ui.graphics.Color(0xFF9FB0BA),
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

/**
 * Contact avatar: the photo I chose (on this phone only) or, if none, the colored initial.
 */
@Composable
fun ContactAvatar(contact: Contact, size: Dp = 48.dp, modifier: Modifier = Modifier) {
    val key = contact.avatarKey
    if (key == null) {
        if (contact.isGroup) GroupAvatar(size, modifier) else Avatar(contact.name, size, modifier)
        return
    }
    val store = appContainer().attachments
    // With a new photo (new key) produceState restarts but keeps the previous value: the photo
    // must always be reloaded for the current key, otherwise the old one would stay until
    // leaving the screen.
    val bmp by produceState(AvatarCache.get(key), key) {
        value = AvatarCache.get(key)
            ?: withContext(Dispatchers.IO) { store.loadAvatar(key) }?.asImageBitmap()?.also { AvatarCache.put(key, it) }
    }
    val image = bmp
    if (image == null) {
        if (contact.isGroup) GroupAvatar(size, modifier) else Avatar(contact.name, size, modifier)
    } else {
        Image(
            image,
            contentDescription = contact.name,
            contentScale = ContentScale.Crop,
            // Round clip first, then any click: the ripple stays inside the circle.
            modifier = Modifier.size(size).clip(CircleShape).then(modifier),
        )
    }
}
