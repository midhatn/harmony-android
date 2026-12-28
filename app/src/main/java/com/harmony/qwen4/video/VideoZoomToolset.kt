// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Base64
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpToolExecutionOutcome
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Registered handle to a video currently attached to the active conversation.
 * Only explicitly registered handles can be inspected by `video_inspect_clip` — arbitrary file
 * paths or unattached URIs are strictly denied.
 */
data class ActiveVideoHandle(
    val videoId: String,
    val displayLabel: String,
    val durationMs: Long,
    val sourceUri: String,
    val localFile: File? = null,
)

/**
 * Validated & clamped temporal zoom plan produced by [VideoZoomToolset.planZoomWindow].
 */
data class ZoomWindowPlan(
    val requestedStartSec: Double,
    val requestedEndSec: Double,
    val clampedStartSec: Double,
    val clampedEndSec: Double,
    val windowClamped: Boolean,
    val frameCount: Int,
    val framesClamped: Boolean,
    val durationMs: Long,
    val timestampsUs: List<Long>,
    val timestampsMs: List<Long>,
    val formattedTimestamps: List<String>,
    val effectiveFps: Double,
)

/**
 * Single dense zoomed frame returned by a [ZoomFrameExtractor].
 */
data class ExtractedZoomFrame(
    val timestampMs: Long,
    val dataUri: String,
)

/**
 * Pluggable dense-frame extractor so Android uses `MediaMetadataRetriever` (`OPTION_CLOSEST_SYNC`
 * primary + exact `OPTION_CLOSEST` fallback via [MediaEncoder.extractFrameWithClosestFallback])
 * while pure-JVM unit tests run deterministically with zero Android runtime dependency.
 */
fun interface ZoomFrameExtractor {
    suspend fun extractFrames(
        handle: ActiveVideoHandle,
        plan: ZoomWindowPlan,
        maxDim: Int,
    ): List<ExtractedZoomFrame>
}

/**
 * SOTA Agentic Video Understanding Temporal Zoom Toolset (`video_inspect_clip`) inspired by
 * Google's *Agentic Video Understanding*:
 *
 * Lets `Qwen4-35B-A3B` skim an entire video cheaply via adaptive keyframes first, then dynamically
 * call `video_inspect_clip(start_sec, end_sec, frames=6)` to inspect high-detail dense frames with
 * `[MM:SS.d]` timestamps from an exact temporal window (`1..30 s`, `2..8` frames) — `+0 B` extra
 * weights, `0` extra permissions, strict active-attachment-only & path-traversal security!
 */
class VideoZoomToolset(
    private val activeVideosProvider: () -> List<ActiveVideoHandle>,
    private val frameExtractor: ZoomFrameExtractor,
    private val allowedLocalRootDir: File? = null,
    private val maxDim: Int = DEFAULT_ZOOM_MAX_DIM,
    private val maxCallsPerTurn: Int = MAX_CALLS_PER_TURN,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ownPackageName: String = "",
) {
    private val safeMaxCallsPerTurn: Int = maxCallsPerTurn.coerceAtLeast(1)
    private val executedZoomCalls = AtomicInteger(0)

    val zoomCallsExecuted: Int
        get() = executedZoomCalls.get()

    val maxZoomCallsPerTurn: Int
        get() = safeMaxCallsPerTurn

    val remainingZoomCalls: Int
        get() = (safeMaxCallsPerTurn - executedZoomCalls.get()).coerceAtLeast(0)

    val isZoomBudgetExhausted: Boolean
        get() = executedZoomCalls.get() >= safeMaxCallsPerTurn

    private fun tryReserveZoomCallSlot(): Int {
        while (true) {
            val cur = executedZoomCalls.get()
            if (cur >= safeMaxCallsPerTurn) return -1
            if (executedZoomCalls.compareAndSet(cur, cur + 1)) return cur + 1
        }
    }

    /**
     * Scopes `video_inspect_clip` strictly to turns with an active video attachment so non-video
     * turns keep Harmony's `.q4pc` Sticky L0 prefix cache at `0` extra prompt tokens.
     */
    fun shouldExposeToolForTurn(): Boolean = activeVideosProvider().isNotEmpty()

    /**
     * Builds the OpenAI-compatible `tools` JSON array for `video_inspect_clip`.
     */
    fun buildOpenAiToolsJson(): JSONArray = VideoZoomToolset.buildOpenAiToolsJson()

    /**
     * Builds the compact Qwen4 `<tools>` system prompt block listing active attached videos and
     * instructing skim-first, temporal-zoom-on-demand inspection.
     */
    fun buildQwenToolSystemPrompt(): String {
        val active = activeVideosProvider()
        val schemas = buildOpenAiToolsJson()
        return buildString {
            appendLine("# Built-in Offline Agentic Video Temporal Zoom Tool")
            appendLine("You have a 100% offline local tool `video_inspect_clip` to extract dense high-detail frames from a specific time window of an attached video.")
            if (active.isNotEmpty()) {
                append("Active attached video(s): ")
                appendLine(
                    active.joinToString(", ") { h ->
                        val dur = VideoTimelineFormatter.formatTimestampMs(h.durationMs)
                        "\"${h.videoId}\" (${h.displayLabel}, duration $dur)"
                    },
                )
            }
            appendLine("Workflow: skim the initial adaptive keyframes & timeline first; if you need to read fine text, count rapid actions, or verify a brief moment, call `video_inspect_clip` with `start_sec`, `end_sec` (window clamped to 1..30 s), and optional `frames` (2..8, default 6) or `fps` (0.25..4.0). Max $safeMaxCallsPerTurn zoom calls per turn.")
            appendLine("To invoke the tool, emit a JSON block wrapped in <tool_call> and </tool_call> tags:")
            appendLine("""<tool_call>{"name": "video_inspect_clip", "arguments": {"start_sec": 70.0, "end_sec": 76.0, "frames": 6}}</tool_call>""")
            appendLine("<tools>")
            appendLine(schemas.toString())
            append("</tools>")
        }
    }

    /**
     * Executes a parsed `video_inspect_clip` tool call with strict schema validation, bounds
     * clamping, active-attachment-only & path-traversal enforcement, and `[MM:SS.d]` frame output.
     */
    suspend fun execute(call: ParsedMcpToolCall): McpToolExecutionOutcome {
        val startedMs = clockMs()
        val toolName = call.rawName.trim().lowercase(Locale.ROOT)
        return try {
            if (toolName != TOOL_VIDEO_INSPECT_CLIP) {
                return errorOutcome(call.id, toolName, "Unknown video zoom tool '${call.rawName}'", startedMs)
            }
            val args = call.arguments

            // Reject any attempt to smuggle raw filesystem/URI parameters in tool arguments.
            for (forbiddenKey in FORBIDDEN_PATH_ARG_KEYS) {
                if (args.has(forbiddenKey) && !args.isNull(forbiddenKey)) {
                    return errorOutcome(
                        callId = call.id,
                        toolName = toolName,
                        error = "Security policy denied: arbitrary path parameter '$forbiddenKey' is not allowed; only active attached videos may be inspected.",
                        startedMs = startedMs,
                        decisionLabel = "BLOCKED_PATH_SAFETY",
                    )
                }
            }

            val requestedVideoId = if (args.has("video_id") && !args.isNull("video_id")) {
                args.optString("video_id", "").trim()
            } else {
                ""
            }
            val targetHandle = resolveActiveVideoHandle(
                activeVideos = activeVideosProvider(),
                requestedVideoId = requestedVideoId,
                allowedLocalRootDir = allowedLocalRootDir,
                ownPackageName = ownPackageName,
            ).getOrElse { err ->
                return errorOutcome(
                    callId = call.id,
                    toolName = toolName,
                    error = err.message ?: "Active video target denied",
                    startedMs = startedMs,
                    decisionLabel = "BLOCKED_ACTIVE_VIDEO_SECURITY",
                )
            }

            val startSec = parseFiniteDoubleArg(args, "start_sec")
                ?: return errorOutcome(call.id, toolName, "Missing or invalid required numeric parameter 'start_sec'.", startedMs)
            val endSec = parseFiniteDoubleArg(args, "end_sec")
                ?: return errorOutcome(call.id, toolName, "Missing or invalid required numeric parameter 'end_sec'.", startedMs)
            val framesArg: Int? = if (args.has("frames") && !args.isNull("frames")) {
                parseIntArg(args, "frames")
                    ?: return errorOutcome(call.id, toolName, "Invalid integer parameter 'frames'.", startedMs)
            } else {
                null
            }
            val fpsArg: Double? = if (args.has("fps") && !args.isNull("fps")) {
                parseFiniteDoubleArg(args, "fps")
                    ?: return errorOutcome(call.id, toolName, "Invalid numeric parameter 'fps'.", startedMs)
            } else {
                null
            }

            val plan = planZoomWindow(
                startSecRaw = startSec,
                endSecRaw = endSec,
                framesRaw = framesArg,
                durationMs = targetHandle.durationMs,
                fpsRaw = fpsArg,
            ).getOrElse { err ->
                return errorOutcome(call.id, toolName, err.message ?: "Invalid temporal zoom window", startedMs)
            }

            val callOrdinal = tryReserveZoomCallSlot()
            if (callOrdinal < 0) {
                return errorOutcome(
                    callId = call.id,
                    toolName = toolName,
                    error = "Video zoom call cap ($safeMaxCallsPerTurn per turn) reached. Synthesize your final answer from the keyframes and zoomed frames already inspected.",
                    startedMs = startedMs,
                    decisionLabel = "BLOCKED_ZOOM_CALL_LIMIT",
                )
            }

            val safeMaxDim = maxDim.coerceIn(256, 1536)
            val extracted = frameExtractor.extractFrames(targetHandle, plan, safeMaxDim)
            if (extracted.isEmpty()) {
                return errorOutcome(
                    callId = call.id,
                    toolName = toolName,
                    error = "Could not extract dense frames for window [${plan.formattedTimestamps.firstOrNull() ?: "00:00.0"}–${plan.formattedTimestamps.lastOrNull() ?: "00:00.0"}].",
                    startedMs = startedMs,
                )
            }

            val useHours = targetHandle.durationMs >= 3_600_000L
            val actualTimestampsMs = extracted.map { it.timestampMs }
            val actualFormatted = actualTimestampsMs.map {
                VideoTimelineFormatter.formatTimestampMs(it, includeTenths = true, forceHours = useHours)
            }
            val startLabel = VideoTimelineFormatter.formatTimestampMs(
                (plan.clampedStartSec * 1_000.0).roundToLong(),
                includeTenths = true,
                forceHours = useHours,
            )
            val endLabel = VideoTimelineFormatter.formatTimestampMs(
                (plan.clampedEndSec * 1_000.0).roundToLong(),
                includeTenths = true,
                forceHours = useHours,
            )
            val windowDurMs = ((plan.clampedEndSec - plan.clampedStartSec) * 1_000.0).roundToLong().coerceAtLeast(100L)

            // Maintain Q4V1 even-frame parity for Kind.VIDEO; emit crisp per-frame IMAGE attachments
            // when an odd frame count was explicitly requested or decoded so zero frames are dropped.
            val attachments: List<MediaAttachment> = if (extracted.size >= 2 && extracted.size % 2 == 0) {
                listOf(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.VIDEO,
                        label = "Zoom [$startLabel–$endLabel] (${extracted.size}f)",
                        dataUris = extracted.map { it.dataUri },
                        fps = MediaEncoder.computeEffectiveVideoFps(extracted.size, windowDurMs),
                        frameTimestampsMs = actualTimestampsMs,
                        durationMs = targetHandle.durationMs,
                    ),
                )
            } else {
                extracted.mapIndexed { idx, frame ->
                    MediaAttachment(
                        kind = MediaAttachment.Kind.IMAGE,
                        label = "Zoom [${actualFormatted[idx]}]",
                        dataUris = listOf(frame.dataUri),
                        frameTimestampsMs = listOf(frame.timestampMs),
                        durationMs = targetHandle.durationMs,
                    )
                }
            }

            val timelineLine = VideoTimelineFormatter.formatVideoTimelineLine(
                frameTimestampsMs = actualTimestampsMs,
                frameCount = extracted.size,
                durationMs = targetHandle.durationMs,
                includeTenths = true,
            )
            val tsArr = JSONArray().apply { actualFormatted.forEach { put(it) } }
            val resultJson = JSONObject()
                .put("ok", true)
                .put("tool", TOOL_VIDEO_INSPECT_CLIP)
                .put("video_id", targetHandle.videoId)
                .put("start_sec", round2(plan.clampedStartSec))
                .put("end_sec", round2(plan.clampedEndSec))
                .put("window_label", "[$startLabel–$endLabel]")
                .put("window_clamped", plan.windowClamped)
                .put("frames_extracted", extracted.size)
                .put("frames_clamped", plan.framesClamped)
                .put("effective_fps", round2(plan.effectiveFps))
                .put("zoom_calls_used", callOrdinal)
                .put("zoom_calls_limit", safeMaxCallsPerTurn)
                .put("timestamps", tsArr)
                .put("timeline", timelineLine)

            McpToolExecutionOutcome(
                callId = call.id,
                serverId = LOCAL_VIDEO_ZOOM_SERVER_ID,
                serverName = LOCAL_VIDEO_ZOOM_SERVER_NAME,
                serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                toolName = TOOL_VIDEO_INSPECT_CLIP,
                allowed = true,
                decisionLabel = "AUTO_ALLOW_LOCAL_VIDEO_ZOOM",
                isError = false,
                textSummary = resultJson.toString(),
                mediaAttachments = attachments,
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            errorOutcome(
                callId = call.id,
                toolName = toolName,
                error = t.message ?: t.javaClass.simpleName,
                startedMs = startedMs,
            )
        }
    }

    private fun errorOutcome(
        callId: String,
        toolName: String,
        error: String,
        startedMs: Long,
        decisionLabel: String = "LOCAL_VIDEO_ZOOM_ERROR",
    ): McpToolExecutionOutcome {
        val errObj = JSONObject()
            .put("ok", false)
            .put("tool", toolName)
            .put("error", error)
        return McpToolExecutionOutcome(
            callId = callId,
            serverId = LOCAL_VIDEO_ZOOM_SERVER_ID,
            serverName = LOCAL_VIDEO_ZOOM_SERVER_NAME,
            serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
            toolName = toolName,
            allowed = !decisionLabel.startsWith("BLOCKED_"),
            decisionLabel = decisionLabel,
            isError = true,
            textSummary = errObj.toString(),
            durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
        )
    }

    companion object {
        const val LOCAL_VIDEO_ZOOM_SERVER_ID: String = "harmony_video_zoom_local"
        const val LOCAL_VIDEO_ZOOM_SERVER_NAME: String = "Harmony Video Temporal Zoom"
        const val TOOL_VIDEO_INSPECT_CLIP: String = "video_inspect_clip"

        const val DEFAULT_ZOOM_FRAMES: Int = 6
        const val MIN_ZOOM_FRAMES: Int = 2
        const val MAX_ZOOM_FRAMES: Int = 8
        const val MIN_WINDOW_SEC: Double = 1.0
        const val MAX_WINDOW_SEC: Double = 30.0
        const val MIN_ZOOM_FPS: Double = 0.25
        const val MAX_ZOOM_FPS: Double = 4.0
        const val MAX_CALLS_PER_TURN: Int = 3
        const val DEFAULT_ZOOM_MAX_DIM: Int = 1024

        private val SAFE_VIDEO_ID_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        private val FORBIDDEN_PATH_ARG_KEYS = listOf("path", "file", "file_path", "uri", "url", "source")

        fun isVideoZoomTool(rawName: String?): Boolean =
            rawName?.trim()?.lowercase(Locale.ROOT) == TOOL_VIDEO_INSPECT_CLIP

        /**
         * Builds the OpenAI-compatible `tools` JSON schema for `video_inspect_clip`.
         */
        fun buildOpenAiToolsJson(): JSONArray = JSONArray().put(
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", TOOL_VIDEO_INSPECT_CLIP)
                        .put(
                            "description",
                            "Extract dense, high-detail frames with [MM:SS.d] timestamps from a specific temporal window of an active attached video. Use this after skimming the initial keyframes to zoom into exact moments, read fine text, or verify brief events. Window is clamped to 1..30 seconds and frames are clamped to 2..8.",
                        )
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put(
                                            "start_sec",
                                            JSONObject()
                                                .put("type", "number")
                                                .put("description", "Start timestamp in seconds (must satisfy 0 <= start_sec < end_sec <= duration_sec)."),
                                        )
                                        .put(
                                            "end_sec",
                                            JSONObject()
                                                .put("type", "number")
                                                .put("description", "End timestamp in seconds (must satisfy start_sec < end_sec <= duration_sec; span clamped to 1..30 s)."),
                                        )
                                        .put(
                                            "frames",
                                            JSONObject()
                                                .put("type", "integer")
                                                .put("description", "Number of dense high-detail frames to extract (default 6, clamped to 2..8)."),
                                        )
                                        .put(
                                            "fps",
                                            JSONObject()
                                                .put("type", "number")
                                                .put("description", "Optional sampling rate in frames per second (clamped to 0.25..4.0; used to derive frame count clamped to 2..8 when 'frames' is omitted)."),
                                        )
                                        .put(
                                            "video_id",
                                            JSONObject()
                                                .put("type", "string")
                                                .put("description", "Optional ID of the active attached video when multiple videos are attached."),
                                        ),
                                )
                                .put("required", JSONArray().put("start_sec").put("end_sec")),
                        ),
                ),
        )

        /**
         * Validates that a requested [requestedVideoId] is path-safe (no `..`, `/`, `\`, URI
         * schemes, or NUL bytes), resolves strictly to a registered active attachment, and — if
         * backed by a local [File] with [allowedLocalRootDir] — stays canonically inside that root.
         */
        fun isUnsafeVideoSourceUri(
            rawUri: String,
            ownPackageName: String = "",
        ): Boolean {
            val trimmed = rawUri.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.contains('\u0000')) return true
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.startsWith("file:")) return true
            // Iteratively percent-decode to block %2e%2e / %252e%252e traversal bypasses (#200).
            var decoded = trimmed
            repeat(3) {
                if (decoded.contains("..")) return true
                val next = decodePercentEscapes(decoded)
                if (next == decoded) return@repeat
                decoded = next
            }
            if (decoded.contains("..")) return true
            if (lower.startsWith("content://")) {
                val authority = lower.removePrefix("content://").substringBefore('/').substringBefore('?')
                val cleanPkg = ownPackageName.trim().lowercase(Locale.ROOT)
                if (cleanPkg.isNotEmpty() &&
                    (authority == "$cleanPkg.fileprovider" ||
                        (authority.endsWith(".fileprovider") && authority.startsWith("$cleanPkg.")))
                ) {
                    return true
                }
                if (authority == "com.harmony.qwen4.fileprovider" ||
                    authority == "com.harmony.qwen4.direct.fileprovider" ||
                    (authority.endsWith(".fileprovider") && authority.startsWith("com.harmony.qwen4."))
                ) {
                    return true
                }
            }
            return false
        }

        private fun decodePercentEscapes(input: String): String {
            if ('%' !in input) return input
            val sb = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%' && i + 2 < input.length) {
                    val hi = Character.digit(input[i + 1], 16)
                    val lo = Character.digit(input[i + 2], 16)
                    if (hi >= 0 && lo >= 0) {
                        sb.append(((hi shl 4) or lo).toChar())
                        i += 3
                        continue
                    }
                }
                sb.append(c)
                i++
            }
            return sb.toString()
        }

        fun resolveActiveVideoHandle(
            activeVideos: List<ActiveVideoHandle>,
            requestedVideoId: String = "",
            allowedLocalRootDir: File? = null,
            ownPackageName: String = "",
        ): Result<ActiveVideoHandle> {
            if (activeVideos.isEmpty()) {
                return Result.failure(SecurityException("No active video attachment is available to inspect."))
            }
            val cleanId = requestedVideoId.trim()
            val handle = if (cleanId.isEmpty()) {
                activeVideos.last()
            } else {
                if (cleanId.contains("..") ||
                    cleanId.contains('/') ||
                    cleanId.contains('\\') ||
                    cleanId.contains('\u0000') ||
                    cleanId.contains("://") ||
                    !SAFE_VIDEO_ID_RE.matches(cleanId)
                ) {
                    return Result.failure(SecurityException("Invalid video_id '$cleanId': path traversal and URI schemes are forbidden."))
                }
                activeVideos.firstOrNull { it.videoId == cleanId }
                    ?: return Result.failure(SecurityException("Video '$cleanId' is not an active attachment in this conversation."))
            }

            // Defense-in-depth canonical path confinement for file-backed handles.
            val file = handle.localFile
            if (file != null) {
                if (file.path.contains("..")) {
                    return Result.failure(SecurityException("Video file path contains forbidden '..' traversal segment."))
                }
                if (allowedLocalRootDir != null) {
                    val rootCanonical = allowedLocalRootDir.canonicalFile
                    val fileCanonical = file.canonicalFile
                    val rootPrefix = rootCanonical.path.let { p ->
                        if (p.endsWith(File.separator)) p else p + File.separator
                    }
                    if (fileCanonical.path != rootCanonical.path && !fileCanonical.path.startsWith(rootPrefix)) {
                        return Result.failure(SecurityException("Video file escapes allowed attachment sandbox root."))
                    }
                }
            }
            if (isUnsafeVideoSourceUri(handle.sourceUri, ownPackageName = ownPackageName)) {
                return Result.failure(SecurityException("Unsafe video source URI rejected."))
            }
            return Result.success(handle)
        }

        /**
         * Pure-JVM validator and dense-window timestamp planner for `video_inspect_clip`:
         * - Strictly enforces `0 <= start_sec < end_sec <= duration_sec` (rejects NaN/Inf/out-of-bounds).
         * - Clamps window duration into `[1.0 s, 30.0 s]` (for clips shorter than `1.0 s`, safely uses
         *   the full clip `[0, duration_sec]`).
         * - Clamps `frames` into `[2, 8]` (default `6`).
         * - Emits dense ascending timestamps in microseconds & milliseconds plus `[MM:SS.d]` labels.
         */
        fun planZoomWindow(
            startSecRaw: Double,
            endSecRaw: Double,
            framesRaw: Int? = DEFAULT_ZOOM_FRAMES,
            durationMs: Long,
            fpsRaw: Double? = null,
        ): Result<ZoomWindowPlan> {
            if (durationMs <= 0L) {
                return Result.failure(IllegalArgumentException("Active video duration is invalid ($durationMs ms)."))
            }
            if (!startSecRaw.isFinite() || !endSecRaw.isFinite()) {
                return Result.failure(IllegalArgumentException("start_sec and end_sec must be finite numbers."))
            }
            if (fpsRaw != null && (!fpsRaw.isFinite() || fpsRaw <= 0.0)) {
                return Result.failure(IllegalArgumentException("fps ($fpsRaw) must be a finite positive number."))
            }
            val durationSec = durationMs.toDouble() / 1_000.0
            if (startSecRaw < 0.0) {
                return Result.failure(IllegalArgumentException("start_sec ($startSecRaw) must be >= 0."))
            }
            if (endSecRaw <= startSecRaw) {
                return Result.failure(IllegalArgumentException("end_sec ($endSecRaw) must be strictly greater than start_sec ($startSecRaw)."))
            }
            if (endSecRaw > durationSec + 1e-6) {
                return Result.failure(
                    IllegalArgumentException(
                        "end_sec (${round2(endSecRaw)}) exceeds video duration (${round2(durationSec)} s).",
                    ),
                )
            }

            val rawSpan = endSecRaw - startSecRaw
            var clampedStart = startSecRaw.coerceIn(0.0, durationSec)
            var clampedEnd = endSecRaw.coerceIn(0.0, durationSec)
            var windowClamped = false

            if (rawSpan > MAX_WINDOW_SEC + 1e-9) {
                clampedEnd = minOf(durationSec, clampedStart + MAX_WINDOW_SEC)
                windowClamped = true
            } else if (rawSpan < MIN_WINDOW_SEC - 1e-9) {
                if (durationSec <= MIN_WINDOW_SEC) {
                    clampedStart = 0.0
                    clampedEnd = durationSec
                } else {
                    val mid = (clampedStart + clampedEnd) * 0.5
                    var s = mid - (MIN_WINDOW_SEC * 0.5)
                    var e = mid + (MIN_WINDOW_SEC * 0.5)
                    if (s < 0.0) {
                        e = minOf(durationSec, e - s)
                        s = 0.0
                    } else if (e > durationSec) {
                        s = maxOf(0.0, s - (e - durationSec))
                        e = durationSec
                    }
                    clampedStart = s
                    clampedEnd = e
                }
                windowClamped = abs((clampedEnd - clampedStart) - rawSpan) > 1e-6
            }

            val clampedFrames: Int
            val framesClamped: Boolean
            if (framesRaw != null) {
                clampedFrames = framesRaw.coerceIn(MIN_ZOOM_FRAMES, MAX_ZOOM_FRAMES)
                framesClamped = clampedFrames != framesRaw
            } else if (fpsRaw != null) {
                val clampedFps = fpsRaw.coerceIn(MIN_ZOOM_FPS, MAX_ZOOM_FPS)
                val effectiveSpanSec = (clampedEnd - clampedStart).coerceAtLeast(0.1)
                val derivedRaw = (effectiveSpanSec * clampedFps).roundToInt()
                clampedFrames = derivedRaw.coerceIn(MIN_ZOOM_FRAMES, MAX_ZOOM_FRAMES)
                framesClamped = (clampedFrames != derivedRaw) || abs(clampedFps - fpsRaw) > 1e-9
            } else {
                clampedFrames = DEFAULT_ZOOM_FRAMES.coerceIn(MIN_ZOOM_FRAMES, MAX_ZOOM_FRAMES)
                framesClamped = false
            }

            val startUs = (clampedStart * 1_000_000.0).roundToLong().coerceIn(0L, durationMs * 1_000L)
            val maxEndUs = (durationMs * 1_000L).coerceAtLeast(startUs)
            val endUs = (clampedEnd * 1_000_000.0).roundToLong().coerceIn(startUs, maxEndUs)
            val spanUs = (endUs - startUs).coerceAtLeast(0L)

            val timestampsUs = List(clampedFrames) { idx ->
                val frac = idx.toDouble() / (clampedFrames - 1).coerceAtLeast(1).toDouble()
                (startUs + (spanUs.toDouble() * frac).roundToLong()).coerceIn(startUs, endUs)
            }
            val timestampsMs = timestampsUs.map { (it + 500L) / 1_000L }
            val useHours = durationMs >= 3_600_000L
            val formatted = timestampsMs.map {
                VideoTimelineFormatter.formatTimestampMs(it, includeTenths = true, forceHours = useHours)
            }
            val effectiveSpanMs = ((clampedEnd - clampedStart) * 1_000.0).roundToLong().coerceAtLeast(100L)
            val effectiveFps = MediaEncoder.computeEffectiveVideoFps(clampedFrames, effectiveSpanMs)

            return Result.success(
                ZoomWindowPlan(
                    requestedStartSec = startSecRaw,
                    requestedEndSec = endSecRaw,
                    clampedStartSec = clampedStart,
                    clampedEndSec = clampedEnd,
                    windowClamped = windowClamped,
                    frameCount = clampedFrames,
                    framesClamped = framesClamped,
                    durationMs = durationMs,
                    timestampsUs = timestampsUs,
                    timestampsMs = timestampsMs,
                    formattedTimestamps = formatted,
                    effectiveFps = effectiveFps,
                ),
            )
        }

        /**
         * Pure-JVM helper for dense sub-GOP zoom extraction: uses exact
         * [MediaMetadataRetriever.OPTION_CLOSEST] FIRST (scaled -> unscaled) so dense `[MM:SS.d]`
         * zoom windows never snap backward to out-of-window IDR keyframes, falling back to
         * [MediaMetadataRetriever.OPTION_CLOSEST_SYNC] strictly as a last resort when exact decode
         * returns `null`.
         */
        internal fun <T> extractZoomFrameExactFirst(
            timeUs: Long,
            decodeScaled: (timeUs: Long, option: Int) -> T?,
            decodeUnscaled: (timeUs: Long, option: Int) -> T?,
        ): T? = decodeScaled(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            ?: decodeUnscaled(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            ?: decodeScaled(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)

        /**
         * Creates an Android `MediaMetadataRetriever` dense frame extractor using exact
         * [MediaMetadataRetriever.OPTION_CLOSEST] primary (scaled -> unscaled -> `OPTION_CLOSEST_SYNC`
         * last resort) so sub-GOP dense temporal zoom windows (`2..8` frames) always capture the exact
         * `[MM:SS.d]` moments with zero out-of-window IDR ping-pong and zero bitmap leaks.
         */
        fun createAndroidExtractor(context: Context): ZoomFrameExtractor =
            ZoomFrameExtractor { handle, plan, maxDim ->
                withContext(Dispatchers.IO) {
                    val retriever = MediaMetadataRetriever()
                    try {
                        val local = handle.localFile
                        if (local != null && local.isFile) {
                            retriever.setDataSource(local.absolutePath)
                        } else {
                            retriever.setDataSource(context, Uri.parse(handle.sourceUri))
                        }
                        val safeMaxDim = maxDim.coerceIn(256, 1536)
                        val out = ArrayList<ExtractedZoomFrame>(plan.timestampsUs.size)
                        for (timeUs in plan.timestampsUs) {
                            currentCoroutineContext().ensureActive()
                            val bmp = extractZoomFrameExactFirst(
                                timeUs = timeUs,
                                decodeScaled = { ts, opt ->
                                    runCatching { retriever.getScaledFrameAtTime(ts, opt, safeMaxDim, safeMaxDim) }.getOrNull()
                                },
                                decodeUnscaled = { ts, opt ->
                                    runCatching { retriever.getFrameAtTime(ts, opt) }.getOrNull()
                                },
                            )
                            if (bmp != null) {
                                var scaled: Bitmap? = null
                                try {
                                    scaled = scaleBitmapToMaxDim(bmp, safeMaxDim)
                                    val dataUri = encodeJpegDataUri(scaled, quality = 86)
                                    out += ExtractedZoomFrame(
                                        timestampMs = (timeUs + 500L) / 1_000L,
                                        dataUri = dataUri,
                                    )
                                } finally {
                                    val s = scaled
                                    if (s != null && s !== bmp && !s.isRecycled) s.recycle()
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            }
                        }
                        out
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        emptyList()
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
            }

        private fun parseFiniteDoubleArg(args: JSONObject, key: String): Double? {
            if (!args.has(key) || args.isNull(key)) return null
            val raw = args.opt(key) ?: return null
            val parsed = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            }
            return parsed?.takeIf { it.isFinite() }
        }

        private fun parseIntArg(args: JSONObject, key: String): Int? {
            val raw = args.opt(key) ?: return null
            return when (raw) {
                is Int -> raw
                is Long -> raw.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                is Number -> {
                    val d = raw.toDouble()
                    if (!d.isFinite()) null else d.toInt()
                }
                is String -> raw.trim().toIntOrNull()
                else -> null
            }
        }

        private fun scaleBitmapToMaxDim(src: Bitmap, maxDim: Int): Bitmap {
            val w = src.width
            val h = src.height
            val longest = maxOf(w, h)
            if (longest <= maxDim || w <= 0 || h <= 0) return src
            val ratio = maxDim.toFloat() / longest.toFloat()
            val nw = (w * ratio).toInt().coerceAtLeast(1)
            val nh = (h * ratio).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(src, nw, nh, true)
        }

        private fun encodeJpegDataUri(bmp: Bitmap, quality: Int): String {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            return "data:image/jpeg;base64,$b64"
        }

        private fun round2(v: Double): Double = kotlin.math.round(v * 100.0) / 100.0
    }
}
