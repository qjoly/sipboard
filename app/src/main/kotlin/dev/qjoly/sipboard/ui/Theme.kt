package dev.qjoly.sipboard.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import dev.qjoly.sipboard.R

// hooked's "Coffee" scheme, dark appearance (hooked/android ui/kit/Kit.kt).
object Palette {
    val bg = Color(0xFF18110E)
    val surface = Color(0xFF261B18)
    val chip = Color(0xFF2F231F)
    val border = Color(0xFF3A2D27)
    val fg = Color(0xFFF2F3EC)
    val muted = Color(0xFFAAA497)
    val accent = Color(0xFFE4CDB1)
    val accentFg = Color(0xFF18110E)
    val working = Color(0xFF70C47E)
    val background = Color(0xFFCA92DC)
    val idle = Color(0xFF6F7D84)
    val ended = Color(0xFFBE947D)
    val warning = Color(0xFFF5AD5A)
    val danger = Color(0xFFED737B)
}

private fun inter(weight: Int) =
    Font(R.font.inter, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

val Inter = FontFamily(inter(400), inter(500), inter(600), inter(700))
val Mono = FontFamily(Font(R.font.jetbrains_mono))

@Composable
fun PanelTheme(content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
        primary = Palette.accent, onPrimary = Palette.accentFg,
        background = Palette.bg, onBackground = Palette.fg,
        surface = Palette.surface, onSurface = Palette.fg,
        surfaceVariant = Palette.chip, onSurfaceVariant = Palette.muted,
        outline = Palette.border, error = Palette.danger,
    )
    val base = Typography()
    fun TextStyle.inter() = copy(fontFamily = Inter)
    val typography = Typography(
        displaySmall = base.displaySmall.inter(), headlineSmall = base.headlineSmall.inter(),
        titleLarge = base.titleLarge.inter(), titleMedium = base.titleMedium.inter(), titleSmall = base.titleSmall.inter(),
        bodyLarge = base.bodyLarge.inter(), bodyMedium = base.bodyMedium.inter(), bodySmall = base.bodySmall.inter(),
        labelLarge = base.labelLarge.inter(), labelMedium = base.labelMedium.inter(), labelSmall = base.labelSmall.inter(),
    )
    MaterialTheme(colorScheme = scheme, typography = typography, content = content)
}
