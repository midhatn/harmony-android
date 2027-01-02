// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker

/**
 * Material 3 / Android 16 (API 36) adaptive width classes:
 * - [COMPACT]: `< 600 dp` (phones, foldable cover screens)
 * - [MEDIUM]: `600..839 dp` (small tablets, inner square foldables, split-screen)
 * - [EXPANDED]: `>= 840 dp` (Snapdragon tablets, unfolded landscape foldables, desktop windowing)
 */
enum class HarmonyWidthClass {
    COMPACT,
    MEDIUM,
    EXPANDED,
}

@Immutable
data class HarmonyAdaptiveSpec(
    val widthClass: HarmonyWidthClass,
    val isCompactHeight: Boolean,
    val isTabletop: Boolean,
    val hasSeparatingHinge: Boolean,
    val starterColumns: Int,
    val usePermanentDrawer: Boolean,
    val useSplitPreview: Boolean,
)

/**
 * Pure, JVM-testable adaptive layout solver spanning `320dp` cover screens, standard phones,
 * landscape compact heights (`< 480dp`), `200%` non-linear font scaling, foldables (book &
 * tabletop postures), and `840–1280dp+` tablets/desktop windows.
 */
fun computeAdaptiveSpec(
    widthDp: Int,
    heightDp: Int,
    fontScale: Float = 1.0f,
    isTabletop: Boolean = false,
    hasSeparatingHinge: Boolean = false,
): HarmonyAdaptiveSpec {
    val safeWidth = widthDp.coerceAtLeast(1)
    val safeHeight = heightDp.coerceAtLeast(1)
    val widthClass = when {
        safeWidth >= 840 -> HarmonyWidthClass.EXPANDED
        safeWidth >= 600 -> HarmonyWidthClass.MEDIUM
        else -> HarmonyWidthClass.COMPACT
    }
    val isCompactHeight = safeHeight < 480
    val starterColumns = when {
        safeWidth < 360 || fontScale >= 1.5f -> 1
        widthClass == HarmonyWidthClass.EXPANDED -> 4
        else -> 2
    }
    val isExpanded = widthClass == HarmonyWidthClass.EXPANDED
    return HarmonyAdaptiveSpec(
        widthClass = widthClass,
        isCompactHeight = isCompactHeight,
        isTabletop = isTabletop,
        hasSeparatingHinge = hasSeparatingHinge,
        starterColumns = starterColumns,
        usePermanentDrawer = isExpanded && !isCompactHeight,
        useSplitPreview = isExpanded && !isCompactHeight,
    )
}

val LocalHarmonyAdaptiveSpec = staticCompositionLocalOf {
    computeAdaptiveSpec(widthDp = 412, heightDp = 915)
}

private tailrec fun Context.findActivityOrNull(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivityOrNull()
    else -> null
}

@Composable
fun rememberHarmonyAdaptiveSpec(): HarmonyAdaptiveSpec {
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val context = LocalContext.current
    // Resolve dynamically (without caching a stale null ContextWrapper before Activity attachment, #341).
    val activity = context.findActivityOrNull()

    var isTabletop by remember { mutableStateOf(false) }
    var hasSeparatingHinge by remember { mutableStateOf(false) }

    LaunchedEffect(activity) {
        if (activity == null) return@LaunchedEffect
        try {
            WindowInfoTracker.getOrCreate(activity)
                .windowLayoutInfo(activity)
                .collect { info ->
                    val folding = info.displayFeatures.filterIsInstance<FoldingFeature>()
                    isTabletop = folding.any {
                        it.state == FoldingFeature.State.HALF_OPENED &&
                            it.orientation == FoldingFeature.Orientation.HORIZONTAL
                    }
                    hasSeparatingHinge = folding.any { it.isSeparating }
                }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // WindowInfoTracker unavailable on headless/non-foldable contexts
        }
    }

    return remember(
        config.screenWidthDp,
        config.screenHeightDp,
        density.fontScale,
        isTabletop,
        hasSeparatingHinge,
    ) {
        computeAdaptiveSpec(
            widthDp = config.screenWidthDp,
            heightDp = config.screenHeightDp,
            fontScale = density.fontScale,
            isTabletop = isTabletop,
            hasSeparatingHinge = hasSeparatingHinge,
        )
    }
}
