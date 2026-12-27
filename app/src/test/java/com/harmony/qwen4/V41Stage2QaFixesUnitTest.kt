// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.HarmonyPackProgress
import com.harmony.qwen4.models.HarmonyPackStatus
import com.harmony.qwen4.models.StorageSummary
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.PackDownloadBlockReason
import com.harmony.qwen4.ui.TurnFailureClassifier
import com.harmony.qwen4.ui.TurnFailureKind
import com.harmony.qwen4.ui.attachmentAccessDeniedNotice
import com.harmony.qwen4.ui.formatGentleStatusBanner
import com.harmony.qwen4.ui.packCoreLowRamNotice
import com.harmony.qwen4.ui.packInsufficientStorageNotice
import com.harmony.qwen4.ui.packLowStorageBadge
import com.harmony.qwen4.ui.resolvePackDownloadGate
import com.harmony.qwen4.ui.shouldScrollFullDrawerBody
import com.harmony.qwen4.ui.shouldUseCompactEmptyStarterLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException

/**
 * Regression suite covering 5 UI, hardware-gating, error-sanitization, and streaming UX fixes:
 * 1. Landscape + 200% font scale Navigation Drawer full-body scrollability (EN + AR RTL)
 * 2. Landscape + 200% font scale uncrushed Empty-State `Snap & Ask` starter cards
 * 3. `< 8 GB` RAM + low-storage pre-gating for `Harmony V8 Core` in `ModelsScreen` & ViewModel
 * 4. Clean EN/AR attachment error sanitizer (zero raw package / URI / `0xFFFFFFEA` leaks)
 * 5. Intentional `Steer Now` clears superseded turn cleanly (no lingering amber recovery card)
 */
class V41Stage2QaFixesUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun hasBalancedBidiIsolates(text: String): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                '\u2066', '\u2067', '\u2068' -> depth++
                '\u2069' -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    private fun notInstalledProgress(
        packId: HarmonyPackId,
        totalBytes: Long,
        remainingBytes: Long = totalBytes,
        status: HarmonyPackStatus = HarmonyPackStatus.NOT_INSTALLED,
    ): HarmonyPackProgress = HarmonyPackProgress(
        packId = packId,
        status = status,
        totalBytes = totalBytes,
        downloadedBytes = (totalBytes - remainingBytes).coerceAtLeast(0L),
        remainingBytes = remainingBytes,
        fraction = if (totalBytes > 0L) ((totalBytes - remainingBytes).toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f,
        percent = if (totalBytes > 0L) (((totalBytes - remainingBytes) * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0,
        speedBps = 0L,
        etaSeconds = -1L,
        installedCount = 0,
        totalCount = 4,
    )

    // =========================================================================
    // [P1-1] Landscape 200% Font Scale Drawer Full-Body Scroll
    // =========================================================================

    @Test
    fun p1_1_drawerScrollsEntireBodyInLandscapeAndLargeFontScaleWhilePreservingNormalPortrait() {
        assertTrue(shouldScrollFullDrawerBody(isCompactHeight = true, fontScale = 1.0f))
        assertTrue(shouldScrollFullDrawerBody(isCompactHeight = true, fontScale = 2.0f))
        assertTrue(shouldScrollFullDrawerBody(isCompactHeight = false, fontScale = 1.3f))
        assertTrue(shouldScrollFullDrawerBody(isCompactHeight = false, fontScale = 1.5f))
        assertTrue(shouldScrollFullDrawerBody(isCompactHeight = false, fontScale = 2.0f))
        assertFalse(shouldScrollFullDrawerBody(isCompactHeight = false, fontScale = 1.0f))
        assertFalse(shouldScrollFullDrawerBody(isCompactHeight = false, fontScale = 1.25f))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        val drawerSection = chatSrc.substringAfter("internal fun ChatHistoryDrawerSheet(")
            .substringBefore("@Composable\nprivate fun DrawerFooterNavRow(")
        assertTrue(drawerSection.contains("shouldScrollFullDrawerBody(adaptive.isCompactHeight, fontScale)"))
        assertTrue(drawerSection.contains("item(key = \"drawer_header_scrollable\")"))
        assertTrue(drawerSection.contains("item(key = \"drawer_search_scrollable\")"))
        assertTrue(drawerSection.contains("item(key = \"drawer_personal_notes_scrollable\")"))
        assertTrue(drawerSection.contains("item(key = \"drawer_footer_scrollable\")"))
        assertTrue(drawerSection.contains("shouldStackDrawerHeader(fontScale)"))
    }

    // =========================================================================
    // [P1-2] Landscape 200% Font Scale Uncrushed Empty-State Snap & Ask Card
    // =========================================================================

    @Test
    fun p1_2_emptyStateUsesCompactScrollableHorizontalCardsWithSafeMinTouchHeight() {
        assertTrue(shouldUseCompactEmptyStarterLayout(isCompactHeight = true, fontScale = 1.0f))
        assertTrue(shouldUseCompactEmptyStarterLayout(isCompactHeight = true, fontScale = 2.0f))
        assertTrue(shouldUseCompactEmptyStarterLayout(isCompactHeight = false, fontScale = 1.5f))
        assertTrue(shouldUseCompactEmptyStarterLayout(isCompactHeight = false, fontScale = 2.0f))
        assertFalse(shouldUseCompactEmptyStarterLayout(isCompactHeight = false, fontScale = 1.0f))
        assertFalse(shouldUseCompactEmptyStarterLayout(isCompactHeight = false, fontScale = 1.2f))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        val emptySection = chatSrc.substringAfter("private fun EmptyChatStarterView(")
            .substringBefore("private fun AnswerStyleSheetContent(")
        assertTrue("Empty state must stay vertically scrollable", emptySection.contains(".verticalScroll(rememberScrollState())"))
        assertTrue("Empty state must switch to compact row layout on compact height / large font", emptySection.contains("shouldUseCompactEmptyStarterLayout("))
        assertTrue("StarterActionTile must enforce >= 48.dp touch target", emptySection.contains(".heightIn(min = 48.dp)"))
        assertTrue("Single-column starter rows must bypass IntrinsicSize.Max", emptySection.contains("if (rowItems.size == 1)"))
    }

    // =========================================================================
    // [P1-3] < 8 GB RAM & Free-Storage Pre-Gating for Harmony V8 Core
    // =========================================================================

    @Test
    fun p1_3_coreAiIsGatedOnSub8GbRamInBothEnglishAndArabicMatchingOption3() {
        val ram481GiB = (4.81 * 1024.0 * 1024.0 * 1024.0).toLong()
        val report6Gb = HardwareCompatibility.classify(
            totalRamBytes = ram481GiB,
            socTier = DspSkelExtractor.SupportTier.VERIFIED_SM8850,
            detectedSoc = "SM8850",
        )
        assertTrue(report6Gb.blocksOfficial35bDownload)
        assertEquals("~6 GB", report6Gb.detectedRamGbLabel)

        val ampleStorage = StorageSummary(
            modelsDirPath = "/data/models",
            usedBytes = 0L,
            freeBytes = 100L * 1024L * 1024L * 1024L,
            totalBytes = 128L * 1024L * 1024L * 1024L,
        )
        val coreProgress = notInstalledProgress(HarmonyPackId.CORE_AI, HarmonyPackCatalog.CORE_AI_DESCRIPTOR.defaultSizeBytes)
        val imgProgress = notInstalledProgress(HarmonyPackId.IMAGE_GENERATION, HarmonyPackCatalog.IMAGE_GENERATION_DESCRIPTOR.defaultSizeBytes)
        val voiceProgress = notInstalledProgress(HarmonyPackId.VOICE, HarmonyPackCatalog.VOICE_DESCRIPTOR.defaultSizeBytes)

        val coreEnGate = resolvePackDownloadGate(HarmonyPackId.CORE_AI, coreProgress, report6Gb, ampleStorage, EnglishStrings)
        assertNotNull(coreEnGate)
        assertEquals(PackDownloadBlockReason.INSUFFICIENT_RAM, coreEnGate!!.reason)
        assertEquals("8 GB+ RAM", coreEnGate.badge)
        assertTrue(coreEnGate.notice.contains("8 GB+ RAM required (detected ~6 GB)"))
        assertFalse("Must never show stale 12 GB copy", coreEnGate.notice.contains("12 GB"))

        val coreArGate = resolvePackDownloadGate(HarmonyPackId.CORE_AI, coreProgress, report6Gb, ampleStorage, ArabicStrings)
        assertNotNull(coreArGate)
        assertEquals(PackDownloadBlockReason.INSUFFICIENT_RAM, coreArGate!!.reason)
        assertTrue(OfflineTtsController.containsArabicScript(coreArGate.notice))
        assertTrue(coreArGate.notice.contains("8 GB+"))
        assertTrue(coreArGate.notice.contains("~6 GB"))
        assertFalse(coreArGate.notice.contains("12 GB"))
        assertTrue("BiDi isolates must stay balanced in Arabic notice", hasBalancedBidiIsolates(coreArGate.notice))

        // Option 3 (Image Generation) stays gated on < 8 GB RAM too
        val imgGate = resolvePackDownloadGate(HarmonyPackId.IMAGE_GENERATION, imgProgress, report6Gb, ampleStorage, EnglishStrings)
        assertNotNull(imgGate)
        assertEquals(PackDownloadBlockReason.INSUFFICIENT_RAM, imgGate!!.reason)

        // Voice pack (~1.3 GiB) is NOT RAM-blocked when ample storage is free
        val voiceGate = resolvePackDownloadGate(HarmonyPackId.VOICE, voiceProgress, report6Gb, ampleStorage, EnglishStrings)
        assertNull(voiceGate)

        // Even when both RAM (<8 GB) and storage (10 GB free) are tight, RAM gate takes precedence for Core AI
        val tight10GbStorage = StorageSummary(
            modelsDirPath = "/data/models",
            usedBytes = 0L,
            freeBytes = 10L * 1024L * 1024L * 1024L,
            totalBytes = 64L * 1024L * 1024L * 1024L,
        )
        val bothTightGate = resolvePackDownloadGate(HarmonyPackId.CORE_AI, coreProgress, report6Gb, tight10GbStorage, EnglishStrings)
        assertEquals(PackDownloadBlockReason.INSUFFICIENT_RAM, bothTightGate?.reason)
    }

    @Test
    fun p1_3_coreAiAndOptionalPacksPreGateLowFreeStorageBeforeDownload() {
        val report12Gb = HardwareCompatibility.classify(
            totalRamBytes = 12L * 1024L * 1024L * 1024L,
            socTier = DspSkelExtractor.SupportTier.VERIFIED_SM8850,
            detectedSoc = "SM8850",
        )
        assertFalse(report12Gb.blocksOfficial35bDownload)

        val storage10GbFree = StorageSummary(
            modelsDirPath = "/data/models",
            usedBytes = 0L,
            freeBytes = 10L * 1024L * 1024L * 1024L,
            totalBytes = 64L * 1024L * 1024L * 1024L,
        )
        val coreBytes = HarmonyPackCatalog.CORE_AI_DESCRIPTOR.defaultSizeBytes
        val coreProgress = notInstalledProgress(HarmonyPackId.CORE_AI, coreBytes)

        val enStorageGate = resolvePackDownloadGate(HarmonyPackId.CORE_AI, coreProgress, report12Gb, storage10GbFree, EnglishStrings)
        assertNotNull(enStorageGate)
        assertEquals(PackDownloadBlockReason.INSUFFICIENT_STORAGE, enStorageGate!!.reason)
        assertEquals(EnglishStrings.packLowStorageBadge, enStorageGate.badge)
        assertTrue(enStorageGate.notice.contains("Not enough storage"))
        assertTrue(enStorageGate.notice.contains(HarmonyPackCatalog.formatPackGib(coreBytes)))
        assertTrue(enStorageGate.notice.contains("10.0 GiB free"))

        val arStorageGate = resolvePackDownloadGate(HarmonyPackId.CORE_AI, coreProgress, report12Gb, storage10GbFree, ArabicStrings)
        assertNotNull(arStorageGate)
        assertEquals(PackDownloadBlockReason.INSUFFICIENT_STORAGE, arStorageGate!!.reason)
        assertEquals(ArabicStrings.packLowStorageBadge, arStorageGate.badge)
        assertTrue(OfflineTtsController.containsArabicScript(arStorageGate.notice))
        assertTrue(arStorageGate.notice.contains(HarmonyPackCatalog.formatPackGib(coreBytes)))
        assertTrue(hasBalancedBidiIsolates(arStorageGate.notice))

        // Installed or actively downloading packs are NEVER blocked so Pause / Remove stay usable
        val installedCore = notInstalledProgress(HarmonyPackId.CORE_AI, coreBytes, remainingBytes = 0L, status = HarmonyPackStatus.INSTALLED)
        val downloadingCore = notInstalledProgress(HarmonyPackId.CORE_AI, coreBytes, remainingBytes = coreBytes / 2, status = HarmonyPackStatus.DOWNLOADING)
        assertNull(resolvePackDownloadGate(HarmonyPackId.CORE_AI, installedCore, report12Gb, storage10GbFree, EnglishStrings))
        assertNull(resolvePackDownloadGate(HarmonyPackId.CORE_AI, downloadingCore, report12Gb, storage10GbFree, EnglishStrings))

        // Ample storage + >= 8 GB RAM unlocks all 3 packs cleanly
        val storage64GbFree = StorageSummary(
            modelsDirPath = "/data/models",
            usedBytes = 0L,
            freeBytes = 64L * 1024L * 1024L * 1024L,
            totalBytes = 128L * 1024L * 1024L * 1024L,
        )
        assertNull(resolvePackDownloadGate(HarmonyPackId.CORE_AI, coreProgress, report12Gb, storage64GbFree, EnglishStrings))

        // Unknown StatFs (0/0) fails open
        val unknownStorage = StorageSummary(modelsDirPath = "", usedBytes = 0L, freeBytes = 0L, totalBytes = 0L)
        assertNull(resolvePackDownloadGate(HarmonyPackId.CORE_AI, coreProgress, report12Gb, unknownStorage, EnglishStrings))

        // Direct localization helper checks
        assertTrue(EnglishStrings.packCoreLowRamNotice("~6 GB").contains("8 GB+ RAM required (detected ~6 GB)"))
        assertTrue(EnglishStrings.packInsufficientStorageNotice(coreBytes, storage10GbFree.freeBytes).contains("Not enough storage"))

        // Defense-in-depth VM check in startOneTapOnboardingDownloadWithStatus
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val onboardingStartSection = vmSrc.substringAfter("private fun startOneTapOnboardingDownloadWithStatus(")
            .substringBefore("fun startRecommendedDownload(")
        assertTrue(onboardingStartSection.contains("cur.hardwareCompatibility.blocksOfficial35bDownload"))
    }

    // =========================================================================
    // [P2-4] Attachment Error Sanitizer (EN + AR, Zero Raw Leaks)
    // =========================================================================

    @Test
    fun p2_4_attachmentErrorSanitizerReplacesRawPermissionAndJniHexCodesWithFriendlyEnAndArCopy() {
        val rawCases = listOf(
            "Could not read file: com.harmony.qwen4 has no access to content://media/external/file/102",
            "Could not read file: com.harmony.qwen4 has no access to",
            "Could not read video: setDataSource failed: status = 0xFFFFFFEA",
            "Video error: setDataSource failed: status = 0x80000000",
            "Could not read file: java.lang.SecurityException: Permission Denial: opening provider com.android.providers.media.MediaDocumentsProvider",
            "Image error: java.io.FileNotFoundException: /data/user/0/com.harmony.qwen4/cache/pic.jpg (ENOENT)",
        )

        for (raw in rawCases) {
            val en = formatGentleStatusBanner(raw, isArabic = false)
            val ar = formatGentleStatusBanner(raw, isArabic = true)

            assertEquals("Expected friendly EN message for '$raw'", EnglishStrings.attachmentAccessDeniedNotice, en)
            assertEquals("Expected friendly AR message for '$raw'", ArabicStrings.attachmentAccessDeniedNotice, ar)
            assertFalse("EN must not leak package name: $en", en.contains("com.harmony.qwen4"))
            assertFalse("EN must not leak content:// URI: $en", en.contains("content://"))
            assertFalse("EN must not leak hex error: $en", en.contains("0xFFFFFFEA", ignoreCase = true))
            assertFalse("EN must not leak setDataSource failed: $en", en.contains("setDataSource", ignoreCase = true))
            assertFalse("EN must not leave truncated 'has no access to': $en", en.contains("has no access", ignoreCase = true))
            assertTrue("AR must contain Arabic script: $ar", OfflineTtsController.containsArabicScript(ar))
            assertFalse("AR must not leak package name: $ar", ar.contains("com.harmony.qwen4"))
            assertFalse("AR must not leak hex error: $ar", ar.contains("0xFFFFFFEA", ignoreCase = true))
        }

        // Direct Throwable classification catches SecurityException & FileNotFoundException even with empty message
        assertEquals(
            EnglishStrings.attachmentAccessDeniedNotice,
            HarmonyViewModel.formatFriendlyAttachmentError("file", "", isArabic = false, error = SecurityException()),
        )
        assertEquals(
            ArabicStrings.attachmentAccessDeniedNotice,
            HarmonyViewModel.formatFriendlyAttachmentError("video", null, isArabic = true, error = FileNotFoundException()),
        )

        // Friendly EN/AR access-denied banners auto-dismiss on subsequent successful attachment
        assertEquals("", HarmonyViewModel.resolveBannerAfterAttachmentSuccess(EnglishStrings.attachmentAccessDeniedNotice))
        assertEquals("", HarmonyViewModel.resolveBannerAfterAttachmentSuccess(ArabicStrings.attachmentAccessDeniedNotice))
        // Non-attachment engine notices remain untouched
        assertEquals("Loading Qwen4 weights…", HarmonyViewModel.resolveBannerAfterAttachmentSuccess("Loading Qwen4 weights…"))
    }

    // =========================================================================
    // [P2-5] Intentional Steer Now Must NOT Leave Amber Recovery Card
    // =========================================================================

    @Test
    fun p2_5_steerNowMarksSupersededTurnCleanWhileRealAbortsAndErrorsKeepRecoveryCard() {
        // 1. Steer Now supersedes cleanly even if socket cancel triggered streamInterrupted / error / !isCurrentTurn
        assertFalse(
            HarmonyViewModel.resolveFinalTurnInterruptedState(
                supersededBySteer = true,
                streamInterrupted = true,
                streamEncounteredError = true,
                finalContentBlank = false,
                isCurrentTurn = false,
                viewingTurnChatNow = true,
                loopTriggered = false,
            ),
        )

        // 2. Real user Stop (!isCurrentTurn && viewingTurnChatNow) STILL marks INTERRUPTED
        assertTrue(
            HarmonyViewModel.resolveFinalTurnInterruptedState(
                supersededBySteer = false,
                streamInterrupted = false,
                streamEncounteredError = false,
                finalContentBlank = false,
                isCurrentTurn = false,
                viewingTurnChatNow = true,
                loopTriggered = false,
            ),
        )

        // 3. Real stream EOF / network drop STILL marks INTERRUPTED
        assertTrue(
            HarmonyViewModel.resolveFinalTurnInterruptedState(
                supersededBySteer = false,
                streamInterrupted = true,
                streamEncounteredError = false,
                finalContentBlank = false,
                isCurrentTurn = true,
                viewingTurnChatNow = true,
                loopTriggered = false,
            ),
        )
        assertTrue(
            HarmonyViewModel.resolveFinalTurnInterruptedState(
                supersededBySteer = false,
                streamInterrupted = false,
                streamEncounteredError = true,
                finalContentBlank = false,
                isCurrentTurn = true,
                viewingTurnChatNow = true,
                loopTriggered = false,
            ),
        )

        // 4. Superseded partial assistant turn yields NULL from TurnFailureClassifier (no amber card, canContinue/canRetry absent)
        val partialBeforeSteer = listOf(
            ChatMessage(id = "u1", seq = 1, role = "user", content = "LONG_STREAM_14S"),
            ChatMessage(
                id = "a1",
                seq = 2,
                role = "assistant",
                content = "Chunk 1: Harmony Stage-2 background stream persistence check.",
                reasoning = "Step 1: Streaming long-horizon...",
                interrupted = true,
                failureDetail = "Stream cancelled",
            ),
        )
        val afterSteer = HarmonyViewModel.applySteerSupersedeToMessages(partialBeforeSteer, "a1")
        assertEquals(2, afterSteer.size)
        val supersededAssistant = afterSteer[1]
        assertFalse(supersededAssistant.interrupted)
        assertEquals("", supersededAssistant.failureDetail)
        assertEquals("Chunk 1: Harmony Stage-2 background stream persistence check.", supersededAssistant.content)

        val failureAfterSteer = TurnFailureClassifier.classify(
            interrupted = supersededAssistant.interrupted,
            loopStopped = supersededAssistant.loopStopped,
            errorDetail = supersededAssistant.failureDetail,
            hitContextCompaction = supersededAssistant.hitContextCompaction,
            hasPartialContent = supersededAssistant.content.isNotBlank(),
            isArabic = false,
        )
        assertNull("Steered turn must NOT render an amber Continue/Retry recovery card", failureAfterSteer)

        // 5. Empty pre-token placeholder superseded by Steer Now is dropped cleanly so no orphan empty card appears
        val emptyBeforeSteer = listOf(
            ChatMessage(id = "u1", seq = 1, role = "user", content = "LONG_STREAM_14S"),
            ChatMessage(id = "a1", seq = 2, role = "assistant", content = "", interrupted = true),
        )
        val afterEmptySteer = HarmonyViewModel.applySteerSupersedeToMessages(emptyBeforeSteer, "a1")
        assertEquals(1, afterEmptySteer.size)
        assertEquals("u1", afterEmptySteer.first().id)

        // 6. Real non-steered interrupted turn STILL renders INTERRUPTED recovery card with Continue & Retry
        val realAbortFailure = TurnFailureClassifier.classify(
            interrupted = true,
            loopStopped = false,
            errorDetail = "",
            hitContextCompaction = false,
            hasPartialContent = true,
            isArabic = false,
        )
        assertNotNull(realAbortFailure)
        assertEquals(TurnFailureKind.INTERRUPTED, realAbortFailure!!.kind)
        assertTrue(realAbortFailure.canContinue)
        assertTrue(realAbortFailure.canRetry)

        // 7. Wiring check: steerWithPrompt & steerQueuedPrompt route through abortGenerationForSteer()
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val steerSection = vmSrc.substringAfter("fun steerWithPrompt(")
            .substringBefore("fun editQueuedPrompt(")
        assertTrue(steerSection.contains("abortGenerationForSteer()"))
        assertFalse("steerWithPrompt/steerQueuedPrompt must use abortGenerationForSteer(), not raw abortGeneration()", steerSection.contains("abortGeneration()"))
    }
}
