package com.influentcoder.expenses.ui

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

private val Light = lightColorScheme(
    primary = Color(0xFF14524A), onPrimary = Color.White,
    primaryContainer = Color(0xFFC3E8DF), onPrimaryContainer = Color(0xFF00201B),
    secondary = Color(0xFF4A635D), tertiary = Color(0xFF44617A),
    secondaryContainer = Color(0xFFD9E6E1), onSecondaryContainer = Color(0xFF131E1B),
    background = Color(0xFFF7F9F7), onBackground = Color(0xFF181C1B),
    surface = Color(0xFFF7F9F7), onSurface = Color(0xFF181C1B),
    surfaceVariant = Color(0xFFDFE5E1), onSurfaceVariant = Color(0xFF444B48),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF1F4F1),
    surfaceContainer = Color(0xFFEBEFEC), surfaceContainerHigh = Color(0xFFE4E9E5),
    surfaceContainerHighest = Color(0xFFDEE3E0), outline = Color(0xFF747C78), outlineVariant = Color(0xFFC3CAC6),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF93D3C6), onPrimary = Color(0xFF003730),
    primaryContainer = Color(0xFF14524A), onPrimaryContainer = Color(0xFFC3E8DF),
    secondary = Color(0xFFB1CCC4), tertiary = Color(0xFFABCAE6),
    secondaryContainer = Color(0xFF34423E), onSecondaryContainer = Color(0xFFD9E6E1),
    background = Color(0xFF101412), onBackground = Color(0xFFE0E4E1),
    surface = Color(0xFF101412), onSurface = Color(0xFFE0E4E1),
    surfaceVariant = Color(0xFF424946), onSurfaceVariant = Color(0xFFC2C9C5),
    surfaceContainerLowest = Color(0xFF0B0F0D), surfaceContainerLow = Color(0xFF181C1B),
    surfaceContainer = Color(0xFF1C211F), surfaceContainerHigh = Color(0xFF272B29),
    surfaceContainerHighest = Color(0xFF313634), outline = Color(0xFF8C938F), outlineVariant = Color(0xFF424946),
)

@Composable
fun ExpensesTheme(dark: Boolean = isSystemInDarkTheme(), dynamic: Boolean = Build.VERSION.SDK_INT >= 31, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = when {
        dynamic && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = colors, content = content)
}
