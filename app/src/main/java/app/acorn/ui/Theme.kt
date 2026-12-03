package app.acorn.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF8A5A2B),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDDB8),
    onPrimaryContainer = Color(0xFF2E1500),
    secondary = Color(0xFF5B6B3C),
    secondaryContainer = Color(0xFFDDE8B8),
    background = Color(0xFFFFFBF7),
    surface = Color(0xFFFFFBF7),
    surfaceVariant = Color(0xFFF2DFD0),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFF1BB84),
    onPrimary = Color(0xFF4A2800),
    primaryContainer = Color(0xFF6A3E10),
    onPrimaryContainer = Color(0xFFFFDDB8),
    secondary = Color(0xFFC1CC9E),
    secondaryContainer = Color(0xFF434F27),
    background = Color(0xFF1F1B16),
    surface = Color(0xFF1F1B16),
    surfaceVariant = Color(0xFF4F4338),
)

@Composable
fun AcornTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}
