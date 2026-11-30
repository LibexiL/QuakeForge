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
    primary = Color(0xFFFF9F0A), onPrimary = Color(0xFF1C1300),
    secondary = Color(0xFF64D2FF), tertiary = Color(0xFFFF453A),
    background = Color(0xFF10141A), onBackground = Color(0xFFE6E9EF),
    surface = Color(0xFF151A21), onSurface = Color(0xFFE6E9EF),
    surfaceVariant = Color(0xFF1E242D), onSurfaceVariant = Color(0xFFAEB5BF),
    surfaceContainer = Color(0xFF181D24), surfaceContainerHigh = Color(0xFF1E242D),
    surfaceContainerHighest = Color(0xFF242B35), surfaceContainerLow = Color(0xFF141920),
    outline = Color(0xFF3A424E), outlineVariant = Color(0xFF2C333E),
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
