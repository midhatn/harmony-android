// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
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
import com.harmony.qwen4.data.ThemeMode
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
    }

    override fun onStart() {
        super.onStart()
        vm.setUiForeground(true)
    }

    override fun onResume() {
        super.onResume()
        vm.refreshSideloadCuaState()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (SideloadCuaController.isSupported) {
            SideloadCuaController.onDispatchTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onStop() {
        vm.setUiForeground(false)
        super.onStop()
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
        val externalCaller = isUntrustedExternalCaller()
        var handled = false
        when (action) {
            HarmonyViewModel.SHORTCUT_NEW_CHAT,
            HarmonyViewModel.SHORTCUT_PHOTO_QA,
            HarmonyViewModel.SHORTCUT_TOGGLE_API,
            -> {
                vm.handleShortcutAction(action, requireExplicitConfirmation = externalCaller)
                handled = true
            }
            Intent.ACTION_VIEW -> {
                val dataUri = intent.data
                if (dataUri != null && dataUri.scheme.equals("harmony-mcp", ignoreCase = true)) {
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
            extraText = runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull(),
            extraSubject = runCatching { intent.getStringExtra(Intent.EXTRA_SUBJECT) }.getOrNull(),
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
    private fun extractStreamUri(intent: Intent): Uri? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun extractMultipleStreamUris(intent: Intent): List<Uri> {
        if (intent.action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
        val list = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
        }.getOrNull()
        return list?.filterNotNull().orEmpty()
    }

    companion object {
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
         * and rejects `file://` or self-`FileProvider` URIs to prevent confused-deputy exfiltration.
         */
        fun isSafeIncomingShareUri(uriString: String, ownPackageName: String): Boolean {
            val clean = uriString.trim()
            if (clean.isEmpty() || !clean.startsWith("content://", ignoreCase = true)) return false
            val afterScheme = clean.substring("content://".length)
            val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfter('@')
                .trim()
                .lowercase(Locale.ROOT)
            if (authority.isEmpty()) return false
            val own = ownPackageName.trim().lowercase(Locale.ROOT)
            if (own.isNotEmpty() && (authority == own || authority == "$own.fileprovider" || authority.startsWith("$own."))) {
                return false
            }
            return true
        }
    }
}
