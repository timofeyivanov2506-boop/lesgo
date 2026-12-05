package com.klipper.app.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val Scheme = darkColorScheme(
    primary = Color(0xFFB39DFF),
    onPrimary = Color(0xFF1B0B4D),
    primaryContainer = Color(0xFF3A2D78),
    onPrimaryContainer = Color(0xFFE6DEFF),
    secondary = Color(0xFF6FE3C1),
    onSecondary = Color(0xFF00382B),
    background = Color(0xFF0E0E13),
    surface = Color(0xFF17171F),
    surfaceVariant = Color(0xFF23232F),
    onSurfaceVariant = Color(0xFFB8B8C8),
    onBackground = Color(0xFFECECF4),
    onSurface = Color(0xFFECECF4),
    error = Color(0xFFFF8A8A)
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp)
)

@Composable
fun KlipperTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = Scheme, shapes = AppShapes, content = content)
