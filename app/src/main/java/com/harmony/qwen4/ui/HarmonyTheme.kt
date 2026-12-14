// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.engine.DspSkelExtractor

/**
 * Semantic SoC verification badge color:
 *  - Emerald green strictly for live-silicon Verified SM8850 (Hexagon v81)
 *  - Crisp cyan for Tier 1 Zero-Day Beta SM8845 (Hexagon v81) & SM8750 (Hexagon v79)
 *  - Warm amber for Unsupported / Roadmap NPU SoCs running ARM64 CPU fallback
 */
fun socTierColor(tier: DspSkelExtractor.SupportTier): Color = when (tier) {
    DspSkelExtractor.SupportTier.VERIFIED_SM8850 -> Color(0xFF34D399)
    DspSkelExtractor.SupportTier.BETA_SM8845 -> Color(0xFF38BDF8)
    DspSkelExtractor.SupportTier.BETA_SM8750 -> Color(0xFF38BDF8)
    DspSkelExtractor.SupportTier.UNSUPPORTED -> Color(0xFFF59E0B)
}

/**
 * True #000000 AMOLED-black dark surface palette with elevated #0C0C0E cards and
 * crisp high-contrast typography for OLED battery efficiency and zero eye strain.
 */
private val AmoledDarkPalette = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF00141F),
    primaryContainer = Color(0xFF0A2738),
    onPrimaryContainer = Color(0xFFE0F4FF),
    secondary = Color(0xFF34D399),
    onSecondary = Color(0xFF002116),
    secondaryContainer = Color(0xFF0A2920),
    onSecondaryContainer = Color(0xFFC8FAE6),
    tertiary = Color(0xFFA78BFA),
    onTertiary = Color(0xFF1A0D3D),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF4F4F6),
    surface = Color(0xFF0C0C0E),
    onSurface = Color(0xFFF4F4F6),
    surfaceVariant = Color(0xFF16161A),
    onSurfaceVariant = Color(0xFFA1A1AA),
    outline = Color(0xFF27272E),
    outlineVariant = Color(0xFF1C1C22),
    error = Color(0xFFF87171),
    onError = Color(0xFF3B0909),
)

private val LightPalette = lightColorScheme(
    primary = Color(0xFF0284C7),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF07314A),
    secondary = Color(0xFF059669),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD1FAE5),
    onSecondaryContainer = Color(0xFF043B29),
    tertiary = Color(0xFF6D28D9),
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF09090B),
    surface = Color.White,
    onSurface = Color(0xFF09090B),
    surfaceVariant = Color(0xFFEDF1F5),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFDC2626),
    onError = Color.White,
)

@Composable
fun HarmonyTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) AmoledDarkPalette else LightPalette,
        content = content,
    )
}
