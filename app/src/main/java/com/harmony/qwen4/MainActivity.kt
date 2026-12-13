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
import com.harmony.qwen4.ui.HarmonyApp
import com.harmony.qwen4.ui.HarmonyTheme
import com.harmony.qwen4.ui.HarmonyViewModel

class MainActivity : ComponentActivity() {

    private val vm: HarmonyViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        handleIncomingIntent(intent)

        setContent {
            HarmonyTheme {
                HarmonyApp(vm = vm)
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
                val mime = intent.type.orEmpty()
                when {
                    mime.startsWith("text/") -> {
                        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { vm.handleIncomingShareText(it) }
                    }
                    mime.startsWith("image/") -> {
                        extractStreamUri(intent)?.let { vm.attachImageUri(it) }
                    }
                    mime.startsWith("video/") -> {
                        extractStreamUri(intent)?.let { vm.attachVideoUri(it) }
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
