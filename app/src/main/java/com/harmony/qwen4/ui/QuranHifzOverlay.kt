// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.quran.QuranMetadataCatalog
import com.harmony.qwen4.quran.QuranTajweedByteSpan
import com.harmony.qwen4.quran.QuranWordSpanMapper
import com.harmony.qwen4.quran.SurahMetadata
import com.harmony.qwen4.quran.TajweedPaletteTheme
import com.harmony.qwen4.quran.TilawaErrorClassLabels
import com.harmony.qwen4.quran.TilawaEvent
import com.harmony.qwen4.quran.TilawaPassage
import com.harmony.qwen4.quran.TilawaRecitationEngine
import com.harmony.qwen4.quran.TilawaRecitationSession
import com.harmony.qwen4.quran.TilawaSessionPolicy
import com.harmony.qwen4.quran.TilawaWordRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM-testable state summary of active Tilawa recitation mistakes (keyed by checker `id`).
 * Surfaces mistakes only when `confirmed || (suspected && due)` and auto-clears them when the
 * reciter self-corrects (`resolved`) or evidence becomes `uncertain`.
 */
internal object QuranHifzMistakeReducer {
    fun applyCheckerEvent(
        current: Map<String, TilawaEvent.Checker>,
        event: TilawaEvent.Checker,
    ): Map<String, TilawaEvent.Checker> {
        val next = LinkedHashMap(current)
        when {
            event.shouldClear -> next.remove(event.id)
            event.shouldDisplay -> next[event.id] = event
        }
        return next
    }
}

/**
 * Pure JVM-testable verdict gate preventing false-green `"Clean recitation — 0 mistakes detected"`
 * banners when Tilawa never locked onto the recitation, lost tracking, or stopped before finishing
 * a declared Memorization passage (`#224` P1-7).
 */
internal object QuranHifzVerdictPolicy {
    fun shouldShowCleanVerdict(
        isListening: Boolean,
        everLocked: Boolean,
        trackingState: String,
        activeMistakeCount: Int,
        isMemorizationMode: Boolean,
        reachedPassageEnd: Boolean,
    ): Boolean {
        if (isListening || !everLocked) return false
        if (trackingState.equals("lost", ignoreCase = true)) return false
        if (activeMistakeCount > 0) return false
        if (isMemorizationMode && !reachedPassageEnd) return false
        return true
    }
}

/**
 * Pure JVM-testable bilingual error formatter for [QuranHifzModeContent], replacing verbose raw
 * QuickJS/host exception prefixes (e.g., `UnsupportedCpuAbi` on x86_64 emulators) with concise
 * EN/AR user-facing messages across all [com.harmony.qwen4.quran.TilawaEngineException] codes.
 */
internal object QuranHifzErrorFormatter {
    fun format(err: Throwable, isArabic: Boolean): String {
        val code = (err as? com.harmony.qwen4.quran.TilawaEngineException)?.code.orEmpty()
        val msg = err.message.orEmpty()
        if (code == "UnsupportedCpuAbi" || msg.contains("UnsupportedCpuAbi", ignoreCase = true)) {
            return if (isArabic) {
                "يتطلب تسميع القرآن الحي جهاز \u2066\u200EARM64\u200E\u2069 أصلياً (غير مدعوم على محاكيات \u2066\u200Ex86_64\u200E\u2069)"
            } else {
                "Live Quran Hifz requires a native ARM64 device (x86_64 emulators unsupported)"
            }
        }
        if (msg.contains("fail-closed", ignoreCase = true) || msg.contains("SHA-256", ignoreCase = true)) {
            return if (isArabic) {
                "تعذّر التحقق من سلامة ملفات تلاوة — أعد تنزيل حزمة الصوت"
            } else {
                "Tilawa pack verification failed — please re-download the Voice Pack"
            }
        }
        return when (code) {
            "PackMissingError" -> if (isArabic) {
                "ملفات تلاوة غير مثبّتة — نزّل حزمة الصوت أولاً"
            } else {
                "Tilawa voice pack is not installed — download Voice Pack first"
            }
            "NativeLoadError" -> if (isArabic) {
                "تعذّر تحميل مكتبة تلاوة الأصلية على هذا الجهاز"
            } else {
                "Unable to load native Tilawa library on this device"
            }
            "MicrophoneError" -> if (isArabic) {
                "تعذّر تشغيل الميكروفون للاستماع — تحقّق من إذن الميكروفون أو أغلق التطبيقات الصوتية الأخرى"
            } else {
                "Unable to start microphone capture — check mic permission or close other audio apps"
            }
            "RangeError" -> if (isArabic) {
                "نطاق السورة أو الآيات المحدد غير صالح"
            } else {
                "Selected Surah or Ayah passage range is invalid"
            }
            "SessionEndedError" -> if (isArabic) {
                "انتهت جلسة التسميع — اضغط «ابدأ التلاوة» للبدء من جديد"
            } else {
                "Recitation session ended — tap Recite to start again"
            }
            "TilawaLoadError", "TilawaRuntimeError", "TilawaError" -> if (isArabic) {
                "تعذّر تشغيل محرك تلاوة محلياً — أعد المحاولة"
            } else {
                "Offline Tilawa engine encountered an error — please try again"
            }
            else -> if (isArabic) {
                "حدث خطأ أثناء التسميع المحلي — أعد المحاولة"
            } else {
                msg.ifBlank { err.javaClass.simpleName }
            }
        }
    }
}

/**
 * Clean-room, 100%-offline **Quran Recitation & Hifz Mode** embedded inside [LiveVoiceDialog].
 *
 * - **Zero extra Consumer Settings / zero extra top-level tabs / zero extra permissions**
 * - **Verbatim Sacred Uthmani + 8-Color Tajweed:** loads canonical Uthmani verses via local
 *   `/v1/harmony/quran/lookup` (`hqur_v1.q4qr`) with offline fallback to verified `tilawa_ref_v6_45.json`,
 *   renders deterministic 8-color Tajweed via [QuranTajweedRenderer], and aligns Tilawa's live
 *   `WordRef(surah, ayah, word)` via [QuranWordSpanMapper] (skipping standalone Waqf marks).
 * - **Incognito-safe & `0 MiB` idle RAM:** halts `AudioRecord` and disposes `TilawaRecitationEngine`
 *   immediately on `ON_STOP`, mode switch, or close. Never writes audio to disk.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuranHifzModeContent(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    initialPassage: TilawaPassage?,
    onRequestMicPermission: () -> Unit,
    onAskHarmonyRule: (String) -> Unit,
    onOpenVoicePackModels: () -> Unit,
    onNotice: (String) -> Unit,
    onRegisterTeardown: ((suspend () -> Unit)?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val isArabic = LocalIsArabic.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    val defaultPassage = remember(initialPassage) {
        initialPassage?.takeIf { it.isValid() } ?: TilawaPassage(surah = 36, fromAyah = 1, toAyah = 5)
    }

    var isMemorizationMode by rememberSaveable(initialPassage) { mutableStateOf(initialPassage != null) }
    var selectedSurah by rememberSaveable(defaultPassage) { mutableIntStateOf(defaultPassage.surah) }
    var fromAyah by rememberSaveable(defaultPassage) { mutableIntStateOf(defaultPassage.fromAyah) }
    var toAyah by rememberSaveable(defaultPassage) { mutableIntStateOf(defaultPassage.toAyah) }
    var pronunciationMode by rememberSaveable { mutableStateOf(false) }
    var showSurahPicker by rememberSaveable { mutableStateOf(false) }

    val selectedSurahMeta = remember(selectedSurah) {
        QuranMetadataCatalog.surahOrNull(selectedSurah) ?: QuranMetadataCatalog.SURAHS.first()
    }
    val activePassage = remember(selectedSurah, fromAyah, toAyah, selectedSurahMeta) {
        val clampedFrom = fromAyah.coerceIn(1, selectedSurahMeta.ayahCount)
        val clampedTo = toAyah.coerceIn(clampedFrom, selectedSurahMeta.ayahCount)
        TilawaPassage(selectedSurahMeta.number, clampedFrom, clampedTo)
    }

    // Engine + Session lifecycle (strictly foreground, serialized via Mutex + sessionGen, 0 MiB idle on ON_STOP / dispose)
    val sessionOpMutex = remember { Mutex() }
    val sessionGen = remember { AtomicLong(0L) }
    var startJob by remember { mutableStateOf<Job?>(null) }
    var engineRef by remember { mutableStateOf<TilawaRecitationEngine?>(null) }
    var activeSession by remember { mutableStateOf<TilawaRecitationSession?>(null) }
    var eventCollectorJob by remember { mutableStateOf<Job?>(null) }
    var isLoadingEngine by remember { mutableStateOf(false) }
    var isListening by remember { mutableStateOf(false) }
    var isStopping by remember { mutableStateOf(false) }
    var trackingState by remember { mutableStateOf("idle") } // idle | acquiring | locked | ambiguous | lost
    var currentWordRef by remember { mutableStateOf<TilawaWordRef?>(null) }
    var everLocked by remember { mutableStateOf(false) }
    var reachedPassageEnd by remember { mutableStateOf(false) }
    var engineError by remember { mutableStateOf<String?>(null) }
    var activeMistakes by remember { mutableStateOf<Map<String, TilawaEvent.Checker>>(emptyMap()) }
    var inspectedMistake by remember { mutableStateOf<TilawaEvent.Checker?>(null) }
    var activeEventGuard by remember { mutableStateOf<com.harmony.qwen4.quran.TilawaSessionEventGuard?>(null) }

    // Canonical verbatim Uthmani ayah texts & 8-color Tajweed spans (keyed by "surah:ayah")
    val ayahTexts = remember { mutableStateMapOf<String, String>() }
    val ayahTajweedSpans = remember { mutableStateMapOf<String, List<QuranTajweedByteSpan>>() }

    val tilawaReady = state.audioTilawaPackInstalled

    // Display passage: in Memorization mode show declared passage; in Free Recitation show tracked surah +/- 1 ayah
    val displayRange: TilawaPassage = remember(isMemorizationMode, activePassage, currentWordRef) {
        if (isMemorizationMode || currentWordRef == null) {
            activePassage
        } else {
            val w = currentWordRef!!
            val sMeta = QuranMetadataCatalog.surahOrNull(w.surah) ?: selectedSurahMeta
            val lo = (w.ayah - 1).coerceAtLeast(1)
            val hi = (w.ayah + 2).coerceAtMost(sMeta.ayahCount)
            TilawaPassage(sMeta.number, lo, hi)
        }
    }

    // Load canonical verbatim Tanzil Uthmani + 8-color Tajweed spans whenever displayRange changes.
    // Compute results off-main in Dispatchers.IO, then mutate Compose SnapshotStateMap strictly on Main.
    LaunchedEffect(displayRange, state.telemetry.running, state.port, tilawaReady) {
        val surah = displayRange.surah
        val lo = displayRange.fromAyah
        val hi = displayRange.toAyah
        val missingAyahs = (lo..hi).filter { "$surah:$it" !in ayahTexts }
        if (missingAyahs.isNotEmpty()) {
            val loadedAyahs: Map<Int, String> = withContext(Dispatchers.IO) {
                val fromEngine = vm.lookupQuranHifzAyahs(surah = surah, fromAyah = lo, toAyah = hi)
                if (fromEngine.isNotEmpty()) {
                    fromEngine
                } else {
                    val refFile = java.io.File(
                        AudioModelCatalog.audioModelsDir(context),
                        AudioModelCatalog.V42_TILAWA_REF_FILENAME,
                    )
                    if (refFile.isFile) {
                        QuranWordSpanMapper.loadVerbatimAyahsFromTilawaRef(refFile, surah, lo, hi)
                    } else {
                        emptyMap()
                    }
                }
            }
            loadedAyahs.forEach { (ayahNum, text) ->
                ayahTexts["$surah:$ayahNum"] = text
            }
        }
        // Fetch deterministic 8-color Tajweed spans when local :engine is running
        if (state.telemetry.running) {
            val pendingKeys = (lo..hi).mapNotNull { a ->
                val key = "$surah:$a"
                if (key in ayahTajweedSpans) return@mapNotNull null
                val uthmani = ayahTexts[key] ?: return@mapNotNull null
                key to uthmani
            }
            if (pendingKeys.isNotEmpty()) {
                val loadedSpans: Map<String, List<QuranTajweedByteSpan>> = withContext(Dispatchers.IO) {
                    val out = LinkedHashMap<String, List<QuranTajweedByteSpan>>(pendingKeys.size)
                    for ((key, uthmani) in pendingKeys) {
                        currentCoroutineContext().ensureActive()
                        val spans = vm.annotateQuranHifzTajweed(uthmani)
                        if (spans.isNotEmpty()) {
                            out[key] = spans
                        }
                    }
                    out
                }
                loadedSpans.forEach { (key, spans) ->
                    ayahTajweedSpans[key] = spans
                }
            }
        }
    }

    suspend fun stopSessionAndReleaseEngineAwait(releaseEngine: Boolean) {
        // Invalidate any in-flight startRecitation() synchronously before acquiring teardown mutex (#224 P1-2/P1-3).
        sessionGen.incrementAndGet()
        val inflightStart = startJob
        startJob = null
        inflightStart?.cancel()
        val collector = eventCollectorJob
        eventCollectorJob = null
        collector?.cancel()
        val sess = activeSession
        activeSession = null
        isListening = false
        isLoadingEngine = false
        isStopping = false
        val eng = if (releaseEngine) {
            val e = engineRef
            engineRef = null
            e
        } else {
            null
        }
        withContext(NonCancellable) {
            sessionOpMutex.withLock {
                if (sess != null) {
                    runCatching { sess.stopListening() }
                    runCatching { sess.dispose() }
                }
                if (eng != null) {
                    runCatching { eng.dispose() }
                }
            }
        }
    }

    fun stopSessionAndReleaseEngine(releaseEngine: Boolean) {
        sessionGen.incrementAndGet()
        val inflightStart = startJob
        startJob = null
        inflightStart?.cancel()
        val collector = eventCollectorJob
        eventCollectorJob = null
        collector?.cancel()
        val sess = activeSession
        activeSession = null
        isListening = false
        isLoadingEngine = false
        isStopping = false
        val eng = if (releaseEngine) {
            val e = engineRef
            engineRef = null
            e
        } else {
            null
        }
        if (sess != null || eng != null) {
            // Standalone IO teardown scope so onDispose cancellation of rememberCoroutineScope()
            // can never skip AudioRecord stop or LiteRT/QuickJS 0-MiB native disposal.
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                sessionOpMutex.withLock {
                    if (sess != null) {
                        runCatching { sess.stopListening() }
                        runCatching { sess.dispose() }
                    }
                    if (eng != null) {
                        runCatching { eng.dispose() }
                    }
                }
            }
        }
    }

    // Release idle Tilawa LiteRT engine cleanly when Harmony receives onTrimMemory (#224 P2-1).
    LaunchedEffect(state.tilawaMemoryTrimNonce) {
        if (state.tilawaMemoryTrimNonce > 0L && !isListening && !isLoadingEngine) {
            stopSessionAndReleaseEngineAwait(releaseEngine = true)
        }
    }

    // Strictly release foreground microphone AND LiteRT + QuickJS RAM (0 MiB idle) on ON_STOP, mode switch, or dispose!
    DisposableEffect(lifecycleOwner) {
        onRegisterTeardown { stopSessionAndReleaseEngineAwait(releaseEngine = true) }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                stopSessionAndReleaseEngine(releaseEngine = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            onRegisterTeardown(null)
            lifecycleOwner.lifecycle.removeObserver(observer)
            stopSessionAndReleaseEngine(releaseEngine = true)
        }
    }

    fun startRecitation() {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            onRequestMicPermission()
            return
        }
        if (!tilawaReady) {
            onNotice(
                if (isArabic) {
                    "نزّل حزمة الصوت (تشمل تلاوة القرآن \u2066\u200E+41 MB\u200E\u2069) لبدء التسميع بدون إنترنت"
                } else {
                    "Download the Voice Pack (includes Quran Hifz +41 MB) to start offline recitation"
                },
            )
            return
        }
        if (isLoadingEngine || isListening || isStopping) return
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val myGen = sessionGen.incrementAndGet()
        engineError = null
        activeMistakes = emptyMap()
        currentWordRef = null
        everLocked = false
        reachedPassageEnd = false
        trackingState = "acquiring"

        val job = scope.launch {
            isLoadingEngine = true
            var createdSession: TilawaRecitationSession? = null
            var createdCollector: Job? = null
            try {
                val (eng, session) = sessionOpMutex.withLock {
                    if (sessionGen.get() != myGen || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        throw CancellationException("Recitation start superseded or backgrounded")
                    }
                    val newlyCreated = if (engineRef == null) TilawaRecitationEngine.create(context) else null
                    val loadedEng = engineRef ?: newlyCreated!!
                    if (sessionGen.get() != myGen || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        if (newlyCreated != null) {
                            withContext(NonCancellable) {
                                runCatching { newlyCreated.dispose() }
                            }
                        }
                        throw CancellationException("Recitation start superseded after engine load")
                    }
                    if (newlyCreated != null) {
                        engineRef = newlyCreated
                    }
                    val policy = TilawaSessionPolicy(
                        pronunciationEnabled = pronunciationMode,
                        passageHoldEnabled = false,
                    )
                    val s = if (isMemorizationMode) {
                        loadedEng.startMemorization(activePassage, policy)
                    } else {
                        loadedEng.startFreeRecitation(policy)
                    }
                    loadedEng to s
                }
                createdSession = session
                val finalAyahText = if (isMemorizationMode) {
                    ayahTexts["${activePassage.surah}:${activePassage.toAyah}"]
                } else {
                    null
                }
                val finalWordCount = finalAyahText
                    ?.let { QuranWordSpanMapper.lexicalWordRanges(it).size }
                    ?.takeIf { it > 0 }
                val eventGuard = com.harmony.qwen4.quran.TilawaSessionEventGuard(
                    passage = if (isMemorizationMode) activePassage else null,
                    expectedFinalAyahWordCount = finalWordCount,
                )
                activeEventGuard = eventGuard
                if (sessionGen.get() != myGen || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    throw CancellationException("Recitation start cancelled before mic open")
                }
                val collector = launch {
                    try {
                        session.events.collect { ev ->
                            if (sessionGen.get() != myGen) return@collect
                            when (ev) {
                                is TilawaEvent.Position -> {
                                    eventGuard.onPosition(ev)
                                    trackingState = ev.state
                                    ev.lockedWord?.let { locked ->
                                        everLocked = true
                                        currentWordRef = locked
                                        if (isMemorizationMode &&
                                            locked.surah == activePassage.surah &&
                                            locked.ayah >= activePassage.toAyah
                                        ) {
                                            reachedPassageEnd = true
                                        }
                                    }
                                }
                                is TilawaEvent.Checker -> {
                                    if (!eventGuard.shouldSuppressChecker(ev, isSessionEnding = false)) {
                                        activeMistakes = QuranHifzMistakeReducer.applyCheckerEvent(activeMistakes, ev)
                                    }
                                }
                                else -> Unit
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        if (sessionGen.get() == myGen) {
                            engineError = QuranHifzErrorFormatter.format(err, isArabic)
                            isListening = false
                        }
                    }
                }
                createdCollector = collector
                if (sessionGen.get() != myGen || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    throw CancellationException("Recitation start cancelled before AudioRecord open")
                }
                session.startListening(context)
                // Re-check lifecycle immediately after startListening in case ON_STOP raced open
                if (sessionGen.get() != myGen || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    throw CancellationException("Backgrounded during AudioRecord start")
                }
                activeSession = session
                eventCollectorJob = collector
                isListening = true
                runCatching { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
            } catch (ce: CancellationException) {
                createdCollector?.cancel()
                if (createdSession != null && activeSession !== createdSession) {
                    val s = createdSession
                    withContext(NonCancellable) {
                        runCatching { s.stopListening() }
                        runCatching { s.dispose() }
                    }
                }
                if (sessionGen.get() == myGen) {
                    trackingState = "idle"
                    isListening = false
                }
                throw ce
            } catch (t: Throwable) {
                createdCollector?.cancel()
                if (createdSession != null) {
                    if (activeSession === createdSession) activeSession = null
                    val s = createdSession
                    withContext(NonCancellable) {
                        runCatching { s.stopListening() }
                        runCatching { s.dispose() }
                    }
                }
                if (sessionGen.get() == myGen) {
                    engineError = QuranHifzErrorFormatter.format(t, isArabic)
                    trackingState = "idle"
                    isListening = false
                }
            } finally {
                if (sessionGen.get() == myGen) {
                    isLoadingEngine = false
                }
            }
        }
        startJob = job
    }

    fun stopRecitation() {
        val stopGen = sessionGen.incrementAndGet()
        val inflightStart = startJob
        startJob = null
        inflightStart?.cancel()
        val sess = activeSession
        activeSession = null
        val collector = eventCollectorJob
        eventCollectorJob = null
        collector?.cancel()
        isListening = false
        isLoadingEngine = false
        if (sess == null) return
        isStopping = true
        scope.launch {
            try {
                val tailEvents = sessionOpMutex.withLock {
                    val tail = runCatching { sess.stopListening() }.getOrDefault(emptyList())
                    runCatching { sess.dispose() }
                    tail
                }
                if (sessionGen.get() == stopGen) {
                    val guard = activeEventGuard
                    for (ev in tailEvents) {
                        if (ev is TilawaEvent.Position) {
                            guard?.onPosition(ev)
                        } else if (ev is TilawaEvent.Checker) {
                            if (guard == null || !guard.shouldSuppressChecker(ev, isSessionEnding = true)) {
                                activeMistakes = QuranHifzMistakeReducer.applyCheckerEvent(activeMistakes, ev)
                            }
                        }
                    }
                }
            } finally {
                if (sessionGen.get() == stopGen) {
                    isStopping = false
                }
            }
        }
    }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Mode & Passage Controls Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HifzPillButton(
                label = if (isArabic) "تلاوة حرة" else "Free Recitation",
                selected = !isMemorizationMode,
                onClick = {
                    if (isListening || isLoadingEngine) stopRecitation()
                    isMemorizationMode = false
                    everLocked = false
                    reachedPassageEnd = false
                },
            )
            HifzPillButton(
                label = if (isArabic) "تسميع حافظ" else "Memorization",
                selected = isMemorizationMode,
                onClick = {
                    if (isListening || isLoadingEngine) stopRecitation()
                    isMemorizationMode = true
                    everLocked = false
                    reachedPassageEnd = false
                },
            )
            if (isMemorizationMode) {
                val isolatedActiveRef = "\u2066\u200E${activePassage.displayRef}\u200E\u2069"
                HifzPillButton(
                    label = if (isArabic) {
                        "${selectedSurahMeta.nameArabic} ($isolatedActiveRef)"
                    } else {
                        "${selectedSurahMeta.nameEnglish} (${activePassage.displayRef})"
                    },
                    selected = true,
                    accentColor = Color(0xFF10B981),
                    onClick = { showSurahPicker = true },
                )
            }
        }

        // Opt-in Pronunciation / Tajweed toggle (strictly inside Hifz overlay, off by default!)
        Surface(
            color = Color(0xFF10141D),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFF232B3A)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isArabic) "فحص التجويد والنطق (اختياري)" else "Tajweed & Pronunciation Check (Opt-in)",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color(0xFFF1F5F9),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (isArabic) {
                            "يرصد الحركات والشدّة والمدّ والغُنّة والقلقلة والتفخيم محلياً"
                        } else {
                            "Checks harakat, shaddah, madd, ghunnah, qalqalah & tafkheem offline"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = pronunciationMode,
                    enabled = !isListening && !isLoadingEngine && !isStopping,
                    onCheckedChange = { pronunciationMode = it },
                )
            }
        }

        // Missing Option 2 Voice Pack prompt (zero crash, 1-tap jump to existing 3-Pack ModelsScreen)
        if (!tilawaReady) {
            Surface(
                color = Color(0xFF151923),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, Color(0xFF334155)),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoStories,
                        contentDescription = null,
                        tint = Color(0xFF10B981),
                        modifier = Modifier.size(40.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = if (isArabic) "تسميع القرآن الحي بدون إنترنت" else "Live Offline Quran Recitation & Hifz",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFF8FAFC),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (isArabic) {
                            "حزمة الصوت (الخيار الثاني) تتضمن نموذج تلاوة \u2066\u200Ev3.2.0 LiteRT\u200E\u2069 (\u2066\u200E+41 MB\u200E\u2069) لتتبع الكلمات وكشف الأخطاء محلياً 100%."
                        } else {
                            "Option 2 (Voice Pack) bundles Tilawa v3.2.0 LiteRT (+41 MB) for 100% offline word tracking and memorization verification."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFCBD5E1),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onOpenVoicePackModels,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (isArabic) "فتح حزم النماذج (حزمة الصوت)" else "Open Models (Voice Pack)")
                    }
                }
            }
        } else {
            // Live Verbatim Sacred Uthmani + 8-Color Tajweed Display Card
            Surface(
                color = Color(0xFF0E121B),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(
                    1.dp,
                    if (isListening) Color(0xFF10B981).copy(alpha = 0.55f) else Color(0xFF232B3A),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(14.dp),
                ) {
                    val headerSurah = QuranMetadataCatalog.surahOrNull(displayRange.surah) ?: selectedSurahMeta
                    val madaniPage = QuranMetadataCatalog.pageForAyah(displayRange.surah, displayRange.fromAyah)
                    val juz = QuranMetadataCatalog.juzForAyah(displayRange.surah, displayRange.fromAyah)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val isolatedDisplayRef = "\u2066\u200E${displayRange.displayRef}\u200E\u2069"
                        Text(
                            text = if (isArabic) {
                                "سورة ${headerSurah.nameArabic} · $isolatedDisplayRef"
                            } else {
                                "${headerSurah.nameEnglish} (${headerSurah.nameArabic}) · ${displayRange.displayRef}"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF6EE7B7),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (madaniPage != null && juz != null) {
                            Text(
                                text = if (isArabic) "ج$juz · ص$madaniPage" else "Juz $juz · p.$madaniPage",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF94A3B8),
                                maxLines = 1,
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    // Always render Quranic text in RTL regardless of app locale!
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            for (ayahNum in displayRange.fromAyah..displayRange.toAyah) {
                                val key = "${displayRange.surah}:$ayahNum"
                                val uthmani = ayahTexts[key]
                                if (uthmani != null) {
                                    val spans = ayahTajweedSpans[key].orEmpty()
                                    val cur = currentWordRef
                                    val activeWord = if (cur != null && cur.surah == displayRange.surah && cur.ayah == ayahNum) {
                                        cur.word
                                    } else {
                                        null
                                    }
                                    val completedUpTo = when {
                                        cur == null -> 0
                                        cur.surah == displayRange.surah && cur.ayah > ayahNum -> Int.MAX_VALUE
                                        cur.surah == displayRange.surah && cur.ayah == ayahNum -> (cur.word - 1).coerceAtLeast(0)
                                        else -> 0
                                    }
                                    val mistakeWords = activeMistakes.values
                                        .filter { it.location.surah == displayRange.surah && it.location.ayah == ayahNum }
                                        .map { it.location.word }
                                        .toSet()

                                    val annotated = remember(
                                        ayahNum,
                                        uthmani,
                                        spans,
                                        activeWord,
                                        completedUpTo,
                                        mistakeWords,
                                    ) {
                                        QuranWordSpanMapper.renderLiveRecitationAyah(
                                            uthmaniText = uthmani,
                                            tajweedSpans = spans,
                                            theme = TajweedPaletteTheme.DARK,
                                            baseColor = Color(0xFFF8FAFC),
                                            activeWordIndex1Based = activeWord,
                                            completedUpToWord1Based = completedUpTo,
                                            mistakeWordIndices1Based = mistakeWords,
                                            ayahNumber = ayahNum,
                                        )
                                    }
                                    Text(
                                        text = annotated,
                                        style = MaterialTheme.typography.headlineSmall.copy(
                                            fontSize = 24.sp,
                                            lineHeight = 42.sp,
                                            textDirection = TextDirection.Rtl,
                                        ),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                            if (ayahTexts.isEmpty()) {
                                Text(
                                    text = if (isArabic) {
                                        "اضغط «ابدأ التلاوة» واتلُ من أي سورة أو من المقطع المحدد."
                                    } else {
                                        "Tap Start Recitation and recite freely or from the selected passage."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color(0xFF94A3B8),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 24.dp),
                                )
                            }
                        }
                    }

                    // Active confirmed/due mistake pills (non-intrusive; tap for verbatim Uthmani + Harmony explanation)
                    if (activeMistakes.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            activeMistakes.values.take(6).forEach { m ->
                                val ayahTxt = ayahTexts[m.location.verseKey].orEmpty()
                                val expectedWord = QuranWordSpanMapper.extractCanonicalWord(ayahTxt, m.location.word)
                                val errLabel = TilawaErrorClassLabels.label(m.errorClass, isArabic)
                                Surface(
                                    color = Color(0xFF2B1217),
                                    shape = RoundedCornerShape(999.dp),
                                    border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.65f)),
                                    onClick = { inspectedMistake = m },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Warning,
                                            contentDescription = null,
                                            tint = Color(0xFFFCA5A5),
                                            modifier = Modifier.size(14.dp),
                                        )
                                        val isolatedVerseKey = "\u2066\u200E${m.location.verseKey}\u200E\u2069"
                                        Text(
                                            text = if (expectedWord != null) {
                                                "$errLabel · $expectedWord ($isolatedVerseKey)"
                                            } else {
                                                "$errLabel ($isolatedVerseKey)"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFFECACA),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Live Tracking Status + Start / Stop Mic Control
            val showCleanVerdict = QuranHifzVerdictPolicy.shouldShowCleanVerdict(
                isListening = isListening,
                everLocked = everLocked,
                trackingState = trackingState,
                activeMistakeCount = activeMistakes.size,
                isMemorizationMode = isMemorizationMode,
                reachedPassageEnd = reachedPassageEnd,
            )
            val statusLabel = when {
                engineError != null -> engineError!!
                isLoadingEngine -> if (isArabic) "جارٍ تهيئة تلاوة LiteRT محلياً…" else "Loading offline Tilawa LiteRT…"
                isStopping -> if (isArabic) "جارٍ إيقاف الجلسة…" else "Stopping session…"
                showCleanVerdict ->
                    if (isArabic) "تلاوة متقنة — دون أخطاء مرصودة" else "Clean recitation — 0 mistakes detected"
                !isListening && everLocked && activeMistakes.isEmpty() ->
                    if (isArabic) "توقفت الجلسة — دون أخطاء مرصودة حتى الآن" else "Stopped — 0 mistakes detected so far"
                !isListening -> if (isArabic) "جاهز للاستماع محلياً 100%" else "Ready to listen 100% offline"
                trackingState == "locked" -> if (isArabic) "متصل بالآية — يتتبع كلمة بكلمة" else "Locked — tracking word by word"
                trackingState == "acquiring" -> if (isArabic) "يستمع ويحدد موضع التلاوة…" else "Listening & locating verse…"
                trackingState == "ambiguous" -> if (isArabic) "تحديد الموضع بين آيات متشابهة…" else "Disambiguating similar verses…"
                trackingState == "lost" -> if (isArabic) "فُقد التتبع — واصل التلاوة لإعادة التثبيت…" else "Tracking lost — keep reciting to re-lock…"
                else -> if (isArabic) "جاري الاستماع…" else "Listening…"
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    if (isLoadingEngine || isStopping) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFF10B981),
                        )
                    } else if (showCleanVerdict) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = Color(0xFF10B981),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (engineError != null) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.width(10.dp))

                Button(
                    onClick = { if (isListening) stopRecitation() else startRecitation() },
                    enabled = !isLoadingEngine && !isStopping,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isListening) Color(0xFFEF4444) else Color(0xFF10B981),
                    ),
                    modifier = Modifier.sizeIn(minWidth = 128.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        imageVector = if (isListening) Icons.Default.Stop else Icons.Default.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (isListening) {
                            if (isArabic) "إيقاف" else "Stop"
                        } else {
                            if (isArabic) "ابدأ التلاوة" else "Recite"
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }

    // Surah & Ayah Range Picker Dialog (powered by QuranMetadataCatalog 114 Surahs)
    if (showSurahPicker) {
        QuranPassagePickerDialog(
            initialSurah = selectedSurah,
            initialFrom = fromAyah,
            initialTo = toAyah,
            isArabic = isArabic,
            onDismiss = { showSurahPicker = false },
            onConfirm = { s, from, to ->
                selectedSurah = s
                fromAyah = from
                toAyah = to
                showSurahPicker = false
            },
        )
    }

    // Mistake Detail + Optional Ask-Harmony Handoff Dialog
    inspectedMistake?.let { m ->
        val ayahTxt = ayahTexts[m.location.verseKey].orEmpty()
        val expectedWord = QuranWordSpanMapper.extractCanonicalWord(ayahTxt, m.location.word)
        val errLabel = TilawaErrorClassLabels.label(m.errorClass, isArabic)
        val surahName = QuranMetadataCatalog.surahOrNull(m.location.surah)?.let {
            if (isArabic) it.nameArabic else it.nameEnglish
        } ?: "${m.location.surah}"
        AlertDialog(
            onDismissRequest = { inspectedMistake = null },
            title = { Text(errLabel) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isArabic) {
                            "الموضع: سورة $surahName · الآية ${m.location.ayah} (الكلمة ${m.location.word})"
                        } else {
                            "Location: $surahName · Ayah ${m.location.ayah} (Word #${m.location.word})"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!expectedWord.isNullOrBlank()) {
                        Text(
                            text = if (isArabic) "اللفظ الصحيح بالرسم العثماني: $expectedWord" else "Expected verbatim Uthmani: $expectedWord",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = if (isArabic) {
                            "مستوى الثقة المحلي: ${(m.confidence * 100).toInt()}%"
                        } else {
                            "Offline confidence: ${(m.confidence * 100).toInt()}%"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val prompt = if (isArabic) {
                            "اشرح لي بإيجاز حكم التجويد أو الصواب في الكلمة (${expectedWord ?: m.location.verseKey}) من سورة $surahName الآية ${m.location.ayah} (الملاحظة: $errLabel)."
                        } else {
                            "Briefly explain the correct recitation or Tajweed rule for word '${expectedWord ?: m.location.verseKey}' in Surah $surahName Ayah ${m.location.ayah} (flagged: $errLabel)."
                        }
                        inspectedMistake = null
                        onAskHarmonyRule(prompt)
                    },
                ) {
                    Text(if (isArabic) "اسأل هارموني" else "Ask Harmony")
                }
            },
            dismissButton = {
                TextButton(onClick = { inspectedMistake = null }) {
                    Text(if (isArabic) "إغلاق" else "Close")
                }
            },
        )
    }
}

@Composable
private fun HifzPillButton(
    label: String,
    selected: Boolean,
    accentColor: Color = Color(0xFF38BDF8),
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(50))
            .semantics {
                role = Role.Button
                contentDescription = label
            }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Surface(
            color = if (selected) accentColor.copy(alpha = 0.2f) else Color(0xFF14171F),
            shape = RoundedCornerShape(50),
            border = BorderStroke(
                1.dp,
                if (selected) accentColor.copy(alpha = 0.75f) else Color(0xFF3B4254),
            ),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) Color(0xFFF8FAFC) else Color(0xFFCBD5E1),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }
}

@Composable
private fun QuranPassagePickerDialog(
    initialSurah: Int,
    initialFrom: Int,
    initialTo: Int,
    isArabic: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (surah: Int, fromAyah: Int, toAyah: Int) -> Unit,
) {
    var surahNum by remember { mutableIntStateOf(initialSurah) }
    val meta: SurahMetadata = remember(surahNum) {
        QuranMetadataCatalog.surahOrNull(surahNum) ?: QuranMetadataCatalog.SURAHS.first()
    }
    var fromVal by remember { mutableIntStateOf(initialFrom.coerceIn(1, meta.ayahCount)) }
    var toVal by remember { mutableIntStateOf(initialTo.coerceIn(fromVal, meta.ayahCount)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isArabic) "اختر السورة والآيات للتسميع" else "Choose Surah & Ayah Passage") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(QuranMetadataCatalog.SURAHS, key = { it.number }) { s ->
                        val isSel = s.number == surahNum
                        Surface(
                            color = if (isSel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            shape = RoundedCornerShape(10.dp),
                            onClick = {
                                surahNum = s.number
                                fromVal = 1
                                toVal = if (s.ayahCount <= 10) s.ayahCount else minOf(5, s.ayahCount)
                            },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${s.number}. ${if (isArabic) s.nameArabic else "${s.nameEnglish} (${s.nameArabic})"}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (isArabic) "${s.ayahCount} آية" else "${s.ayahCount} ayahs",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                // Simple +/- Ayah range controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isArabic) "من الآية: $fromVal" else "From Ayah: $fromVal",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { if (fromVal > 1) fromVal-- }) { Text("-") }
                        OutlinedButton(onClick = {
                            if (fromVal < meta.ayahCount) {
                                fromVal++
                                if (toVal < fromVal) toVal = fromVal
                            }
                        }) { Text("+") }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isArabic) "إلى الآية: $toVal" else "To Ayah: $toVal",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { if (toVal > fromVal) toVal-- }) { Text("-") }
                        OutlinedButton(onClick = { if (toVal < meta.ayahCount) toVal++ }) { Text("+") }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(meta.number, fromVal, toVal) }) {
                Text(if (isArabic) "تأكيد" else "Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(if (isArabic) "إلغاء" else "Cancel")
            }
        },
    )
}
