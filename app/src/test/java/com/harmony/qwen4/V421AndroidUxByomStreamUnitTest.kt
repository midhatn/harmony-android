// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.SafZeroCopyByomMount
import com.harmony.qwen4.models.SafZeroCopyMountSession
import com.harmony.qwen4.ui.ActiveStreamingMessageState
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.BubbleTelemetryFormatter
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyUiState
import com.harmony.qwen4.ui.StreamingScrollLockController
import com.harmony.qwen4.ui.byomZeroCopyBadge
import com.harmony.qwen4.ui.byomZeroCopyMountSubtitle
import com.harmony.qwen4.ui.byomZeroCopyMountTitle
import com.harmony.qwen4.ui.byomZeroCopyOverlayCopyNote
import com.harmony.qwen4.ui.jumpToLatestLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies Android v4.2.1 PR-2 clean-room mobile UX & BYOM improvements:
 * 1. Zero-copy SAF `ParcelFileDescriptor` read-only BYOM mount (`SafZeroCopyByomMount` &
 *    `SafZeroCopyMountSession`): fail-closed magic/ELF/GGUF/non-regular FD checks, `.q4sc`
 *    overlay refusal, exact `/proc/self/fd/<N>` path mapping, deterministic FD closing on both
 *    happy-path teardown and mid-mount failure (0 FD leaks), and `CustomModelProfile` round-trip.
 * 2. Streaming UX user-scroll-lock & `33 ms` (~30 Hz) paced scroll following
 *    (`StreamingScrollLockController`): zero scroll-fight on first-pixel upward user drag,
 *    unread-output indicator tracking, clean bottom re-arm, and `33 ms` frame pacing.
 * 3. Optional per-bubble TTFT / tok/s / token telemetry chip (`BubbleTelemetryFormatter`):
 *    exact formatting from `ChatHistoryStore` / live stream fields, NaN/Inf/negative sanitization,
 *    bilingual accessibility copy, and strict `showPerformanceStats` gating (zero consumer clutter).
 * 4. Strict preservation of 5-item Consumer Settings, 3-Option ModelsScreen, and EN/AR parity.
 */
class V421AndroidUxByomStreamUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun headerWithMagic(magic: Int, size: Int = 896): ByteArray {
        val buf = ByteArray(size)
        ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).putInt(0, magic)
        return buf
    }

    private fun baseStartConfig(
        modelPath: String,
        tokenizerPath: String,
        engramPath: String = "",
        dflash2Path: String = "",
        visionPath: String = "",
    ): HarmonyEngineService.StartConfig = HarmonyEngineService.StartConfig(
        modelPath = modelPath,
        engramPath = engramPath,
        tokenizerPath = tokenizerPath,
        dflash2Path = dflash2Path,
        visionPath = visionPath,
        bindHost = "127.0.0.1",
        port = 8080,
        apiKey = "",
        maxContext = 32_768,
        ramBudgetMb = 0,
        enableShortlist = true,
        moeTier2Mode = "dma40",
    )

    // =========================================================================
    // 1. Zero-Copy SAF BYOM Mount Helper & Profile Round-Trip
    // =========================================================================

    @Test
    fun safZeroCopyHelperClassifiesUrisRolesAndDisplayNamesCleanly() {
        assertTrue(SafZeroCopyByomMount.isContentUri("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fqwen4.q4rm"))
        assertTrue(SafZeroCopyByomMount.isContentUri("  CONTENT://provider/doc/42 "))
        assertFalse(SafZeroCopyByomMount.isContentUri("/data/user/0/com.harmony.qwen4/no_backup/models/qwen4.q4rm"))
        assertFalse(SafZeroCopyByomMount.isContentUri(""))

        // Eligible weight containers support zero-copy; .q4sc overlay is strictly fail-closed
        assertTrue(SafZeroCopyByomMount.supportsZeroCopyMount(ModelRole.TRUNK))
        assertTrue(SafZeroCopyByomMount.supportsZeroCopyMount(ModelRole.ENGRAM))
        assertTrue(SafZeroCopyByomMount.supportsZeroCopyMount(ModelRole.TOKENIZER))
        assertTrue(SafZeroCopyByomMount.supportsZeroCopyMount(ModelRole.DFLASH2))
        assertTrue(SafZeroCopyByomMount.supportsZeroCopyMount(ModelRole.VISION))
        assertFalse(SafZeroCopyByomMount.supportsZeroCopyMount(ModelRole.OVERLAY))

        // URL-decoded SAF document names preserve literal '+' and strip tree prefixes
        assertEquals(
            "qwen4+fitq2.q4rm",
            SafZeroCopyByomMount.displayNameForPath(
                "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fqwen4+fitq2.q4rm",
            ),
        )
        assertEquals(
            "engram_q4.q4e2",
            SafZeroCopyByomMount.displayNameForPath(
                "content://com.android.externalstorage.documents/document/1A2B-3C4D%3AModels%2Fengram_q4.q4e2",
            ),
        )
        assertEquals(
            "local_trunk.q4rm",
            SafZeroCopyByomMount.displayNameForPath("/storage/emulated/0/Download/local_trunk.q4rm"),
        )
    }

    @Test
    fun customModelProfileRoundTripsZeroCopyUriAndAvailabilityChecksPersistedGrants() {
        val safUri = "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fcustom_qwen4.q4rm"
        val profile = CustomModelProfile(
            id = "byom_saf001",
            displayName = "Custom Qwen4 SAF",
            trunkPath = safUri,
            trunkDisplayName = "custom_qwen4.q4rm",
            useOfficialEngram = true,
            useOfficialTokenizer = true,
        )
        assertTrue(profile.hasZeroCopySafMount)
        assertEquals("custom_qwen4.q4rm", profile.effectiveTrunkLabel())
        assertFalse(profile.isTrunkAvailable(persistedSafReadUris = emptySet()))
        assertTrue(profile.isTrunkAvailable(persistedSafReadUris = setOf(safUri)))

        val json = CustomModelProfile.toJsonArrayString(listOf(profile))
        val parsed = CustomModelProfile.fromJsonArrayString(json)
        assertEquals(1, parsed.size)
        assertEquals(safUri, parsed.first().trunkPath)
        assertEquals("custom_qwen4.q4rm", parsed.first().trunkDisplayName)
        assertTrue(parsed.first().hasZeroCopySafMount)

        // Regular file availability still works seamlessly
        val localFile = tempFolder.newFile("local_model.q4rm").apply { writeBytes(headerWithMagic(HarmonyBinaryValidator.MAGIC_Q4RM)) }
        val localProfile = CustomModelProfile(
            id = "byom_local01",
            displayName = "Local Trunk",
            trunkPath = localFile.absolutePath,
        )
        assertFalse(localProfile.hasZeroCopySafMount)
        assertTrue(localProfile.isTrunkAvailable())
    }

    // =========================================================================
    // 2. SafZeroCopyMountSession: Happy Path, TOCTOU Guard & Zero FD Leaks
    // =========================================================================

    @Test
    fun safMountSessionMapsAllSlotsToProcSelfFdAndClosesDeterministically() {
        val trunkUri = "content://docs/document/primary%3Aqwen4.q4rm"
        val engramUri = "content://docs/document/primary%3Aengram.q4e2"
        val tokUri = "content://docs/document/primary%3Atokenizer.q4t"
        val draftUri = "content://docs/document/primary%3Adraft.q4d"
        val visionUri = "content://docs/document/primary%3Avision.q4v"

        val closedCount = AtomicInteger(0)
        val opener = SafZeroCopyByomMount.SlotFdOpener { uri, role ->
            val (fd, magic, size, name) = when (role) {
                ModelRole.TRUNK -> Quad(41, HarmonyBinaryValidator.MAGIC_Q4RM, 12_000_000_000L, "qwen4.q4rm")
                ModelRole.TOKENIZER -> Quad(42, HarmonyBinaryValidator.MAGIC_Q4TK, 12_500_000L, "tokenizer.q4t")
                ModelRole.ENGRAM -> Quad(43, HarmonyBinaryValidator.MAGIC_Q4E2, 6_400_000_000L, "engram.q4e2")
                ModelRole.DFLASH2 -> Quad(44, HarmonyBinaryValidator.MAGIC_Q4DF, 900_000_000L, "draft.q4d")
                ModelRole.VISION -> Quad(45, HarmonyBinaryValidator.MAGIC_Q4V1, 500_000_000L, "vision.q4v")
                else -> error("Unexpected role $role for $uri")
            }
            Result.success(
                SafZeroCopyByomMount.OpenedSlotDescriptor(
                    fd = fd,
                    sizeBytes = size,
                    isRegularSeekable = true,
                    displayName = name,
                    headerPrefix = headerWithMagic(magic),
                    closeable = Closeable { closedCount.incrementAndGet() },
                ),
            )
        }

        val outcome = SafZeroCopyMountSession.mountForStartConfig(
            cfg = baseStartConfig(
                modelPath = trunkUri,
                tokenizerPath = tokUri,
                engramPath = engramUri,
                dflash2Path = draftUri,
                visionPath = visionUri,
            ),
            opener = opener,
        )
        assertTrue("Expected Ready outcome, got $outcome", outcome is SafZeroCopyMountSession.MountOutcome.Ready)
        val session = (outcome as SafZeroCopyMountSession.MountOutcome.Ready).session
        assertEquals("/proc/self/fd/41", session.resolvedModelPath)
        assertEquals(12_000_000_000L, session.modelBytes)
        assertEquals("qwen4.q4rm", session.modelDisplayName)
        assertEquals("/proc/self/fd/42", session.resolvedTokenizerPath)
        assertEquals("/proc/self/fd/43", session.resolvedEngramPath)
        assertEquals("/proc/self/fd/44", session.resolvedDflash2Path)
        assertEquals("/proc/self/fd/45", session.resolvedVisionPath)
        assertEquals(5, session.mountedSlotCount)
        assertFalse(session.isClosed)
        assertEquals(0, closedCount.get())

        // Idempotent close releases all 5 FDs exactly once
        session.close()
        session.close()
        assertTrue(session.isClosed)
        assertEquals(5, closedCount.get())
    }

    @Test
    fun safMountSessionFailsClosedOnElfSwapNonRegularFdAndClosesAlreadyOpenedFds() {
        val trunkUri = "content://docs/document/primary%3Aqwen4.q4rm"
        val tokUri = "content://docs/document/primary%3Atokenizer.q4t"

        // Case A: Trunk opens fine, then tokenizer was swapped with an ELF binary -> trunk FD MUST close!
        val openedA = AtomicInteger(0)
        val closedA = AtomicInteger(0)
        val outcomeA = SafZeroCopyMountSession.mountForStartConfig(
            cfg = baseStartConfig(modelPath = trunkUri, tokenizerPath = tokUri),
            opener = { _, role ->
                openedA.incrementAndGet()
                val magic = if (role == ModelRole.TRUNK) {
                    HarmonyBinaryValidator.MAGIC_Q4RM
                } else {
                    HarmonyBinaryValidator.MAGIC_ELF
                }
                Result.success(
                    SafZeroCopyByomMount.OpenedSlotDescriptor(
                        fd = if (role == ModelRole.TRUNK) 51 else 52,
                        sizeBytes = 4096L,
                        isRegularSeekable = true,
                        displayName = if (role == ModelRole.TRUNK) "qwen4.q4rm" else "tokenizer.q4t",
                        headerPrefix = headerWithMagic(magic),
                        closeable = Closeable { closedA.incrementAndGet() },
                    ),
                )
            },
        )
        assertTrue("ELF swap must fail closed", outcomeA is SafZeroCopyMountSession.MountOutcome.Failed)
        assertEquals("Every opened FD must be closed on failure (0 leaks)", openedA.get(), closedA.get())

        // Case B: Non-regular pipe/virtual provider (!isRegularSeekable) rejected cleanly
        val closedB = AtomicInteger(0)
        val outcomeB = SafZeroCopyMountSession.mountForStartConfig(
            cfg = baseStartConfig(modelPath = trunkUri, tokenizerPath = tokUri),
            opener = { _, _ ->
                Result.success(
                    SafZeroCopyByomMount.OpenedSlotDescriptor(
                        fd = 61,
                        sizeBytes = 4096L,
                        isRegularSeekable = false,
                        displayName = "virtual.q4rm",
                        headerPrefix = headerWithMagic(HarmonyBinaryValidator.MAGIC_Q4RM),
                        closeable = Closeable { closedB.incrementAndGet() },
                    ),
                )
            },
        )
        assertTrue("Non-regular virtual stream must fail closed", outcomeB is SafZeroCopyMountSession.MountOutcome.Failed)
        assertEquals(1, closedB.get())

        // Case C: Non-reopenable /proc/self/fd/<fd> (Scoped Storage FUSE EACCES) fails closed with 0 FD leaks!
        val openedProc = AtomicInteger(0)
        val closedProc = AtomicInteger(0)
        val outcomeProc = SafZeroCopyMountSession.mountForStartConfig(
            cfg = baseStartConfig(modelPath = trunkUri, tokenizerPath = tokUri),
            opener = { _, role ->
                openedProc.incrementAndGet()
                val isTrunk = role == ModelRole.TRUNK
                Result.success(
                    SafZeroCopyByomMount.OpenedSlotDescriptor(
                        fd = if (isTrunk) 65 else 66,
                        sizeBytes = 4096L,
                        isRegularSeekable = true,
                        displayName = if (isTrunk) "qwen4.q4rm" else "tokenizer.q4t",
                        headerPrefix = headerWithMagic(
                            if (isTrunk) HarmonyBinaryValidator.MAGIC_Q4RM else HarmonyBinaryValidator.MAGIC_Q4TK,
                        ),
                        closeable = Closeable { closedProc.incrementAndGet() },
                        isProcFdReopenable = isTrunk, // Tokenizer fails /proc/self/fd re-open -> trunk FD must close!
                    ),
                )
            },
        )
        assertTrue("Non-reopenable /proc/self/fd must fail closed", outcomeProc is SafZeroCopyMountSession.MountOutcome.Failed)
        assertEquals("Trunk and tokenizer FDs must both close on /proc/self/fd failure", openedProc.get(), closedProc.get())

        // Case D: Unreferenced draft SAF grant pruning keeps saved & active URIs, releases canceled/overwritten URIs
        val savedUri = "content://docs/document/primary%3Asaved.q4rm"
        val replacedUri = "content://docs/document/primary%3Areplaced.q4rm"
        val activeDraftUri = "content://docs/document/primary%3Aactive.q4rm"
        val toReleaseOnOverwrite = SafZeroCopyByomMount.computeUnreferencedDraftUrisToRelease(
            newlyTakenDraftUris = setOf(savedUri, replacedUri, activeDraftUri),
            keptDraftUris = setOf(activeDraftUri),
            savedProfiles = listOf(CustomModelProfile(id = "p1", displayName = "Saved", trunkPath = savedUri)),
        )
        assertEquals(setOf(replacedUri), toReleaseOnOverwrite)
        val toReleaseOnCancel = SafZeroCopyByomMount.computeUnreferencedDraftUrisToRelease(
            newlyTakenDraftUris = setOf(savedUri, replacedUri, activeDraftUri),
            keptDraftUris = emptySet(),
            savedProfiles = listOf(CustomModelProfile(id = "p1", displayName = "Saved", trunkPath = savedUri)),
        )
        assertEquals(setOf(replacedUri, activeDraftUri), toReleaseOnCancel)

        // Case E: Optional Engram slot fails/revoked -> required trunk+tok still boot cleanly & bad optional FD closes
        val closedOpt = AtomicInteger(0)
        val skippedRoles = mutableListOf<ModelRole>()
        val tokFile = tempFolder.newFile("tokenizer.q4t").apply { writeBytes(headerWithMagic(HarmonyBinaryValidator.MAGIC_Q4TK)) }
        val outcomeC = SafZeroCopyMountSession.mountForStartConfig(
            cfg = baseStartConfig(
                modelPath = trunkUri,
                tokenizerPath = tokFile.absolutePath,
                engramPath = "content://docs/document/revoked_engram.q4e",
            ),
            opener = { _, role ->
                if (role == ModelRole.TRUNK) {
                    Result.success(
                        SafZeroCopyByomMount.OpenedSlotDescriptor(
                            fd = 71,
                            sizeBytes = 8_000_000_000L,
                            isRegularSeekable = true,
                            displayName = "qwen4.q4rm",
                            headerPrefix = headerWithMagic(HarmonyBinaryValidator.MAGIC_Q4RM),
                            closeable = Closeable { closedOpt.incrementAndGet() },
                        ),
                    )
                } else {
                    Result.failure(SecurityException("revoked"))
                }
            },
            onOptionalSlotSkipped = { r, _ -> skippedRoles += r },
        )
        assertTrue(outcomeC is SafZeroCopyMountSession.MountOutcome.Ready)
        val sessionC = (outcomeC as SafZeroCopyMountSession.MountOutcome.Ready).session
        assertEquals("/proc/self/fd/71", sessionC.resolvedModelPath)
        assertEquals(tokFile.absolutePath, sessionC.resolvedTokenizerPath)
        assertEquals("", sessionC.resolvedEngramPath)
        assertEquals(listOf(ModelRole.ENGRAM), skippedRoles)
        sessionC.close()
        assertEquals(1, closedOpt.get())
    }

    // =========================================================================
    // 3. Streaming UX Sticky-Bottom User-Scroll-Lock & 33 ms Frame Pacing
    // =========================================================================

    @Test
    fun streamingScrollLockYieldsOnFirstPixelUpwardDragAndPacesAt33Ms() {
        val ctrl = StreamingScrollLockController()
        assertEquals(33L, StreamingScrollLockController.PACED_STREAMING_SCROLL_MS)
        assertTrue(ctrl.stickToBottom)
        assertFalse(ctrl.hasUnreadStreamingOutput)

        // First streaming advance scrolls immediately
        assertEquals(
            StreamingScrollLockController.ScrollAdvanceDecision.ScrollNow,
            ctrl.evaluateStreamingAdvance(totalChars = 24, nowMs = 1_000L),
        )
        ctrl.recordScrollExecuted(totalChars = 24, nowMs = 1_000L)

        // Unchanged length skips cleanly
        assertEquals(
            StreamingScrollLockController.ScrollAdvanceDecision.SkipUnchanged,
            ctrl.evaluateStreamingAdvance(totalChars = 24, nowMs = 1_010L),
        )

        // Inside 33 ms pacing window -> WaitMs(remaining)
        val wait = ctrl.evaluateStreamingAdvance(totalChars = 48, nowMs = 1_012L)
        assertEquals(StreamingScrollLockController.ScrollAdvanceDecision.WaitMs(21L), wait)

        // Once 33 ms elapses -> ScrollNow
        assertEquals(
            StreamingScrollLockController.ScrollAdvanceDecision.ScrollNow,
            ctrl.evaluateStreamingAdvance(totalChars = 64, nowMs = 1_033L),
        )
        ctrl.recordScrollExecuted(totalChars = 64, nowMs = 1_033L)

        // First-pixel user upward drag (deltaY > 0.5f) immediately detaches before any scrollToItem runs!
        assertFalse(ctrl.onUserScrollDelta(deltaY = 2.0f, canScrollForward = true))
        assertFalse(ctrl.stickToBottom)
        assertTrue(ctrl.userManuallyDetached)

        // Subsequent streaming tokens NEVER fight the user's thumb, and flag unread streaming output
        assertEquals(
            StreamingScrollLockController.ScrollAdvanceDecision.SkipDetached,
            ctrl.evaluateStreamingAdvance(totalChars = 128, nowMs = 1_200L),
        )
        assertTrue(ctrl.hasUnreadStreamingOutput)

        // Downward drag reaching the bottom (!canScrollForward) re-arms stickToBottom cleanly
        assertTrue(ctrl.onUserScrollDelta(deltaY = -4.0f, canScrollForward = false))
        assertTrue(ctrl.stickToBottom)
        assertFalse(ctrl.userManuallyDetached)
        assertFalse(ctrl.hasUnreadStreamingOutput)

        // Detach for anchor hold & explicit snapToBottom button
        ctrl.detachForAnchorHold()
        assertFalse(ctrl.stickToBottom)
        ctrl.snapToBottom()
        assertTrue(ctrl.stickToBottom)
        assertFalse(ctrl.hasUnreadStreamingOutput)

        // Programmatic "Jump to latest" & nested streaming scrollToItem must NOT self-detach on
        // isScrollInProgress && canScrollForward, yet user upward drag MUST still win immediately!
        ctrl.detachForAnchorHold()
        ctrl.beginProgrammaticScroll(rearmStick = true)
        ctrl.beginProgrammaticScroll(rearmStick = false) // nested structural/streaming scroll
        assertTrue(ctrl.programmaticScrollInFlight)
        assertTrue(ctrl.onScrollStateChanged(isScrollInProgress = true, canScrollForward = true))
        assertTrue(ctrl.stickToBottom)
        ctrl.endProgrammaticScroll()
        assertTrue("Nested programmatic scroll must stay active until outer completes", ctrl.programmaticScrollInFlight)
        // User interrupts mid-animation with upward finger drag -> immediately detaches and zeroes depth!
        assertFalse(ctrl.onUserScrollDelta(deltaY = 3.0f, canScrollForward = true, canScrollBackward = true))
        assertFalse(ctrl.programmaticScrollInFlight)
        assertFalse(ctrl.stickToBottom)
        ctrl.endProgrammaticScroll()

        // Unscrollable 1-turn short chat (!canScrollBackward && !canScrollForward):
        // brushing down 1 px must NOT detach or pop up "Jump to latest"!
        ctrl.snapToBottom()
        assertTrue(ctrl.onUserScrollDelta(deltaY = 4.0f, canScrollForward = false, canScrollBackward = false))
        assertTrue(ctrl.stickToBottom)
        assertFalse(ctrl.userManuallyDetached)
    }

    // =========================================================================
    // 4. Optional Per-Bubble Telemetry Chip (ChatHistoryStore -> Bubble Footer)
    // =========================================================================

    @Test
    fun bubbleTelemetryFormatterRendersCompactMetricsAndSanitizesInvalidValues() {
        val full = BubbleTelemetryFormatter.format(
            ttftMs = 420L,
            tokPerSec = 44.14,
            completionTokens = 182,
        )
        assertNotNull(full)
        assertEquals("420ms TTFT · 44.1 tok/s · 182 tok", full!!.displayText)
        assertTrue(full.accessibilityDescription(isArabic = false).contains("420ms TTFT"))
        assertTrue(OfflineTtsController.containsArabicScript(full.accessibilityDescription(isArabic = true)))

        // Multi-second TTFT formats as seconds with 2 decimals
        val slowTtft = BubbleTelemetryFormatter.format(
            ttftMs = 1_240L,
            tokPerSec = 31.5,
            completionTokens = 96,
        )
        assertEquals("1.24s TTFT · 31.5 tok/s · 96 tok", slowTtft!!.displayText)

        // Partial subsets (e.g. cloud turn with TTFT + tokens, or live pre-usage stream) still render cleanly
        assertEquals(
            "310ms TTFT · 64 tok",
            BubbleTelemetryFormatter.format(ttftMs = 310L, tokPerSec = null, completionTokens = 64)!!.displayText,
        )
        assertEquals(
            "38.2 tok/s",
            BubbleTelemetryFormatter.format(ttftMs = null, tokPerSec = 38.2, completionTokens = 0)!!.displayText,
        )

        // Invalid / empty metrics fail closed to null (zero broken chips)
        assertNull(BubbleTelemetryFormatter.format(ttftMs = null, tokPerSec = null, completionTokens = 0))
        assertNull(BubbleTelemetryFormatter.format(ttftMs = -5L, tokPerSec = Double.NaN, completionTokens = -1))
        assertNull(BubbleTelemetryFormatter.format(ttftMs = null, tokPerSec = Double.POSITIVE_INFINITY, completionTokens = 0))

        // ActiveStreamingMessageState carries live completionTokens alongside ttftMs & tokPerSec
        val live = ActiveStreamingMessageState(
            messageId = "m1",
            content = "Hello",
            ttftMs = 215L,
            tokPerSec = 41.2,
            completionTokens = 12,
        )
        assertEquals(12, live.completionTokens)
        assertFalse("Developer HUD must remain OFF by default for consumer UX", HarmonyUiState().showPerformanceStats)
    }

    // =========================================================================
    // 5. Wiring, Play/UX Invariants & Bilingual EN/AR Parity
    // =========================================================================

    @Test
    fun pr2WiringPreservesConsumerSurfacesAndBilingualCopy() {
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("StreamingScrollLockController"))
        assertTrue(chatSrc.contains(".nestedScroll(scrollLockNestedConnection)"))
        assertTrue(chatSrc.contains("StreamingScrollLockController.PACED_STREAMING_SCROLL_MS"))
        assertTrue(chatSrc.contains("BubbleTelemetryFormatter.format("))
        assertTrue(chatSrc.contains("strings.jumpToLatestLabel"))

        val safSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/SafZeroCopyByomMount.kt").readText()
        assertTrue("Zero-copy mount must explicitly probe /proc/self/fd re-open", safSrc.contains("Os.open(procPath, OsConstants.O_RDONLY, 0)"))

        val serviceSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(serviceSrc.contains("SafZeroCopyMountSession.mountForStartConfig("))
        assertTrue(serviceSrc.contains("closeActiveSafMountSession()"))
        assertTrue(serviceSrc.contains("SafZeroCopyByomMount.isPathAvailableForEngine("))
        assertTrue("Startup guard must catch Throwable (not just CancellationException) to avoid FD leaks", serviceSrc.contains("} catch (t: Throwable) {"))

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        val devCardStart = modelsSrc.indexOf("internal fun DeveloperByomStorageCard(")
        assertTrue(devCardStart > 0)
        val normalModelsBody = modelsSrc.substring(0, devCardStart)
        val devModelsBody = modelsSrc.substring(devCardStart)
        assertFalse("Zero-copy SAF switch must NOT leak into consumer ModelsScreen", normalModelsBody.contains("byomZeroCopyMountTitle"))
        assertTrue("Zero-copy SAF switch must live in Developer LoadCustomModelDialog", devModelsBody.contains("byomZeroCopyMountTitle"))
        assertTrue("Zero-copy SAF switch must default OFF (opt-in)", devModelsBody.contains("var mountZeroCopySaf by rememberSaveable { mutableStateOf(false) }"))
        assertTrue(devModelsBody.contains("vm.mountCustomFileZeroCopyForDraft("))
        assertTrue(devModelsBody.contains("dismissAndReleaseDraftGrants()"))

        // Bilingual EN + AR parity
        val pairs = listOf(
            EnglishStrings.byomZeroCopyMountTitle to ArabicStrings.byomZeroCopyMountTitle,
            EnglishStrings.byomZeroCopyMountSubtitle to ArabicStrings.byomZeroCopyMountSubtitle,
            EnglishStrings.byomZeroCopyBadge to ArabicStrings.byomZeroCopyBadge,
            EnglishStrings.byomZeroCopyOverlayCopyNote to ArabicStrings.byomZeroCopyOverlayCopyNote,
            EnglishStrings.jumpToLatestLabel to ArabicStrings.jumpToLatestLabel,
        )
        for ((en, ar) in pairs) {
            assertTrue("EN string must not be blank", en.isNotBlank())
            assertTrue("AR string must not be blank", ar.isNotBlank())
            assertNotEquals("AR must differ from EN: $en", en, ar)
            assertTrue("Expected Arabic script in '$ar'", OfflineTtsController.containsArabicScript(ar))
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
