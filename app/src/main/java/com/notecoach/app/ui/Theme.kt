package com.notecoach.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Scheme = darkColorScheme(
    primary = Color(0xFF7FC8FF),
    onPrimary = Color(0xFF001B2E),
    secondary = Color(0xFF4ADE80),
    onSecondary = Color(0xFF002E0E),
    background = Color(0xFF0B1020),
    onBackground = Color(0xFFE3E8F5),
    surface = Color(0xFF141A2E),
    onSurface = Color(0xFFE3E8F5),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF2B0000),
    surfaceVariant = Color(0xFF20273F),
    onSurfaceVariant = Color(0xFFBFC7DF),
)

@Composable
fun NoteCoachTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, content = content)
}