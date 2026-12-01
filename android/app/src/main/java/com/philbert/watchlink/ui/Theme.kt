package com.philbert.watchlink.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Paper = Color(0xFFF4F1EA)
val Ink = Color(0xFF1C1B19)
val Moss = Color(0xFF0E6B4F)
val MossDark = Color(0xFF14382C)
val Clay = Color(0xFF8A4B08)
val CardWhite = Color(0xFFFFFCF7)
val Line = Color(0xFFE2DDD4)

private val colors = lightColorScheme(
    primary = Moss,
    onPrimary = Color.White,
    secondary = MossDark,
    onSecondary = Color.White,
    background = Paper,
    onBackground = Ink,
    surface = CardWhite,
    onSurface = Ink,
    error = Clay,
    onError = Color.White,
)

@Composable
fun WatchLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}
