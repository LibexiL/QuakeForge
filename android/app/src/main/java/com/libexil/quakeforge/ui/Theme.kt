package com.libexil.quakeforge.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val Dark = darkColorScheme(
    primary = Color(0xFFE8E6E1), onPrimary = Color(0xFF0B0B0C),
    primaryContainer = Color(0xFF343438), onPrimaryContainer = Color(0xFFE8E6E1),
    secondary = Color(0xFFA5A39E), onSecondary = Color(0xFF0B0B0C),
    secondaryContainer = Color(0xFF343438), onSecondaryContainer = Color(0xFFE8E6E1),
    tertiary = Color(0xFFFF7A2B), onTertiary = Color(0xFF0B0B0C),
    background = Color(0xFF0B0B0C), onBackground = Color(0xFFE8E6E1),
    surface = Color(0xFF121214), onSurface = Color(0xFFE8E6E1),
    surfaceVariant = Color(0xFF1D1D20), onSurfaceVariant = Color(0xFFA5A39E),
    surfaceContainer = Color(0xFF161618), surfaceContainerHigh = Color(0xFF1D1D20),
    surfaceContainerHighest = Color(0xFF242427), surfaceContainerLow = Color(0xFF121214),
    outline = Color(0xFF45454A), outlineVariant = Color(0xFF2A2A2D),
)
private val Light = lightColorScheme(
    primary = Color(0xFFD6301F), secondary = Color(0xFF0A84FF), tertiary = Color(0xFFFF9500),
)

@Composable
fun QuakeTheme(theme: String, dynamic: Boolean, content: @Composable () -> Unit) {
    val dark = when (theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val ctx = LocalContext.current
    val scheme = when {
        dynamic && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
