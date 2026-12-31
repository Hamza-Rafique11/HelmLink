package local.helmlink.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val HlBg = Color(0xFF0B1118)
val HlSurface = Color(0xFF121B26)
val HlSurface2 = Color(0xFF192534)
val HlBorder = Color(0xFF243447)
val HlAccent = Color(0xFF38BDF8)
val HlAccentInk = Color(0xFF04131D)
val HlInk = Color(0xFFEEF4FA)
val HlMuted = Color(0xFF8FA3B8)
val HlOk = Color(0xFF34D399)
val HlWarn = Color(0xFFFBBF24)
val HlDanger = Color(0xFFF87171)

private val HelmLinkDarkColors = darkColorScheme(
    primary = HlAccent,
    onPrimary = HlAccentInk,
    background = HlBg,
    onBackground = HlInk,
    surface = HlSurface,
    onSurface = HlInk,
    surfaceVariant = HlSurface2,
    onSurfaceVariant = HlMuted,
    error = HlDanger,
    outline = HlBorder
)

@Composable
fun HelmLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HelmLinkDarkColors,
        content = content
    )
}
