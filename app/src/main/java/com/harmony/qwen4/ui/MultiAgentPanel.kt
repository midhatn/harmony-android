// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.agent.AgentLane
import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.agent.AgentTaskUiCard
import com.harmony.qwen4.agent.CuaExecutionMode
import com.harmony.qwen4.agent.CuaTeachGuideStep
import com.harmony.qwen4.agent.MultiAgentUiSnapshot
import com.harmony.qwen4.agent.PendingWebActionApproval
import com.harmony.qwen4.mcp.McpHumanReadableFormatter
import java.util.Locale

/**
 * Subtle top/collapsible active-agents strip in [ChatScreen] expanding into [MultiAgentPanel]
 * whenever `>= 1` parallel agent is active, paused, waiting approval, or needs reconciliation.
 *
 * The prominent red **Stop All** kill switch is strictly pinned to physical `LayoutDirection.Ltr`
 * gravity for safe muscle-memory tapping even in Arabic RTL mode!
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MultiAgentActiveStrip(
    snapshot: MultiAgentUiSnapshot,
    onCancelTask: (String) -> Unit,
    onStopAllBackground: () -> Unit,
    onResolveUncertain: (String, Boolean) -> Unit,
    onResumePausedAgents: () -> Unit = {},
    onSetCuaExecutionMode: (CuaExecutionMode) -> Unit = {},
    onDismissTeachGuide: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val appStrings = LocalAppStrings.current
    val strings = appStrings.multiAgent
    var expanded by rememberSaveable { mutableStateOf(false) }
    val activeCards = remember(snapshot.cards) {
        snapshot.cards.filter { it.task.status.isActiveOrPaused || it.task.status == AgentTaskStatus.RECONCILE_REQUIRED }
    }
    val batteryBanner = if (appStrings.isArabic) snapshot.lowBatteryBannerAr else snapshot.lowBatteryBannerEn
    val teachStep = snapshot.activeTeachGuideStep
    if (activeCards.isEmpty() && batteryBanner.isBlank() && teachStep == null) return

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (teachStep != null) {
            CuaTeachGuideBanner(
                step = teachStep,
                isArabic = appStrings.isArabic,
                onDismiss = onDismissTeachGuide,
            )
        }
        if (batteryBanner.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.78f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.BatteryAlert,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = batteryBanner,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        if (snapshot.pausedResumableCount > 0) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${strings.resumeBannerPrefix} (${snapshot.pausedResumableCount} ${strings.resumeSavedAgentsSuffix})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .align(Alignment.CenterVertically),
                    )
                    Button(
                        onClick = onResumePausedAgents,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            strings.resumeContinueBtn,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (activeCards.isEmpty()) return

        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Pin outer control bar to physical LTR so Stop All stays fixed on the physical right edge
            // in BOTH English LTR and Arabic RTL for reliable emergency muscle-memory tapping!
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .semantics {
                            stateDescription = if (expanded) appStrings.expandedStateDesc else appStrings.collapsedStateDesc
                        }
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = formatMultiAgentStripLabel(
                            cards = activeCards,
                            strings = strings,
                            screenLockedPaused = snapshot.screenLockedPaused,
                        ),
                        style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Button(
                        onClick = onStopAllBackground,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFDC2626),
                            contentColor = Color.White,
                        ),
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.StopCircle, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            strings.stopAllBtn,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (expanded) {
            MultiAgentPanel(
                cards = activeCards,
                strings = strings,
                isArabic = appStrings.isArabic,
                showHeaderStopAll = false,
                cuaExecutionMode = snapshot.cuaExecutionMode,
                onSetCuaExecutionMode = onSetCuaExecutionMode,
                onCancelTask = onCancelTask,
                onStopAllBackground = onStopAllBackground,
                onResolveUncertain = onResolveUncertain,
            )
        }
    }
}

@Composable
private fun CuaTeachGuideBanner(
    step: CuaTeachGuideStep,
    isArabic: Boolean,
    onDismiss: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.TouchApp,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = if (isArabic) {
                        "وضع الإرشاد (بدون تحكم تلقائي) · خطوة ${step.stepNumber}"
                    } else {
                        "Teach / Guide Mode (point without controlling) · Step ${step.stepNumber}"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(if (isArabic) "تم" else "Got it", fontSize = 11.5.sp)
                }
            }
            Text(
                text = if (isArabic) step.instructionAr else step.instructionEn,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            if (step.normBoxSummary.isNotBlank()) {
                Text(
                    text = "${step.targetLabel} · ${isolateLtr(step.normBoxSummary)}",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        textDirection = TextDirection.Ltr,
                    ),
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun MultiAgentPanel(
    cards: List<AgentTaskUiCard>,
    strings: MultiAgentStrings,
    isArabic: Boolean = false,
    showHeaderStopAll: Boolean = true,
    cuaExecutionMode: CuaExecutionMode = CuaExecutionMode.AUTONOMOUS_APPROVED,
    onSetCuaExecutionMode: (CuaExecutionMode) -> Unit = {},
    onCancelTask: (String) -> Unit,
    onStopAllBackground: () -> Unit,
    onResolveUncertain: (String, Boolean) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header with physical LTR pinned red Stop All kill switch (hidden when strip already displays Stop All)
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = strings.panelTitle,
                        style = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Content),
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (showHeaderStopAll) {
                        Button(
                            onClick = onStopAllBackground,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFDC2626),
                                contentColor = Color.White,
                            ),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(Icons.Default.StopCircle, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.stopAllBtn, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            // Play-safe Teach / Guide Mode ("point without controlling") toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val guideOnly = cuaExecutionMode == CuaExecutionMode.TEACH_GUIDE_ONLY
                FilterChip(
                    selected = guideOnly,
                    onClick = {
                        onSetCuaExecutionMode(
                            if (guideOnly) CuaExecutionMode.AUTONOMOUS_APPROVED else CuaExecutionMode.TEACH_GUIDE_ONLY,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.TouchApp,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                    },
                    label = {
                        Text(
                            text = if (isArabic) {
                                if (guideOnly) "وضع الإرشاد مفعّل (أشِر دون تحكم)" else "وضع الإرشاد (أشِر دون تحكم)"
                            } else {
                                if (guideOnly) "Teach / Guide Mode ON" else "Teach / Guide Mode"
                            },
                            fontSize = 11.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }

            cards.forEach { card ->
                MultiAgentTaskCardItem(
                    card = card,
                    strings = strings,
                    onCancel = { onCancelTask(card.task.id) },
                    onResolveUncertain = { confirmed -> onResolveUncertain(card.task.id, confirmed) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MultiAgentTaskCardItem(
    card: AgentTaskUiCard,
    strings: MultiAgentStrings,
    onCancel: () -> Unit,
    onResolveUncertain: (Boolean) -> Unit,
) {
    val appStrings = LocalAppStrings.current
    var traceExpanded by remember(card.task.id) { mutableStateOf(false) }
    val laneMeta = laneLabelAndIcon(card.task.lane, strings)
    val statusLabel = statusLabel(card.task.status, strings)
    val effectiveElapsedMs = computeDisplayedTaskElapsedMs(card)
    val elapsedText = formatElapsedCompact(effectiveElapsedMs)

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            1.dp,
            if (card.task.status == AgentTaskStatus.RECONCILE_REQUIRED) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            ) {
                                Icon(
                                    imageVector = laneMeta.second,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(12.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = laneMeta.first,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text(
                            text = isolateLtr(elapsedText),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                textDirection = TextDirection.Ltr,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                    Text(
                        text = card.task.title,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // Hide the per-card Stop icon on RECONCILE_REQUIRED tasks (user resolves via explicit Mark Done / Stop buttons below)
                if (card.task.status.isActiveOrPaused && card.task.status != AgentTaskStatus.RECONCILE_REQUIRED) {
                    IconButton(
                        onClick = onCancel,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = strings.stopTaskBtn,
                            tint = Color(0xFFDC2626),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .semantics {
                        stateDescription = if (traceExpanded) appStrings.expandedStateDesc else appStrings.collapsedStateDesc
                    }
                    .clickable { traceExpanded = !traceExpanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "$statusLabel · ${card.currentStepLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (traceExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }

            if (card.task.status == AgentTaskStatus.RECONCILE_REQUIRED && !card.task.uncertainCallId.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${strings.reconcileWarningPrefix} (${isolateLtr(card.task.uncertainCallId.orEmpty())})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onResolveUncertain(true) },
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.65f),
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(strings.reconcileMarkDoneBtn, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            TextButton(
                                onClick = { onResolveUncertain(false) },
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(strings.stopTaskBtn, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            if (traceExpanded && card.steps.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                card.steps.forEach { step ->
                    Text(
                        text = "#${step.seq} [${step.status.wire}] ${step.label}" +
                            if (step.detail.isNotBlank()) " — ${step.detail}" else "",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            textDirection = TextDirection.Ltr,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Non-blocking contextual bottom approval card for WebView CUA web actions so users can keep
 * scrolling and verifying the conversation behind it while enforcing tapjacking protection.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentWebActionApprovalBottomCard(
    approval: PendingWebActionApproval,
    onResolve: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val appStrings = LocalAppStrings.current
    val strings = appStrings.multiAgent
    val isArabic = appStrings.isArabic
    val summary = remember(approval) {
        McpHumanReadableFormatter.formatWebActionApproval(
            actionKind = approval.actionKind,
            url = approval.url,
            targetLabel = approval.targetLabel,
            detail = approval.detail,
            normBoxLabel = approval.normBoxLabel,
        )
    }
    var showTechnical by remember(approval.approvalId) { mutableStateOf(false) }

    val hostView = LocalView.current
    SideEffect {
        hostView.filterTouchesWhenObscured = true
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 340.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.webApprovalTitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = if (isArabic) summary.headlineAr else summary.headlineEn,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            val bullets = if (isArabic) summary.detailBulletsAr else summary.detailBulletsEn
            if (bullets.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        bullets.forEach { line ->
                            Text(
                                text = "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
            TextButton(
                onClick = { showTechnical = !showTechnical },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = if (showTechnical) {
                        if (isArabic) "إخفاء التفاصيل التقنية" else "Hide technical details"
                    } else {
                        if (isArabic) "عرض التفاصيل التقنية" else "Show technical details"
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            if (showTechnical) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 120.dp),
                    ) {
                        Text(
                            text = summary.rawTechnicalJson,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                textDirection = TextDirection.Ltr,
                            ),
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(8.dp),
                        )
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { onResolve(false) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.webApprovalDenyBtn, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = { onResolve(true) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.webApprovalApproveBtn)
                }
            }
        }
    }
}

@Composable
fun AgentWebActionApprovalDialog(
    approval: PendingWebActionApproval,
    onResolve: (Boolean) -> Unit,
) {
    val appStrings = LocalAppStrings.current
    val strings = appStrings.multiAgent
    val isArabic = appStrings.isArabic
    val summary = remember(approval) {
        McpHumanReadableFormatter.formatWebActionApproval(
            actionKind = approval.actionKind,
            url = approval.url,
            targetLabel = approval.targetLabel,
            detail = approval.detail,
            normBoxLabel = approval.normBoxLabel,
        )
    }
    var showTechnical by remember(approval.approvalId) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { onResolve(false) },
        icon = {
            // Tapjacking / clickjacking defense (#163): ignore obscured touches on approval dialog window.
            val dialogView = LocalView.current
            SideEffect {
                dialogView.filterTouchesWhenObscured = true
                (dialogView.parent as? DialogWindowProvider)?.window?.decorView?.filterTouchesWhenObscured = true
            }
            Icon(
                imageVector = Icons.Default.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text(strings.webApprovalTitle) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (isArabic) summary.headlineAr else summary.headlineEn,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val bullets = if (isArabic) summary.detailBulletsAr else summary.detailBulletsEn
                        bullets.forEach { line ->
                            Text(
                                text = "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                TextButton(
                    onClick = { showTechnical = !showTechnical },
                ) {
                    Text(
                        text = if (showTechnical) {
                            if (isArabic) "إخفاء التفاصيل التقنية" else "Hide technical details"
                        } else {
                            if (isArabic) "عرض التفاصيل التقنية" else "Show technical details"
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (showTechnical) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 140.dp),
                    ) {
                        Text(
                            text = summary.rawTechnicalJson,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                            ),
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onResolve(true) }) {
                Text(strings.webApprovalApproveBtn)
            }
        },
        dismissButton = {
            TextButton(onClick = { onResolve(false) }) {
                Text(strings.webApprovalDenyBtn, color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

private fun laneLabelAndIcon(lane: AgentLane, s: MultiAgentStrings): Pair<String, ImageVector> = when (lane) {
    AgentLane.TIER0_REFLEX -> s.laneTier0Label to Icons.Default.Bolt
    AgentLane.TIER1_QWEN4 -> s.laneQwen4Label to Icons.Default.Memory
    AgentLane.TIER2_MEDIA_OCR -> s.laneMediaOcrLabel to Icons.Default.Tune
    AgentLane.REMOTE_MCP -> s.laneRemoteMcpLabel to Icons.Default.Computer
    AgentLane.WEBVIEW_CUA -> s.laneWebCuaLabel to Icons.Default.Language
}

private fun statusLabel(status: AgentTaskStatus, s: MultiAgentStrings): String = when (status) {
    AgentTaskStatus.QUEUED -> s.statusQueued
    AgentTaskStatus.RUNNING -> s.statusRunning
    AgentTaskStatus.WAITING_DEPENDENCY -> s.statusWaitingDependency
    AgentTaskStatus.WAITING_APPROVAL -> s.statusWaitingApproval
    AgentTaskStatus.PAUSED_SCREEN_LOCK -> s.statusPausedLocked
    AgentTaskStatus.PAUSED_RESUMABLE -> s.statusPausedResumable
    AgentTaskStatus.RECONCILE_REQUIRED -> s.statusReconcileRequired
    AgentTaskStatus.COMPLETED -> s.statusCompleted
    AgentTaskStatus.FAILED -> s.statusFailed
    AgentTaskStatus.CANCELLED -> s.statusCancelled
}

private fun formatElapsedCompact(elapsedMs: Long): String {
    if (elapsedMs < 1_000L) return "${elapsedMs}ms"
    val sec = elapsedMs / 1000.0
    return String.format(Locale.US, "%.1fs", sec)
}

/**
 * Separates live running agents from paused / needs-inspection tasks so dead restored tasks
 * are never misreported as `"1 active agent(s)"`.
 */
internal fun formatMultiAgentStripLabel(
    cards: List<AgentTaskUiCard>,
    strings: MultiAgentStrings,
    screenLockedPaused: Boolean,
): String {
    val reconcileCount = cards.count { it.task.status == AgentTaskStatus.RECONCILE_REQUIRED }
    val pausedCount = cards.count {
        it.task.status == AgentTaskStatus.PAUSED_RESUMABLE ||
            it.task.status == AgentTaskStatus.PAUSED_SCREEN_LOCK
    }
    val runningCount = (cards.size - reconcileCount - pausedCount).coerceAtLeast(0)
    val base = when {
        runningCount > 0 && reconcileCount > 0 ->
            "$runningCount ${strings.activeAgentsPillSuffix} · $reconcileCount ${strings.statusReconcileRequired}"
        runningCount > 0 ->
            "$runningCount ${strings.activeAgentsPillSuffix}"
        reconcileCount > 0 ->
            "$reconcileCount ${strings.statusReconcileRequired}"
        pausedCount > 0 ->
            "$pausedCount ${strings.statusPausedResumable}"
        else ->
            "${cards.size} ${strings.activeAgentsPillSuffix}"
    }
    return if (screenLockedPaused && runningCount > 0) "$base · ${strings.statusPausedLocked}" else base
}

/**
 * Freezes displayed elapsed time at `updatedAtMs - startedAtMs` for paused / interrupted tasks
 * so restored `RECONCILE_REQUIRED` or `PAUSED_RESUMABLE` cards never show runaway multi-hour timers.
 */
internal fun computeDisplayedTaskElapsedMs(card: AgentTaskUiCard): Long {
    val t = card.task
    if (
        t.status == AgentTaskStatus.RECONCILE_REQUIRED ||
        t.status == AgentTaskStatus.PAUSED_RESUMABLE ||
        t.status == AgentTaskStatus.PAUSED_SCREEN_LOCK
    ) {
        if (t.finishedAtMs > 0L && t.startedAtMs > 0L) {
            return (t.finishedAtMs - t.startedAtMs).coerceAtLeast(0L)
        }
        if (t.updatedAtMs > 0L && t.startedAtMs > 0L) {
            return (t.updatedAtMs - t.startedAtMs).coerceAtLeast(0L)
        }
    }
    return card.elapsedMs.coerceAtLeast(0L)
}
