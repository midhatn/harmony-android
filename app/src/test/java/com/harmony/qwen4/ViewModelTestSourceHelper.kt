// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import java.io.File

/**
 * Shared test helper for source-wiring regression tests after Harmony v5.0 decomposed
 * `HarmonyViewModel.kt` into `HarmonyViewModelState.kt` and 8 modular domain controllers.
 */
internal object ViewModelTestSourceHelper {

    private val VIEWMODEL_UNIT_FILES = listOf(
        "src/main/java/com/harmony/qwen4/ui/HarmonyViewModelState.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyOcrTashkeelController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyMcpClientController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyDownloadStorageController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyCreativeMediaController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyMemoryHistoryController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyVoiceSessionController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyEngineLifecycleController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyChatGenerationController.kt",
        "src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt",
    )

    fun readCombinedViewModelSource(resolveAppFile: (String) -> File): String =
        VIEWMODEL_UNIT_FILES.joinToString("\n\n") { rel -> resolveAppFile(rel).readText() }

    fun readCombinedViewModelSourceFromCwd(): String = readCombinedViewModelSource { rel ->
        listOf(File(rel), File("app", rel)).firstOrNull { it.isFile }
            ?: error("Could not locate $rel from ${File(".").absolutePath}")
    }
}
