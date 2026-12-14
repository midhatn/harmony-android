// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

enum class AppDestination {
    CHAT,
    MODELS,
    SETTINGS,
}

@Composable
fun HarmonyApp(vm: HarmonyViewModel) {
    val state by vm.ui.collectAsState()
    val context = LocalContext.current
    var dest by remember { mutableStateOf(AppDestination.CHAT) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Android 16 predictive-back navigation from Models / Settings straight back to Chat
    BackHandler(enabled = dest != AppDestination.CHAT) {
        dest = AppDestination.CHAT
    }

    // Contextual POST_NOTIFICATIONS launcher (triggered ONLY on user Download / Start tap, never on frame 1!)
    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { /* Notification permission is optional; FGS & UIDT proceed either way */ }

    val requestNotifIfNeeded: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val showToast: (String) -> Unit = { msg ->
        scope.launch { snackbarHostState.showSnackbar(msg) }
    }

    if (!state.disclaimerAccepted) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Welcome to Harmony") },
            text = {
                Text(
                    "Harmony runs Qwen4 privately on your phone with zero cloud chat uploads or tracking.\n\n" +
                        "AI answers can occasionally be inaccurate. Tap the Flag icon on any reply to report or hide it locally.",
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.acceptDisclaimer() }) {
                    Text("Continue")
                }
            },
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        // Full-bleed chat-first canvas (responsive centered container for foldables & tablets)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 840.dp),
            ) {
                when (dest) {
                    AppDestination.CHAT -> ChatScreen(
                        state = state,
                        vm = vm,
                        onRequestNotifications = requestNotifIfNeeded,
                        onToast = showToast,
                        onOpenModels = { dest = AppDestination.MODELS },
                        onOpenSettings = { dest = AppDestination.SETTINGS },
                    )
                    AppDestination.MODELS -> ModelsScreen(
                        state = state,
                        vm = vm,
                        onRequestNotifications = requestNotifIfNeeded,
                        onToast = showToast,
                        onBack = { dest = AppDestination.CHAT },
                    )
                    AppDestination.SETTINGS -> ApiIntegrationsScreen(
                        state = state,
                        vm = vm,
                        onRequestNotifications = requestNotifIfNeeded,
                        onToast = showToast,
                        onBack = { dest = AppDestination.CHAT },
                    )
                }
            }
        }
    }
}
