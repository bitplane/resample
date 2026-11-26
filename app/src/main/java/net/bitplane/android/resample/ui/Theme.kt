package net.bitplane.android.resample.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** The dark studio look: the waveform is the brightest thing on screen. */
object Studio {
    val background = Color(0xFF111316)
    val surface = Color(0xFF1A1D22)
    val lane = Color(0xFF15181C)
    val grid = Color(0xFF2A3038)
    val text = Color(0xFFD8DEE5)
    val dim = Color(0xFF808A96)
    val wave = Color(0xFF45C9BC)
    val waveSelected = Color(0xFFE4FFFB)
    val accent = Color(0xFF4DA3FF)
    val selection = accent.copy(alpha = 0.22f)
    val cursor = Color(0xFFFFFFFF)
    val playhead = Color(0xFFFFB020)
    val record = Color(0xFFE5483F)
}

@Composable
fun ResampleTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Studio.accent,
        background = Studio.background,
        surface = Studio.surface,
        surfaceContainer = Studio.surface,
        onBackground = Studio.text,
        onSurface = Studio.text,
        onSurfaceVariant = Studio.dim,
        error = Studio.record,
    ),
    content = content,
)
