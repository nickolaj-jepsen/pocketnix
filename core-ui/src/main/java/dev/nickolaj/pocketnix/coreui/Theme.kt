package dev.nickolaj.pocketnix.coreui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext

/** What is on or connected: Material has no colour for it, and the accent is for what wants attention. */
val ColorScheme.on: Color get() = if (surface.luminance() > 0.5f) Color(0xFF2E7D32) else Color(0xFF81C784)

/** The app's Material theme: the system's dynamic colours. */
@Composable
fun PocketnixTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, content = content)
}
