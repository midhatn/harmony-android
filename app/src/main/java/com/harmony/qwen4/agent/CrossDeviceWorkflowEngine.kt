// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.mcp.McpServerStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Companion `harmony_mcp` `v1.0.0` one-line setup guide for pairing Windows, macOS, and Linux
 * desktops with Harmony Android (`https://github.com/midhatn/harmony_mcp/releases`).
 */
@Immutable
data class CompanionPlatformSetupCommand(
    val osId: String,
    val osLabel: String,
    val binaryName: String,
    val oneLineCommand: String,
)

object HarmonyMcpQuickSetupGuide {
    const val RELEASES_URL: String = "https://github.com/midhatn/harmony_mcp/releases"
    const val VERSION_TAG: String = "v1.0.0"

    val PLATFORM_COMMANDS: List<CompanionPlatformSetupCommand> = listOf(
        CompanionPlatformSetupCommand(
            osId = "windows",
            osLabel = "Windows (x64)",
            binaryName = "harmony-mcp.exe",
            oneLineCommand = ".\\harmony-mcp.exe start --lan --tray",
        ),
        CompanionPlatformSetupCommand(
            osId = "macos",
            osLabel = "macOS (Apple Silicon / Intel)",
            binaryName = "harmony-mcp",
            oneLineCommand = "chmod +x ./harmony-mcp && ./harmony-mcp start --lan --tray",
        ),
        CompanionPlatformSetupCommand(
            osId = "linux",
            osLabel = "Linux (x64 / ARM64)",
            binaryName = "harmony-mcp",
            oneLineCommand = "chmod +x ./harmony-mcp && ./harmony-mcp start --lan",
        ),
    )
}

/**
 * Built-in Harmony v3 Cross-Device Agent Workflow templates orchestrating Phone (`AtMe`) <-> Paired
 * `PC` / `Mac` / `Linux` (`harmony_mcp`).
 */
enum class CrossDeviceWorkflowTemplate(
    val id: String,
    val defaultTitleEn: String,
    val defaultTitleAr: String,
    val stepLabels: List<String>,
    val remoteToolName: String,
    val requiresRemoteWriteConfirmation: Boolean,
) {
    SCAN_AND_SEND_TO_PC(
        id = "scan_and_send_to_pc",
        defaultTitleEn = "Scan & Send to PC",
        defaultTitleAr = "مسح وإرسال إلى الحاسوب",
        stepLabels = listOf(
            "Waraqa offline OCR scan",
            "Qwen4 bilingual summary & Markdown/Slide formatting",
            "Push Markdown / Slide deck to paired desktop",
        ),
        remoteToolName = "fs_write",
        requiresRemoteWriteConfirmation = true,
    ),
    VOICE_NOTE_TO_ACTION_PLAN(
        id = "voice_note_to_action_plan",
        defaultTitleEn = "Voice Note to Action Plan",
        defaultTitleAr = "مذكرة صوتية إلى خطة عمل",
        stepLabels = listOf(
            "Offline Cohere Transcribe 2.0 2B voice note transcription",
            "Qwen4 structured EN/AR action plan extraction",
            "Save action plan to paired desktop or local notes",
        ),
        remoteToolName = "fs_write",
        requiresRemoteWriteConfirmation = true,
    ),
    DEEP_LOCAL_RESEARCH_TO_DESKTOP(
        id = "deep_local_research_to_desktop",
        defaultTitleEn = "Deep Local Research → Desktop Brief",
        defaultTitleAr = "بحث محلي عميق ← ملخص للحاسوب",
        stepLabels = listOf(
            "Local Qwen4 deep synthesis",
            "Format structured Markdown executive brief",
            "Push formatted brief to paired PC/Mac",
        ),
        remoteToolName = "fs_write",
        requiresRemoteWriteConfirmation = true,
    );

    companion object {
        fun fromId(raw: String?): CrossDeviceWorkflowTemplate? =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Explicit user confirmation request surfaced before ANY cross-device remote write executes.
 */
@Immutable
data class PendingCrossDeviceConfirmation(
    val taskId: String,
    val requestId: String,
    val template: CrossDeviceWorkflowTemplate,
    val targetHandle: String,
    val toolName: String,
    val contentPreview: String,
    val createdAtMs: Long,
)

/**
 * Execution callbacks injected by Android runtime or JVM unit tests for each cross-device stage.
 */
interface CrossDeviceWorkflowExecutors {
    suspend fun runWaraqaOcr(sourceInput: String): String
    suspend fun runOfflineAsr(audioPathOrInput: String): String
    suspend fun runLocalQwenSummary(template: CrossDeviceWorkflowTemplate, rawContent: String): String
    suspend fun pushToPairedDesktop(
        targetHandle: String,
        toolName: String,
        formattedContent: String,
        requestId: String,
    ): String
}

/**
 * Harmony v3 Cross-Device Agent Workflow Engine (`Phone <-> Paired PC/Mac/Linux`).
 *
 * Non-negotiable safety & recovery guarantees:
 * 1. **Resumable Step Checkpointing (`#1500`):** Every multi-step workflow runs directly on
 *    [ParallelAgentOrchestrator.launchResumableStepsTask] backed by [AgentStateStore] and
 *    [BatteryAndShutdownCheckpointGuard] so low-battery/app-restart resumes at `lastCompletedStepSeq + 1`
 *    without re-running OCR, ASR, or local Qwen4 synthesis!
 * 2. **Mandatory Explicit Confirmation Before Remote Write:** Before step 3 touches a paired desktop
 *    via `harmony_mcp`, pauses in `WAITING_APPROVAL` and emits [PendingCrossDeviceConfirmation].
 *    Denying confirmation preserves the local draft safely without executing any remote write.
 * 3. **Fail-Closed `RECONCILE_REQUIRED` on In-Flight Remote Write Interruption:** Stamps
 *    `uncertainCallId = requestId` on the task BEFORE invoking [CrossDeviceWorkflowExecutors.pushToPairedDesktop]
 *    and clears it ONLY after the remote write confirms completion — so crash/battery-critical mid-write
 *    ALWAYS fail-closes to `RECONCILE_REQUIRED` (never silently double-writes!).
 */
class CrossDeviceWorkflowEngine(
    private val orchestrator: ParallelAgentOrchestrator,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val confirmationLock = Any()
    private val pendingConfirmations = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val confirmationQueue = ArrayDeque<PendingCrossDeviceConfirmation>()
    private val _activeConfirmation = MutableStateFlow<PendingCrossDeviceConfirmation?>(null)
    val activeConfirmation: StateFlow<PendingCrossDeviceConfirmation?> = _activeConfirmation.asStateFlow()

    /**
     * Launches a cross-device workflow template cleanly on [orchestrator].
     *
     * When [pushToRemoteDesktop] is `false` (e.g. Voice Note -> Local Notes), step 3 saves locally
     * without requiring remote MCP confirmation. When `true`, step 3 strictly requires explicit
     * user confirmation via [resolveConfirmation] and stamps `uncertainCallId` during in-flight RPC.
     */
    fun launchWorkflow(
        template: CrossDeviceWorkflowTemplate,
        inputPayload: String,
        targetHandle: String = "@pc",
        pushToRemoteDesktop: Boolean = true,
        executors: CrossDeviceWorkflowExecutors,
    ): String {
        val normHandle = McpServerStore.normalizeHandle(targetHandle.ifBlank { "@pc" })
        val requiredRisk = if (pushToRemoteDesktop) TaskRiskTier.COMMIT else TaskRiskTier.DRAFT
        val envelope = TaskCapabilityEnvelope(
            allowedDomains = emptySet(),
            allowedMcpHandles = if (pushToRemoteDesktop) setOf(normHandle) else emptySet(),
            maxRiskTier = requiredRisk,
            allowSubdomains = false,
            lockedFromPromptSha256 = sha256Hex("${template.id}|$normHandle|$inputPayload"),
            sealedAtMs = clockMs(),
        )
        val taskTitle = if (pushToRemoteDesktop) {
            "${template.defaultTitleEn} ($normHandle)"
        } else {
            "${template.defaultTitleEn} (Local)"
        }

        return orchestrator.launchResumableStepsTask(
            title = taskTitle,
            lane = if (pushToRemoteDesktop) AgentLane.REMOTE_MCP else AgentLane.TIER1_QWEN4,
            stepLabels = template.stepLabels,
            priority = AgentPriority.P1_INTERACTIVE_CUA,
            envelope = envelope,
            isForegroundUserTask = true,
        ) { taskId, stepSeq, _, priorOutput ->
            when (stepSeq) {
                1 -> when (template) {
                    CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC ->
                        executors.runWaraqaOcr(inputPayload)
                    CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN ->
                        executors.runOfflineAsr(inputPayload)
                    CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP ->
                        executors.runLocalQwenSummary(template, inputPayload)
                }

                2 -> when (template) {
                    CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP ->
                        formatDesktopBrief(template.defaultTitleEn, priorOutput)
                    else ->
                        executors.runLocalQwenSummary(template, priorOutput)
                }

                3 -> {
                    val formatted = priorOutput.ifBlank { inputPayload }
                    if (!pushToRemoteDesktop) {
                        "Saved locally (0 remote writes):\n$formatted"
                    } else {
                        if (!envelope.isMcpHandleAllowed(normHandle) || !envelope.isRiskPermitted(TaskRiskTier.COMMIT)) {
                            throw IllegalStateException("Capability envelope blocked remote write to $normHandle")
                        }
                        val requestId = "xd_${UUID.randomUUID().toString().take(10)}"
                        val confirmed = awaitExplicitRemoteWriteConfirmation(
                            taskId = taskId,
                            requestId = requestId,
                            template = template,
                            targetHandle = normHandle,
                            preview = formatted.take(400),
                        )
                        if (!confirmed) {
                            orchestrator.store.appendEvent(
                                taskId,
                                "REMOTE_WRITE_DECLINED",
                                AgentLane.REMOTE_MCP,
                                "User kept output local; skipped remote push to $normHandle",
                                clockMs(),
                            )
                            "Kept locally (remote push to $normHandle declined by user):\n$formatted"
                        } else {
                            // Fail-closed in-flight marker + SQLite request ledger BEFORE remote side-effecting call!
                            val began = markInFlightRemoteWrite(
                                taskId = taskId,
                                requestId = requestId,
                                targetHandle = normHandle,
                                toolName = template.remoteToolName,
                                preview = formatted.take(200),
                            )
                            if (!began) {
                                throw IllegalStateException("Duplicate or unresolved side-effecting request $requestId for $normHandle")
                            }
                            try {
                                val remoteReply = executors.pushToPairedDesktop(
                                    targetHandle = normHandle,
                                    toolName = template.remoteToolName,
                                    formattedContent = formatted,
                                    requestId = requestId,
                                )
                                clearInFlightRemoteWrite(taskId, requestId, succeeded = true)
                                "Pushed to $normHandle: $remoteReply"
                            } catch (t: Throwable) {
                                // Keep uncertainCallId / escalate to RECONCILE_REQUIRED on interruption/network ambiguity
                                orchestrator.store.markUncertainCallForReconcile(
                                    taskId = taskId,
                                    callId = requestId,
                                    reason = "Remote write to $normHandle interrupted (${t.message ?: t.javaClass.simpleName}); reconcile before retrying",
                                    nowMs = clockMs(),
                                )
                                throw t
                            }
                        }
                    }
                }

                else -> priorOutput
            }
        }
    }

    /**
     * Resolves an active [PendingCrossDeviceConfirmation] (`approved = true` executes remote write,
     * `approved = false` keeps the local result cleanly without touching the paired desktop).
     */
    fun resolveConfirmation(taskId: String, approved: Boolean): Boolean {
        val deferred = synchronized(confirmationLock) {
            val d = pendingConfirmations.remove(taskId) ?: return false
            confirmationQueue.removeAll { it.taskId == taskId }
            _activeConfirmation.value = confirmationQueue.firstOrNull()
            d
        }
        val taskStatus = orchestrator.store.getTask(taskId)?.status
        if (taskStatus != AgentTaskStatus.WAITING_APPROVAL) {
            // Task was concurrently cancelled, paused, or escalated to RECONCILE_REQUIRED:
            // fail closed and never approve a remote write on a non-waiting task (#241.2).
            deferred.complete(false)
            return false
        }
        deferred.complete(approved)
        return true
    }

    private suspend fun awaitExplicitRemoteWriteConfirmation(
        taskId: String,
        requestId: String,
        template: CrossDeviceWorkflowTemplate,
        targetHandle: String,
        preview: String,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val initialStatus = orchestrator.store.getTask(taskId)?.status
        if (initialStatus == null ||
            initialStatus.isTerminal ||
            initialStatus == AgentTaskStatus.RECONCILE_REQUIRED ||
            initialStatus == AgentTaskStatus.PAUSED_RESUMABLE ||
            initialStatus == AgentTaskStatus.PAUSED_SCREEN_LOCK
        ) {
            return false
        }
        val now = clockMs()
        val req = PendingCrossDeviceConfirmation(
            taskId = taskId,
            requestId = requestId,
            template = template,
            targetHandle = targetHandle,
            toolName = template.remoteToolName,
            contentPreview = preview,
            createdAtMs = now,
        )
        val deferred = CompletableDeferred<Boolean>()
        synchronized(confirmationLock) {
            pendingConfirmations[taskId] = deferred
            confirmationQueue.removeAll { it.taskId == taskId }
            confirmationQueue.addLast(req)
            _activeConfirmation.value = confirmationQueue.firstOrNull()
        }
        orchestrator.store.updateTaskStatus(taskId, AgentTaskStatus.WAITING_APPROVAL, nowMs = now)
        orchestrator.store.appendEvent(
            taskId,
            "REMOTE_WRITE_CONFIRM_REQUIRED",
            AgentLane.REMOTE_MCP,
            "Awaiting explicit confirmation to push ${template.remoteToolName} to $targetHandle",
            now,
        )
        return try {
            val ok = deferred.await()
            currentCoroutineContext().ensureActive()
            val afterStatus = orchestrator.store.getTask(taskId)?.status
            if (afterStatus != AgentTaskStatus.WAITING_APPROVAL) {
                // Never overwrite CANCELLED/PAUSED_RESUMABLE/RECONCILE_REQUIRED back to RUNNING (#241.2).
                return false
            }
            orchestrator.store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
            ok
        } finally {
            synchronized(confirmationLock) {
                if (pendingConfirmations[taskId] === deferred) {
                    pendingConfirmations.remove(taskId)
                }
                confirmationQueue.removeAll { it.taskId == taskId && it.requestId == requestId }
                _activeConfirmation.value = confirmationQueue.firstOrNull()
            }
        }
    }

    private fun markInFlightRemoteWrite(
        taskId: String,
        requestId: String,
        targetHandle: String,
        toolName: String,
        preview: String,
    ): Boolean {
        val now = clockMs()
        val payloadJson = org.json.JSONObject()
            .put("tool", toolName)
            .put("preview_len", preview.length)
            .toString()
        // beginSideEffectingCall atomically validates active task status and writes uncertain_call_id
        // inside a single transaction/lock; avoid non-atomic getTask -> upsertTask clobbers (#241.2).
        return orchestrator.store.beginSideEffectingCall(
            taskId = taskId,
            stepId = "${taskId}_step_3",
            callId = requestId,
            target = targetHandle,
            actionKind = toolName,
            redactedPayloadJson = payloadJson,
            nowMs = now,
        )
    }

    private fun clearInFlightRemoteWrite(
        taskId: String,
        requestId: String,
        succeeded: Boolean,
    ) {
        val now = clockMs()
        // completeSideEffectingCall atomically clears uncertain_call_id only where callId matches (#241.2).
        orchestrator.store.completeSideEffectingCall(
            taskId = taskId,
            callId = requestId,
            succeeded = succeeded,
            nowMs = now,
        )
    }

    companion object {
        fun formatDesktopBrief(title: String, body: String): String {
            val cleanBody = body.trim()
            return buildString {
                appendLine("# $title")
                appendLine()
                appendLine(cleanBody)
            }.trim()
        }

        fun defaultDesktopFilePath(template: CrossDeviceWorkflowTemplate, requestId: String): String {
            val safeId = requestId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(16).ifBlank { "note" }
            val prefix = when (template) {
                CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC -> "harmony_scan"
                CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN -> "harmony_action_plan"
                CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP -> "harmony_research_brief"
            }
            return "harmony_exports/${prefix}_$safeId.md"
        }

        private fun sha256Hex(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        }
    }
}
