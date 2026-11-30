package com.example.tuio.ui.chat

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.example.tuio.R
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.ChatBackground
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Wallpapers made for Kumo, each in a portrait and a landscape version (phone, tablet, rotated
 * screen): the one matching the shape of the space to fill is used.
 */
enum class WallpaperPreset(
    val id: String, @StringRes val label: Int,
    @DrawableRes val portrait: Int, @DrawableRes val landscape: Int,
    /** Light thumbnail for the picker (does not load the full image). */
    @DrawableRes val thumb: Int,
) {
    MIDNIGHT("midnight", R.string.wall_midnight, R.drawable.wall_1_v, R.drawable.wall_1_o, R.drawable.wall_1_t),
    CYBER_WAVE("cyber", R.string.wall_cyber, R.drawable.wall_2_v, R.drawable.wall_2_o, R.drawable.wall_2_t),
    SUNSET("sunset", R.string.wall_sunset, R.drawable.wall_3_v, R.drawable.wall_3_o, R.drawable.wall_3_t),
    FRESH("fresh", R.string.wall_fresh, R.drawable.wall_4_v, R.drawable.wall_4_o, R.drawable.wall_4_t),
    BLUE_WAVES("bluewaves", R.string.wall_blue_waves, R.drawable.wall_5_v, R.drawable.wall_5_o, R.drawable.wall_5_t);

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
    }
}

/**
 * Wallpaper per the setting: "" = solid color (default), "p:<name>" = one of ours,
 * "i:<key>" = image chosen by the user (encrypted in Kumo's storage).
 * [dim] = how much to darken it (0 = not at all): the chat list darkens it more, because the text
 * sits directly on the wallpaper. Always clipped to its bounds: it never goes under the bars.
 */
@Composable
fun ChatBackdrop(spec: String, modifier: Modifier = Modifier, dim: Float = 0f) {
    Box(modifier.clipToBounds().background(ChatBackground)) {
        when {
            spec.startsWith("p:") -> WallpaperPreset.of(spec.removePrefix("p:"))?.let { WallpaperArt(it, Modifier.fillMaxSize()) }
            spec.startsWith("i:") -> {
                val key = spec.removePrefix("i:")
                val attachments = appContainer().attachments
                val bmp by produceState<android.graphics.Bitmap?>(null, key) {
                    value = withContext(Dispatchers.IO) { runCatching { attachments.thumbnail(key, 1600) }.getOrNull() }
                }
                bmp?.let {
                    Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    // The user's photos slightly darker: messages stay readable on any photo.
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
                }
            }
        }
        if (dim > 0f && spec.isNotEmpty()) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
    }
}

/** Thumbnail of a wallpaper (for the picker). */
@Composable
fun WallpaperThumb(preset: WallpaperPreset, modifier: Modifier = Modifier) {
    Image(painterResource(preset.thumb), contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier.clipToBounds())
}

/** A preset wallpaper: portrait or landscape version depending on the space. */
@Composable
fun WallpaperArt(preset: WallpaperPreset, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.clipToBounds()) {
        val landscape = maxWidth > maxHeight
        Image(
            painterResource(if (landscape) preset.landscape else preset.portrait),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
