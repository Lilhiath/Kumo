package app.kumo.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// Same palette as the phone app (app/src/main/java/com/example/tuio/ui/theme/Color.kt).
val ChatBackground = Color(0xFF0B141A)
val SurfaceColor = Color(0xFF111B21)
val Bar = Color(0xFF1F2C34)
/** Rows of the chat lists: rounded cards, not full-width strips. */
val ChatRowShape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp)
val Accent = Color(0xFF00A884)
val AccentDark = Color(0xFF005C4B)
val TextPrimary = Color(0xFFE9EDEF)
val TextSecondary = Color(0xFF8696A0)
val Danger = Color(0xFFF15C6D)

private val KumoColors = darkColorScheme(
    primary = Accent,
    onPrimary = ChatBackground,
    secondary = Accent,
    background = SurfaceColor,
    onBackground = TextPrimary,
    surface = SurfaceColor,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary,
    surfaceContainer = Bar,
    surfaceContainerHigh = Bar,
    error = Danger,
)

@Composable
fun KumoTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = KumoColors, content = content)
