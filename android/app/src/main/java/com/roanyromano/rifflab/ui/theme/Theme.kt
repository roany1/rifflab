package com.roanyromano.rifflab.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Amber = Color(0xFFFFB300)
val Sky = Color(0xFF4FC3F7)
val Coral = Color(0xFFFF7043)

private val Scheme = darkColorScheme(
    primary = Amber,
    onPrimary = Color(0xFF1A1200),
    secondary = Sky,
    tertiary = Coral,
    background = Color(0xFF121212),
    surface = Color(0xFF1C1C1C),
    surfaceVariant = Color(0xFF262626),
    onSurface = Color(0xFFEDEDED),
    onSurfaceVariant = Color(0xFFB8B8B8),
)

@Composable
fun RiffLabTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, content = content)
}
