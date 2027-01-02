// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.view.View
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ToolCallRecord
import com.harmony.qwen4.data.ToolCallFormatter
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import java.util.WeakHashMap

private val hostTapjackingControllers = WeakHashMap<View, ScopedTapjackingGuardController>()

/**
 * Refcounted lifecycle-scoped tapjacking guard for non-blocking contextual approval cards.
 * Enables `filterTouchesWhenObscured = true` while visible and restores the host view's original
 * flag cleanly once the last active approval card leaves composition.
 */
@Composable
internal fun ScopedTapjackingGuard(hostView: View = LocalView.current) {
    DisposableEffect(hostView) {
        val controller = synchronized(hostTapjackingControllers) {
            hostTapjackingControllers.getOrPut(hostView) { ScopedTapjackingGuardController() }
        }
        controller.acquire(
            readCurrent = { hostView.filterTouchesWhenObscured },
            writeValue = { hostView.filterTouchesWhenObscured = it },
        )
        onDispose {
            controller.release { hostView.filterTouchesWhenObscured = it }
        }
    }
}

// =============================================================================
// UX #1 — Fixed 3-Line Rolling Thinking Viewport + 1-Line Collapsible Summary
// =============================================================================

@Composable
internal fun RollingThinkingViewportCard(
    reasoning: String,
    thinkingMs: Long,
    stillThinking: Boolean,
    expandedFull: Boolean,
    stepCount: Int = 0,
    onToggleExpand: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val surfaceBg = MaterialTheme.colorScheme.surface
    val density = LocalDensity.current
    val slice = remember(reasoning, stepCount) {
        ThinkingViewportFormatter.slice(reasoning = reasoning, agentStepCount = stepCount)
    }
    val secsIsolated = remember(thinkingMs) {
        isolateLtr(String.format(Locale.US, "%.1fs", (thinkingMs / 1000.0).coerceAtLeast(0.1)))
    }
    val headerLabel = remember(stillThinking, thinkingMs, slice, strings.isArabic, secsIsolated) {
        if (stillThinking) {
            "${strings.thinkingElapsedPrefix} ($secsIsolated)"
        } else {
            ThinkingViewportFormatter.formatCollapsedSummary(
                thinkingMs = thinkingMs,
                stepCount = slice.stepCount,
                previewSnippet = slice.summaryPreview,
                isArabic = strings.isArabic,
            )
        }
    }
    // Scale 3-line viewport height smoothly with user fontScale (200% A11y safe!).
    val fixedViewportHeight = with(density) { (20.sp.toDp() * ThinkingViewportFormatter.DEFAULT_VIEWPORT_LINES) + 6.dp }

    Surface(
        color = surfaceBg,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .semantics {
                stateDescription = if (expandedFull) strings.expandedStateDesc else strings.collapsedStateDesc
            }
            .clickable { onToggleExpand(!expandedFull) },
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Psychology,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = headerLabel,
                    style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (stillThinking) {
                    SlowBlinkCursorDot(modifier = Modifier.padding(end = 6.dp))
                }
                Icon(
                    imageVector = if (expandedFull) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
            }

            if (expandedFull) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = reasoning,
                    style = TextStyle(
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textDirection = TextDirection.Content,
                    ),
                )
            } else if (stillThinking && slice.rollingLines.isNotEmpty()) {
                Spacer(Modifier.height(5.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(fixedViewportHeight)
                        .drawWithContent {
                            drawContent()
                            val fadeH = 16.dp.toPx().coerceAtMost(size.height * 0.45f)
                            drawRect(
                                brush = Brush.verticalGradient(
                                    colors = listOf(surfaceBg.copy(alpha = 0.92f), Color.Transparent),
                                    startY = 0f,
                                    endY = fadeH,
                                ),
                                topLeft = Offset.Zero,
                                size = Size(size.width, fadeH),
                            )
                        },
                    contentAlignment = Alignment.BottomStart,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        slice.rollingLines.forEach { line ->
                            Text(
                                text = line,
                                style = TextStyle(
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.86f),
                                    textDirection = TextDirection.Content,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

// =============================================================================
// UX #3 — Unified Post-Turn Process Summary + Single Live Activity Pill
// =============================================================================

@Composable
internal fun SingleLiveActivityPill(
    activity: LiveActivitySummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalHarmonyDarkTheme.current
    val pillBg = if (isDark) Color(0xFF151923) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f)
    val icon = when (activity.phase) {
        LiveActivityPhase.SEARCHING_WEB -> Icons.Default.Language
        LiveActivityPhase.RUNNING_TOOL -> Icons.Default.Build
        LiveActivityPhase.THINKING -> Icons.Default.Psychology
        LiveActivityPhase.READING_FILE -> Icons.Default.Description
        LiveActivityPhase.COMPACTING -> Icons.Default.AutoAwesome
        LiveActivityPhase.WRITING, LiveActivityPhase.IDLE -> Icons.Default.Science
    }

    Surface(
        color = pillBg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .semantics {
                role = Role.Button
            },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = if (activity.detail.isNotBlank()) "${activity.label} · ${activity.detail}" else activity.label,
                style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            SlowBlinkCursorDot(color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun UnifiedTurnProcessSummaryCard(
    summary: TurnProcessSummaryModel,
    reasoning: String,
    agentSteps: List<AgentStep>,
    toolCalls: List<ToolCallRecord>,
    expanded: Boolean,
    showRawTools: Boolean,
    onToggleExpanded: (Boolean) -> Unit,
    onToggleRawTools: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val doneTint = if (isDark) Color(0xFF34D399) else Color(0xFF047857)
    val failTint = if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309)

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .semantics {
                stateDescription = if (expanded) strings.expandedStateDesc else strings.collapsedStateDesc
            }
            .clickable { onToggleExpanded(!expanded) },
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Psychology,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = summary.compactLabel,
                    style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
            }

            if (expanded) {
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (agentSteps.isNotEmpty()) {
                        Text(
                            text = strings.turnProcessStepsSection,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            agentSteps.forEach { step ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    when (step.status) {
                                        AgentStepStatus.DONE -> Icon(
                                            Icons.Default.Check,
                                            contentDescription = null,
                                            tint = doneTint,
                                            modifier = Modifier.size(14.dp),
                                        )
                                        AgentStepStatus.RUNNING -> SlowBlinkCursorDot(color = MaterialTheme.colorScheme.primary)
                                        AgentStepStatus.FAILED -> Icon(
                                            Icons.Default.Close,
                                            contentDescription = null,
                                            tint = failTint,
                                            modifier = Modifier.size(14.dp),
                                        )
                                        AgentStepStatus.PENDING -> Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.outline),
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = step.title,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (step.detail.isNotBlank()) {
                                            Text(
                                                text = stripMarkdownPreview(step.detail),
                                                style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (reasoning.isNotBlank()) {
                        if (agentSteps.isNotEmpty()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        Text(
                            text = strings.turnProcessReasoningSection,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = reasoning,
                            style = TextStyle(
                                fontSize = 13.5.sp,
                                lineHeight = 20.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textDirection = TextDirection.Content,
                            ),
                        )
                    }

                    if (toolCalls.isNotEmpty()) {
                        if (agentSteps.isNotEmpty() || reasoning.isNotBlank()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(onClick = onToggleRawTools)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Build,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "${strings.toolCallsTitle} (${toolCalls.size})",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (showRawTools) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (showRawTools) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    toolCalls.forEach { tc ->
                                        val formatted = remember(tc.arguments) { ToolCallFormatter.formatSafe(tc.arguments) }
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = if (formatted.isValidJson) tc.name else "${tc.name} (raw view)",
                                            style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
                                            color = MaterialTheme.colorScheme.secondary,
                                        )
                                        Text(
                                            text = formatted.text,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            style = TextStyle(textDirection = TextDirection.Ltr),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// =============================================================================
// UX #2 — Mid-Generation Prompt Queue & Interrupt-Steer Controls
// =============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MidStreamQueueAndSteerBar(
    onSendNext: () -> Unit,
    onSteerNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            onClick = onSendNext,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .semantics { role = Role.Button },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = strings.sendNextLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                )
            }
        }
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
            onClick = onSteerNow,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .semantics { role = Role.Button },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Bolt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = strings.steerNowLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun QueuedPromptsTray(
    items: List<QueuedPromptItem>,
    onSteerItem: (String) -> Unit,
    onEditItem: (String) -> Unit,
    onRemoveItem: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val strings = LocalAppStrings.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 5.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${strings.queuedPromptsHeader} (${isolateLtr(items.size.toString())})",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )
            items.forEach { item ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                    )
                    IconButton(
                        onClick = { onSteerItem(item.id) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = strings.steerNowLabel,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = { onEditItem(item.id) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = strings.editQueuedDesc,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    IconButton(
                        onClick = { onRemoveItem(item.id) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = strings.removeQueuedDesc,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// UX #6 — Dismissible Session Auto-Approve Chip
// =============================================================================

@Composable
internal fun SessionAutoApproveChip(
    grants: List<SessionAutoApproveGrant>,
    onRevoke: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val label = remember(grants, strings.isArabic) {
        SessionAutoApproveReducer.formatChipLabel(grants, strings.isArabic)
    }
    if (label.isBlank()) return
    val bg = if (isDark) Color(0xFF1F2414) else Color(0xFFECFCCB)
    val fg = if (isDark) Color(0xFFD9F99D) else Color(0xFF365314)
    val border = if (isDark) Color(0xFF84CC16).copy(alpha = 0.45f) else Color(0xFF65A30D).copy(alpha = 0.55f)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 5.dp),
        horizontalArrangement = Arrangement.Start,
    ) {
        Surface(
            color = bg,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(1.dp, border),
            onClick = onRevoke,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .semantics {
                    role = Role.Button
                    contentDescription = strings.revokeAutoApproveDesc
                    liveRegion = LiveRegionMode.Polite
                },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.VerifiedUser,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

// =============================================================================
// UX #7 — Quote-to-Composer Chip + Full-Screen Draft Sheet + Ambient Arc
// =============================================================================

@Composable
internal fun QuotedReplyComposerChip(
    quote: QuotedMessageDraft,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val header = if (quote.authorRole == "user") strings.quotingUserLabel else strings.quotingAssistantLabel
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
        ) {
            Icon(
                imageVector = Icons.Default.FormatQuote,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = header,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
                Text(
                    text = quote.previewText,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onRemove,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = strings.removeQuoteDesc,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun FullScreenDraftSheetDialog(
    textFieldState: TextFieldState,
    isIncognito: Boolean,
    keyboardOptions: KeyboardOptions,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val currentText = textFieldState.text.toString()
    val lineCount = remember(currentText) { ComposerDraftMetrics.countLogicalLines(currentText) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.fullScreenDraftTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = strings.draftLineAndCharCount(lineCount, currentText.length),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(strings.fullScreenDraftDoneBtn)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp),
                    ) {
                        IncognitoKeyboardScope(enabled = isIncognito) {
                            DynamicBidiInputScope(textFieldState.text) { inputDir ->
                                BasicTextField(
                                    state = textFieldState,
                                    textStyle = dynamicTextStyleForDirection(
                                        MaterialTheme.typography.bodyLarge.copy(
                                            color = MaterialTheme.colorScheme.onSurface,
                                        ),
                                        inputDir,
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = keyboardOptions,
                                    lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 8),
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Isolated composer `+` button with draw-phase ambient context-fill arc (`Canvas`).
 * Subscribes locally to [streamingContextUsedTokensFlow] so 41.6 Hz token updates NEVER
 * recompose `UnifiedComposerBar` or `ChatScreen`.
 */
@Composable
internal fun AmbientContextAttachButton(
    baseUsedTokens: Int,
    maxContextTokens: Int,
    streamingContextUsedTokensFlow: StateFlow<Int?>?,
    mutedCircleBg: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val liveTokens = streamingContextUsedTokensFlow?.collectAsStateWithLifecycle()?.value
    val effectiveUsed = maxOf(baseUsedTokens, liveTokens ?: 0)
    val arcSpec = remember(effectiveUsed, maxContextTokens) {
        ContextFillArcSpec.compute(effectiveUsed, maxContextTokens)
    }
    val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val arcColor = when (arcSpec.tier) {
        ContextFillArcTier.CRITICAL -> MaterialTheme.colorScheme.error
        ContextFillArcTier.WARNING -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
        ContextFillArcTier.NORMAL -> MaterialTheme.colorScheme.primary
        ContextFillArcTier.HIDDEN -> Color.Transparent
    }
    val accessibleDesc = if (arcSpec.isVisible) {
        "${strings.addAttachmentDesc} · ${strings.contextUsagePercentDesc(arcSpec.percentInt)}"
    } else {
        strings.addAttachmentDesc
    }

    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = accessibleDesc
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (arcSpec.isVisible) {
            Canvas(modifier = Modifier.size(41.dp)) {
                val strokePx = 2.2.dp.toPx()
                val inset = strokePx / 2f
                val arcSize = Size(size.width - strokePx, size.height - strokePx)
                drawArc(
                    color = trackColor,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
                drawArc(
                    color = arcColor,
                    startAngle = -90f,
                    sweepAngle = arcSpec.sweepDegrees,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(mutedCircleBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

// =============================================================================
// UX #5 — Drawer Live Status Badges + On-Demand Filter Bar
// =============================================================================

@Composable
internal fun DrawerConversationStatusBadge(
    kind: DrawerConversationBadgeKind,
    modifier: Modifier = Modifier,
) {
    if (kind == DrawerConversationBadgeKind.NONE) return
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val (bg, fg, label, pulseDot) = when (kind) {
        DrawerConversationBadgeKind.NEEDS_ACTION -> DrawerBadgePalette(
            if (isDark) Color(0xFF2D2109) else Color(0xFFFEF3C7),
            if (isDark) Color(0xFFFDE68A) else Color(0xFF78350F),
            strings.drawerBadgeNeedsAction,
            false,
        )
        DrawerConversationBadgeKind.GENERATING -> DrawerBadgePalette(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
            MaterialTheme.colorScheme.onPrimaryContainer,
            strings.drawerBadgeGenerating,
            true,
        )
        DrawerConversationBadgeKind.UNREAD_REPLY -> DrawerBadgePalette(
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f),
            MaterialTheme.colorScheme.onSecondaryContainer,
            strings.drawerBadgeUnread,
            false,
        )
        DrawerConversationBadgeKind.DRAFT -> DrawerBadgePalette(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            strings.drawerBadgeDraft,
            false,
        )
        DrawerConversationBadgeKind.NONE -> return
    }
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp),
        modifier = modifier.padding(horizontal = 4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
            if (pulseDot) {
                SlowBlinkCursorDot(color = fg)
            } else if (kind == DrawerConversationBadgeKind.UNREAD_REPLY) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class DrawerBadgePalette(
    val bg: Color,
    val fg: Color,
    val label: String,
    val pulseDot: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DrawerStatusFilterBar(
    selectedMode: DrawerFilterMode,
    onSelectMode: (DrawerFilterMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val options = listOf(
            DrawerFilterMode.ALL to strings.drawerFilterAll,
            DrawerFilterMode.ACTIVE to strings.drawerFilterActive,
            DrawerFilterMode.NEEDS_ACTION to strings.drawerFilterNeedsAction,
        )
        options.forEach { (mode, label) ->
            FilterChip(
                selected = selectedMode == mode,
                onClick = { onSelectMode(mode) },
                label = {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                },
            )
        }
    }
}

// =============================================================================
// UX #8A — Priority-Collapsed Top Banner Slot
// =============================================================================

@Composable
internal fun PriorityCollapsedTopBannerHost(
    resolution: TopBannerResolution,
    onSelectKind: (TopBannerKind) -> Unit,
    renderBanner: @Composable (TopBannerKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = resolution.primary ?: return
    val strings = LocalAppStrings.current
    var showOverflowMenu by remember(resolution.overflowCount) { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                renderBanner(primary.kind)
            }
            if (resolution.overflowCount > 0) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    onClick = { showOverflowMenu = !showOverflowMenu },
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = strings.bannerOverflowPillDesc(resolution.overflowCount)
                            stateDescription = if (showOverflowMenu) strings.expandedStateDesc else strings.collapsedStateDesc
                        },
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 10.dp),
                    ) {
                        Text(
                            text = strings.bannerOverflowPillLabel(resolution.overflowCount),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (showOverflowMenu && resolution.overflow.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    resolution.overflow.forEach { entry ->
                        TextButton(
                            onClick = {
                                showOverflowMenu = false
                                onSelectKind(entry.kind)
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = entry.summaryLabel,
                                style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}
