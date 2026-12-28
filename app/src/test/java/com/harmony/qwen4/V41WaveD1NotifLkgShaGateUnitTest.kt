// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.ApplicationExitInfo
import com.harmony.qwen4.engine.BoundedWakeLockGracePolicy
import com.harmony.qwen4.engine.EngineExitKind
import com.harmony.qwen4.engine.EngineLkgConfigStore
import com.harmony.qwen4.engine.EngineLkgSessionHook
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HistoricalEngineExit
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.ServiceGenerationFence
import com.harmony.qwen4.engine.TeardownWakeLockGraceGuard
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpRiskTier
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.service.ApprovalDispatchStatus
import com.harmony.qwen4.service.ApprovalTicketRegistry
import com.harmony.qwen4.service.HarmonyApprovalActionReceiver
import com.harmony.qwen4.service.HarmonyNotificationPrivacy
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import com.harmony.qwen4.service.KeepAliveLifecycleCoordinator
import com.harmony.qwen4.ui.formatEngineFamilyDiagnostic
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Comprehensive verification suite for Harmony v4.1 Wave-D1:
 * 1. `Sys #3`: Lock-screen-safe `VISIBILITY_PRIVATE` + redacted `setPublicVersion(...)` across
 *    all notifications, plus non-exported 128-bit nonce + generation-fenced inline shade
 *    Approve/Deny MCP/CUA approval bus (`0` extra Play permissions).
 * 2. `Sys #5`: Monotonic generation-fenced `ACTION_STOP`, bounded `6 s` WakeLock grace
 *    (`acquire(6_000L)`, unconditionally released in `finally`/`onDestroy`), and live
 *    `EngineLkgConfigStore` 2-strike crash-pin + 2-minute probation hook.
 * 3. `[MED-7]`: Pure-Gradle pre-package `verifyStagedEngineSha256` task wired before
 *    `merge*JniLibFolders` against `ENGINE_VERSION.json`.
 * 4. `#2921`: Dynamic `BuildConfig.VERSION_NAME` in `formatEngineFamilyDiagnostic`.
 */
class V41WaveD1NotifLkgShaGateUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. Sys #3: Lock-screen privacy redaction across all notification builders ----

    @Test
    fun sys3_lockScreenPrivacyRedactsReplyApprovalAndKeepAliveAcrossAllNotificationBuilders() {
        val secretTitle = "Private Legal Contract Q4"
        val secretReply = "The confidential settlement amount is 420,000 USD."
        val secretServer = "Workstation-Desktop-SSH"
        val secretTool = "delete_production_bucket"
        val secretRisk = "destructive write"

        // Reply notification: locked suppresses conversation title, preview, and action buttons (EN + AR)
        val lockedReplyEn = HarmonyNotificationPrivacy.redactReplyForLockScreen(
            conversationTitle = secretTitle,
            replyPreview = secretReply,
            isKeyguardLocked = true,
            isArabic = false,
        )
        assertFalse(lockedReplyEn.includeSensitiveActions)
        assertNull(lockedReplyEn.subText)
        assertFalse(lockedReplyEn.title.contains(secretTitle))
        assertFalse(lockedReplyEn.body.contains("420,000"))
        assertFalse(lockedReplyEn.body.contains("settlement"))
        assertEquals(HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN, lockedReplyEn.title)
        assertEquals(HarmonyNotificationPrivacy.PUBLIC_REPLY_TEXT_EN, lockedReplyEn.body)

        val lockedReplyAr = HarmonyNotificationPrivacy.redactReplyForLockScreen(
            conversationTitle = secretTitle,
            replyPreview = secretReply,
            isKeyguardLocked = true,
            isArabic = true,
        )
        assertFalse(lockedReplyAr.includeSensitiveActions)
        assertEquals(HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_AR, lockedReplyAr.title)
        assertEquals(HarmonyNotificationPrivacy.PUBLIC_REPLY_TEXT_AR, lockedReplyAr.body)

        // Reply notification: unlocked shows clean preview and subText
        val unlockedReplyEn = HarmonyNotificationPrivacy.redactReplyForLockScreen(
            conversationTitle = secretTitle,
            replyPreview = "Line 1\nLine 2",
            isKeyguardLocked = false,
            isArabic = false,
        )
        assertTrue(unlockedReplyEn.includeSensitiveActions)
        assertEquals("Line 1 Line 2", unlockedReplyEn.body)
        assertEquals(secretTitle, unlockedReplyEn.subText)

        // Approval notification: locked suppresses server, tool, risk, and inline action buttons
        val lockedApproval = HarmonyNotificationPrivacy.redactApprovalForLockScreen(
            serverName = secretServer,
            toolName = secretTool,
            riskLabel = secretRisk,
            isKeyguardLocked = true,
            isArabic = false,
        )
        assertFalse(lockedApproval.includeSensitiveActions)
        assertNull(lockedApproval.subText)
        assertFalse(lockedApproval.title.contains(secretTool))
        assertFalse(lockedApproval.body.contains(secretServer))
        assertFalse(lockedApproval.body.contains(secretRisk))
        assertEquals(HarmonyNotificationPrivacy.PUBLIC_APPROVAL_TEXT_EN, lockedApproval.body)

        val unlockedApproval = HarmonyNotificationPrivacy.redactApprovalForLockScreen(
            serverName = secretServer,
            toolName = secretTool,
            riskLabel = secretRisk,
            isKeyguardLocked = false,
            isArabic = false,
        )
        assertTrue(unlockedApproval.includeSensitiveActions)
        assertTrue(unlockedApproval.title.contains(secretTool))
        assertTrue(unlockedApproval.body.contains(secretServer))
        assertEquals(secretServer, unlockedApproval.subText)

        // Keep-alive streaming notification: locked never leaks private conversation title
        val lockedKeepAlive = HarmonyNotificationPrivacy.redactStreamKeepAliveForLockScreen(
            conversationTitle = secretTitle,
            isKeyguardLocked = true,
            isArabic = false,
        )
        assertFalse(lockedKeepAlive.includeSensitiveActions)
        assertFalse(lockedKeepAlive.body.contains(secretTitle))
        assertEquals(HarmonyNotificationPrivacy.PUBLIC_STREAM_TEXT_EN, lockedKeepAlive.body)

        val unlockedKeepAlive = HarmonyNotificationPrivacy.redactStreamKeepAliveForLockScreen(
            conversationTitle = secretTitle,
            isKeyguardLocked = false,
            isArabic = false,
        )
        assertTrue(unlockedKeepAlive.includeSensitiveActions)
        assertEquals(secretTitle, unlockedKeepAlive.body)

        // Source-level audit: EVERY notification builder in Harmony enforces VISIBILITY_PRIVATE + setPublicVersion
        val notifSources = listOf(
            "src/main/java/com/harmony/qwen4/service/HarmonyNotificationCenter.kt",
            "src/main/java/com/harmony/qwen4/engine/Android16NotificationProgressCompat.kt",
            "src/main/java/com/harmony/qwen4/service/HarmonyStreamKeepAliveService.kt",
            "src/main/java/com/harmony/qwen4/models/ModelDownloadWorker.kt",
            "src/sideload/java/com/harmony/app/cua/SideloadScreenCoPilotService.kt",
        )
        for (rel in notifSources) {
            val src = resolveAppFile(rel).readText()
            assertTrue("$rel must set VISIBILITY_PRIVATE", src.contains("VISIBILITY_PRIVATE"))
            assertTrue("$rel must attach redacted setPublicVersion(...)", src.contains(".setPublicVersion("))
            assertFalse("$rel must never call setRequestPromotedOngoing(", src.contains("setRequestPromotedOngoing("))
        }
    }

    // ---- 2. Sys #3: Nonce-gated + generation-fenced inline shade approval broadcast ----

    @Test
    fun sys3_nonceGatedInlineApprovalBroadcastValidates128BitTokenGenerationTtlAndSingleUse() {
        var nowMs = 1_000_000L
        val registry = ApprovalTicketRegistry(clockMs = { nowMs }, ticketTtlMs = 300_000L)
        val receivedChoices = mutableListOf<McpApprovalChoice>()

        val req1 = McpToolApprovalRequest(
            requestId = "req_shell_1",
            serverId = "pc_work",
            serverName = "Work PC",
            toolName = "run_tests",
            riskTier = McpRiskTier.STANDARD_WRITE,
            policyProfile = McpPolicyProfile.BALANCED,
            redactedArgsJson = "{\"cmd\":\"gradle test\"}",
        )
        val ticket1 = registry.registerTicket(req1, isArabic = false) { choice ->
            receivedChoices += choice
        }
        assertEquals(
            "Auth token must be 128-bit (32 lowercase hex chars)",
            ApprovalTicketRegistry.TOKEN_HEX_LENGTH,
            ticket1.authToken.length,
        )
        assertTrue(Regex("^[0-9a-f]{32}$").matches(ticket1.authToken))
        assertEquals(1L, ticket1.generationId)

        // Wrong action fails closed
        val badAction = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = "com.evil.SPOOFED_ACTION",
            requestId = ticket1.requestId,
            authToken = ticket1.authToken,
            generationId = ticket1.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertEquals(ApprovalDispatchStatus.INVALID_ACTION, badAction.status)
        assertFalse(badAction.accepted)
        assertTrue(receivedChoices.isEmpty())

        // Missing fields fail closed
        val missingToken = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket1.requestId,
            authToken = "",
            generationId = ticket1.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertEquals(ApprovalDispatchStatus.MISSING_FIELDS, missingToken.status)
        assertTrue(receivedChoices.isEmpty())

        // Forged 1-char-flipped 128-bit token fails closed
        val flippedLastChar = if (ticket1.authToken.last() == 'a') 'b' else 'a'
        val forgedToken = ticket1.authToken.dropLast(1) + flippedLastChar
        val badToken = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket1.requestId,
            authToken = forgedToken,
            generationId = ticket1.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertEquals(ApprovalDispatchStatus.INVALID_TOKEN, badToken.status)
        assertTrue(receivedChoices.isEmpty())

        // Stale / wrong generation ID fails closed
        val badGen = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket1.requestId,
            authToken = ticket1.authToken,
            generationId = ticket1.generationId + 1L,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertEquals(ApprovalDispatchStatus.STALE_GENERATION, badGen.status)
        assertTrue(receivedChoices.isEmpty())

        // Escalated 'always_allow' from notification shade is strictly forbidden (only allow_once / deny)
        val alwaysAllowRejected = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket1.requestId,
            authToken = ticket1.authToken,
            generationId = ticket1.generationId,
            decisionWire = McpApprovalChoice.ALWAYS_ALLOW.wire,
            registry = registry,
        )
        assertEquals(ApprovalDispatchStatus.UNSUPPORTED_DECISION, alwaysAllowRejected.status)
        assertTrue(receivedChoices.isEmpty())

        // Valid token + matching generation + allow_once is accepted and routes into approval bus
        val approved = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket1.requestId,
            authToken = ticket1.authToken,
            generationId = ticket1.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertTrue(approved.accepted)
        assertEquals(ApprovalDispatchStatus.ACCEPTED, approved.status)
        assertEquals(McpApprovalChoice.ALLOW_ONCE, approved.choice)
        assertEquals(listOf(McpApprovalChoice.ALLOW_ONCE), receivedChoices)

        // Single-use replay / double-tap with same valid credentials is rejected cleanly
        val replay = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket1.requestId,
            authToken = ticket1.authToken,
            generationId = ticket1.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertFalse(replay.accepted)
        assertEquals(ApprovalDispatchStatus.UNKNOWN_REQUEST, replay.status)
        assertEquals(1, receivedChoices.size)

        // Second request: valid Deny decision works cleanly with distinct nonce and bumped generation
        val req2 = req1.copy(requestId = "req_cua_2", toolName = "click_submit")
        val ticket2 = registry.registerTicket(req2, isArabic = true) { choice ->
            receivedChoices += choice
        }
        assertEquals(2L, ticket2.generationId)
        assertNotEquals(ticket1.authToken, ticket2.authToken)
        val denied = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket2.requestId,
            authToken = ticket2.authToken,
            generationId = ticket2.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_DENY,
            registry = registry,
        )
        assertTrue(denied.accepted)
        assertEquals(McpApprovalChoice.DENY, denied.choice)
        assertEquals(listOf(McpApprovalChoice.ALLOW_ONCE, McpApprovalChoice.DENY), receivedChoices)

        // Expired ticket fails closed
        val req3 = req1.copy(requestId = "req_expired_3")
        val ticket3 = registry.registerTicket(req3, isArabic = false) { choice ->
            receivedChoices += choice
        }
        nowMs += 300_001L
        val expired = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket3.requestId,
            authToken = ticket3.authToken,
            generationId = ticket3.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertEquals(ApprovalDispatchStatus.EXPIRED, expired.status)
        assertEquals(2, receivedChoices.size)

        // UI-resolved cancellation invalidates shade ticket immediately
        val req4 = req1.copy(requestId = "req_ui_resolved_4")
        val ticket4 = registry.registerTicket(req4, isArabic = false) { choice ->
            receivedChoices += choice
        }
        assertTrue(registry.cancelTicket(ticket4.requestId))
        val afterUiCancel = HarmonyApprovalActionReceiver.handleDecisionPayload(
            action = HarmonyApprovalActionReceiver.ACTION_APPROVAL_DECISION,
            requestId = ticket4.requestId,
            authToken = ticket4.authToken,
            generationId = ticket4.generationId,
            decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
            registry = registry,
        )
        assertEquals(ApprovalDispatchStatus.UNKNOWN_REQUEST, afterUiCancel.status)
        assertEquals(2, receivedChoices.size)

        // Manifest verification: HarmonyApprovalActionReceiver MUST be exported="false" with 0 new perms
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val receivers = doc.getElementsByTagName("receiver")
        var foundReceiver = false
        for (i in 0 until receivers.length) {
            val el = receivers.item(i) as Element
            if (el.getAttributeNS(androidNs, "name") == ".service.HarmonyApprovalActionReceiver") {
                foundReceiver = true
                assertEquals(
                    "HarmonyApprovalActionReceiver MUST have android:exported=\"false\"",
                    "false",
                    el.getAttributeNS(androidNs, "exported"),
                )
            }
        }
        assertTrue("HarmonyApprovalActionReceiver must be declared in AndroidManifest.xml", foundReceiver)

        val notifCenterSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyNotificationCenter.kt").readText()
        assertTrue(notifCenterSrc.contains(".setAuthenticationRequired(true)"))
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("HarmonyApprovalNotificationBus.registerTicket("))
        assertTrue(vmSrc.contains("HarmonyNotificationCenter.postToolApprovalRequired("))
        assertTrue(vmSrc.contains("HarmonyNotificationCenter.postBackgroundReplyReady("))
    }

    // ---- 3. Sys #5: Generation-fenced ACTION_STOP ----

    @Test
    fun sys5_generationFencedActionStopIgnoresStaleStopAndHonorsCurrentOrUnscopedStop() {
        val fence = ServiceGenerationFence()
        val gen1 = fence.nextGeneration()
        assertEquals(1L, gen1)
        assertTrue(fence.shouldHonorStop(gen1))
        assertTrue(fence.shouldHonorStop(ServiceGenerationFence.UNFENCED_GENERATION))

        // New session starts (gen2): stale gen1 stop MUST be rejected!
        val gen2 = fence.nextGeneration()
        assertEquals(2L, gen2)
        assertFalse("Stale gen1 ACTION_STOP must NEVER kill active gen2 session", fence.shouldHonorStop(gen1))
        assertTrue("Matching gen2 ACTION_STOP must be honored", fence.shouldHonorStop(gen2))
        assertTrue("Explicit unscoped manual stop must always be honored", fence.shouldHonorStop(0L))
        assertTrue("Negative unscoped stop extra must be honored", fence.shouldHonorStop(-1L))

        // KeepAliveLifecycleCoordinator enforces generation fence across rapid session restarts
        val coord = KeepAliveLifecycleCoordinator()
        var promoteCalls = 0
        var stopCalls = 0
        assertTrue(coord.acquire { true })
        val streamGen1 = coord.currentGenerationId
        assertEquals(1L, streamGen1)
        assertTrue(
            coord.onServiceStartCommand(
                forceStopAction = false,
                promoteForeground = { promoteCalls++; true },
                stopAndRemoveSelf = { stopCalls++ },
            ),
        )
        // Stream 1 ends, Stream 2 starts immediately (gen2)
        coord.release { }
        assertTrue(coord.acquire { true })
        val streamGen2 = coord.currentGenerationId
        assertEquals(2L, streamGen2)

        // Late queued ACTION_STOP tagged with stale streamGen1 MUST NOT kill active Stream 2!
        val keptAliveOnStaleStop = coord.onServiceStartCommand(
            forceStopAction = true,
            expectedGeneration = streamGen1,
            promoteForeground = { promoteCalls++; true },
            stopAndRemoveSelf = { stopCalls++ },
        )
        assertTrue("Stale gen1 ACTION_STOP must NOT kill newly started Stream 2", keptAliveOnStaleStop)
        assertEquals(0, stopCalls)

        // Generation-matched ACTION_STOP for streamGen2 stops cleanly
        val stoppedOnMatchingGen = coord.onServiceStartCommand(
            forceStopAction = true,
            expectedGeneration = streamGen2,
            promoteForeground = { promoteCalls++; true },
            stopAndRemoveSelf = { stopCalls++ },
        )
        assertFalse("Matching gen2 ACTION_STOP must stop Stream 2", stoppedOnMatchingGen)
        assertEquals(1, stopCalls)

        // Verify source wiring in both HarmonyEngineService & HarmonyStreamKeepAliveService
        val engineSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engineSrc.contains("EXTRA_EXPECTED_GENERATION"))
        assertTrue(engineSrc.contains("generationFence.shouldHonorStop(expectedGen)"))
        assertTrue(engineSrc.contains("generationFence.nextGeneration()"))

        val keepAliveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyStreamKeepAliveService.kt").readText()
        assertTrue(keepAliveSrc.contains("EXTRA_EXPECTED_GENERATION"))
        assertTrue(keepAliveSrc.contains("generationFence.shouldHonorStop(expectedGeneration)"))
    }

    // ---- 4. Sys #5: Bounded 6 s WakeLock grace & unconditional finally/onDestroy release ----

    @Test
    fun sys5_bounded6sWakeLockGraceClampsTo6000MsAndReleasesUnconditionally() = runBlocking {
        assertEquals(6_000L, BoundedWakeLockGracePolicy.TEARDOWN_GRACE_MS)
        assertEquals(6_000L, HarmonyEngineService.TEARDOWN_WAKELOCK_GRACE_MS)
        assertEquals(6_000L, HarmonyStreamKeepAliveService.TEARDOWN_WAKELOCK_GRACE_MS)

        // Policy strictly clamps excessive timeout to 6_000 ms (never unbounded!)
        val policy = BoundedWakeLockGracePolicy(graceWindowMs = 60_000L, activeTimeoutMs = 600_000L)
        assertEquals(6_000L, policy.graceWindowMs)

        // Active work -> held normally
        val active = policy.evaluate(engineRunning = true, baseShouldHold = true, explicitStop = false, nowElapsedMs = 10_000L)
        assertTrue(active.shouldHold)
        assertFalse(active.inGraceWindow)
        assertEquals(600_000L, active.acquireTimeoutMs)

        // Transition busy -> idle opens bounded 6 s grace
        val g0 = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = 11_000L)
        assertTrue(g0.shouldHold)
        assertTrue(g0.inGraceWindow)
        assertEquals(6_000L, g0.acquireTimeoutMs)

        // Mid-grace (+3.5 s): remaining timeout shrinks monotonically to 2.5 s
        val gMid = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = 14_500L)
        assertTrue(gMid.shouldHold)
        assertTrue(gMid.inGraceWindow)
        assertEquals(2_500L, gMid.acquireTimeoutMs)

        // At exact 6 s boundary (+6.0 s): released cleanly!
        val gEnd = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = 17_000L)
        assertFalse(gEnd.shouldHold)
        assertFalse(gEnd.inGraceWindow)
        assertEquals(0L, gEnd.acquireTimeoutMs)

        // Explicit stop mid-grace immediately cancels grace
        policy.evaluate(engineRunning = true, baseShouldHold = true, explicitStop = false, nowElapsedMs = 20_000L)
        policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = 21_000L)
        val stopped = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = true, nowElapsedMs = 21_500L)
        assertFalse(stopped.shouldHold)
        assertEquals(0L, stopped.acquireTimeoutMs)

        // TeardownWakeLockGraceGuard clamps to 6_000 ms and releases unconditionally in finally even on throw!
        val guard = TeardownWakeLockGraceGuard(graceTimeoutMs = 999_999L)
        assertEquals(6_000L, guard.boundedTimeoutMs)

        val acquiredTimeout = AtomicLong(0L)
        val releaseCount = AtomicInteger(0)
        val okRes = guard.runWithBoundedGrace(
            acquireBounded = { t -> acquiredTimeout.set(t) },
            release = { releaseCount.incrementAndGet() },
        ) {
            "sqlite_committed"
        }
        assertEquals("sqlite_committed", okRes)
        assertEquals(6_000L, acquiredTimeout.get())
        assertEquals(1, releaseCount.get())

        // Exception inside SQLite commit MUST STILL release WakeLock in finally!
        acquiredTimeout.set(0L)
        try {
            guard.runWithBoundedGraceSuspend(
                acquireBounded = { t -> acquiredTimeout.set(t) },
                release = { releaseCount.incrementAndGet() },
            ) {
                throw IllegalStateException("Simulated SQLite disk full")
            }
            fail("Expected exception to propagate")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(6_000L, acquiredTimeout.get())
        assertEquals("WakeLock MUST be unconditionally released in finally on throw", 2, releaseCount.get())

        // Verify ZERO unbounded wakeLock.acquire() calls exist in either service and VM wires checkpoint grace
        val engineSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        val keepAliveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyStreamKeepAliveService.kt").readText()
        assertFalse("HarmonyEngineService must never call unbounded wakeLock.acquire()", engineSrc.contains("wakeLock?.acquire()"))
        assertFalse("HarmonyStreamKeepAliveService must never call unbounded wakeLock.acquire()", keepAliveSrc.contains("wl.acquire()"))
        assertTrue(keepAliveSrc.contains("releaseTeardownGraceWakeLock()"))
        assertTrue(keepAliveSrc.contains("suspend fun <T> withTeardownWakeLockGrace("))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("HarmonyStreamKeepAliveService.withTeardownWakeLockGrace(appContext)"))
    }

    // ---- 5. Sys #5: Live EngineLkgConfigStore 2-strike hook & LMKD immunity ----

    @Test
    fun sys5_liveEngineLkgSessionHookPinsLkgRecoversOnTwoStartupCrashesAndIgnoresLmkd() {
        var nowMs = 10_000L
        val storeDir = tempFolder.newFolder("engine_lkg_live_test")
        val modelGood = File(storeDir, "good_model.q4rm").apply { writeBytes(ByteArray(16) { 1 }) }
        val modelBad = File(storeDir, "bad_model.q4rm").apply { writeBytes(ByteArray(16) { 2 }) }
        val tokGood = File(storeDir, "tokenizer.q4t").apply { writeBytes(ByteArray(16) { 3 }) }
        val store = EngineLkgConfigStore(
            storageDir = storeDir,
            clockMs = { nowMs },
            isPinnedModelAvailable = { p -> p.isNotBlank() && File(p).isFile },
        )
        val hook = EngineLkgSessionHook(store)

        val goodCfg = HarmonyEngineService.StartConfig(
            modelPath = modelGood.absolutePath,
            engramPath = "",
            tokenizerPath = tokGood.absolutePath,
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 4096,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            moeCacheMode = MoeCacheMode.LOSSLESS,
        )
        val badCfg = goodCfg.copy(
            modelPath = modelBad.absolutePath,
            moeCacheMode = MoeCacheMode.BALANCED_CECAR,
            aceColdMissSkipEnabled = true,
        )

        // Boot 1: healthy config A runs for 2 minutes -> pins LKG!
        val boot1 = hook.beginLaunch(goodCfg)
        assertFalse(boot1.usedLkgFallback)
        nowMs += 60_000L
        assertFalse("Should not promote LKG before 2 minutes", hook.onHealthyHeartbeat())
        nowMs += 60_000L
        assertTrue("2-minute healthy heartbeat MUST pin LKG config", hook.onHealthyHeartbeat())
        assertNotNull(hook.finishActiveBoot(EngineExitKind.HEALTHY_STOP))

        // Historical LMKD exit (REASON_LOW_MEMORY) must NEVER increment config crash strikes
        val wmAfterLmkd = hook.reconcileHistoricalExits(
            exits = listOf(
                HistoricalEngineExit(
                    processName = "com.harmony.qwen4:engine",
                    reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                    timestampMs = 500L,
                ),
            ),
            engineProcessName = "com.harmony.qwen4:engine",
            lastHandledTimestampMs = 0L,
        )
        assertEquals(500L, wmAfterLmkd)
        assertEquals(0, hook.readState().consecutiveStartupCrashes)

        // Boot 2: bad config B crashes early -> strike 1; duplicate finishActiveBoot (onDestroy) does NOT double-count!
        nowMs += 5_000L
        val boot2 = hook.beginLaunch(badCfg)
        assertFalse(boot2.usedLkgFallback)
        nowMs += 2_000L
        val afterCrash1 = hook.finishActiveBoot(EngineExitKind.STARTUP_CRASH)
        assertNotNull(afterCrash1)
        assertEquals(1, afterCrash1!!.consecutiveStartupCrashes)
        assertNull("Duplicate finishActiveBoot in onDestroy must be idempotent no-op", hook.finishActiveBoot(EngineExitKind.LMKD_OR_EXTERNAL_KILL))
        assertEquals(1, hook.readState().consecutiveStartupCrashes)

        // Boot 3: bad config B dies via native SIGSEGV reconciled from ApplicationExitInfo -> strike 2!
        nowMs += 5_000L
        hook.beginLaunch(badCfg)
        val wmAfterNativeCrash = hook.reconcileHistoricalExits(
            exits = listOf(
                HistoricalEngineExit(
                    processName = "com.harmony.qwen4:engine",
                    reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
                    timestampMs = 1_500L,
                ),
            ),
            engineProcessName = "com.harmony.qwen4:engine",
            lastHandledTimestampMs = wmAfterLmkd,
        )
        assertEquals(1_500L, wmAfterNativeCrash)
        assertEquals(2, hook.readState().consecutiveStartupCrashes)
        assertTrue(hook.readState().safeModeActive)

        // Re-reconciling with updated watermark does NOT re-count old crash
        assertEquals(
            1_500L,
            hook.reconcileHistoricalExits(
                exits = listOf(
                    HistoricalEngineExit(
                        processName = "com.harmony.qwen4:engine",
                        reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
                        timestampMs = 1_500L,
                    ),
                ),
                engineProcessName = "com.harmony.qwen4:engine",
                lastHandledTimestampMs = wmAfterNativeCrash,
            ),
        )

        // Boot 4: 2 consecutive startup crashes pin LKG config A for the 2-minute probation window!
        nowMs += 5_000L
        val recovered = hook.beginLaunch(badCfg)
        assertTrue("2 consecutive startup crashes must activate LKG fallback", recovered.usedLkgFallback)
        assertTrue(recovered.inSafeModeProbation)
        assertEquals(EngineLkgConfigStore.REASON_TWO_STRIKE_LKG_FALLBACK, recovered.reason)
        assertEquals(modelGood.absolutePath, recovered.effectiveConfig.modelPath)
        assertEquals(MoeCacheMode.LOSSLESS, recovered.effectiveConfig.moeCacheMode)

        // 2 minutes healthy on LKG clears strikes and sets probation for next user retry
        nowMs += 120_000L
        assertTrue(hook.onHealthyHeartbeat())
        val recoveredState = hook.readState()
        assertEquals(0, recoveredState.consecutiveStartupCrashes)
        assertFalse(recoveredState.safeModeActive)
        assertTrue(recoveredState.probationActive)

        // Verify live wiring inside HarmonyEngineService.kt
        val engineSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engineSrc.contains("EngineLkgConfigStore("))
        assertTrue(engineSrc.contains("EngineLkgSessionHook("))
        assertTrue(engineSrc.contains("reconcileHistoricalEngineExitsForLkg()"))
        assertTrue(engineSrc.contains("lkgHook.beginLaunch(cfg)"))
        assertTrue(engineSrc.contains("lkgHook.onHealthyHeartbeat(isHealthy = true)"))
        assertTrue(engineSrc.contains("lkgHook.finishActiveBoot(EngineExitKind.STARTUP_CRASH)"))
    }

    // ---- 6. [MED-7] Gradle pre-package native .so SHA-256 verification task ----

    @Test
    fun med7_gradlePrePackageSha256GateIsWiredBeforeMergeJniAndMatchesEngineVersionJson() {
        val gradleSrc = resolveAppFile("build.gradle.kts").readText()
        assertTrue("build.gradle.kts must register verifyStagedEngineSha256", gradleSrc.contains("tasks.register(\"verifyStagedEngineSha256\")"))
        assertTrue("verifyStagedEngineSha256 must run before merge*JniLibFolders", gradleSrc.contains("endsWith(\"JniLibFolders\")"))
        assertTrue("verifyStagedEngineSha256 must inspect .so and .q4ocr files", gradleSrc.contains(".q4ocr") && gradleSrc.contains(".so"))
        assertTrue("verifyStagedEngineSha256 must validate against ENGINE_VERSION.json", gradleSrc.contains("ENGINE_VERSION.json"))
        assertTrue("verifyStagedEngineSha256 must skip cleanly when no native binaries are staged", gradleSrc.contains("stagedFiles.isEmpty()"))
        assertTrue("verifyStagedEngineSha256 must fail packaging via GradleException on mismatch", gradleSrc.contains("throw GradleException("))

        // Verify root ENGINE_VERSION.json and assets copy stay byte-identical with valid 64-hex SHA-256 digests
        val rootEv = resolveRepoFile("ENGINE_VERSION.json")
        val assetsEv = resolveAppFile("src/main/assets/ENGINE_VERSION.json")
        assertEquals(
            "Root ENGINE_VERSION.json and app/src/main/assets/ENGINE_VERSION.json must stay synced",
            rootEv.readText(Charsets.UTF_8),
            assetsEv.readText(Charsets.UTF_8),
        )
        val parsed = JSONObject(rootEv.readText(Charsets.UTF_8))
        val artifacts = parsed.getJSONObject("artifacts")
        val hex64 = Regex("^[0-9a-f]{64}$")
        var checkedBinaries = 0
        val keys = artifacts.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val art = artifacts.getJSONObject(key)
            val stageRel = art.getString("stage_relpath")
            if (stageRel.endsWith(".so") || stageRel.endsWith(".q4ocr")) {
                checkedBinaries++
                assertTrue("Invalid sha256 for $key", hex64.matches(art.getString("sha256").lowercase()))
                assertTrue("Invalid size_bytes for $key", art.getLong("size_bytes") > 0L)
            }
        }
        assertTrue("Expected at least 10 pinned .so/.q4ocr artifacts in ENGINE_VERSION.json", checkedBinaries >= 10)
    }

    // ---- 7. #2921 Dynamic Engine Diagnostics Version ----

    @Test
    fun issue2921_formatEngineFamilyDiagnosticUsesDynamicBuildConfigVersionName() {
        val normalized = formatEngineFamilyDiagnostic("arm30a-ready (V5-A + V4 compatible)")
        assertFalse("Legacy arm30a-ready tag must be normalized", normalized.contains("arm30a-ready"))
        assertTrue(
            "Diagnostics family MUST use dynamic BuildConfig.VERSION_NAME (${BuildConfig.VERSION_NAME}), got '$normalized'",
            normalized.contains("v${BuildConfig.VERSION_NAME}"),
        )
        if (BuildConfig.VERSION_NAME != "4.0.0") {
            assertFalse("Must NOT contain stale hardcoded v4.0.0", normalized.contains("v4.0.0"))
        }

        // Dynamic version parameter formats clean semver and strips duplicate leading 'v'
        assertEquals(
            "v4.1.0 (V8 · V6-B/V5-A compatible)",
            formatEngineFamilyDiagnostic("arm30a-ready (V5-A + V4 compatible)", versionName = "4.1.0"),
        )
        assertEquals(
            "v4.2.0-direct (V8 · V6-B/V5-A compatible)",
            formatEngineFamilyDiagnostic("arm30a-ready", versionName = "v4.2.0-direct"),
        )

        // Non-legacy family strings pass through unchanged
        assertEquals("Hexagon v81 Custom", formatEngineFamilyDiagnostic("Hexagon v81 Custom"))

        // Source-level guard: ApiIntegrationsScreen.formatEngineFamilyDiagnostic uses BuildConfig.VERSION_NAME
        val apiSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val fnIdx = apiSrc.indexOf("internal fun formatEngineFamilyDiagnostic(")
        assertTrue("formatEngineFamilyDiagnostic must exist in ApiIntegrationsScreen.kt", fnIdx >= 0)
        val fnSnippet = apiSrc.substring(fnIdx, (fnIdx + 360).coerceAtMost(apiSrc.length))
        assertTrue("formatEngineFamilyDiagnostic must reference BuildConfig.VERSION_NAME", fnSnippet.contains("BuildConfig.VERSION_NAME"))
        assertFalse("formatEngineFamilyDiagnostic must NOT hardcode v4.0.0", fnSnippet.contains("v4.0.0"))
    }
}
