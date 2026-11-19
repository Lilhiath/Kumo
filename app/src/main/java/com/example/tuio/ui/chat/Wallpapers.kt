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
 * Sfondi preparati per Kumo, ognuno in versione verticale e orizzontale (telefono, tablet,
 * schermo ruotato): si usa quella adatta alla forma dello spazio da riempire.
 */
enum class WallpaperPreset(
    val id: String, @StringRes val label: Int,
    @DrawableRes val portrait: Int, @DrawableRes val landscape: Int,
    /** Miniatura leggera per la scelta (non carica l'immagine intera). */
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
 * Sfondo secondo l'impostazione: "" = tinta unita (predefinito), "p:<nome>" = uno dei nostri,
 * "i:<chiave>" = immagine scelta dall'utente (cifrata nell'archivio di Kumo).
 * [dim] = quanto scurirlo (0 = per niente): l'elenco chat lo scurisce di più, perché il testo sta
 * direttamente sopra lo sfondo. Sempre ritagliato ai suoi bordi: non finisce mai sotto le barre.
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
                    // Le foto dell'utente un po' più scure: i messaggi restano leggibili con qualunque foto.
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
                }
            }
        }
        if (dim > 0f && spec.isNotEmpty()) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
    }
}

/** Miniatura di uno sfondo (per la scelta). */
@Composable
fun WallpaperThumb(preset: WallpaperPreset, modifier: Modifier = Modifier) {
    Image(painterResource(preset.thumb), contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier.clipToBounds())
}

/** Uno sfondo preimpostato: versione verticale o orizzontale secondo lo spazio. */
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
