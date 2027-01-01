// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.harmony.app.cua.SideloadCuaController
import com.harmony.qwen4.data.IncomingIntentParser
import com.harmony.qwen4.data.ParsedIncomingEntry
import com.harmony.qwen4.data.StartupStageTimeline
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.engine.AdpfWorkDurationController
import com.harmony.qwen4.engine.HtpLifecycleGuardService
import com.harmony.qwen4.ui.HarmonyApp
import com.harmony.qwen4.ui.HarmonyTheme
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.LocalHarmonyAdaptiveSpec
import com.harmony.qwen4.ui.rememberHarmonyAdaptiveSpec
import com.harmony.qwen4.ui.resolveIsArabic
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val vm: HarmonyViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupStageTimeline.markActivityCreated(
            processStartElapsedMs = runCatching { Process.getStartElapsedRealtime() }.getOrDefault(0L),
            nowElapsedMs = SystemClock.elapsedRealtime(),
        )
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        if (savedInstanceState == null &&
            ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
        ) {
            handleIncomingIntent(intent)
        }

        setContent {
            // Observe ONLY themeMode & appLanguage at the Activity root so 120 Hz token streaming,
            // typing, scrolling, and telemetry polls NEVER trigger root-level recomposition!
            val themeMode by remember(vm) { vm.ui.map { it.themeMode }.distinctUntilChanged() }
                .collectAsStateWithLifecycle(initialValue = vm.ui.value.themeMode)
            val appLanguage by remember(vm) { vm.ui.map { it.appLanguage }.distinctUntilChanged() }
                .collectAsStateWithLifecycle(initialValue = vm.ui.value.appLanguage)
            val systemDark = isSystemInDarkTheme()
            val effectiveDark = when (themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> systemDark
            }
            val isArabic = resolveIsArabic(appLanguage, Locale.getDefault())
            val adaptiveSpec = rememberHarmonyAdaptiveSpec()

            LaunchedEffect(effectiveDark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { effectiveDark },
                    navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { effectiveDark },
                )
            }

            HarmonyTheme(darkTheme = effectiveDark, isArabic = isArabic) {
                CompositionLocalProvider(LocalHarmonyAdaptiveSpec provides adaptiveSpec) {
                    HarmonyApp(vm = vm, isArabic = isArabic)
                }
            }
        }
        StartupStageTimeline.markUiContentSet(SystemClock.elapsedRealtime())
    }

    override fun onStart() {
        super.onStart()
        // M4 (:app-only ADPF): capture UI TID immediately and dispatch PerformanceHintManager
        // Binder IPC off the Main Thread on a serialized daemon executor (never :engine TIDs
        // owned by native src/adpf_hint.c; +0 permissions, fail-safe on null HAL).
        AdpfWorkDurationController.shared.startFromAndroidAsync(this)
        vm.setUiForeground(true)
        val snap = vm.ui.value
        val localSessionActive = !snap.telemetry.attachedExternal &&
            (snap.telemetry.running || snap.telemetry.loadStage.isNotBlank() || snap.isImageHandoffActive)
        HtpLifecycleGuardService.notifyUiForeground(
            context = this,
            sessionActive = localSessionActive,
        )
    }

    override fun onResume() {
        super.onResume()
        StartupStageTimeline.markFirstResumed(SystemClock.elapsedRealtime())?.let { timeline ->
            runCatching { Log.i(STARTUP_LOG_TAG, "Startup timeline: ${timeline.formatSummaryLine()}") }
        }
        vm.refreshSideloadCuaState()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (SideloadCuaController.isSupported) {
            SideloadCuaController.onDispatchTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onStop() {
        AdpfWorkDurationController.shared.closeAsync()
        vm.setUiForeground(false)
        val snap = vm.ui.value
        val localSessionActive = !snap.telemetry.attachedExternal &&
            (snap.telemetry.running || snap.telemetry.loadStage.isNotBlank() || snap.isImageHandoffActive)
        HtpLifecycleGuardService.notifyUiBackground(
            context = this,
            sessionActive = localSessionActive,
            inferenceBusy = snap.isGenerating || snap.telemetry.busy || snap.isImageHandoffActive,
            keepLoaded = snap.keepEngineLoaded,
            headlessApiPersistence = snap.apiHubKeepAwake,
        )
        super.onStop()
    }

    override fun onDestroy() {
        AdpfWorkDurationController.shared.closeAsync()
        super.onDestroy()
    }

    // TRIM_MEMORY_RUNNING_* levels are deprecated since API 34 (only UI_HIDDEN/BACKGROUND are
    // delivered there), but minSdk 31-33 devices still send them, so keep the >= RUNNING_MODERATE
    // threshold for those devices; on API 34+ it is equivalent to reacting to every delivered level.
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            vm.onUiMemoryTrim(level)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val action = intent?.action ?: return
        // Fast-path standard launcher cold start: skip PackageManager referrer IPC & parser work.
        if (action == Intent.ACTION_MAIN) return
        val trustedProcessToken = ShortcutEntryActivity.isTrustedLaunchIntent(intent)
        val externalCaller = if (trustedProcessToken) false else isUntrustedExternalCaller()
        var handled = false
        when (action) {
            HarmonyViewModel.SHORTCUT_NEW_CHAT,
            HarmonyViewModel.SHORTCUT_PHOTO_QA,
            HarmonyViewModel.SHORTCUT_TOGGLE_API,
            -> {
                vm.handleShortcutAction(action, requireExplicitConfirmation = externalCaller)
                handled = true
            }
            ShortcutEntryActivity.ACTION_OPEN_CONVERSATION -> {
                if (trustedProcessToken) {
                    val convId = ShortcutEntryActivity.sanitizeConversationId(
                        runCatching { intent.getStringExtra(ShortcutEntryActivity.EXTRA_CONVERSATION_ID) }.getOrNull(),
                    )
                    if (convId.isNotEmpty()) {
                        vm.selectConversation(convId)
                    }
                    vm.requestNavigateToChat()
                }
                handled = true
            }
            ShortcutEntryActivity.ACTION_WIDGET_NEW_CHAT -> {
                if (trustedProcessToken) {
                    vm.newChat()
                    vm.requestNavigateToChat()
                }
                handled = true
            }
            ShortcutEntryActivity.ACTION_WIDGET_VOICE -> {
                if (trustedProcessToken) {
                    vm.requestNavigateToChat()
                    if (vm.ui.value.voiceConsentAccepted) {
                        vm.openLiveVoice()
                    } else {
                        runCatching {
                            Toast.makeText(
                                this,
                                getString(R.string.widget_voice_consent_notice),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
                handled = true
            }
            ShortcutEntryActivity.ACTION_WIDGET_CAMERA_OCR -> {
                if (trustedProcessToken) {
                    vm.handleShortcutAction(
                        HarmonyViewModel.SHORTCUT_PHOTO_QA,
                        requireExplicitConfirmation = false,
                    )
                }
                handled = true
            }
            ShortcutEntryActivity.ACTION_WIDGET_IMAGE_STUDIO -> {
                if (trustedProcessToken) {
                    vm.newChat()
                    val isArabic = resolveIsArabic(vm.ui.value.appLanguage, Locale.getDefault())
                    val starter = if (isArabic) "صمم لي صورة " else "Create an image of "
                    vm.updateComposerText(starter)
                    vm.requestNavigateToChat()
                }
                handled = true
            }
            ShortcutEntryActivity.ACTION_QS_TILE_OPEN -> {
                if (trustedProcessToken) {
                    vm.requestNavigateToChat()
                }
                handled = true
            }
            Intent.ACTION_VIEW -> {
                val dataUri = intent.data
                if (dataUri != null && ShareTrampolineActivity.isAllowedMcpPairViewUri(dataUri.toString())) {
                    // Never silently overwrite/pair or pre-pin TLS certs from a BROWSABLE deep link!
                    vm.requestMcpPairDeepLinkConfirmation(dataUri.toString())
                    handled = true
                }
            }
        }
        if (handled) {
            consumeHandledIntent()
            return
        }

        val parsed = IncomingIntentParser.parse(
            action = action,
            mimeType = intent.type,
            processText = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) }.getOrNull(),
            processTextReadOnly = runCatching { intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true) }.getOrDefault(true),
            extraText = extractSharedText(intent),
            extraSubject = extractSharedSubject(intent),
            singleUriString = extractStreamUri(intent)?.toString()?.takeIf { isSafeIncomingShareUri(it, packageName) },
            multipleUriStrings = extractMultipleStreamUris(intent)
                .map { it.toString() }
                .filter { isSafeIncomingShareUri(it, packageName) },
            assistPackage = runCatching { intent.getStringExtra(Intent.EXTRA_ASSIST_PACKAGE) }.getOrNull(),
            // Never allow third-party apps to silently trigger microphone capture via ACTION_ASSIST.
            assistLaunchVoice = false,
        )

        when (parsed) {
            is ParsedIncomingEntry.AssistEntry -> {
                vm.handleAssistLaunch(
                    queryText = parsed.queryText,
                    assistPackage = parsed.assistPackage,
                    launchVoice = false,
                )
                vm.requestNavigateToChat()
                consumeHandledIntent()
            }
            is ParsedIncomingEntry.ProcessText -> {
                vm.handleIncomingProcessText(parsed.promptText)
                vm.requestNavigateToChat()
                consumeHandledIntent()
            }
            is ParsedIncomingEntry.SharedText -> {
                val combined = if (parsed.subject.isNotBlank() && !parsed.text.contains(parsed.subject)) {
                    "${parsed.subject}\n${parsed.text}".trim()
                } else {
                    parsed.text
                }
                if (combined.isNotBlank()) {
                    vm.handleIncomingShareText(combined)
                    vm.requestNavigateToChat()
                }
                consumeHandledIntent()
            }
            is ParsedIncomingEntry.SharedMediaUris -> {
                val companion = if (parsed.companionSubject.isNotBlank() &&
                    !parsed.companionText.contains(parsed.companionSubject)
                ) {
                    "${parsed.companionSubject}\n${parsed.companionText}".trim()
                } else {
                    parsed.companionText.trim()
                }
                if (companion.isNotBlank()) {
                    vm.handleIncomingShareText(companion)
                }
                val outerMime = parsed.mimeType
                for (uriStr in parsed.uriStrings) {
                    if (!isSafeIncomingShareUri(uriStr, packageName)) continue
                    val uri = Uri.parse(uriStr)
                    val resolvedMime = runCatching { contentResolver.getType(uri) }
                        .getOrNull()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() && it != "*/*" && it != "application/octet-stream" }
                        ?: outerMime
                    when {
                        resolvedMime.startsWith("image/") -> vm.attachImageUri(uri)
                        resolvedMime.startsWith("video/") -> vm.attachVideoUri(uri)
                        else -> vm.attachDocumentUri(uri, mimeHint = resolvedMime)
                    }
                }
                vm.requestNavigateToChat()
                consumeHandledIntent()
            }
            ParsedIncomingEntry.Ignored -> Unit
        }
    }

    private fun consumeHandledIntent() {
        setIntent(Intent(Intent.ACTION_MAIN))
    }

    private fun isUntrustedExternalCaller(): Boolean {
        val kernelCallingPkg = runCatching { callingPackage }.getOrNull()?.trim().orEmpty()
        val launchedFromPkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { launchedFromPackage }.getOrNull()?.trim().orEmpty()
        } else {
            ""
        }
        val refHost = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { referrer?.host }.getOrNull()?.trim().orEmpty()
        } else {
            ""
        }
        val resolvedHome = runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo
                ?.packageName
        }.getOrNull()
        return evaluateUntrustedExternalCaller(
            callingPackage = kernelCallingPkg,
            launchedFromPackage = launchedFromPkg,
            fallbackReferrerHost = refHost,
            ownPackageName = packageName,
            defaultHomeLauncherPackage = resolvedHome,
        )
    }

    @Suppress("DEPRECATION")
    private fun extractStreamUri(intent: Intent): Uri? {
        val fromExtra = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        }.getOrNull()
        if (fromExtra != null) return fromExtra
        val clip = intent.clipData ?: return null
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i)?.uri
            if (uri != null) return uri
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun extractMultipleStreamUris(intent: Intent): List<Uri> {
        if (intent.action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
        val collected = LinkedHashMap<String, Uri>()
        val list = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
        }.getOrNull()
        if (list != null) {
            for (uri in list) {
                if (uri != null) collected.putIfAbsent(uri.toString(), uri)
            }
        }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val uri = clip.getItemAt(i)?.uri
                if (uri != null) collected.putIfAbsent(uri.toString(), uri)
            }
        }
        return collected.values.toList()
    }

    private fun extractSharedSubject(intent: Intent): String? {
        val cs = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT) }.getOrNull()?.toString()
        if (!cs.isNullOrBlank()) return cs
        return runCatching { intent.getStringExtra(Intent.EXTRA_SUBJECT) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun extractSharedText(intent: Intent): String? {
        val singleExtra: CharSequence? = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT) }.getOrNull()
            ?: runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull()
        val multiExtra: List<CharSequence> = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            runCatching { intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT) }
                .getOrNull()
                ?.filterNotNull()
                ?.takeIf { it.isNotEmpty() }
                ?: runCatching { intent.getStringArrayListExtra(Intent.EXTRA_TEXT) }
                    .getOrNull()
                    ?.filterNotNull()
                    .orEmpty()
        } else {
            emptyList()
        }
        val clipTexts = mutableListOf<CharSequence>()
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val txt = clip.getItemAt(i)?.text
                if (!txt.isNullOrBlank()) clipTexts += txt
            }
        }
        return ShareTrampolineActivity.combineSharedTexts(
            extraText = singleExtra,
            extraTextMultiple = multiExtra,
            clipDataTexts = clipTexts,
        ).takeIf { it.isNotBlank() }
    }

    companion object {
        private const val STARTUP_LOG_TAG: String = "HarmonyStartup"

        /**
         * Pure JVM-testable caller trust verification (fail-closed on null/unverified callers):
         * trusts only kernel-verified `callingPackage` / API 34+ `launchedFromPackage` matching
         * Harmony itself or the default Android home launcher (`MATCH_DEFAULT_ONLY`).
         */
        fun evaluateUntrustedExternalCaller(
            callingPackage: String?,
            launchedFromPackage: String?,
            fallbackReferrerHost: String?,
            ownPackageName: String,
            defaultHomeLauncherPackage: String?,
        ): Boolean {
            val verifiedCaller = callingPackage?.trim().orEmpty()
                .ifBlank { launchedFromPackage?.trim().orEmpty() }
                .ifBlank { fallbackReferrerHost?.trim().orEmpty() }
            if (verifiedCaller.isEmpty()) return true // fail closed!
            if (verifiedCaller == ownPackageName) return false
            val home = defaultHomeLauncherPackage?.trim().orEmpty()
            return !(home.isNotEmpty() && verifiedCaller == home)
        }

        /**
         * Pure JVM-testable incoming `ACTION_SEND` URI guard: accepts strictly `content://` URIs
         * and rejects `file://`, `;`-authority spoofing, and self-`FileProvider` URIs to prevent
         * confused-deputy exfiltration.
         */
        fun isSafeIncomingShareUri(uriString: String, ownPackageName: String): Boolean =
            ShareTrampolineActivity.isSafeIncomingShareUri(uriString, ownPackageName)
    }
}
