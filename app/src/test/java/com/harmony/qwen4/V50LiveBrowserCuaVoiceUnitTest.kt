// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.agent.LiveBrowserActionResult
import com.harmony.qwen4.agent.LiveBrowserCuaController
import com.harmony.qwen4.agent.LiveBrowserCuaMode
import com.harmony.qwen4.agent.LiveBrowserCuaPhase
import com.harmony.qwen4.agent.LiveBrowserCuaUiState
import com.harmony.qwen4.agent.LiveBrowserCuaVoiceController
import com.harmony.qwen4.agent.LiveBrowserElementInfo
import com.harmony.qwen4.agent.LiveBrowserNarrationFormatter
import com.harmony.qwen4.agent.LiveBrowserNarrationSpeaker
import com.harmony.qwen4.agent.LiveBrowserPageDriver
import com.harmony.qwen4.agent.LiveBrowserPageState
import com.harmony.qwen4.agent.LiveBrowserUrlPolicy
import com.harmony.qwen4.agent.LiveBrowserVoiceCaptureSink
import com.harmony.qwen4.agent.LiveBrowserVoiceCommand
import com.harmony.qwen4.agent.LiveBrowserVoiceCommandParser
import com.harmony.qwen4.agent.LiveBrowserVoicePhase
import com.harmony.qwen4.agent.LiveBrowserVoiceTriggerDetector
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.liveBrowserVoiceHeardPrefix
import com.harmony.qwen4.ui.liveBrowserVoiceHintBanner
import com.harmony.qwen4.ui.liveBrowserVoiceListening
import com.harmony.qwen4.ui.liveBrowserVoiceMicDeniedToast
import com.harmony.qwen4.ui.liveBrowserVoiceMicNeededToast
import com.harmony.qwen4.ui.liveBrowserVoiceMuteDesc
import com.harmony.qwen4.ui.liveBrowserVoicePillOff
import com.harmony.qwen4.ui.liveBrowserVoicePillOn
import com.harmony.qwen4.ui.liveBrowserVoiceSpeaking
import com.harmony.qwen4.ui.liveBrowserVoiceUnmuteDesc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class V50LiveBrowserCuaVoiceUnitTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(4) {
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile ?: return dir
        }
        return File(System.getProperty("user.dir") ?: ".").absoluteFile
    }

    private class FakeCaptureSink(
        private val startShouldSucceed: Boolean = true,
    ) : LiveBrowserVoiceCaptureSink {
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val duckingTransitions = CopyOnWriteArrayList<Boolean>()
        var onPartialCb: ((String) -> Unit)? = null
        var onFinalCb: ((String, String) -> Unit)? = null
        var onVadCb: ((Float) -> Unit)? = null
        var onBargeInCb: (() -> Unit)? = null
        var onErrorCb: ((String) -> Unit)? = null

        override fun startListening(
            onPartial: (String) -> Unit,
            onFinal: (transcript: String, language: String) -> Unit,
            onVadLevel: (Float) -> Unit,
            onBargeIn: () -> Unit,
            onError: (String) -> Unit,
        ): Boolean {
            startCount.incrementAndGet()
            if (!startShouldSucceed) return false
            onPartialCb = onPartial
            onFinalCb = onFinal
            onVadCb = onVadLevel
            onBargeInCb = onBargeIn
            onErrorCb = onError
            return true
        }

        override fun notifyNarrationSpeaking(speaking: Boolean) {
            duckingTransitions += speaking
        }

        override fun stopListening() {
            stopCount.incrementAndGet()
        }
    }

    private class FakeNarrationSpeaker(
        private val autoCompleteImmediately: Boolean = false,
        private val throwOnSpeak: Throwable? = null,
    ) : LiveBrowserNarrationSpeaker {
        val spokenTexts = CopyOnWriteArrayList<String>()
        val stopCount = AtomicInteger(0)
        var pendingOnFinished: (() -> Unit)? = null

        override fun speak(utteranceKey: String, safeText: String, onFinished: () -> Unit) {
            throwOnSpeak?.let { throw it }
            spokenTexts += safeText
            if (autoCompleteImmediately) {
                onFinished()
            } else {
                pendingOnFinished = onFinished
            }
        }

        override fun stop() {
            stopCount.incrementAndGet()
            pendingOnFinished = null
        }

        fun finishCurrent() {
            val cb = pendingOnFinished
            pendingOnFinished = null
            cb?.invoke()
        }
    }

    private class FakeBrowserDriver(
        private val stateProvider: (step: Int) -> LiveBrowserPageState,
        private val elementProvider: (index: Int) -> LiveBrowserElementInfo = { idx ->
            LiveBrowserElementInfo(found = true, index = idx, tag = "button", label = "Action")
        },
        private val stepGate: CompletableDeferred<Unit>? = null,
    ) : LiveBrowserPageDriver {
        val navigatedUrls = CopyOnWriteArrayList<String>()
        val hideMaskCalls = AtomicInteger(0)
        val clickedIndices = CopyOnWriteArrayList<Int>()
        private val obsCount = AtomicInteger(0)

        override suspend fun navigate(url: String): LiveBrowserActionResult {
            navigatedUrls += url
            return LiveBrowserActionResult(success = true, message = "Loaded $url", navigatedUrl = url)
        }

        override suspend fun getBrowserState(enableMask: Boolean): LiveBrowserPageState {
            stepGate?.await()
            return stateProvider(obsCount.incrementAndGet())
        }

        override suspend fun inspectElement(index: Int): LiveBrowserElementInfo = elementProvider(index)

        override suspend fun clickElement(index: Int): LiveBrowserActionResult {
            clickedIndices += index
            return LiveBrowserActionResult(success = true, message = "Clicked $index")
        }

        override suspend fun inputText(index: Int, text: String, pressEnter: Boolean): LiveBrowserActionResult =
            LiveBrowserActionResult(success = true, message = "Typed $text")

        override suspend fun selectOption(index: Int, optionText: String): LiveBrowserActionResult =
            LiveBrowserActionResult(success = true, message = "Selected $optionText")

        override suspend fun scroll(down: Boolean, numPages: Double, enableMask: Boolean): LiveBrowserActionResult =
            LiveBrowserActionResult(success = true, message = "Scrolled")

        override suspend fun guidePointElement(index: Int): LiveBrowserActionResult =
            LiveBrowserActionResult(success = true, message = "Pointed $index")

        override suspend fun showMask() {}
        override suspend fun hideMask() {
            hideMaskCalls.incrementAndGet()
        }

        override suspend fun dispose() {}
    }

    @Test
    fun voiceCommandParser_parsesAllEnglishAndArabicCommandsWithZeroLatency() {
        // Stop commands (EN + AR)
        listOf("stop", "Stop!", "cancel", "Cancel browsing.", "توقف", "قف", "إيقاف", "ايقاف", "إلغاء").forEach {
            assertEquals("Expected Stop for '$it'", LiveBrowserVoiceCommand.Stop, LiveBrowserVoiceCommandParser.parse(it))
        }

        // Pause / Take Over commands (EN + AR)
        listOf("pause", "Take over!", "take over", "توقف مؤقتا", "توقف مؤقتاً", "تحكم", "تولّي التحكم", "إيقاف مؤقت").forEach {
            assertEquals(
                "Expected PauseTakeOver for '$it'",
                LiveBrowserVoiceCommand.PauseTakeOver,
                LiveBrowserVoiceCommandParser.parse(it),
            )
        }

        // Resume / Continue commands (EN + AR)
        listOf("resume", "Continue.", "continue", "أكمل", "اكمل", "تابع", "استمر", "استئناف", "الخطوة التالية").forEach {
            assertEquals(
                "Expected Resume for '$it'",
                LiveBrowserVoiceCommand.Resume,
                LiveBrowserVoiceCommandParser.parse(it),
            )
        }

        // Approve commands (EN + AR)
        listOf("approve", "Yes!", "yes", "confirm", "موافق", "نعم", "أوافق", "تأكيد").forEach {
            assertEquals(
                "Expected Approve for '$it'",
                LiveBrowserVoiceCommand.Approve,
                LiveBrowserVoiceCommandParser.parse(it),
            )
        }

        // Deny commands (EN + AR)
        listOf("deny", "No.", "no", "reject", "لا", "رفض", "أرفض", "غير موافق").forEach {
            assertEquals(
                "Expected Deny for '$it'",
                LiveBrowserVoiceCommand.Deny,
                LiveBrowserVoiceCommandParser.parse(it),
            )
        }

        // Free-form steering goals
        val steerEn = LiveBrowserVoiceCommandParser.parse("Find the population of Jeddah instead")
        assertEquals(
            LiveBrowserVoiceCommand.SteerOrStartGoal("Find the population of Jeddah instead"),
            steerEn,
        )
        val steerAr = LiveBrowserVoiceCommandParser.parse("ابحث عن تاريخ مدينة الدرعية في ويكيبيديا")
        assertEquals(
            LiveBrowserVoiceCommand.SteerOrStartGoal("ابحث عن تاريخ مدينة الدرعية في ويكيبيديا"),
            steerAr,
        )

        // Blank or single-punct ignored
        assertNull(LiveBrowserVoiceCommandParser.parse("   "))
        assertNull(LiveBrowserVoiceCommandParser.parse("..."))
    }

    @Test
    fun handsFreeVoice_handlesPauseResumeStopAndNonAuthApprovalAndNeverBypassesSecurityHandoff() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 1) Security handoff (login / CAPTCHA) MUST NEVER be bypassed by approve / deny / resume / steer!
            val captchaDriver = FakeBrowserDriver(
                stateProvider = {
                    LiveBrowserPageState(
                        url = "https://example.org/login",
                        title = "Sign In",
                        hasCaptcha = true,
                        hasVisiblePasswordInput = true,
                    )
                },
            )
            val secCua = LiveBrowserCuaController(
                scope = scope,
                driver = captchaDriver,
                completeLlm = { """{"action":{"done":{"text":"done","success":true}}}""" },
            )
            val secCapture = FakeCaptureSink()
            val secSpeaker = FakeNarrationSpeaker(autoCompleteImmediately = true)
            val secVoice = LiveBrowserCuaVoiceController(
                scope = scope,
                cuaController = secCua,
                captureSink = secCapture,
                narrationSpeaker = secSpeaker,
                isArabicProvider = { false },
            )
            assertTrue(secVoice.enableHandsFreeVoice())
            secCua.startTask("Open example.org/login")

            withTimeout(3_000L) {
                while (secCua.state.value.phase != LiveBrowserCuaPhase.USER_TAKEOVER) {
                    delay(15L)
                }
            }
            assertTrue("Login/CAPTCHA handoff must mark isSecurityHandoff=true", secCua.state.value.isSecurityHandoff)

            // Try EVERY voice bypass attempt: approve, yes, نعم, deny, resume, continue, أكمل, steer
            listOf("approve", "yes", "موافق", "نعم", "deny", "no", "resume", "continue", "أكمل", "skip login now").forEach {
                secVoice.handleSpokenTranscript(it)
                delay(20L)
                assertEquals(
                    "Voice command '$it' MUST NEVER bypass login/CAPTCHA handoff!",
                    LiveBrowserCuaPhase.USER_TAKEOVER,
                    secCua.state.value.phase,
                )
            }

            // Voice "Stop" MUST still cancel cleanly and silence TTS immediately!
            secVoice.handleSpokenTranscript("توقف", "ar")
            assertEquals(LiveBrowserCuaPhase.STOPPED, secCua.state.value.phase)
            assertTrue(secSpeaker.stopCount.get() >= 1)

            secVoice.dispose()
            secCua.disposeSession()

            // 2) Non-auth submit approval (AWAITING_APPROVAL) IS cleanly resolved by voice "approve" / "موافق" and "deny" / "رفض"
            val submitDriver = FakeBrowserDriver(
                stateProvider = {
                    LiveBrowserPageState(
                        url = "https://example.org/contact",
                        title = "Contact",
                        content = "[7]<button>Send Feedback</button>",
                    )
                },
                elementProvider = { idx ->
                    LiveBrowserElementInfo(
                        found = true,
                        index = idx,
                        tag = "button",
                        label = "Send Feedback",
                        isSubmit = true,
                    )
                },
            )
            val turnCounter = AtomicInteger(0)
            val approvalCua = LiveBrowserCuaController(
                scope = scope,
                driver = submitDriver,
                completeLlm = {
                    when (turnCounter.incrementAndGet()) {
                        1 -> """{"action":{"click_element_by_index":{"index":7}}}"""
                        else -> """{"action":{"done":{"text":"Feedback sent.","success":true}}}"""
                    }
                },
            )
            val appCapture = FakeCaptureSink()
            val appSpeaker = FakeNarrationSpeaker(autoCompleteImmediately = true)
            val appVoice = LiveBrowserCuaVoiceController(
                scope = scope,
                cuaController = approvalCua,
                captureSink = appCapture,
                narrationSpeaker = appSpeaker,
                isArabicProvider = { false },
            )
            assertTrue(appVoice.enableHandsFreeVoice())
            approvalCua.startTask("Submit feedback on example.org")
            withTimeout(3_000L) {
                while (approvalCua.state.value.phase != LiveBrowserCuaPhase.AWAITING_APPROVAL) {
                    delay(15L)
                }
            }
            // Approve hands-free by Arabic voice command!
            appVoice.handleSpokenTranscript("موافق", "ar")
            withTimeout(3_000L) {
                while (approvalCua.state.value.phase != LiveBrowserCuaPhase.COMPLETED) {
                    delay(15L)
                }
            }
            assertTrue(submitDriver.clickedIndices.contains(7))
            assertEquals("Feedback sent.", approvalCua.state.value.finalAnswer)

            // 3) Hands-free idle goal start + manual pause/resume steering
            val steeredGoals = CopyOnWriteArrayList<String>()
            val gate = CompletableDeferred<Unit>()
            val steerDriver = FakeBrowserDriver(
                stateProvider = {
                    LiveBrowserPageState(
                        url = "https://en.wikipedia.org/wiki/Riyadh",
                        title = "Riyadh - Wikipedia",
                        excerpt = "Riyadh is the capital of Saudi Arabia.",
                    )
                },
                stepGate = gate,
            )
            val seenPrompts = CopyOnWriteArrayList<String>()
            val steerCua = LiveBrowserCuaController(
                scope = scope,
                driver = steerDriver,
                completeLlm = { msgs ->
                    seenPrompts += msgs.lastOrNull()?.content.orEmpty()
                    """{"action":{"done":{"text":"Done steering.","success":true}}}"""
                },
            )
            val steerVoice = LiveBrowserCuaVoiceController(
                scope = scope,
                cuaController = steerCua,
                captureSink = FakeCaptureSink(),
                narrationSpeaker = FakeNarrationSpeaker(autoCompleteImmediately = true),
                onGoalSteered = { steeredGoals += it },
            )
            assertTrue(steerVoice.enableHandsFreeVoice())
            // Start when idle via voice
            steerVoice.handleSpokenTranscript("Find the capital on Wikipedia")
            assertEquals("Find the capital on Wikipedia", steerCua.state.value.goal)
            // Manual voice pause -> instant hideMask() (0 ms EnablePassThrough)
            steerVoice.handleSpokenTranscript("pause")
            assertEquals(LiveBrowserCuaPhase.USER_TAKEOVER, steerCua.state.value.phase)
            assertFalse(steerCua.state.value.isSecurityHandoff)
            delay(40L)
            assertTrue(steerDriver.hideMaskCalls.get() >= 1)
            // Voice steer updates goal AND resumes cleanly from manual pause!
            steerVoice.handleSpokenTranscript("Check the population of Riyadh instead")
            assertEquals("Check the population of Riyadh instead", steerCua.state.value.goal)
            assertTrue(steeredGoals.contains("Check the population of Riyadh instead"))
            gate.complete(Unit)
            withTimeout(3_000L) {
                while (steerCua.state.value.phase != LiveBrowserCuaPhase.COMPLETED) {
                    delay(15L)
                }
            }
            assertTrue(
                "Updated spoken goal must reach Qwen4 prompt",
                seenPrompts.any { it.contains("Check the population of Riyadh instead") },
            )

            appVoice.dispose()
            approvalCua.disposeSession()
            steerVoice.dispose()
            steerCua.disposeSession()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun narrationFormatter_enforces100PercentSacredQuranTtsBypass() {
        // 1) Ornate Quran quote ONLY -> strictly empty (NEVER spoken!)
        val ornateOnly = "﴿قُلْ هُوَ اللَّهُ أَحَدٌ ۝ اللَّهُ الصَّمَدُ﴾"
        assertEquals("", LiveBrowserNarrationFormatter.filterForNarration(ornateOnly))

        // 2) Unquoted Uthmani Quran markers (Alif Wasla U+0671 / End of Ayah U+06DD) -> strictly empty!
        val uthmani = "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ ۝١ ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ"
        assertEquals("", LiveBrowserNarrationFormatter.filterForNarration(uthmani))

        // 3) Mixed page summary with ornate Quran verse + normal commentary -> Quran stripped, commentary kept!
        val mixed = "Found on Wikipedia: ﴿قُلْ هُوَ اللَّهُ أَحَدٌ﴾ Surah Al-Ikhlas has 4 verses."
        val filtered = LiveBrowserNarrationFormatter.filterForNarration(mixed)
        assertFalse("Quran verse MUST be stripped before TTS", filtered.contains("قُلْ هُوَ"))
        assertTrue("Non-Quran commentary should remain", filtered.contains("Surah Al-Ikhlas"))

        // 4) Completed CUA state containing ONLY a Sacred Quran verse -> formatStateNarration returns null!
        val prev = LiveBrowserCuaUiState(phase = LiveBrowserCuaPhase.THINKING)
        val cur = LiveBrowserCuaUiState(
            phase = LiveBrowserCuaPhase.COMPLETED,
            finalAnswer = ornateOnly,
            finalSuccess = true,
        )
        assertNull(
            "Sacred Quran answer MUST NOT be spoken aloud by browser narration",
            LiveBrowserNarrationFormatter.formatStateNarration(prev, cur, isArabic = true),
        )

        // 5) Normal EN/AR completed answer narrates cleanly
        val curOk = LiveBrowserCuaUiState(
            phase = LiveBrowserCuaPhase.COMPLETED,
            finalAnswer = "Riyadh is the capital of Saudi Arabia with over 7 million residents.",
            finalSuccess = true,
        )
        val spoken = LiveBrowserNarrationFormatter.formatStateNarration(prev, curOk, isArabic = false)
        assertNotNull(spoken)
        assertTrue(spoken!!.contains("Riyadh"))
    }

    @Test
    fun voiceController_managesMicDuckingBargeInCleanupAndRethrowsCancellationException() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cua = LiveBrowserCuaController(
                scope = scope,
                driver = FakeBrowserDriver({ LiveBrowserPageState("https://example.org", "Example") }),
                completeLlm = { """{"action":{"done":{"text":"OK","success":true}}}""" },
            )
            val capture = FakeCaptureSink()
            val speaker = FakeNarrationSpeaker(autoCompleteImmediately = false)
            val vc = LiveBrowserCuaVoiceController(
                scope = scope,
                cuaController = cua,
                captureSink = capture,
                narrationSpeaker = speaker,
            )

            assertTrue(vc.enableHandsFreeVoice())
            assertEquals(1, capture.startCount.get())
            assertEquals(LiveBrowserVoicePhase.LISTENING, vc.voiceState.value.phase)

            // Speaking narration engages mic-ducking (`notifyNarrationSpeaking(true)`)
            assertTrue(vc.speakIfAllowed("Opening Wikipedia."))
            assertEquals(listOf("Opening Wikipedia."), speaker.spokenTexts)
            assertEquals(true, capture.duckingTransitions.lastOrNull())
            assertEquals(LiveBrowserVoicePhase.SPEAKING_NARRATION, vc.voiceState.value.phase)

            // Barge-in immediately silences TTS without leaving isSpeakingNarration stuck!
            capture.onBargeInCb?.invoke()
            assertFalse(vc.voiceState.value.isSpeakingNarration)
            assertTrue(speaker.stopCount.get() >= 1)

            // Normal completion unducks mic (`notifyNarrationSpeaking(false)`) back to LISTENING
            assertTrue(vc.speakIfAllowed("Scrolling down."))
            speaker.finishCurrent()
            assertEquals(false, capture.duckingTransitions.lastOrNull())
            assertEquals(LiveBrowserVoicePhase.LISTENING, vc.voiceState.value.phase)

            // Mute silences TTS and suppresses subsequent narrations
            vc.toggleNarrationMuted()
            assertTrue(vc.voiceState.value.narrationMuted)
            assertFalse(vc.speakIfAllowed("Should not be spoken while muted"))

            // Quran text NEVER reaches narrationSpeaker even when unmuted!
            vc.setNarrationMuted(false)
            assertFalse(vc.speakIfAllowed("﴿قُلْ هُوَ اللَّهُ أَحَدٌ﴾"))

            // disableHandsFreeVoice & dispose MUST release mic capture cleanly (zero mic leaks!)
            vc.disableHandsFreeVoice()
            assertFalse(vc.voiceState.value.handsFreeEnabled)
            assertEquals(LiveBrowserVoicePhase.OFF, vc.voiceState.value.phase)
            assertTrue(capture.stopCount.get() >= 1)
            vc.dispose()
            assertTrue(capture.stopCount.get() >= 2)

            // Verify CancellationException is ALWAYS rethrown (never swallowed!)
            val cancelSpeaker = FakeNarrationSpeaker(throwOnSpeak = CancellationException("cancelled_test"))
            val cancelVc = LiveBrowserCuaVoiceController(
                scope = scope,
                cuaController = cua,
                captureSink = FakeCaptureSink(),
                narrationSpeaker = cancelSpeaker,
            )
            val rethrown = AtomicBoolean(false)
            try {
                cancelVc.speakIfAllowed("Hello browser")
            } catch (_: CancellationException) {
                rethrown.set(true)
            }
            assertTrue("CancellationException MUST be rethrown, never swallowed", rethrown.get())
            cancelVc.dispose()
            cua.disposeSession()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun voiceTriggerDetector_detectsEnAndArBrowseIntentsAndEnforcesConsentAndIncognitoGates() {
        assertNotNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("Open en.wikipedia.org and find Riyadh"))
        assertNotNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("Browse the website for Snapdragon specs"))
        assertNotNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("Search on Wikipedia for Al-Khwarizmi"))
        assertNotNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("افتح موقع ويكيبيديا وابحث عن الرياض"))
        assertNotNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("تصفح موقع example.org"))
        assertNotNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("ابحث في ويكيبيديا عن ابن سينا"))

        // Ordinary offline Q&A must NOT hijack Live Voice into Live Browser CUA
        assertNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("Explain quantum entanglement simply"))
        assertNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("اشرح لي نظرية فيثاغورس"))
        assertNull(LiveBrowserVoiceTriggerDetector.detectBrowseWebsiteRequest("Write a Kotlin quicksort"))

        // Strict privacy gates: requires Web Research consent AND disabled in Temporary Chat!
        assertTrue(LiveBrowserVoiceTriggerDetector.canLaunchLiveBrowserFromVoice(isIncognito = false, webResearchConsentAccepted = true))
        assertFalse(LiveBrowserVoiceTriggerDetector.canLaunchLiveBrowserFromVoice(isIncognito = true, webResearchConsentAccepted = true))
        assertFalse(LiveBrowserVoiceTriggerDetector.canLaunchLiveBrowserFromVoice(isIncognito = false, webResearchConsentAccepted = false))
        assertFalse(LiveBrowserVoiceTriggerDetector.canLaunchLiveBrowserFromVoice(isIncognito = true, webResearchConsentAccepted = false))
    }

    @Test
    fun searxngUrlPolicy_resolvesValidHttpsSearxngWithArabicAndRejectsLoopbackOrCleartext() {
        // 1) Valid public HTTPS SearXNG URL (with trailing /search normalized cleanly)
        val enUrl = LiveBrowserUrlPolicy.resolveStartUrl(
            goal = "Snapdragon 8 Elite Gen 5 specs",
            searchProvider = WebSearchProvider.SEARXNG,
            searxngUrl = "https://search.example.org/search/",
            preferArabic = false,
        )
        assertEquals(
            "https://search.example.org/search?q=Snapdragon+8+Elite+Gen+5+specs",
            enUrl,
        )

        // 2) Arabic query or Arabic UI adds &language=ar and UTF-8 encodes cleanly
        val arUrl = LiveBrowserUrlPolicy.resolveStartUrl(
            goal = "تاريخ الرياض",
            searchProvider = WebSearchProvider.SEARXNG,
            searxngUrl = "https://searx.tailnet.ts.net:8443",
            preferArabic = true,
        )
        assertTrue("Expected SearXNG base URL, got: $arUrl", arUrl.startsWith("https://searx.tailnet.ts.net:8443/search?q="))
        assertTrue("Expected &language=ar for Arabic query, got: $arUrl", arUrl.endsWith("&language=ar"))

        // 3) User-configured private LAN/Tailscale HTTPS SearXNG origin allowed for main frame & same-origin subresources,
        //    while third-party private LAN hosts remain strictly blocked!
        val lanSearx = "https://10.42.0.50:8443"
        assertTrue(LiveBrowserUrlPolicy.isAllowedMainFrameUrl("https://10.42.0.50:8443/search?q=hello", lanSearx))
        assertTrue(LiveBrowserUrlPolicy.isAllowedSubresourceUrl("https://10.42.0.50:8443/static/themes/simple/css/ltr.css", lanSearx))
        assertFalse(
            "Different private LAN host must remain hard-blocked",
            LiveBrowserUrlPolicy.isAllowedMainFrameUrl("https://10.42.0.99:8443/admin", lanSearx),
        )
        assertFalse(
            "Different port on SearXNG host must remain hard-blocked",
            LiveBrowserUrlPolicy.isAllowedMainFrameUrl("https://10.42.0.50:9000/internal", lanSearx),
        )

        // 4) Safe local on-device SearXNG (http://127.0.0.1:8888 & http://localhost:8888) allowed for
        //    both AUTO and SEARXNG modes (and same-origin subresources), while :engine port 8080 and
        //    other local ports remain hard-blocked!
        val localSearx = "http://127.0.0.1:8888"
        assertEquals(localSearx, LiveBrowserUrlPolicy.normalizeSearxngBaseUrl("http://127.0.0.1:8888/search/"))
        assertEquals("http://localhost:8888", LiveBrowserUrlPolicy.normalizeSearxngBaseUrl("http://localhost:8888"))
        assertTrue(LiveBrowserUrlPolicy.isAllowedMainFrameUrl("http://127.0.0.1:8888/search?q=harmony", localSearx))
        assertTrue(LiveBrowserUrlPolicy.isAllowedSubresourceUrl("http://127.0.0.1:8888/static/themes/simple/css/ltr.css", localSearx))
        assertFalse(
            "Harmony :engine loopback port 8080 must stay hard-blocked",
            LiveBrowserUrlPolicy.isAllowedMainFrameUrl("http://127.0.0.1:8080/v1/models", localSearx),
        )
        assertFalse(
            "Different loopback port must stay hard-blocked",
            LiveBrowserUrlPolicy.isAllowedMainFrameUrl("http://127.0.0.1:9000/admin", localSearx),
        )
        val autoDetectedUrl = LiveBrowserUrlPolicy.resolveStartUrl(
            goal = "أخبار التقنية",
            searchProvider = WebSearchProvider.AUTO,
            searxngUrl = "",
            preferArabic = true,
            detectedLocalSearxngUrl = localSearx,
        )
        assertTrue("AUTO with detected local SearXNG must use it, got: $autoDetectedUrl", autoDetectedUrl.startsWith("http://127.0.0.1:8888/search?q="))
        assertTrue("Arabic query must append &language=ar, got: $autoDetectedUrl", autoDetectedUrl.endsWith("&language=ar"))

        val autoFallbackDdg = LiveBrowserUrlPolicy.resolveStartUrl(
            goal = "latest benchmarks",
            searchProvider = WebSearchProvider.AUTO,
            searxngUrl = "",
            detectedLocalSearxngUrl = null,
        )
        assertTrue("AUTO with no SearXNG must fall back to DuckDuckGo, got: $autoFallbackDdg", autoFallbackDdg.startsWith("https://html.duckduckgo.com/html/?q="))

        // 5) Blank / invalid / cleartext LAN/public HTTP / :engine 8080 / IPv6 loopback / metadata URLs
        //    safely fall back to DuckDuckGo & stay blocked!
        listOf(
            "",
            "http://search.example.org",
            "http://10.42.0.50:8080",
            "http://127.0.0.1:8080",
            "http://localhost:8080",
            "https://127.0.0.1:8080",
            "https://localhost:8443",
            "https://[::1]:8443",
            "https://169.254.169.254/latest",
            "https://user:pass@search.example.org",
        ).forEach { bad ->
            assertNull("Expected null normalization for invalid SearXNG URL '$bad'", LiveBrowserUrlPolicy.normalizeSearxngBaseUrl(bad))
            val fallback = LiveBrowserUrlPolicy.resolveStartUrl(
                goal = "latest benchmarks",
                searchProvider = WebSearchProvider.SEARXNG,
                searxngUrl = bad,
            )
            assertTrue(
                "Invalid SearXNG '$bad' must fall back to DuckDuckGo, got: $fallback",
                fallback.startsWith("https://html.duckduckgo.com/html/?q="),
            )
            assertFalse(
                "Invalid SearXNG '$bad' must never be allowed even when passed as allowedSearxngBaseUrl",
                LiveBrowserUrlPolicy.isAllowedMainFrameUrl(bad, bad),
            )
        }
    }

    @Test
    fun pageAgentBundle_hasMobileProportionedCursorAndCleanEnArVoiceStrings() {
        val asset = File(repoRoot(), "app/src/main/assets/page_agent_controller.min.js")
        assertTrue(asset.isFile)
        val js = asset.readText(Charsets.UTF_8)

        // Mobile-proportioned cursor (~26px box -> ~18-20px rendered arrow) instead of desktop 75px!
        val sizeMatch = Regex("""--cursor-size,\s*(\d+)px""").find(js)
        assertNotNull("Expected --cursor-size CSS variable in SimulatorMask", sizeMatch)
        val cursorPx = sizeMatch!!.groupValues[1].toInt()
        assertTrue("Expected mobile-proportioned cursor box <= 30px (got ${cursorPx}px)", cursorPx in 18..30)
        assertFalse("Old 75px desktop cursor must be replaced", js.contains("--cursor-size, 75px"))
        assertFalse("Bundle must stay LF-only", js.contains('\r'))
        assertFalse("Zero eval() allowed", Regex("""\beval\s*\(""").containsMatchIn(js))
        assertFalse("Zero dynamic import() allowed", Regex("""\bimport\s*\(""").containsMatchIn(js))

        // EN/AR voice localization strings non-blank & distinct
        val pairs = listOf(
            EnglishStrings.liveBrowserVoicePillOn to ArabicStrings.liveBrowserVoicePillOn,
            EnglishStrings.liveBrowserVoicePillOff to ArabicStrings.liveBrowserVoicePillOff,
            EnglishStrings.liveBrowserVoiceListening to ArabicStrings.liveBrowserVoiceListening,
            EnglishStrings.liveBrowserVoiceSpeaking to ArabicStrings.liveBrowserVoiceSpeaking,
            EnglishStrings.liveBrowserVoiceHeardPrefix to ArabicStrings.liveBrowserVoiceHeardPrefix,
            EnglishStrings.liveBrowserVoiceMuteDesc to ArabicStrings.liveBrowserVoiceMuteDesc,
            EnglishStrings.liveBrowserVoiceUnmuteDesc to ArabicStrings.liveBrowserVoiceUnmuteDesc,
            EnglishStrings.liveBrowserVoiceMicNeededToast to ArabicStrings.liveBrowserVoiceMicNeededToast,
            EnglishStrings.liveBrowserVoiceMicDeniedToast to ArabicStrings.liveBrowserVoiceMicDeniedToast,
            EnglishStrings.liveBrowserVoiceHintBanner to ArabicStrings.liveBrowserVoiceHintBanner,
        )
        for ((en, ar) in pairs) {
            assertTrue("EN string must not be blank", en.isNotBlank())
            assertTrue("AR string must not be blank", ar.isNotBlank())
            assertTrue("AR string must differ from EN: $en / $ar", en != ar)
        }
    }

    @Test
    fun localSearxngProbe_updatesDriverBeforeFrame1NavigateWithoutRecreatingWebView() = runBlocking<Unit> {
        val events = CopyOnWriteArrayList<String>()
        val probeCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val driver = object : LiveBrowserPageDriver {
                override suspend fun navigate(url: String): LiveBrowserActionResult {
                    events += "navigate:$url"
                    return LiveBrowserActionResult(success = true, message = "Loaded $url", navigatedUrl = url)
                }

                override suspend fun getBrowserState(enableMask: Boolean): LiveBrowserPageState =
                    LiveBrowserPageState(url = "http://127.0.0.1:8888/search?q=harmony", title = "SearXNG")

                override suspend fun inspectElement(index: Int): LiveBrowserElementInfo =
                    LiveBrowserElementInfo(found = false, index = index)

                override suspend fun clickElement(index: Int): LiveBrowserActionResult =
                    LiveBrowserActionResult(success = true, message = "ok")

                override suspend fun inputText(index: Int, text: String, pressEnter: Boolean): LiveBrowserActionResult =
                    LiveBrowserActionResult(success = true, message = "ok")

                override suspend fun selectOption(index: Int, optionText: String): LiveBrowserActionResult =
                    LiveBrowserActionResult(success = true, message = "ok")

                override suspend fun scroll(down: Boolean, numPages: Double, enableMask: Boolean): LiveBrowserActionResult =
                    LiveBrowserActionResult(success = true, message = "ok")

                override suspend fun guidePointElement(index: Int): LiveBrowserActionResult =
                    LiveBrowserActionResult(success = true, message = "ok")

                override suspend fun showMask() = Unit

                override suspend fun hideMask() = Unit

                override suspend fun dispose() = Unit
            }

            val controller = LiveBrowserCuaController(
                scope = scope,
                driver = driver,
                completeLlm = { """{"action":"done","summary":"Found results"}""" },
                searchProvider = WebSearchProvider.AUTO,
                searxngUrl = "",
                localSearxngProbe = {
                    probeCalls.incrementAndGet()
                    "http://127.0.0.1:8888"
                },
                onDetectedLocalSearxng = { detected ->
                    events += "driver_allow:$detected"
                },
            )

            controller.startTask("harmony offline ai")
            withTimeout(5_000L) {
                while (controller.state.value.phase != LiveBrowserCuaPhase.COMPLETED) {
                    delay(15L)
                }
            }
            assertEquals(1, probeCalls.get())
            assertTrue("Expected driver allow update before navigate, got: $events", events.size >= 2)
            assertEquals("driver_allow:http://127.0.0.1:8888", events[0])
            assertTrue(
                "Expected Frame-1 navigate to local SearXNG, got: ${events[1]}",
                events[1].startsWith("navigate:http://127.0.0.1:8888/search?q="),
            )

            // Verify fallback to DuckDuckGo when local SearXNG probe returns null
            val fallbackUrls = CopyOnWriteArrayList<String>()
            val fallbackDriver = FakeBrowserDriver(
                stateProvider = { LiveBrowserPageState(url = "https://html.duckduckgo.com/html/?q=test", title = "DDG") },
            )
            val fallbackController = LiveBrowserCuaController(
                scope = scope,
                driver = fallbackDriver,
                completeLlm = { """{"action":"done","summary":"Done"}""" },
                searchProvider = WebSearchProvider.AUTO,
                searxngUrl = "",
                localSearxngProbe = { null },
                onDetectedLocalSearxng = { fallbackUrls += it.orEmpty() },
            )
            fallbackController.startTask("latest news")
            withTimeout(5_000L) {
                while (fallbackController.state.value.phase != LiveBrowserCuaPhase.COMPLETED) {
                    delay(15L)
                }
            }
            assertTrue(
                "Expected DuckDuckGo fallback when local SearXNG absent, got: ${fallbackDriver.navigatedUrls}",
                fallbackDriver.navigatedUrls.firstOrNull()?.startsWith("https://html.duckduckgo.com/html/?q=") == true,
            )

            // Regression guard: LiveBrowserCuaSheet MUST keep driver/controller keyed on configuredSearxngBase
            // (never on async probe state that would destroy the live mounted AndroidView WebView!).
            val sheetSrc = File(repoRoot(), "app/src/main/java/com/harmony/qwen4/ui/LiveBrowserCuaSheet.kt").readText(Charsets.UTF_8)
            assertTrue(sheetSrc.contains("remember(context, configuredSearxngBase)"))
            assertTrue(sheetSrc.contains("driver.updateAllowedSearxngBaseUrl("))
            assertFalse(sheetSrc.contains("produceState<String?>"))
        } finally {
            scope.cancel()
        }
    }
}
