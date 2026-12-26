package live.koharu.pcremote.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF0071E3),
    onPrimary = Color.White,
    primaryContainer = Color(0x1F0071E3),
    onPrimaryContainer = Color(0xFF0051A8),
    background = Color(0xFFF5F5F7),
    onBackground = Color(0xFF1D1D1F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1D1D1F),
    surfaceVariant = Color(0xFFECECF0),
    onSurfaceVariant = Color(0xFF6E6E73),
    outline = Color(0x14000000),
    outlineVariant = Color(0x14000000),
    error = Color(0xFFFF3B30),
    onError = Color.White,
    errorContainer = Color(0x1AFF3B30),
    onErrorContainer = Color(0xFFFF3B30),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF0A84FF),
    onPrimary = Color.White,
    primaryContainer = Color(0x330A84FF),
    onPrimaryContainer = Color(0xFF9CCBFF),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF5F5F7),
    surface = Color(0xFF1C1C1E),
    onSurface = Color(0xFFF5F5F7),
    surfaceVariant = Color(0xFF2C2C2E),
    onSurfaceVariant = Color(0xFF98989D),
    outline = Color(0x1FFFFFFF),
    outlineVariant = Color(0x1FFFFFFF),
    error = Color(0xFFFF453A),
    onError = Color.White,
    errorContainer = Color(0x33FF453A),
    onErrorContainer = Color(0xFFFF6961),
)

@Composable
fun PcRemoteTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
