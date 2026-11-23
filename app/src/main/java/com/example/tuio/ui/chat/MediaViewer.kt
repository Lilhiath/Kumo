package com.example.tuio.ui.chat

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role

import android.graphics.Bitmap
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.view.WindowManager
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.example.tuio.BuildConfig
import com.example.tuio.security.hideFromNonAccessibilityTools
import com.example.tuio.R
import com.example.tuio.ui.theme.Accent

/**
 * Le finestre di dialogo (schermo intero) sono finestre separate: NON ereditano il FLAG_SECURE
 * dell'activity. Va rimesso qui, altrimenti foto e video a schermo intero si potrebbero
 * fotografare o registrare. Nella build di debug resta libero (screenshot per Google Play).
 */
@Composable
fun SecureDialogWindow() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (!BuildConfig.DEBUG) {
            window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        // Anche le finestre separate sono nascoste ai finti servizi di accessibilità (Android 14+).
        (window?.decorView ?: view.rootView).hideFromNonAccessibilityTools()
        onDispose { }
    }
}

/**
 * Foto (o GIF) a schermo intero DENTRO Kumo: decifrata solo in memoria, nessuna copia su disco.
 * Pizzica o tocca due volte per ingrandire, trascina per spostarti, tocca per mostrare/nascondere
 * i pulsanti. [onOpenExternal] = "Apri con un'altra app" (con il suo avviso), [onSave] = Salva.
 */
@Composable
fun FullscreenImage(
    title: String,
    animated: Boolean,
    loadBitmap: suspend () -> Bitmap?,
    loadAnimated: suspend () -> Drawable?,
    onClose: () -> Unit,
    /** null = niente "apri con un'altra app" (es. "visualizza una volta"). */
    onOpenExternal: (() -> Unit)?,
    onSave: (() -> Unit)?,
) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SecureDialogWindow()
        BackHandler(onBack = onClose)
        val bitmap by produceState<Bitmap?>(null, title) { if (!animated) value = loadBitmap() }
        val drawable by produceState<Drawable?>(null, title) { if (animated) value = loadAnimated() }
        DisposableEffect(drawable) {
            // A schermo intero la GIF continua in loop (in chat invece si ferma dopo 4 giri).
            (drawable as? AnimatedImageDrawable)?.let {
                it.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                it.start()
            }
            onDispose { (drawable as? android.graphics.drawable.Animatable)?.stop() }
        }

        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        var area by remember { mutableStateOf(IntSize.Zero) }
        var showBars by remember { mutableStateOf(true) }

        // Lo spostamento non può far uscire l'immagine ingrandita dallo schermo.
        fun clamp(o: Offset, s: Float): Offset {
            val maxX = area.width * (s - 1f) / 2f
            val maxY = area.height * (s - 1f) / 2f
            return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { area = it }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { showBars = !showBars },
                        onDoubleTap = { tap ->
                            if (scale > 1f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                // Ingrandisce intorno al punto toccato.
                                val s = 2.5f
                                val center = Offset(area.width / 2f, area.height / 2f)
                                scale = s
                                offset = clamp((center - tap) * (s - 1f), s)
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val s = (scale * zoom).coerceIn(1f, 6f)
                        scale = s
                        offset = if (s == 1f) Offset.Zero else clamp(offset + pan, s)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val zoomed = Modifier
                .fillMaxSize()
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y)
            val b = bitmap
            val d = drawable
            when {
                b != null -> Image(b.asImageBitmap(), contentDescription = title, contentScale = ContentScale.Fit, modifier = zoomed)
                d != null -> AndroidView(
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            contentDescription = title
                            // I tocchi restano ai gesti di Compose (zoom, doppio tocco).
                            isClickable = false
                            isLongClickable = false
                        }
                    },
                    update = { iv ->
                        if (iv.drawable !== d) {
                            iv.setImageDrawable(d)
                            // GIF preparata nel processo isolato: in loop a schermo intero.
                            (d as? android.graphics.drawable.AnimationDrawable)?.start()
                        }
                    },
                    modifier = zoomed,
                )
                else -> CircularProgressIndicator(color = Accent)
            }

            if (showBars) {
                ViewerTopBar(
                    title = title,
                    externalLabel = stringResource(R.string.viewer_open_external),
                    onClose = onClose,
                    onOpenExternal = onOpenExternal,
                    onSave = onSave,
                )
            }
        }
    }
}

/** Barra in alto dei visualizzatori: ✕ chiudi, nome, ⬇ salva e "Apri con un'altra app". */
@Composable
internal fun ViewerTopBar(
    title: String?,
    externalLabel: String,
    onClose: () -> Unit,
    onOpenExternal: (() -> Unit)?,
    onSave: (() -> Unit)?,
) {
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                .padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ViewerButton("✕", androidx.compose.ui.res.stringResource(com.example.tuio.R.string.action_close), onClick = onClose)
            if (title != null) {
                Text(
                    title,
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (onSave != null) ViewerButton("⬇", androidx.compose.ui.res.stringResource(com.example.tuio.R.string.action_save), onClick = onSave)
            if (onOpenExternal != null) {
                Text(
                    "↗ $externalLabel",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.18f))
                        .clickable(onClick = onOpenExternal)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun ViewerButton(symbol: String, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.18f))
            .clickable(onClick = onClick)
            // TalkBack legge l'azione ("Chiudi", "Salva"), non il simbolo.
            .clearAndSetSemantics {
                contentDescription = label
                role = androidx.compose.ui.semantics.Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, color = Color.White, style = MaterialTheme.typography.titleMedium)
    }
}
