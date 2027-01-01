// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.FaultReconcileProbe
import com.harmony.qwen4.engine.HardwareLeaseMachine
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.StageEtaEstimator
import com.harmony.qwen4.engine.StageEtaKey
import com.harmony.qwen4.mcp.McpNetworkSecurityGuard
import com.harmony.qwen4.mcp.McpNetworkTier
import com.harmony.qwen4.mcp.McpPolicyFirewall
import com.harmony.qwen4.mcp.McpTieredDns
import com.harmony.qwen4.mcp.McpTransportSecurityInterceptor
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.ResumableHttpDownloader
import com.harmony.qwen4.models.ModelTransferJobService
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaPagePreprocessor
import com.harmony.qwen4.studio.WebProjectZipExporter
import com.harmony.qwen4.studio.WebUiProjectBundle
import com.harmony.qwen4.ui.DevOpsSectionId
import com.harmony.qwen4.ui.HarmonyViewModel
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Harmony v5.0 PR-1 Verification Suite:
 * - Phase 0 Removals, License Firewall, Complexity Pruning (`93 -> <=25` prefs, `14 -> 5` DevOps, ViewModel split)
 * - 5 Founder-Locked Keeps preserved 100%
 * - All 11 Android MUST-FIX bugs (`#319`, `#310`, `#313`, `#336`, `#334`, `#327`, `#342`, `#351`, `#353`, `#371`, `#374`)
 * - `DeviceMemoryTierPolicy.kt` accurate v5.0 Voice/OCR RAM footprints
 * - OkHttp `4.12.1` hold + `McpAuthAndSecurity.kt` trailing-`.` & same-origin redirect guards
 * - `Waraqa Turath H=96` OCR consolidation (`waraqa#35` deskew + `page_clean` + APK unbundling)
 */
class V50Phase0CleanupMustFixUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("..", relativePath))
        return candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("Could not locate repo path '$relativePath' from ${File(".").absolutePath}")
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("app", relativePath))
        return candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("Could not locate app path '$relativePath' from ${File(".").absolutePath}")
    }

    // =========================================================================
    // 1. MUST-FIX #319: ResumableHttpDownloader fails closed BEFORE hashing
    // =========================================================================

    @Test
    fun mustFix319_finalizeAndVerifyRejectsMissingOrMalformedSha256BeforeHashing() {
        val dir = tempFolder.newFolder("dl_319")
        val part = File(dir, "model.q4rm.part").apply { writeBytes("payload".toByteArray()) }
        val meta = File(dir, "model.q4rm.part.meta").apply { writeText("meta") }
        val dest = File(dir, "model.q4rm")

        // Missing pinned SHA-256 when required MUST fail closed immediately and clean up part/meta
        val missingRes = ResumableHttpDownloader.finalizeAndVerify(
            partFile = part,
            metaFile = meta,
            destFile = dest,
            expectedSha256 = "",
            usedUrl = "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/core/test.q4rm",
            parallelUsed = false,
            chunksDownloaded = 1,
            requireExpectedSha256 = true,
        )
        assertFalse(missingRes.success)
        assertEquals("Must fail closed BEFORE computing SHA-256", "", missingRes.sha256)
        assertTrue(missingRes.error.contains("Missing or malformed pinned SHA-256"))
        assertFalse(part.exists())
        assertFalse(meta.exists())
        assertFalse(dest.exists())

        // Malformed non-blank expected SHA-256 (short / non-hex) MUST fail closed even when requireExpectedSha256=false
        part.writeBytes("payload2".toByteArray())
        val malformedRes = ResumableHttpDownloader.finalizeAndVerify(
            partFile = part,
            metaFile = meta,
            destFile = dest,
            expectedSha256 = "not_64_hex_chars",
            usedUrl = "https://example.org/byom.q4rm",
            parallelUsed = false,
            chunksDownloaded = 1,
            requireExpectedSha256 = false,
        )
        assertFalse(malformedRes.success)
        assertEquals("", malformedRes.sha256)
        assertTrue(malformedRes.error.contains("Malformed expected SHA-256"))
        assertFalse(part.exists())
    }

    // =========================================================================
    // 2. MUST-FIX #310: Atomic Pending Queue Dedup, .bak Backup & Quarantine
    // =========================================================================

    @Test
    fun mustFix310_pendingDownloadQueueDeduplicatesWritesBackupAndRecoversCorruptPrimary() {
        val dir = tempFolder.newFolder("queue_310")
        val queueFile = File(dir, "uidt_pending_queue.json")
        val itemA = ModelTransferJobService.PendingUidtTransfer(
            jobId = 42,
            url = "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/core/a.q4rm",
            mirrors = emptyList(),
            filename = "model_a.q4rm",
            sizeBytes = 1024L,
            sha256 = "a".repeat(64),
            destSubdir = "",
            expectedRole = ModelRole.TRUNK,
            wifiOnly = true,
            isCorePack = true,
        )
        val itemAUpdated = itemA.copy(sizeBytes = 2048L)
        val itemB = itemA.copy(jobId = 99, filename = "model_b.q4rm")

        // First save writes primary; deduplicates jobId=42 (last wins)
        ModelTransferJobService.savePendingQueueAtomic(queueFile, listOf(itemA, itemB, itemAUpdated))
        val loaded1 = ModelTransferJobService.loadPendingQueueFromFile(queueFile)
        assertEquals(2, loaded1.size)
        assertEquals(2048L, loaded1.first { it.jobId == 42 }.sizeBytes)

        // Second save snapshots previous primary into .bak before atomic replace
        val itemC = itemA.copy(jobId = 100, filename = "model_c.q4rm")
        ModelTransferJobService.savePendingQueueAtomic(queueFile, listOf(itemAUpdated, itemB, itemC))
        val bakFile = ModelTransferJobService.backupQueueFileFor(queueFile)
        assertTrue("Backup queue file .bak must exist after second save", bakFile.isFile)

        // Corrupt primary queue file -> MUST quarantine to .corrupt-* and recover cleanly from .bak
        queueFile.writeText("{corrupt json truncated")
        val recovered = ModelTransferJobService.loadPendingQueueFromFile(queueFile)
        assertEquals(2, recovered.size)
        assertTrue(ModelTransferJobService.lastQueueRecoveryError.contains("corrupt"))
        val quarantined = dir.listFiles().orEmpty().filter { it.name.startsWith("${queueFile.name}.corrupt-") }
        assertEquals("Corrupt primary must be quarantined, not silently deleted", 1, quarantined.size)
        // Primary should be self-healed back to valid JSON from .bak
        assertEquals(2, ModelTransferJobService.loadPendingQueueFromFile(queueFile).size)
    }

    // =========================================================================
    // 3. MUST-FIX #313: build_apk.sh fail-closed 16 KB zipalign gate
    // =========================================================================

    @Test
    fun mustFix313_buildApkScriptEnforcesFailClosed16KbZipalignGate() {
        val buildApk = resolveRepoFile("build_apk.sh").readText()
        assertTrue("build_apk.sh must support PATH fallback via command -v zipalign", buildApk.contains("command -v zipalign"))
        assertTrue("build_apk.sh must fail closed when zipalign is missing unless SKIP_ALIGN=1", buildApk.contains("SKIP_ALIGN"))
        assertTrue("build_apk.sh must verify 16 KB alignment with zipalign -c -P 16 4", buildApk.contains("-c -P 16 4"))
        assertTrue("build_apk.sh must fail closed if 0 APKs are verified", buildApk.contains("APK_COUNT"))
    }

    // =========================================================================
    // 4. MUST-FIX #327 & #334: HardwareLeaseMachine.resetToIdle() + StageEtaEstimator
    // =========================================================================

    @Test
    fun mustFix327_hardwareLeaseResetToIdleHonorsPolicyAndNeverUnlocksFaultReconcile() {
        val fsm = HardwareLeaseMachine()
        assertTrue(fsm.resetToIdle())
        assertEquals(HardwareLeaseState.IDLE, fsm.state)

        // From RUNNING_STAGE -> IDLE is policy-valid
        assertTrue(fsm.transitionTo(HardwareLeaseState.RUNNING_STAGE))
        assertTrue(fsm.resetToIdle())
        assertEquals(HardwareLeaseState.IDLE, fsm.state)

        // From active non-terminal SUSPENDING / VERIFYING_MEM_AVAIL / RUNNING_EPHEMERAL -> resetToIdle MUST fail closed!
        assertTrue(fsm.transitionTo(HardwareLeaseState.RUNNING_STAGE))
        assertTrue(fsm.transitionTo(HardwareLeaseState.SUSPENDING))
        assertFalse("Must NOT bypass policy from SUSPENDING", fsm.resetToIdle())
        assertEquals(HardwareLeaseState.SUSPENDING, fsm.state)

        assertTrue(fsm.transitionTo(HardwareLeaseState.VERIFYING_MEM_AVAIL))
        assertFalse("Must NOT bypass policy from VERIFYING_MEM_AVAIL", fsm.resetToIdle())
        assertTrue(fsm.transitionTo(HardwareLeaseState.RUNNING_EPHEMERAL))
        assertFalse("Must NOT bypass policy from RUNNING_EPHEMERAL", fsm.resetToIdle())

        // FAULT_RECONCILE latch MUST stay locked across resetToIdle() until explicit probe passes!
        fsm.latchFaultReconcile("worker_pid_still_alive")
        assertTrue(fsm.isFaultLatched)
        assertFalse("resetToIdle() MUST NEVER clear FAULT_RECONCILE", fsm.resetToIdle())
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, fsm.state)

        assertTrue(
            fsm.unlockFromFaultReconcile(
                FaultReconcileProbe(
                    workerPidGone = true,
                    memAvailMb = 4_000L,
                    minReboundMemMb = 2_000L,
                    engineHealthOk = true,
                ),
            ),
        )
        assertEquals(HardwareLeaseState.IDLE, fsm.state)
    }

    @Test
    fun mustFix334_stageEtaEstimatorClampsNonPositiveMinSamplesWithoutCrashing() {
        var now = 10_000L
        val estZero = StageEtaEstimator(clockMs = { now }, minSamples = 0, ttlMs = 1_000L)
        val estNeg = StageEtaEstimator(clockMs = { now }, minSamples = -5, ttlMs = 1_000L)
        val key = StageEtaKey("image_t2i", "flux2", 512)

        // Empty bucket with minSamples <= 0 returns null cleanly
        assertNull(estZero.estimateTotalDurationMs(key, nowMs = now))
        assertNull(estNeg.estimateTotalDurationMs(key, nowMs = now))

        // Record 1 sample, then advance clock past TTL so pruneExpired empties samples:
        // MUST return null cleanly instead of throwing NoSuchElementException / IndexOutOfBounds!
        estZero.recordSuccess(key, 1_200L, nowMs = now)
        assertEquals(1_200L, estZero.estimateTotalDurationMs(key, nowMs = now))
        now += 5_000L
        assertNull("Expired samples with minSamples=0 MUST return null cleanly", estZero.estimateTotalDurationMs(key, nowMs = now))

        estNeg.recordSuccess(key, 2_400L, nowMs = now)
        assertEquals(2_400L, estNeg.estimateTotalDurationMs(key, nowMs = now))
        now += 5_000L
        assertNull("Expired samples with minSamples=-5 MUST return null cleanly", estNeg.estimateTotalDurationMs(key, nowMs = now))
    }

    // =========================================================================
    // 5. MUST-FIX #336, #342, #351, #353, #371, #374
    // =========================================================================

    @Test
    fun mustFix336_steerSupersededTurnsSetIsBoundedLruAndClearedOnTeardown() {
        assertEquals(64, HarmonyViewModel.MAX_TRACKED_STEER_SUPERSEDED_TURNS)
        val chatCtrlSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyChatGenerationController.kt").readText()
        assertTrue(chatCtrlSrc.contains("while (steerSupersededTurnIds.size > MAX_TRACKED_STEER_SUPERSEDED_TURNS)"))
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("clearSteerSupersededTurns()"))
    }

    @Test
    fun mustFix342_shareTrampolineRetainsExtraStreamWhenUriGrantsOmitted() {
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/ShareTrampolineActivity.kt").readText()
        assertTrue(src.contains("putExtra(Intent.EXTRA_STREAM, primaryUri)"))
        assertTrue(src.contains("putParcelableArrayListExtra(Intent.EXTRA_STREAM, parsedUris)"))
        assertTrue(src.contains("if (includeUriGrants)"))
    }

    @Test
    fun mustFix351_mediaCacheDataUriKeysUseSha256WithoutHashCodeCollisions() {
        // Classic Java String.hashCode() colliding pair: "Aa" and "BB" have identical hashCode & length!
        val uri1 = "data:image/png;base64,AaAaAaAa"
        val uri2 = "data:image/png;base64,BBBBBBBB"
        assertEquals(uri1.length, uri2.length)
        assertEquals(uri1.hashCode(), uri2.hashCode())

        val key1 = MediaCache.cacheIdPart(uri1)
        val key2 = MediaCache.cacheIdPart(uri2)
        assertTrue(key1.startsWith("d:") && key1.length == 66)
        assertTrue(key2.startsWith("d:") && key2.length == 66)
        assertNotEquals("SHA-256 data URI keys MUST NOT collide on hashCode collisions", key1, key2)
        assertEquals("r:img_123.jpg", MediaCache.cacheIdPart("img_123.jpg"))
    }

    @Test
    fun mustFix353_jinaRateLimiterUsesMonotonicClockAndGuardsNegativeElapsed() {
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/data/WebResearchEngine.kt").readText()
        assertTrue(src.contains("private var lastJinaRequestMs: Long = Long.MIN_VALUE"))
        assertTrue(src.contains("nowMs: () -> Long = { monotonicNowMs() }"))
        assertTrue(src.contains("elapsed < 0L -> JINA_MIN_INTERVAL_MS"))
        WebResearchEngine.resetJinaRateLimit()
    }

    @Test
    fun mustFix371_audioSha256CacheDetectsSameSizeSameMtimeInPlaceMutation() {
        AudioModelCatalog.clearSha256Cache()
        val file = tempFolder.newFile("voice_pack_371.q4aud")
        val payloadA = ByteArray(16 * 1024) { 0x11 }
        val payloadB = payloadA.copyOf().apply { this[8192] = 0x22 } // middle-byte mutation, same exact size!
        val fixedMtime = 1_750_000_000_000L

        file.writeBytes(payloadA)
        file.setLastModified(fixedMtime)
        val shaA = AudioModelCatalog.computeFileSha256Cached(file)
        val expectedA = sha256Hex(payloadA)
        assertEquals(expectedA, shaA)

        // Mutate bytes in place AND force identical mtime & size
        file.writeBytes(payloadB)
        file.setLastModified(fixedMtime)
        assertEquals(payloadA.size.toLong(), file.length())
        assertEquals(fixedMtime, file.lastModified())

        val shaB = AudioModelCatalog.computeFileSha256Cached(file)
        val expectedB = sha256Hex(payloadB)
        assertEquals("Same-size same-mtime in-place mutation MUST invalidate cache", expectedB, shaB)
        assertNotEquals(shaA, shaB)
    }

    @Test
    fun mustFix374_webProjectZipExporterUsesPerExtensionMimeAndAnchoredReplacement() {
        assertEquals("image/png", WebProjectZipExporter.mimeTypeForAssetPath("assets/logo.png"))
        assertEquals("image/jpeg", WebProjectZipExporter.mimeTypeForAssetPath("assets/photo.JPG"))
        assertEquals("image/webp", WebProjectZipExporter.mimeTypeForAssetPath("assets/hero.webp"))
        assertEquals("image/svg+xml", WebProjectZipExporter.mimeTypeForAssetPath("assets/icon.svg"))
        assertEquals("font/woff2", WebProjectZipExporter.mimeTypeForAssetPath("assets/font.woff2"))
        assertEquals("application/octet-stream", WebProjectZipExporter.mimeTypeForAssetPath("assets/blob.bin"))

        val bundle = WebUiProjectBundle(
            title = "Test",
            isRtlArabic = false,
            indexHtml = """<!DOCTYPE html><html><head><link rel="stylesheet" href="styles.css"></head><body><img src="assets/a.jpg"><img src="other/assets/a.jpg"><p>Text mentioning assets/a.jpg literally</p><script src="app.js"></script></body></html>""",
            stylesCss = """.hero { background: url('assets/icon.svg'); }""",
            appJs = """const price = "${'$'}100";""",
            assets = mapOf(
                "assets/a.jpg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
                "assets/icon.svg" to "<svg></svg>".toByteArray(),
            ),
        )
        val html = WebProjectZipExporter.buildSandboxedWebViewPreviewHtml(bundle)
        assertTrue("JPG must inline as image/jpeg", html.contains("src=\"data:image/jpeg;base64,"))
        assertTrue("SVG must inline as image/svg+xml", html.contains("url('data:image/svg+xml;base64,"))
        assertTrue("Sibling path other/assets/a.jpg must NOT be corrupted", html.contains("src=\"other/assets/a.jpg\""))
        assertTrue("Plain prose text must NOT be rewritten", html.contains("Text mentioning assets/a.jpg literally"))
        assertTrue("Dollar sign in JS must survive verbatim", html.contains("\$100"))
    }

    // =========================================================================
    // 6. DeviceMemoryTierPolicy v5.0 RAM Constants + OkHttp 4.12.1 + MCP Hardening
    // =========================================================================

    @Test
    fun deviceMemoryTierPolicyUsesAccurateV5VoiceAndWaraqaTurathFootprints() {
        assertEquals(64L, DeviceMemoryTierPolicy.WARAQA_TURATH_OCR_ESTIMATED_RAM_MB)
        assertEquals(64L, DeviceMemoryTierPolicy.OCR_VLOCR_ESTIMATED_RAM_MB)
        assertEquals(350L, DeviceMemoryTierPolicy.COHERE_NANO_ASR_ESTIMATED_RAM_MB)
        assertEquals(350L, DeviceMemoryTierPolicy.VOICE_ASR_ESTIMATED_RAM_MB)
        assertEquals(1_480L, DeviceMemoryTierPolicy.COHERE_2B_ASR_ESTIMATED_RAM_MB)
        assertEquals(48L, DeviceMemoryTierPolicy.ANDROID_NATIVE_TTS_ESTIMATED_RAM_MB)
        assertEquals(48L, DeviceMemoryTierPolicy.VOICE_TTS_ESTIMATED_RAM_MB)
        assertEquals(398L, DeviceMemoryTierPolicy.VOICE_COMBINED_ESTIMATED_RAM_MB)
        assertEquals(350L, DeviceMemoryTierPolicy.estimatedVoiceAsrRamMb(isPro2BByom = false))
        assertEquals(1_480L, DeviceMemoryTierPolicy.estimatedVoiceAsrRamMb(isPro2BByom = true))
    }

    @Test
    fun okhttpHeldAt4121AndMcpSecurityBlocksTrailingDotAndCrossOriginRedirects() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue("OkHttp MUST be held at 4.12.1", gradle.contains("com.squareup.okhttp3:okhttp:4.12.1"))
        assertFalse("Must NOT bump OkHttp to 5.5.1 (#9758)", gradle.contains("okhttp:5.5.1"))

        // Trailing-dot normalization & fail-closed validation
        assertEquals("localhost", McpNetworkSecurityGuard.normalizeHostname("LOCALHOST."))
        assertTrue(McpNetworkSecurityGuard.isLoopbackHostname("localhost."))
        assertTrue(McpNetworkSecurityGuard.isPrivateOrTailscaleHostname("my-pc.ts.net."))
        assertTrue(McpNetworkSecurityGuard.isPrivateOrTailscaleHostname("printer.local."))
        assertNotNull(
            "Trailing DNS root dot in MCP endpoint URL MUST be rejected",
            McpPolicyFirewall.validateEndpointUrl("https://mcp.example.com./mcp"),
        )

        // McpTransportSecurityInterceptor rejects trailing-dot host BEFORE DNS/socket connect
        val dns = McpTieredDns(McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE)
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(McpTransportSecurityInterceptor(McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE, dns))
            .build()
        var blockedTrailingDot = false
        try {
            client.newCall(Request.Builder().url("http://localhost.:8765/mcp").build()).execute().close()
        } catch (e: IOException) {
            blockedTrailingDot = e.message.orEmpty().contains("trailing DNS root dot")
        }
        assertTrue("Interceptor MUST block trailing-dot host", blockedTrailingDot)

        // Same-origin redirect validator
        assertTrue(McpNetworkSecurityGuard.isSameOriginUrl("https://mcp.example.com/a", "https://mcp.example.com:443/b"))
        assertFalse(McpNetworkSecurityGuard.isSameOriginUrl("https://mcp.example.com/a", "http://mcp.example.com/a"))
        assertFalse(McpNetworkSecurityGuard.isSameOriginUrl("https://mcp.example.com/a", "https://evil.example.com/a"))
        assertEquals(
            "https://mcp.example.com/v2/mcp",
            McpNetworkSecurityGuard.validateSameOriginRedirect(
                "https://mcp.example.com/v1/mcp",
                "/v2/mcp",
                McpNetworkTier.PUBLIC_HTTPS,
            ),
        )
        var crossOriginBlocked = false
        try {
            McpNetworkSecurityGuard.validateSameOriginRedirect(
                "https://mcp.example.com/v1/mcp",
                "https://evil.example.com/steal",
                McpNetworkTier.PUBLIC_HTTPS,
            )
        } catch (_: IOException) {
            crossOriginBlocked = true
        }
        assertTrue("Cross-origin redirect MUST throw IOException", crossOriginBlocked)
    }

    // =========================================================================
    // 7. WaraqaPagePreprocessor (waraqa#35 deskew + page_clean) & Phase 0 Audit
    // =========================================================================

    @Test
    fun waraqaPagePreprocessorDeskewsTiltedTextLinesAndCleansUnevenGradient() {
        val w = 160
        val h = 120
        val rgba = ByteArray(w * h * 4)
        // Render horizontal text bands tilted by +4.0 degrees on an uneven shaded paper gradient
        val angleRad = Math.toRadians(4.0)
        val cx = w / 2.0
        val cy = h / 2.0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = x - cx
                val dy = y - cy
                val ry = -dx * sin(angleRad) + dy * cos(angleRad) + cy
                val isTextBand = (ry.toInt() in 28..33 || ry.toInt() in 52..57 || ry.toInt() in 76..81) && x in 20..(w - 20)
                val paperBg = (230 - (x * 70) / w).coerceIn(140, 240)
                val lum = if (isTextBand) 25 else paperBg
                val p = (y * w + x) * 4
                rgba[p] = lum.toByte()
                rgba[p + 1] = lum.toByte()
                rgba[p + 2] = lum.toByte()
                rgba[p + 3] = 255.toByte()
            }
        }

        val estAngle = WaraqaPagePreprocessor.estimateSkewDegrees(rgba, w, h)
        assertTrue("Estimated skew ($estAngle deg) should detect ~+4 deg tilt", abs(estAngle - 4.0f) <= 1.25f)

        val processed = WaraqaPagePreprocessor.preprocessRgba(rgba, w, h, enableDeskew = true, enablePageClean = true)
        assertEquals(w, processed.width)
        assertEquals(h, processed.height)
        assertEquals(rgba.size, processed.rgbaBytes.size)
        assertTrue("Expected deskew angle >= MIN_APPLY_SKEW_DEG, got ${processed.appliedSkewDegrees}", abs(processed.appliedSkewDegrees) >= WaraqaPagePreprocessor.MIN_APPLY_SKEW_DEG)
        assertTrue(processed.pageCleaned)
    }

    @Test
    fun phase0RemovalsComplexityBudgetAndFounderLockedKeepsAreVerified() {
        // 1. Deleted Phase 0 assets & files MUST NOT exist
        val deletedPaths = listOf(
            "src/main/assets/licenses/BIGSCIENCE_OPEN_RAIL_M.txt",
            "src/main/assets/waraqa/waraqa_v1_q8.q4ocr",
            "src/main/java/com/harmony/qwen4/reflex/ReflexNativeEngine.kt",
            "src/main/java/com/harmony/qwen4/data/UserNotesClient.kt",
            "src/main/java/com/harmony/qwen4/ui/UserNotesSheet.kt",
            "src/main/java/com/harmony/qwen4/mcp/McpLocalServer.kt",
            "src/main/java/com/harmony/qwen4/appfunctions/HarmonyAppFunctionsService.kt",
            "src/main/java/com/harmony/qwen4/ocr/WaraqaAssetExtractor.kt",
            "src/sideload/java/com/harmony/app/cua/SideloadCuaController.kt",
            "src/play/java/com/harmony/app/cua/SideloadCuaController.kt",
        )
        for (rel in deletedPaths) {
            val f = File(resolveAppFile("build.gradle.kts").parentFile, rel)
            assertFalse("Deleted Phase 0 path must NOT exist: $rel", f.exists())
        }

        // 2. Waraqa Turath H=96 in Core AI pack & pure-C11 7-export JNI bridge
        assertEquals(7, WaraqaNativeBridge.OCR_JNI_EXPORT_COUNT)
        val coreNames = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI).map { it.filename }
        assertTrue(ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME in coreNames)

        // 3. Preferences pruned <= 25 KEY_* constants & DevOps sections pruned to 5
        val prefsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/HarmonyPreferences.kt").readText()
        val keyCount = Regex("""const val KEY_[A-Z0-9_]+\s*=""").findAll(prefsSrc).count()
        assertTrue("Expected <= 25 KEY_* constants in HarmonyPreferences.kt, found $keyCount", keyCount <= 25)
        assertEquals(5, DevOpsSectionId.entries.size)

        // 4. HarmonyViewModel decomposed into modular controllers
        val expectedControllers = listOf(
            "HarmonyViewModelState.kt",
            "HarmonyOcrTashkeelController.kt",
            "HarmonyVoiceSessionController.kt",
            "HarmonyMcpClientController.kt",
            "HarmonyDownloadStorageController.kt",
            "HarmonyCreativeMediaController.kt",
            "HarmonyMemoryHistoryController.kt",
            "HarmonyEngineLifecycleController.kt",
            "HarmonyChatGenerationController.kt",
        )
        for (ctrl in expectedControllers) {
            assertTrue("Missing decomposed controller $ctrl", resolveAppFile("src/main/java/com/harmony/qwen4/ui/$ctrl").isFile)
        }

        // 5. ALL 5 Founder-Locked Keeps MUST exist & stay intact!
        val founderLockedKeeps = listOf(
            "src/main/java/com/harmony/qwen4/studio/SlideToPptxEngine.kt",
            "src/main/java/com/harmony/qwen4/studio/PictureToCodeEngine.kt",
            "src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt",
            "src/main/java/com/harmony/qwen4/office/OfficeDocumentToolset.kt",
            "src/main/java/com/harmony/qwen4/video/AudioVisualVideoAnalyzer.kt",
            "src/main/java/com/harmony/qwen4/agent/ParallelAgentOrchestrator.kt",
            "src/main/java/com/harmony/qwen4/agent/WebViewCuaWorker.kt",
            "src/main/java/com/harmony/qwen4/image/ArabicTypographyHarmonizer.kt",
            "src/main/java/com/harmony/qwen4/ui/Flux2InpaintEditorSheet.kt",
        )
        for (keep in founderLockedKeeps) {
            assertTrue("FOUNDER-LOCKED KEEP MUST NOT BE DELETED: $keep", resolveAppFile(keep).isFile)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
