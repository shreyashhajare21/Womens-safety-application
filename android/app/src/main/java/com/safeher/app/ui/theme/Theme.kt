package com.safeher.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val SafeHerPink = Color(0xFFE6265B)
val SafeHerPinkDark = Color(0xFFB81447)
val SafeHerBg = Color(0xFF12121A)
val SafeHerCard = Color(0xFF1C1C28)
val SafeHerGreen = Color(0xFF3ECF8E)

private val DarkColors = darkColorScheme(
    primary = SafeHerPink,
    secondary = SafeHerPinkDark,
    background = SafeHerBg,
    surface = SafeHerCard,
)

@Composable
fun SafeHerPlusTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        typography = MaterialTheme.typography,
        content = content
    )
}
