// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import com.harmony.qwen4.data.ArabicTextNormalizer
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.WebResearchEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-latency local EN + AR voice commands intercepted BEFORE invoking `Qwen4`.
 */
sealed class LiveBrowserVoiceCommand {
    data object Stop : LiveBrowserVoiceCommand()
    data object PauseTakeOver : LiveBrowserVoiceCommand()
    data object Resume : LiveBrowserVoiceCommand()
    data object Approve : LiveBrowserVoiceCommand()
    data object Deny : LiveBrowserVoiceCommand()
    data class SteerOrStartGoal(val spokenGoal: String) : LiveBrowserVoiceCommand()
}

/**
 * Pure JVM-testable bilingual EN + AR voice command parser for hands-free Live Browser CUA.
 *
 * Intercepts control commands locally with zero LLM latency:
 * - `stop` / `cancel` / `توقف` / `قف` / `إيقاف` -> [LiveBrowserVoiceCommand.Stop]
 * - `pause` / `take over` / `توقف مؤقتا` / `تحكم` -> [LiveBrowserVoiceCommand.PauseTakeOver]
 * - `resume` / `continue` / `أكمل` / `تابع` / `استمر` -> [LiveBrowserVoiceCommand.Resume]
 * - `approve` / `yes` / `موافق` / `نعم` -> [LiveBrowserVoiceCommand.Approve]
 * - `deny` / `no` / `لا` / `رفض` -> [LiveBrowserVoiceCommand.Deny]
 * - Any other spoken sentence -> [LiveBrowserVoiceCommand.SteerOrStartGoal]
 */
object LiveBrowserVoiceCommandParser {

    private val STRIP_EDGE_PUNCT_RE = Regex("""^[\s.,!?;:'"«»()\[\]{}،؛؟…\-–—]+|[\s.,!?;:'"«»()\[\]{}،؛؟…\-–—]+$""")
    private val MULTI_SPACE_RE = Regex("""\s+""")

    private val EN_STOP_PHRASES = setOf(
        "stop", "cancel", "abort", "halt", "quit", "stop now", "cancel now",
        "stop browsing", "cancel browsing", "stop agent", "close browser", "stop please",
    )

    private val AR_STOP_PHRASES = setOf(
        "توقف", "قف", "ايقاف", "الغ", "الغا", "الغاء", "اوقف", "اوقف التصفح",
        "توقف الان", "ايقاف الوكيل", "اغلق المتصفح", "الغي",
    )

    private val EN_PAUSE_PHRASES = setOf(
        "pause", "take over", "takeover", "hold on", "wait", "pause browsing",
        "let me take over", "my turn", "pause please", "i will take over", "i'll take over",
    )

    private val AR_PAUSE_PHRASES = setOf(
        "توقف موقتا", "ايقاف موقت", "توقف موقت", "تحكم", "تول التحكم", "تولي التحكم",
        "تولي القيادة", "دوري", "انتظر", "مهلا", "دعني اتحكم", "خليني اتحكم",
    )

    private val EN_RESUME_PHRASES = setOf(
        "resume", "continue", "go on", "keep going", "carry on",
        "resume browsing", "continue browsing", "next", "next step",
        "done", "i am done", "i'm done", "ready",
    )

    private val AR_RESUME_PHRASES = setOf(
        "اكمل", "تابع", "استمر", "استيناف", "استانف", "كمل",
        "الخطوه التاليه", "الخطوة التالية", "انتهيت", "خلصت", "متابعه", "واصل",
    )

    private val EN_APPROVE_PHRASES = setOf(
        "approve", "yes", "confirm", "allow", "go ahead", "ok", "okay", "accept",
        "yes approve", "yes confirm", "approve it", "yes please",
    )

    private val AR_APPROVE_PHRASES = setOf(
        "موافق", "نعم", "اوافق", "تاكيد", "موافقه", "تمام", "حسنا", "ايوه", "ايه", "اكيد",
    )

    private val EN_DENY_PHRASES = setOf(
        "deny", "no", "reject", "decline", "don't", "do not", "nope", "no thanks", "deny it",
    )

    private val AR_DENY_PHRASES = setOf(
        "لا", "رفض", "ارفض", "غير موافق", "كلا", "لا توافق", "مرفوض",
    )

    fun parse(rawTranscript: String): LiveBrowserVoiceCommand? {
        val trimmed = rawTranscript.trim()
        if (trimmed.isEmpty()) return null
        val cleaned = STRIP_EDGE_PUNCT_RE.replace(trimmed, "")
            .replace(MULTI_SPACE_RE, " ")
            .trim()
        if (cleaned.isEmpty()) return null

        val lowerEn = cleaned.lowercase(Locale.ROOT)
        if (lowerEn in EN_STOP_PHRASES) return LiveBrowserVoiceCommand.Stop
        if (lowerEn in EN_PAUSE_PHRASES) return LiveBrowserVoiceCommand.PauseTakeOver
        if (lowerEn in EN_RESUME_PHRASES) return LiveBrowserVoiceCommand.Resume
        if (lowerEn in EN_APPROVE_PHRASES) return LiveBrowserVoiceCommand.Approve
        if (lowerEn in EN_DENY_PHRASES) return LiveBrowserVoiceCommand.Deny

        val foldedAr = foldArabicCommand(cleaned)
        if (foldedAr.isNotEmpty()) {
            if (foldedAr in AR_STOP_PHRASES) return LiveBrowserVoiceCommand.Stop
            if (foldedAr in AR_PAUSE_PHRASES) return LiveBrowserVoiceCommand.PauseTakeOver
            if (foldedAr in AR_RESUME_PHRASES) return LiveBrowserVoiceCommand.Resume
            if (foldedAr in AR_APPROVE_PHRASES) return LiveBrowserVoiceCommand.Approve
            if (foldedAr in AR_DENY_PHRASES) return LiveBrowserVoiceCommand.Deny
        }

        // Require at least 2 meaningful letters/digits to steer or start a browsing goal.
        val alnumCount = cleaned.count { it.isLetterOrDigit() }
        if (alnumCount < 2) return null
        return LiveBrowserVoiceCommand.SteerOrStartGoal(cleaned)
    }

    internal fun foldArabicCommand(text: String): String {
        val base = ArabicTextNormalizer.normalize(text)
            .replace('\u0624', '\u0648') // ؤ -> و (e.g., مؤقتاً -> موقتا)
            .replace('\u0626', '\u064A') // ئ -> ي (e.g., استئناف -> استيناف)
            .replace('\u0649', '\u064A') // ى -> ي
            .replace('\u0629', '\u0647') // ة -> ه
            .replace("\u0621", "")       // ء (e.g., إلغاء -> الغا)
            .replace(MULTI_SPACE_RE, " ")
            .trim()
        return STRIP_EDGE_PUNCT_RE.replace(base, "").trim()
    }
}

/**
 * Pure JVM-testable hands-free Live Voice -> Live Browser CUA intent detector and privacy gate.
 *
 * Triggers ONLY when the user explicitly asks to open/browse a website or search a site visually,
 * and strictly enforces Web Research consent + zero-launch in Temporary (Incognito) Chat.
 */
object LiveBrowserVoiceTriggerDetector {

    private val EN_EXPLICIT_BROWSE_RE = Regex(
        """(?i)\b(?:browse(?:\s+to|\s+the\s+web|\s+website)?|open\s+(?:the\s+)?(?:live\s+)?(?:web\s+)?(?:browser|website|site|webpage|page|wikipedia)|use\s+(?:the\s+)?live\s+browser|go\s+to\s+(?:website|site|wikipedia)|visit\s+(?:website|site|wikipedia)|search\s+(?:on\s+)?wikipedia)\b""",
    )

    private val EN_DOMAIN_WITH_VERB_RE = Regex(
        """(?i)\b(?:open|browse|visit|go\s+to|check|load|search|look\s+up|navigate\s+to)\b""",
    )

    private val AR_EXPLICIT_BROWSE_RE = Regex(
        """(?:تصفح\s+(?:موقع|الويب|الانترنت|الإنترنت|صفحة|ويكيبيديا)|افتح\s+(?:موقع|المتصفح|متصفح|ويكيبيديا|صفحة)|ادخل\s+(?:على\s+)?موقع|ابحث\s+في\s+ويكيبيديا|استخدم\s+متصفح\s+الوكيل|روح\s+على\s+موقع)""",
    )

    private val AR_DOMAIN_WITH_VERB_RE = Regex(
        """(?:افتح|تصفح|ادخل|زور|اذهب|ابحث)""",
    )

    fun canLaunchLiveBrowserFromVoice(
        isIncognito: Boolean,
        webResearchConsentAccepted: Boolean,
    ): Boolean = !isIncognito && webResearchConsentAccepted

    /**
     * Returns the cleaned browsing goal if [transcript] explicitly asks Harmony to browse a
     * website visually, or `null` for ordinary conversational Live Voice questions.
     */
    fun detectBrowseWebsiteRequest(transcript: String): String? {
        val clean = transcript.trim()
        if (clean.length < 4) return null

        val explicitUrl = LiveBrowserUrlPolicy.extractExplicitTargetUrl(clean)
        if (explicitUrl != null) {
            if (EN_DOMAIN_WITH_VERB_RE.containsMatchIn(clean) ||
                AR_DOMAIN_WITH_VERB_RE.containsMatchIn(clean) ||
                clean.startsWith("https://", ignoreCase = true)
            ) {
                return clean
            }
        }

        if (EN_EXPLICIT_BROWSE_RE.containsMatchIn(clean) ||
            AR_EXPLICIT_BROWSE_RE.containsMatchIn(clean)
        ) {
            return clean
        }

        return null
    }
}

/**
 * Pure JVM-testable concise EN + AR spoken step narration formatter with **100% Mandatory Sacred
 * Quran TTS Bypass** via [OfflineTtsController.filterSacredQuranForSpeech].
 */
object LiveBrowserNarrationFormatter {

    const val MAX_FINAL_ANSWER_SPOKEN_CHARS: Int = 480

    /**
     * Enforces 100% Sacred Quran TTS bypass and strips markdown/URL noise before ANY text can
     * reach `OfflineTtsController`. Returns `""` if the text contains only Sacred Quran verses or
     * has no speakable prose left.
     */
    fun filterForNarration(rawText: String): String {
        if (rawText.isBlank()) return ""
        val quranSafe = OfflineTtsController.filterSacredQuranForSpeech(rawText)
        if (quranSafe.isBlank()) return ""
        val cleaned = OfflineTtsController.stripMarkdownForSpeech(quranSafe)
        if (cleaned.isBlank() || !OfflineTtsController.hasSpokenText(cleaned)) return ""
        // Double-check after markdown stripping so no sacred marker survives formatting transforms.
        return OfflineTtsController.filterSacredQuranForSpeech(cleaned).trim()
    }

    /**
     * Produces a concise bilingual spoken announcement for a meaningful [LiveBrowserCuaUiState]
     * transition, or `null` when the transition should stay silent (e.g. duplicate or intermediate
     * DOM observation).
     */
    fun formatStateNarration(
        prev: LiveBrowserCuaUiState?,
        cur: LiveBrowserCuaUiState,
        isArabic: Boolean,
    ): String? {
        val rawCandidate: String? = when (cur.phase) {
            LiveBrowserCuaPhase.LOADING_PAGE -> {
                if (prev != null && prev.phase == cur.phase && prev.currentUrl == cur.currentUrl) return null
                val domain = WebResearchEngine.domainFromUrl(cur.currentUrl).ifBlank {
                    if (isArabic) "الصفحة" else "the page"
                }
                if (isArabic) "جارٍ فتح $domain." else "Opening $domain."
            }
            LiveBrowserCuaPhase.ACTING -> {
                val status = if (isArabic) cur.statusAr else cur.statusEn
                val prevStatus = if (isArabic) prev?.statusAr else prev?.statusEn
                if (prev != null && prev.phase == cur.phase && prev.stepIndex == cur.stepIndex && status == prevStatus) {
                    return null
                }
                val concise = status.substringAfter("· ", status).trim()
                concise.takeIf { it.isNotBlank() }
            }
            LiveBrowserCuaPhase.AWAITING_APPROVAL -> {
                val app = cur.pendingApproval ?: return null
                if (prev != null && prev.phase == cur.phase && prev.pendingApproval == app) return null
                val summary = if (isArabic) app.summaryAr else app.summaryEn
                if (isArabic) {
                    "$summary قل موافق أو رفض."
                } else {
                    "$summary Say approve or deny."
                }
            }
            LiveBrowserCuaPhase.USER_TAKEOVER -> {
                val reason = if (isArabic) cur.handoffReasonAr else cur.handoffReasonEn
                val prevReason = if (isArabic) prev?.handoffReasonAr else prev?.handoffReasonEn
                if (prev != null && prev.phase == cur.phase && reason == prevReason) return null
                if (cur.isSecurityHandoff) {
                    if (isArabic) {
                        "دورك الآن لإكمال تسجيل الدخول أو التحقق على الشاشة ثم اضغط استئناف."
                    } else {
                        "Your turn to sign in or complete verification on screen, then tap Resume."
                    }
                } else {
                    if (isArabic) {
                        "توقف الوكيل مؤقتاً. التحكم بيدك الآن."
                    } else {
                        "Paused. You are in control."
                    }
                }
            }
            LiveBrowserCuaPhase.GUIDE_STEP_READY -> {
                val guide = cur.pendingGuideStep ?: return null
                if (prev != null && prev.phase == cur.phase && prev.pendingGuideStep == guide) return null
                if (isArabic) guide.instructionAr else guide.instructionEn
            }
            LiveBrowserCuaPhase.COMPLETED -> {
                if (prev != null && prev.phase == cur.phase && prev.finalAnswer == cur.finalAnswer) return null
                val answer = cur.finalAnswer.trim()
                if (answer.isNotEmpty()) {
                    answer.take(MAX_FINAL_ANSWER_SPOKEN_CHARS)
                } else {
                    if (isArabic) "تم إكمال المهمة." else "Task completed."
                }
            }
            LiveBrowserCuaPhase.ERROR -> {
                if (prev != null && prev.phase == cur.phase && prev.errorMessage == cur.errorMessage) return null
                if (isArabic) "توقف متصفح الوكيل." else "Browser agent stopped."
            }
            LiveBrowserCuaPhase.IDLE,
            LiveBrowserCuaPhase.OBSERVING_DOM,
            LiveBrowserCuaPhase.THINKING,
            LiveBrowserCuaPhase.STOPPED,
            -> null
        }

        val candidate = rawCandidate?.takeIf { it.isNotBlank() } ?: return null
        val safe = filterForNarration(candidate)
        return safe.takeIf { it.isNotBlank() }
    }
}

/**
 * Injectable hands-free voice capture sink (implemented on Android by `FullDuplexVoiceSession` +
 * `Cohere 2.0 Nano` + `Smart Turn v3.2` + hardware AEC; trivially mocked in pure-JVM tests).
 */
interface LiveBrowserVoiceCaptureSink {
    fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (transcript: String, language: String) -> Unit,
        onVadLevel: (Float) -> Unit,
        onBargeIn: () -> Unit,
        onError: (String) -> Unit,
    ): Boolean

    /** Notifies the mic pipeline whether TTS narration is currently speaking (enables echo/barge-in ducking). */
    fun notifyNarrationSpeaking(speaking: Boolean)

    /** Immediately stops mic capture and releases `AudioRecord` / AEC handles. */
    fun stopListening()
}

/**
 * Injectable spoken narration sink (implemented on Android strictly by [OfflineTtsController] with
 * `100%` Sacred Quran bypass and native offline `TextToSpeech`).
 */
interface LiveBrowserNarrationSpeaker {
    fun speak(utteranceKey: String, safeText: String, onFinished: () -> Unit)
    fun stop()
}

enum class LiveBrowserVoicePhase {
    OFF,
    LISTENING,
    USER_SPEAKING,
    SPEAKING_NARRATION,
    ERROR,
}

data class LiveBrowserVoiceUiState(
    val handsFreeEnabled: Boolean = false,
    val narrationMuted: Boolean = false,
    val phase: LiveBrowserVoicePhase = LiveBrowserVoicePhase.OFF,
    val vadLevel: Float = 0f,
    val lastHeardText: String = "",
    val lastCommandFeedbackEn: String = "",
    val lastCommandFeedbackAr: String = "",
    val lastSpokenNarration: String = "",
    val isSpeakingNarration: Boolean = false,
)

/**
 * Pure JVM-testable Hands-Free Voice & Spoken Narration Coordinator for [LiveBrowserCuaController].
 *
 * Guarantees:
 * - Zero-latency EN + AR local voice command intercept (`stop`/`pause`/`resume`/`approve`/`deny`)
 *   and live goal steering without push-to-talk.
 * - Security handoff (`USER_TAKEOVER` with `isSecurityHandoff == true`: login/password/OTP/payment/
 *   CAPTCHA) is **NEVER** bypassed by voice commands — requires manual touch on screen (only `stop`
 *   may cancel).
 * - All spoken step narrations and final summaries pass through
 *   [LiveBrowserNarrationFormatter.filterForNarration] (`OfflineTtsController.filterSacredQuranForSpeech`)
 *   so Sacred Quran verses are **NEVER** spoken aloud.
 * - Clean mic-ducking & instant barge-in silencing so speaker TTS never loops back into ASR.
 * - Guaranteed mic/TTS/coroutine cleanup on `stop`, `disableHandsFreeVoice`, and `dispose`, always
 *   rethrowing [CancellationException].
 */
class LiveBrowserCuaVoiceController(
    private val scope: CoroutineScope,
    private val cuaController: LiveBrowserCuaController,
    private val captureSink: LiveBrowserVoiceCaptureSink,
    private val narrationSpeaker: LiveBrowserNarrationSpeaker,
    private val isArabicProvider: () -> Boolean = { false },
    private val onGoalSteered: (String) -> Unit = {},
) {
    private val _voiceState = MutableStateFlow(LiveBrowserVoiceUiState())
    val voiceState: StateFlow<LiveBrowserVoiceUiState> = _voiceState.asStateFlow()

    private val disposed = AtomicBoolean(false)
    private val lastObservedCuaState = AtomicReference<LiveBrowserCuaUiState?>(null)
    private var stateObserverJob: Job? = null
    private val narrationSeq = AtomicLong(0L)

    fun enableHandsFreeVoice(): Boolean {
        if (disposed.get()) return false
        if (_voiceState.value.handsFreeEnabled) return true

        val started = try {
            captureSink.startListening(
                onPartial = { partial ->
                    if (!disposed.get() && _voiceState.value.handsFreeEnabled) {
                        val clean = partial.trim()
                        if (clean.isNotEmpty()) {
                            _voiceState.update {
                                it.copy(
                                    phase = LiveBrowserVoicePhase.USER_SPEAKING,
                                    lastHeardText = clean,
                                )
                            }
                        }
                    }
                },
                onFinal = { transcript, language ->
                    if (!disposed.get() && _voiceState.value.handsFreeEnabled) {
                        handleSpokenTranscript(transcript, language)
                    }
                },
                onVadLevel = { prob ->
                    if (!disposed.get() && _voiceState.value.handsFreeEnabled) {
                        val clamped = prob.coerceIn(0f, 1f)
                        _voiceState.update { cur ->
                            val nextPhase = when {
                                cur.isSpeakingNarration -> LiveBrowserVoicePhase.SPEAKING_NARRATION
                                clamped >= 0.45f -> LiveBrowserVoicePhase.USER_SPEAKING
                                else -> LiveBrowserVoicePhase.LISTENING
                            }
                            cur.copy(vadLevel = clamped, phase = nextPhase)
                        }
                    }
                },
                onBargeIn = {
                    if (!disposed.get()) {
                        stopNarrationInternal(notifyDucking = false)
                        _voiceState.update {
                            it.copy(
                                phase = if (it.handsFreeEnabled) LiveBrowserVoicePhase.USER_SPEAKING else LiveBrowserVoicePhase.OFF,
                                isSpeakingNarration = false,
                            )
                        }
                    }
                },
                onError = { errMsg ->
                    if (!disposed.get()) {
                        stopNarrationInternal(notifyDucking = false)
                        captureSink.stopListening()
                        stateObserverJob?.cancel()
                        stateObserverJob = null
                        _voiceState.update {
                            it.copy(
                                handsFreeEnabled = false,
                                phase = LiveBrowserVoicePhase.ERROR,
                                vadLevel = 0f,
                                isSpeakingNarration = false,
                                lastCommandFeedbackEn = errMsg.ifBlank { "Voice capture unavailable" },
                                lastCommandFeedbackAr = errMsg.ifBlank { "التقاط الصوت غير متاح" },
                            )
                        }
                    }
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }

        if (!started) {
            captureSink.stopListening()
            _voiceState.update {
                it.copy(
                    handsFreeEnabled = false,
                    phase = LiveBrowserVoicePhase.ERROR,
                    vadLevel = 0f,
                )
            }
            return false
        }

        lastObservedCuaState.set(cuaController.state.value)
        _voiceState.update {
            it.copy(
                handsFreeEnabled = true,
                phase = LiveBrowserVoicePhase.LISTENING,
                vadLevel = 0f,
            )
        }

        startCuaStateObserver()
        return true
    }

    fun disableHandsFreeVoice() {
        stateObserverJob?.cancel()
        stateObserverJob = null
        stopNarrationInternal(notifyDucking = false)
        captureSink.stopListening()
        _voiceState.update {
            it.copy(
                handsFreeEnabled = false,
                phase = LiveBrowserVoicePhase.OFF,
                vadLevel = 0f,
                isSpeakingNarration = false,
            )
        }
    }

    fun setNarrationMuted(muted: Boolean) {
        _voiceState.update { it.copy(narrationMuted = muted) }
        if (muted) {
            stopNarrationInternal(notifyDucking = _voiceState.value.handsFreeEnabled)
        }
    }

    fun toggleNarrationMuted() {
        setNarrationMuted(!_voiceState.value.narrationMuted)
    }

    /**
     * Handles a finalized voice transcript with zero-latency local EN/AR command routing.
     */
    fun handleSpokenTranscript(
        transcript: String,
        language: String = "",
    ): LiveBrowserVoiceCommand? {
        if (disposed.get()) return null
        val clean = transcript.trim()
        if (clean.isEmpty()) return null

        val cmd = LiveBrowserVoiceCommandParser.parse(clean)
        val heardArabic = language.equals("ar", ignoreCase = true) ||
            OfflineTtsController.containsArabicScript(clean) ||
            isArabicProvider()

        _voiceState.update {
            it.copy(
                lastHeardText = clean,
                phase = if (it.handsFreeEnabled) LiveBrowserVoicePhase.LISTENING else it.phase,
            )
        }

        if (cmd == null) {
            if (_voiceState.value.handsFreeEnabled && !_voiceState.value.isSpeakingNarration) {
                captureSink.notifyNarrationSpeaking(false)
            }
            return null
        }

        val cuaState = cuaController.state.value
        when (cmd) {
            LiveBrowserVoiceCommand.Stop -> {
                stopNarrationInternal(notifyDucking = false)
                cuaController.stop()
                updateFeedback(
                    en = "Stopped by voice",
                    ar = "تم الإيقاف بالصوت",
                )
                if (_voiceState.value.handsFreeEnabled) {
                    captureSink.notifyNarrationSpeaking(false)
                }
            }

            LiveBrowserVoiceCommand.PauseTakeOver -> {
                stopNarrationInternal(notifyDucking = false)
                if (cuaState.isRunning && cuaState.phase != LiveBrowserCuaPhase.USER_TAKEOVER) {
                    cuaController.pauseForTakeOver()
                }
                updateFeedback(
                    en = "Paused — You are in control",
                    ar = "توقف مؤقت — التحكم بيدك",
                )
                speakIfAllowed(
                    if (heardArabic) "تم الإيقاف مؤقتاً. التحكم بيدك الآن." else "Paused. You are in control.",
                )
            }

            LiveBrowserVoiceCommand.Resume -> {
                when {
                    cuaState.phase == LiveBrowserCuaPhase.USER_TAKEOVER && cuaState.isSecurityHandoff -> {
                        // NEVER voice-bypass login/password/OTP/payment/CAPTCHA handoff!
                        updateFeedback(
                            en = "Manual touch required — tap Resume after sign-in or verification",
                            ar = "يتطلب لمساً يدوياً — اضغط استئناف بعد تسجيل الدخول أو التحقق",
                        )
                        speakIfAllowed(
                            if (heardArabic) {
                                "يرجى إكمال تسجيل الدخول أو التحقق يدوياً ثم الضغط على استئناف."
                            } else {
                                "Please complete sign-in or verification on screen, then tap Resume."
                            },
                        )
                    }
                    cuaState.phase == LiveBrowserCuaPhase.USER_TAKEOVER -> {
                        cuaController.resumeFromTakeOver()
                        updateFeedback(
                            en = "Resumed by voice",
                            ar = "تم الاستئناف بالصوت",
                        )
                        speakIfAllowed(if (heardArabic) "جارٍ الاستئناف." else "Resuming.")
                    }
                    cuaState.phase == LiveBrowserCuaPhase.GUIDE_STEP_READY -> {
                        cuaController.advanceGuideStep()
                        updateFeedback(
                            en = "Next guide step",
                            ar = "الخطوة الإرشادية التالية",
                        )
                        if (_voiceState.value.handsFreeEnabled && !_voiceState.value.isSpeakingNarration) {
                            captureSink.notifyNarrationSpeaking(false)
                        }
                    }
                    else -> {
                        if (_voiceState.value.handsFreeEnabled && !_voiceState.value.isSpeakingNarration) {
                            captureSink.notifyNarrationSpeaking(false)
                        }
                    }
                }
            }

            LiveBrowserVoiceCommand.Approve -> {
                when {
                    cuaState.phase == LiveBrowserCuaPhase.AWAITING_APPROVAL -> {
                        cuaController.approvePendingAction()
                        updateFeedback(
                            en = "Approved by voice",
                            ar = "تمت الموافقة بالصوت",
                        )
                        speakIfAllowed(if (heardArabic) "تمت الموافقة." else "Approved.")
                    }
                    cuaState.phase == LiveBrowserCuaPhase.USER_TAKEOVER -> {
                        // Strictly NEVER allow voice "approve"/"yes" to bypass login/CAPTCHA/payment handoff!
                        updateFeedback(
                            en = "Sign-in & CAPTCHA require manual touch",
                            ar = "تسجيل الدخول والتحقق يتطلبان لمساً يدوياً",
                        )
                        speakIfAllowed(
                            if (heardArabic) {
                                "لا يمكن تخطي تسجيل الدخول أو التحقق بالصوت. أكمله يدوياً على الشاشة."
                            } else {
                                "Sign-in and verification require manual touch on screen."
                            },
                        )
                    }
                    else -> {
                        if (_voiceState.value.handsFreeEnabled && !_voiceState.value.isSpeakingNarration) {
                            captureSink.notifyNarrationSpeaking(false)
                        }
                    }
                }
            }

            LiveBrowserVoiceCommand.Deny -> {
                when {
                    cuaState.phase == LiveBrowserCuaPhase.AWAITING_APPROVAL -> {
                        cuaController.denyPendingAction()
                        updateFeedback(
                            en = "Denied by voice",
                            ar = "تم الرفض بالصوت",
                        )
                        speakIfAllowed(if (heardArabic) "تم الرفض." else "Denied.")
                    }
                    cuaState.phase == LiveBrowserCuaPhase.USER_TAKEOVER -> {
                        updateFeedback(
                            en = "Sign-in & CAPTCHA require manual touch (say Stop to cancel)",
                            ar = "تسجيل الدخول والتحقق يتطلبان لمساً يدوياً (قل توقف للإلغاء)",
                        )
                        if (_voiceState.value.handsFreeEnabled && !_voiceState.value.isSpeakingNarration) {
                            captureSink.notifyNarrationSpeaking(false)
                        }
                    }
                    else -> {
                        if (_voiceState.value.handsFreeEnabled && !_voiceState.value.isSpeakingNarration) {
                            captureSink.notifyNarrationSpeaking(false)
                        }
                    }
                }
            }

            is LiveBrowserVoiceCommand.SteerOrStartGoal -> {
                if (cuaState.phase == LiveBrowserCuaPhase.USER_TAKEOVER && cuaState.isSecurityHandoff) {
                    updateFeedback(
                        en = "Complete sign-in or verification on screen first",
                        ar = "أكمل تسجيل الدخول أو التحقق على الشاشة أولاً",
                    )
                    speakIfAllowed(
                        if (heardArabic) {
                            "أكمل تسجيل الدخول أو التحقق على الشاشة أولاً."
                        } else {
                            "Please complete sign-in or verification on screen first."
                        },
                    )
                } else {
                    val steered = cuaController.steerGoal(cmd.spokenGoal)
                    if (steered) {
                        onGoalSteered(cmd.spokenGoal)
                        updateFeedback(
                            en = "Goal: ${cmd.spokenGoal.take(64)}",
                            ar = "الهدف: ${cmd.spokenGoal.take(64)}",
                        )
                    }
                    if (_voiceState.value.handsFreeEnabled && !_voiceState.value.isSpeakingNarration) {
                        captureSink.notifyNarrationSpeaking(false)
                    }
                }
            }
        }
        return cmd
    }

    /**
     * Speaks a step narration or status string strictly after enforcing Sacred Quran TTS bypass
     * and notifying the voice capture sink for mic-ducking / echo protection.
     */
    fun speakIfAllowed(rawText: String): Boolean {
        if (disposed.get() || _voiceState.value.narrationMuted) {
            if (_voiceState.value.handsFreeEnabled) {
                captureSink.notifyNarrationSpeaking(false)
            }
            return false
        }
        val safeText = LiveBrowserNarrationFormatter.filterForNarration(rawText)
        if (safeText.isBlank()) {
            if (_voiceState.value.handsFreeEnabled) {
                captureSink.notifyNarrationSpeaking(false)
            }
            return false
        }
        val seq = narrationSeq.incrementAndGet()
        val key = "cua_narration_$seq"
        if (_voiceState.value.handsFreeEnabled) {
            captureSink.notifyNarrationSpeaking(true)
        }
        _voiceState.update {
            it.copy(
                isSpeakingNarration = true,
                lastSpokenNarration = safeText,
                phase = if (it.handsFreeEnabled) LiveBrowserVoicePhase.SPEAKING_NARRATION else it.phase,
            )
        }
        try {
            narrationSpeaker.speak(key, safeText) {
                if (!disposed.get() && narrationSeq.get() == seq) {
                    _voiceState.update { cur ->
                        cur.copy(
                            isSpeakingNarration = false,
                            phase = if (cur.handsFreeEnabled) LiveBrowserVoicePhase.LISTENING else cur.phase,
                        )
                    }
                    if (_voiceState.value.handsFreeEnabled) {
                        captureSink.notifyNarrationSpeaking(false)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            _voiceState.update { cur ->
                cur.copy(
                    isSpeakingNarration = false,
                    phase = if (cur.handsFreeEnabled) LiveBrowserVoicePhase.LISTENING else cur.phase,
                )
            }
            if (_voiceState.value.handsFreeEnabled) {
                captureSink.notifyNarrationSpeaking(false)
            }
            return false
        }
        return true
    }

    /**
     * Releases microphone capture, silences TTS narration, and cancels the state observer cleanly.
     * Safe to invoke multiple times (`onDispose`, `ON_STOP`, `Stop`).
     */
    fun dispose() {
        if (!disposed.compareAndSet(false, true)) {
            captureSink.stopListening()
            narrationSpeaker.stop()
            return
        }
        stateObserverJob?.cancel()
        stateObserverJob = null
        narrationSeq.incrementAndGet()
        narrationSpeaker.stop()
        captureSink.stopListening()
        _voiceState.update {
            it.copy(
                handsFreeEnabled = false,
                phase = LiveBrowserVoicePhase.OFF,
                vadLevel = 0f,
                isSpeakingNarration = false,
            )
        }
    }

    private fun startCuaStateObserver() {
        stateObserverJob?.cancel()
        stateObserverJob = scope.launch {
            try {
                cuaController.state.collect { cur ->
                    val prev = lastObservedCuaState.getAndSet(cur)
                    if (disposed.get() || !_voiceState.value.handsFreeEnabled) return@collect
                    if (cur.phase == LiveBrowserCuaPhase.STOPPED) {
                        stopNarrationInternal(notifyDucking = true)
                        return@collect
                    }
                    val narration = LiveBrowserNarrationFormatter.formatStateNarration(
                        prev = prev,
                        cur = cur,
                        isArabic = isArabicProvider(),
                    )
                    if (!narration.isNullOrBlank()) {
                        speakIfAllowed(narration)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    private fun stopNarrationInternal(notifyDucking: Boolean) {
        narrationSeq.incrementAndGet()
        narrationSpeaker.stop()
        _voiceState.update { cur ->
            cur.copy(
                isSpeakingNarration = false,
                phase = if (cur.handsFreeEnabled) LiveBrowserVoicePhase.LISTENING else cur.phase,
            )
        }
        if (notifyDucking) {
            captureSink.notifyNarrationSpeaking(false)
        }
    }

    private fun updateFeedback(en: String, ar: String) {
        _voiceState.update {
            it.copy(
                lastCommandFeedbackEn = en,
                lastCommandFeedbackAr = ar,
            )
        }
    }
}
