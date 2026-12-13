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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

@Composable
fun HarmonyApp(vm: HarmonyViewModel) {
    val state by vm.ui.collectAsState()
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Android 16 predictive-back compliant tab navigation
    BackHandler(enabled = selectedTab != 0) {
        selectedTab = 0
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
            title = { Text("Harmony: Chat with Qwen4") },
            text = {
                Text(
                    "All AI inference runs 100% locally on your device (Qualcomm Hexagon NPU or ARM64 CPU) " +
                        "with zero cloud chat uploads or tracking.\n\n" +
                        "AI-generated outputs may occasionally be inaccurate or incomplete. " +
                        "Use the Flag icon on any assistant message to report or hide problematic outputs locally.",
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
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.ChatBubbleOutline, contentDescription = "Chat") },
                    label = { Text("Chat") },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Storage, contentDescription = "Models") },
                    label = { Text("Models") },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Hub, contentDescription = "API & Tools") },
                    label = { Text("API & Tools") },
                )
            }
        },
    ) { innerPadding ->
        // Responsive centered container for large sw>=600dp foldables & tablets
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
                when (selectedTab) {
                    0 -> ChatScreen(
                        state = state,
                        vm = vm,
                        onRequestNotifications = requestNotifIfNeeded,
                        onToast = showToast,
                    )
                    1 -> ModelsScreen(
                        state = state,
                        vm = vm,
                        onRequestNotifications = requestNotifIfNeeded,
                        onToast = showToast,
                    )
                    else -> ApiIntegrationsScreen(
                        state = state,
                        vm = vm,
                        onRequestNotifications = requestNotifIfNeeded,
                        onToast = showToast,
                    )
                }
            }
        }
    }
}
