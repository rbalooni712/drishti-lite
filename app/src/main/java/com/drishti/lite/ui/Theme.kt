package com.drishti.lite.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import com.drishti.lite.core.Threat

/**
 * Tactical instrument palette: muted phosphor on near-black, the look of a
 * field receiver rather than a consumer app. Colours are deliberately
 * desaturated — readable in the dark, and not tiring over a long watch.
 */
object DColors {
    val Bg = Color(0xFF060A0C)          // near black, faint blue-green cast
    val Panel = Color(0xFF0C1316)       // instrument face
    val PanelHi = Color(0xFF121B20)     // raised block
    val Line = Color(0xFF1E2C32)        // panel edges
    val Grid = Color(0xFF18262B)        // graticule

    val Phosphor = Color(0xFF76C7A1)    // primary readout, muted mint
    val PhosphorDim = Color(0xFF3F6F5C)
    val Ice = Color(0xFF6FA8BF)         // secondary trace, dull cyan
    val Amber = Color(0xFFC9972F)       // caution
    val Ember = Color(0xFFD2763F)       // warning
    val Crimson = Color(0xFFC4545F)     // alert, dull red

    val Text = Color(0xFFB8C7CC)
    val TextDim = Color(0xFF6E838A)

    // Spectrum traces
    val TracePeak = Color(0xFFD9A05B)   // peak hold, warm
    val TraceAvg = Color(0xFF76C7A1)    // average, phosphor
    val TraceFloor = Color(0xFF4A6168)  // learned noise floor
    val TraceThresh = Color(0xFF8E5560) // detection threshold

    fun threat(t: Threat): Color = when (t) {
        Threat.CLEAR -> Phosphor
        Threat.WATCH -> Amber
        Threat.WARNING -> Ember
        Threat.ALERT -> Crimson
    }

    /** Dim fill behind a threat banner, so the text stays readable. */
    fun threatFill(t: Threat): Color = threat(t).copy(alpha = 0.16f)
}

private val Mono = FontFamily.Monospace

private val tacticalType = Typography(
    bodyLarge = TextStyle(fontFamily = Mono, fontSize = 14.sp),
    bodyMedium = TextStyle(fontFamily = Mono, fontSize = 13.sp),
    bodySmall = TextStyle(fontFamily = Mono, fontSize = 11.sp),
    labelLarge = TextStyle(fontFamily = Mono, fontSize = 13.sp),
    labelMedium = TextStyle(fontFamily = Mono, fontSize = 11.sp),
    labelSmall = TextStyle(fontFamily = Mono, fontSize = 10.sp),
    titleLarge = TextStyle(fontFamily = Mono, fontSize = 19.sp),
    titleMedium = TextStyle(fontFamily = Mono, fontSize = 15.sp),
    titleSmall = TextStyle(fontFamily = Mono, fontSize = 13.sp),
)

@Composable
fun DrishtiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = DColors.Phosphor,
            onPrimary = Color(0xFF04120C),
            background = DColors.Bg,
            onBackground = DColors.Text,
            surface = DColors.Panel,
            onSurface = DColors.Text,
            surfaceVariant = DColors.PanelHi,
            onSurfaceVariant = DColors.TextDim,
            secondary = DColors.Ice,
            outline = DColors.Line,
            error = DColors.Crimson,
        ),
        typography = tacticalType,
        content = content,
    )
}
