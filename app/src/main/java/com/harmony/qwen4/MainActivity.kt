// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
        handleIncomingIntent(intent)

        setContent {
            val state by vm.ui.collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val effectiveDark = when (state.themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> systemDark
            }
            val isArabic = resolveIsArabic(state.appLanguage, Locale.getDefault())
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

    override fun onStop() {
        vm.setUiForeground(false)
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            vm.onUiMemoryTrim()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_PROCESS_TEXT -> {
                val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
                if (selected.isNotBlank()) {
                    vm.handleIncomingProcessText(selected)
                }
            }
            Intent.ACTION_SEND -> {
                val mime = intent.type.orEmpty().lowercase()
                val streamUri = extractStreamUri(intent)
                when {
                    mime.startsWith("image/") && streamUri != null -> {
                        vm.attachImageUri(streamUri)
                    }
                    mime.startsWith("video/") && streamUri != null -> {
                        vm.attachVideoUri(streamUri)
                    }
                    streamUri != null -> {
                        vm.attachDocumentUri(streamUri, mimeHint = mime)
                    }
                    mime.startsWith("text/") -> {
                        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { vm.handleIncomingShareText(it) }
                    }
                }
            }
            HarmonyViewModel.SHORTCUT_NEW_CHAT,
            HarmonyViewModel.SHORTCUT_PHOTO_QA,
            HarmonyViewModel.SHORTCUT_TOGGLE_API,
            -> vm.handleShortcutAction(action)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractStreamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }
}
