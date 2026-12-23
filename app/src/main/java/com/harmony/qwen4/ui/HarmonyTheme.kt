// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import com.harmony.qwen4.R
import com.harmony.qwen4.engine.DspSkelExtractor

/**
 * Effective theme state provided by [HarmonyTheme] so every composable responds accurately
 * to user `ThemeMode` overrides (`SYSTEM` / `DARK` / `LIGHT`) — never stale system-only checks.
 */
val LocalHarmonyDarkTheme = staticCompositionLocalOf { true }

/**
 * Semantic SoC verification badge color (shown strictly inside Developer & Advanced views):
 *  - Emerald green strictly for live-silicon Verified SM8850 (Hexagon v81)
 *  - Crisp cyan for Tier 1 Zero-Day Beta (`SM8975`/`SM8950`/`SM8845`/`SM8835`/`SM8750`/future `SM89xx`/`SM9xxx`)
 *  - Warm amber for Unsupported / Roadmap NPU SoCs running ARM64 CPU fallback
 */
fun socTierColor(
    tier: DspSkelExtractor.SupportTier,
    isDark: Boolean = true,
): Color = when (tier) {
    DspSkelExtractor.SupportTier.VERIFIED_SM8850 ->
        if (isDark) Color(0xFF10B981) else Color(0xFF047857)
    DspSkelExtractor.SupportTier.BETA_SM8975,
    DspSkelExtractor.SupportTier.BETA_SM8950,
    DspSkelExtractor.SupportTier.BETA_SM8845,
    DspSkelExtractor.SupportTier.BETA_SM8835,
    DspSkelExtractor.SupportTier.BETA_FUTURE_FLAGSHIP,
    DspSkelExtractor.SupportTier.BETA_SM8750,
    -> if (isDark) Color(0xFF0284C7) else Color(0xFF0369A1)
    DspSkelExtractor.SupportTier.UNSUPPORTED ->
        if (isDark) Color(0xFFD97706) else Color(0xFFB45309)
}

/**
 * 100% original geometric Harmony brand emblem (faceted 4-point prism inside a delicate
 * resonance ring — zero third-party brand trademarks).
 */
@Composable
fun HarmonyEmblem(
    modifier: Modifier = Modifier,
    accentColor: Color = MaterialTheme.colorScheme.primary,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        val r = size.minDimension / 2f

        // Delicate geometric resonance ring
        drawCircle(
            color = accentColor.copy(alpha = 0.42f),
            radius = r * 0.90f,
            center = Offset(cx, cy),
            style = Stroke(width = (r * 0.13f).coerceAtLeast(1.1f)),
        )

        // Crisp faceted 4-point prism star
        val outer = r * 0.72f
        val inner = r * 0.24f
        val star = Path().apply {
            moveTo(cx, cy - outer)
            lineTo(cx + inner, cy - inner)
            lineTo(cx + outer, cy)
            lineTo(cx + inner, cy + inner)
            lineTo(cx, cy + outer)
            lineTo(cx - inner, cy + inner)
            lineTo(cx - outer, cy)
            lineTo(cx - inner, cy - inner)
            close()
        }
        drawPath(
            path = star,
            brush = Brush.linearGradient(
                colors = listOf(accentColor, accentColor.copy(alpha = 0.72f)),
                start = Offset(cx - outer, cy - outer),
                end = Offset(cx + outer, cy + outer),
            ),
        )
        // Subtle luminous center core
        drawCircle(
            color = Color.White.copy(alpha = 0.65f),
            radius = r * 0.11f,
            center = Offset(cx, cy),
        )
    }
}

/**
 * Official SIL OFL 1.1 Fasila Sans (`فاصلة`) variable Arabic/Latin font family
 * (`wght` 100–900 + native Saudi Riyal `⃁` `U+20C1`) for crisp connected Arabic typography.
 */
@OptIn(ExperimentalTextApi::class)
val FasilaSansArabic: FontFamily = FontFamily(
    Font(
        R.font.fasila_sans_variable,
        FontWeight.Normal,
        variationSettings = FontVariation.Settings(FontVariation.weight(400)),
    ),
    Font(
        R.font.fasila_sans_variable,
        FontWeight.Medium,
        variationSettings = FontVariation.Settings(FontVariation.weight(500)),
    ),
    Font(
        R.font.fasila_sans_variable,
        FontWeight.SemiBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(600)),
    ),
    Font(
        R.font.fasila_sans_variable,
        FontWeight.Bold,
        variationSettings = FontVariation.Settings(FontVariation.weight(700)),
    ),
)

private val ArabicLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

/**
 * Arabic-tuned Material 3 Typography:
 * - Uses [FasilaSansArabic] across all roles
 * - Generous line height (`1.6em` body, `1.35em` headings) for diacritics & descenders
 * - STRICTLY `letterSpacing = TextUnit.Unspecified` (`0.sp`) so connected Arabic glyphs NEVER break!
 */
private val ArabicTypography: Typography = run {
    val base = Typography()
    fun TextStyle.arabic(bodyScale: Boolean): TextStyle = copy(
        fontFamily = FasilaSansArabic,
        lineHeight = if (bodyScale) 1.6.em else 1.35.em,
        letterSpacing = TextUnit.Unspecified,
        lineHeightStyle = ArabicLineHeightStyle,
    )
    Typography(
        displayLarge = base.displayLarge.arabic(false),
        displayMedium = base.displayMedium.arabic(false),
        displaySmall = base.displaySmall.arabic(false),
        headlineLarge = base.headlineLarge.arabic(false),
        headlineMedium = base.headlineMedium.arabic(false),
        headlineSmall = base.headlineSmall.arabic(false),
        titleLarge = base.titleLarge.arabic(false),
        titleMedium = base.titleMedium.arabic(false),
        titleSmall = base.titleSmall.arabic(false),
        bodyLarge = base.bodyLarge.arabic(true),
        bodyMedium = base.bodyMedium.arabic(true),
        bodySmall = base.bodySmall.arabic(true),
        labelLarge = base.labelLarge.arabic(false),
        labelMedium = base.labelMedium.arabic(false),
        labelSmall = base.labelSmall.arabic(false),
    )
}

private val DefaultTypography = Typography()

/**
 * Flagship M3 Expressive #000000 AMOLED-black palette with refined tonal surface container
 * elevation (#0E1015 / #13161D / #171A22), hairline #242834 borders, and calm editorial contrast.
 */
internal val AmoledDarkPalette = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF00141F),
    primaryContainer = Color(0xFF14283A),
    onPrimaryContainer = Color(0xFFE0F4FF),
    secondary = Color(0xFF34D399),
    onSecondary = Color(0xFF002116),
    secondaryContainer = Color(0xFF0C2A21),
    onSecondaryContainer = Color(0xFFC8FAE6),
    tertiary = Color(0xFFA78BFA),
    onTertiary = Color(0xFF1A0D3D),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF4F4F6),
    surface = Color(0xFF0E1015),
    onSurface = Color(0xFFF4F4F6),
    surfaceVariant = Color(0xFF171A22),
    onSurfaceVariant = Color(0xFFB4BCCB),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0E1015),
    surfaceContainer = Color(0xFF13161D),
    surfaceContainerHigh = Color(0xFF171A22),
    surfaceContainerHighest = Color(0xFF1E222D),
    outline = Color(0xFF8B92A5),
    outlineVariant = Color(0xFF242834),
    error = Color(0xFFF87171),
    onError = Color(0xFF3B0909),
    errorContainer = Color(0xFF5C1519),
    onErrorContainer = Color(0xFFFFDAD6),
)

internal val LightPalette = lightColorScheme(
    primary = Color(0xFF0369A1),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF0C4A6E),
    secondary = Color(0xFF047857),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD1FAE5),
    onSecondaryContainer = Color(0xFF043B29),
    tertiary = Color(0xFF6D28D9),
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFF1F5F9),
    onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = Color(0xFFF1F5F9),
    surfaceContainerHigh = Color(0xFFE9EEF5),
    surfaceContainerHighest = Color(0xFFE2E8F0),
    outline = Color(0xFF64748B),
    outlineVariant = Color(0xFFE2E8F0),
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
)

@Composable
fun HarmonyTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    isArabic: Boolean = false,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalHarmonyDarkTheme provides darkTheme) {
        MaterialTheme(
            colorScheme = if (darkTheme) AmoledDarkPalette else LightPalette,
            typography = if (isArabic) ArabicTypography else DefaultTypography,
            content = content,
        )
    }
}
