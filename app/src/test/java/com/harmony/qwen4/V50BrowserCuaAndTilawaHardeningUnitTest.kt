// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.agent.CuaRefusalLoopBreaker
import com.harmony.qwen4.agent.LiveBrowserAction
import com.harmony.qwen4.agent.LiveBrowserActionResult
import com.harmony.qwen4.agent.LiveBrowserCuaController
import com.harmony.qwen4.agent.LiveBrowserCuaMode
import com.harmony.qwen4.agent.LiveBrowserCuaPhase
import com.harmony.qwen4.agent.LiveBrowserElementInfo
import com.harmony.qwen4.agent.LiveBrowserPageDriver
import com.harmony.qwen4.agent.LiveBrowserPageState
import com.harmony.qwen4.agent.LiveBrowserPreActionDecision
import com.harmony.qwen4.agent.LiveBrowserSafetyEvaluator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class V50BrowserCuaAndTilawaHardeningUnitTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(4) {
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile ?: return dir
        }
        return File(System.getProperty("user.dir") ?: ".").absoluteFile
    }

    @Test
    fun safetyEvaluator_blocksDestructiveSearchSubstringAndFormActionBypass() {
        val deleteSavedSearch = LiveBrowserElementInfo(
            found = true,
            index = 1,
            tag = "button",
            label = "Delete saved search",
            isSubmit = true,
        )
        assertEquals(
            LiveBrowserPreActionDecision.REQUIRE_APPROVAL,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.ClickElement(1),
                "https://example.org/searches",
                deleteSavedSearch,
            ).first,
        )

        val confirmAndFindOrder = LiveBrowserElementInfo(
            found = true,
            index = 2,
            tag = "button",
            label = "Confirm & find order",
            isSubmit = false,
        )
        assertEquals(
            LiveBrowserPreActionDecision.REQUIRE_APPROVAL,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.ClickElement(2),
                "https://shop.example.org/orders",
                confirmAndFindOrder,
            ).first,
        )

        val applyFilterPublish = LiveBrowserElementInfo(
            found = true,
            index = 3,
            tag = "button",
            label = "Apply filter & publish",
            isSubmit = true,
        )
        assertEquals(
            LiveBrowserPreActionDecision.REQUIRE_APPROVAL,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.ClickElement(3),
                "https://example.org/posts",
                applyFilterPublish,
            ).first,
        )

        val destructiveActionWithSearchQuery = LiveBrowserElementInfo(
            found = true,
            index = 4,
            tag = "button",
            label = "Continue",
            formAction = "/account/delete?ref=search",
            isSubmit = true,
        )
        assertEquals(
            LiveBrowserPreActionDecision.REQUIRE_APPROVAL,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.ClickElement(4),
                "https://example.org/account",
                destructiveActionWithSearchQuery,
            ).first,
        )

        val nonSearchPostInputWithResolvedSelfAction = LiveBrowserElementInfo(
            found = true,
            index = 5,
            tag = "input",
            inputType = "text",
            nameAttr = "comment",
            label = "Add comment",
            formAction = "https://example.org/post/42",
        )
        assertEquals(
            LiveBrowserPreActionDecision.REQUIRE_APPROVAL,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.InputText(5, "Hello", pressEnter = true),
                "https://example.org/post/42",
                nonSearchPostInputWithResolvedSelfAction,
            ).first,
        )

        val arabicDeleteSearch = LiveBrowserElementInfo(
            found = true,
            index = 6,
            tag = "button",
            label = "حذف سجل البحث",
            isSubmit = true,
        )
        assertEquals(
            LiveBrowserPreActionDecision.REQUIRE_APPROVAL,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.ClickElement(6),
                "https://example.org/ar/history",
                arabicDeleteSearch,
            ).first,
        )
    }

    @Test
    fun safetyEvaluator_allowsGenuineSearchControlsByNameAndLabel() {
        val genuineSearchByNameQ = LiveBrowserElementInfo(
            found = true,
            index = 6,
            tag = "input",
            inputType = "text",
            nameAttr = "q",
            label = "Wikipedia",
            formAction = "https://en.wikipedia.org/w/index.php",
        )
        assertEquals(
            LiveBrowserPreActionDecision.ALLOW,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.InputText(6, "Riyadh", pressEnter = true),
                "https://en.wikipedia.org/",
                genuineSearchByNameQ,
            ).first,
        )

        val arabicSearchInput = LiveBrowserElementInfo(
            found = true,
            index = 7,
            tag = "input",
            inputType = "search",
            nameAttr = "search",
            label = "ابحث في ويكيبيديا",
            formAction = "https://ar.wikipedia.org/w/index.php",
        )
        assertEquals(
            LiveBrowserPreActionDecision.ALLOW,
            LiveBrowserSafetyEvaluator.evaluatePreAction(
                LiveBrowserAction.InputText(7, "الرياض", pressEnter = true),
                "https://ar.wikipedia.org/",
                arabicSearchInput,
            ).first,
        )
    }

    @Test
    fun controller_pauseForTakeOverDuringInspectElementDoesNotClickUntilResume() = runBlocking {
        val inspectEntered = CompletableDeferred<Unit>()
        val inspectRelease = CompletableDeferred<Unit>()
        val driver = GatedFakeDriver(
            onInspect = {
                inspectEntered.complete(Unit)
                inspectRelease.await()
            },
        )
        val turn = AtomicInteger(0)
        val controller = LiveBrowserCuaController(
            scope = this,
            driver = driver,
            completeLlm = { _ ->
                if (turn.getAndIncrement() == 0) {
                    """{"action":{"click_element_by_index":{"index":2}}}"""
                } else {
                    """{"action":{"done":{"text":"Done after resume","success":true}}}"""
                }
            },
            maxSteps = 4,
        )

        controller.startTask("Open https://example.org/page")
        withTimeout(5_000L) { inspectEntered.await() }
        controller.pauseForTakeOver()
        assertEquals(LiveBrowserCuaPhase.USER_TAKEOVER, controller.state.value.phase)

        inspectRelease.complete(Unit)
        delay(120L)
        assertEquals(LiveBrowserCuaPhase.USER_TAKEOVER, controller.state.value.phase)
        assertFalse(
            "Must NEVER execute clickElement after pauseForTakeOver during inspectElement",
            driver.log.contains("clickElement:2"),
        )

        controller.resumeFromTakeOver()
        withTimeout(5_000L) {
            while (controller.state.value.phase != LiveBrowserCuaPhase.COMPLETED) {
                delay(15L)
            }
        }
        assertTrue(controller.state.value.finalSuccess)
        controller.disposeSession()
    }

    @Test
    fun controller_pauseForTakeOverDuringApprovalDoesNotTripLoopBreaker() = runBlocking {
        val driver = GatedFakeDriver()
        val turn = AtomicInteger(0)
        val controller = LiveBrowserCuaController(
            scope = this,
            driver = driver,
            completeLlm = { _ ->
                if (turn.getAndIncrement() < 4) {
                    """{"action":{"click_element_by_index":{"index":8}}}"""
                } else {
                    """{"action":{"done":{"text":"Finished cleanly","success":true}}}"""
                }
            },
            loopBreaker = CuaRefusalLoopBreaker(maxConsecutiveRefusals = 3),
            maxSteps = 8,
        )

        controller.startTask("Check https://shop.example.org/cart")
        repeat(4) {
            withTimeout(5_000L) {
                while (controller.state.value.phase != LiveBrowserCuaPhase.AWAITING_APPROVAL) {
                    delay(15L)
                }
            }
            controller.pauseForTakeOver()
            assertEquals(LiveBrowserCuaPhase.USER_TAKEOVER, controller.state.value.phase)
            delay(50L)
            assertEquals(LiveBrowserCuaPhase.USER_TAKEOVER, controller.state.value.phase)
            controller.resumeFromTakeOver()
        }

        withTimeout(5_000L) {
            while (controller.state.value.phase != LiveBrowserCuaPhase.COMPLETED) {
                delay(15L)
            }
        }
        assertTrue(controller.state.value.finalSuccess)
        assertFalse(driver.log.contains("clickElement:8"))
        controller.disposeSession()
    }

    @Test
    fun controller_pauseForTakeOverDuringGuideStepDoesNotRecordSuccess() = runBlocking {
        val driver = GatedFakeDriver()
        val turn = AtomicInteger(0)
        val controller = LiveBrowserCuaController(
            scope = this,
            driver = driver,
            completeLlm = { _ ->
                if (turn.getAndIncrement() == 0) {
                    """{"next_goal":"Tap link","action":{"click_element_by_index":{"index":2}}}"""
                } else {
                    """{"action":{"done":{"text":"Guide done","success":true}}}"""
                }
            },
            maxSteps = 4,
        )

        controller.startTask("Guide on https://example.org/page", mode = LiveBrowserCuaMode.GUIDE_ONLY)
        withTimeout(5_000L) {
            while (controller.state.value.phase != LiveBrowserCuaPhase.GUIDE_STEP_READY) {
                delay(15L)
            }
        }
        controller.pauseForTakeOver()
        delay(80L)
        assertEquals(LiveBrowserCuaPhase.USER_TAKEOVER, controller.state.value.phase)
        assertTrue(
            "Pausing during GUIDE_STEP_READY must not record guide step as succeeded",
            controller.state.value.stepHistory.none { it.actionName == "guide_click_element_by_index" },
        )
        controller.resumeFromTakeOver()
        withTimeout(5_000L) {
            while (controller.state.value.phase != LiveBrowserCuaPhase.COMPLETED) {
                delay(15L)
            }
        }
        assertTrue(controller.state.value.finalSuccess)
        controller.disposeSession()
    }

    @Test
    fun serviceWorker_hardeningUsesStaticFactoryAndEnforcesPolicy() {
        val root = repoRoot()
        val sheet = File(root, "app/src/main/java/com/harmony/qwen4/ui/LiveBrowserCuaSheet.kt").readText(Charsets.UTF_8)
        assertTrue(sheet.contains("ServiceWorkerController.getInstance()"))
        assertTrue(sheet.contains("allowFileAccess = false"))
        assertTrue(sheet.contains("allowContentAccess = false"))
        assertTrue(sheet.contains("internal fun createServiceWorkerClient(allowedSearxngBaseUrl: String?): ServiceWorkerClient"))
        assertTrue(sheet.contains("setServiceWorkerClient(createServiceWorkerClient(null))"))

        val worker = File(root, "app/src/main/java/com/harmony/qwen4/agent/WebViewCuaWorker.kt").readText(Charsets.UTF_8)
        assertTrue(worker.contains("ServiceWorkerController.getInstance()"))
        assertTrue(worker.contains("internal fun createServiceWorkerClient(envelope: TaskCapabilityEnvelope): ServiceWorkerClient"))
    }

    @Test
    fun pageAgentBridge_usesPrivateFrozenSlotAndDomClobberSafeFormAction() {
        val root = repoRoot()
        val sheet = File(root, "app/src/main/java/com/harmony/qwen4/ui/LiveBrowserCuaSheet.kt").readText(Charsets.UTF_8)
        assertTrue(sheet.contains("Object.defineProperty(window"))
        assertTrue(sheet.contains("Object.freeze(HarmonyPageAgent)"))
        assertTrue(sheet.contains("writable: false, configurable: false, enumerable: false"))
        assertTrue(sheet.contains("if (typeof window[\$quotedSlot] === 'undefined') {\\n\$pageAgentBundleJs\\n"))
        assertFalse(sheet.contains("typeof window.HarmonyPageAgent === 'undefined'"))
        assertFalse(sheet.contains("window.HarmonyPageAgent.invoke("))

        val bundle = File(root, "app/src/main/assets/page_agent_controller.min.js").readText(Charsets.UTF_8)
        assertTrue(bundle.contains("typeof r.form.action==\"string\"?r.form.action:\"\""))
        assertTrue(bundle.contains("window.location&&window.location.href"))
    }

    @Test
    fun voiceTtsAndNavigation_verifiesFullDuplexSyncMutexAndErrorGuards() {
        val root = repoRoot()
        val sheet = File(root, "app/src/main/java/com/harmony/qwen4/ui/LiveBrowserCuaSheet.kt").readText(Charsets.UTF_8)
        assertTrue(sheet.contains("FullDuplexState.TENTATIVE_BARGE_IN"))
        assertTrue(sheet.contains("audioDriverMutex"))
        assertTrue(sheet.contains("OfflineTtsController.hasSpokenText(prepared)"))
        assertTrue(Regex("""onStateChanged = \{ msgId ->\s+if \(msgId == null\)""").containsMatchIn(sheet))
        assertTrue(sheet.contains("mainFrameErrorObserved"))
        assertFalse(sheet.contains("loadedUrl.ifBlank { url }"))
    }

    @Test
    fun tilawaOverlayAndJni_verifiesLifecycleLeaksIsStoppingAndQuickJsSafety() {
        val root = repoRoot()
        val overlay = File(root, "app/src/main/java/com/harmony/qwen4/ui/QuranHifzOverlay.kt").readText(Charsets.UTF_8)
        assertTrue(overlay.contains("val newlyCreated = if (engineRef == null)"))
        assertTrue(overlay.contains("runCatching { newlyCreated.dispose() }"))
        assertTrue(Regex("""isLoadingEngine = false\s+isStopping = false""").findAll(overlay).count() >= 2)

        val jni = File(root, "app/src/main/cpp/tilawa/tilawa_jni.c").readText(Charsets.UTF_8)
        val fbankIdx = jni.indexOf("static JSValue js_fbank(")
        assertTrue("js_fbank must exist", fbankIdx >= 0)
        val fbankBody = jni.substring(fbankIdx, (fbankIdx + 700).coerceAtMost(jni.length))
        val toUintIdx = fbankBody.indexOf("JS_ToUint32")
        val getAbIdx = fbankBody.indexOf("JS_GetArrayBuffer")
        assertTrue("JS_ToUint32 must execute before JS_GetArrayBuffer", toUintIdx in 0 until getAbIdx)
        assertTrue(
            "js_fbank must enforce overflow-safe slice bounds",
            fbankBody.contains("(size_t) byte_off > ab_len || (size_t) byte_len > ab_len - (size_t) byte_off"),
        )
        assertTrue(
            "host_call must check JS_IsArray negative exception return",
            jni.contains("if (is_buf_array < 0) return JS_EXCEPTION;"),
        )
    }

    private class GatedFakeDriver(
        private val onInspect: (suspend () -> Unit)? = null,
    ) : LiveBrowserPageDriver {
        val log = CopyOnWriteArrayList<String>()
        private var currentUrl = "https://example.org/page"

        override suspend fun navigate(url: String): LiveBrowserActionResult {
            log += "navigate:$url"
            currentUrl = url
            return LiveBrowserActionResult(success = true, message = "Loaded $url", navigatedUrl = url)
        }

        override suspend fun getBrowserState(enableMask: Boolean): LiveBrowserPageState =
            LiveBrowserPageState(
                url = currentUrl,
                title = "Example Page",
                content = "[2]<a href=\"/next\">Next</a>\n[8]<button type=\"submit\">Place Order</button>",
                excerpt = "Example page content.",
                elementCount = 2,
            )

        override suspend fun inspectElement(index: Int): LiveBrowserElementInfo {
            onInspect?.invoke()
            return when (index) {
                2 -> LiveBrowserElementInfo(found = true, index = 2, tag = "a", href = "https://example.org/next", label = "Next")
                8 -> LiveBrowserElementInfo(found = true, index = 8, tag = "button", label = "Place Order", isSubmit = true)
                else -> LiveBrowserElementInfo(found = false, index = index, reason = "not_found")
            }
        }

        override suspend fun clickElement(index: Int): LiveBrowserActionResult {
            log += "clickElement:$index"
            return LiveBrowserActionResult(success = true, message = "Clicked $index")
        }

        override suspend fun inputText(index: Int, text: String, pressEnter: Boolean): LiveBrowserActionResult {
            log += "inputText:$index:$text:enter=$pressEnter"
            return LiveBrowserActionResult(success = true, message = "Typed")
        }

        override suspend fun selectOption(index: Int, optionText: String): LiveBrowserActionResult =
            LiveBrowserActionResult(success = true, message = "Selected")

        override suspend fun scroll(down: Boolean, numPages: Double, enableMask: Boolean): LiveBrowserActionResult =
            LiveBrowserActionResult(success = true, message = "Scrolled")

        override suspend fun guidePointElement(index: Int): LiveBrowserActionResult {
            log += "guidePointElement:$index"
            return LiveBrowserActionResult(success = true, message = "Pointed")
        }

        override suspend fun showMask() {
            log += "showMask"
        }

        override suspend fun hideMask() {
            log += "hideMask"
        }

        override suspend fun dispose() {
            log += "dispose"
        }
    }
}
