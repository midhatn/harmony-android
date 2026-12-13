// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/**
 * Lightweight SharedPreferences configuration shared across UI and :engine startup intents.
 */
class HarmonyPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var lanEnabled: Boolean
        get() = prefs.getBoolean(KEY_LAN_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_LAN_ENABLED, value).apply()

    val bindHost: String
        get() = if (lanEnabled) "0.0.0.0" else "127.0.0.1"

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var selectedModelFile: String
        get() = prefs.getString(KEY_SELECTED_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SELECTED_MODEL, value).apply()

    var customExternalModelDir: String
        get() = prefs.getString(KEY_CUSTOM_EXTERNAL_DIR, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_EXTERNAL_DIR, value.trim()).apply()

    var reasoningEffort: String
        get() = prefs.getString(KEY_EFFORT, "low") ?: "low"
        set(value) = prefs.edit().putString(KEY_EFFORT, value).apply()

    var maxContext: Int
        get() = clampMaxContext(prefs.getInt(KEY_MAX_CONTEXT, DEFAULT_MAX_CONTEXT))
        set(value) = prefs.edit().putInt(KEY_MAX_CONTEXT, clampMaxContext(value)).apply()

    var ramBudgetMb: Int
        get() = prefs.getInt(KEY_RAM_BUDGET_MB, 0)
        set(value) = prefs.edit().putInt(KEY_RAM_BUDGET_MB, value.coerceAtLeast(0)).apply()

    var enableShortlist: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_SHORTLIST, true)
        set(value) = prefs.edit().putBoolean(KEY_ENABLE_SHORTLIST, value).apply()

    var moeTier2Mode: String
        get() = prefs.getString(KEY_MOE_TIER2_MODE, "dma40") ?: "dma40"
        set(value) = prefs.edit().putString(KEY_MOE_TIER2_MODE, value).apply()

    var disclaimerAccepted: Boolean
        get() = prefs.getBoolean(KEY_DISCLAIMER_ACCEPTED, false)
        set(value) = prefs.edit().putBoolean(KEY_DISCLAIMER_ACCEPTED, value).apply()

    var wifiOnlyDownloads: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY_DL, true)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_ONLY_DL, value).apply()

    var keepEngineLoaded: Boolean
        get() = prefs.getBoolean(KEY_KEEP_ENGINE_LOADED, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_ENGINE_LOADED, value).apply()

    var lastHandledCrashTimestampMs: Long
        get() = prefs.getLong(KEY_LAST_CRASH_TS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_CRASH_TS, value).apply()

    var cachedCpuFallback: Boolean
        get() = prefs.getBoolean(KEY_CACHED_CPU_FALLBACK, false)
        set(value) = prefs.edit().putBoolean(KEY_CACHED_CPU_FALLBACK, value).apply()

    var endpointModeName: String
        get() = prefs.getString(KEY_ENDPOINT_MODE, "LOCAL_NPU") ?: "LOCAL_NPU"
        set(value) = prefs.edit().putString(KEY_ENDPOINT_MODE, value).apply()

    var customEndpointUrl: String
        get() = prefs.getString(KEY_CUSTOM_ENDPOINT_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_ENDPOINT_URL, value.trim()).apply()

    var customEndpointApiKey: String
        get() = prefs.getString(KEY_CUSTOM_ENDPOINT_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_ENDPOINT_KEY, value.trim()).apply()

    var lastEngineStatusJson: String
        get() = prefs.getString(KEY_LAST_STATUS_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_STATUS_JSON, value).apply()

    var visionPresetName: String
        get() = prefs.getString(KEY_VISION_PRESET, VisionPreset.BALANCED.name) ?: VisionPreset.BALANCED.name
        set(value) = prefs.edit().putString(KEY_VISION_PRESET, value).apply()

    var activeConversationId: String
        get() = prefs.getString(KEY_ACTIVE_CONV_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_CONV_ID, value).apply()

    fun ensureApiKeyForLan(): String {
        val current = apiKey
        if (current.length >= MIN_LAN_KEY_LENGTH) return current
        val fresh = generateApiKey()
        apiKey = fresh
        return fresh
    }

    companion object {
        const val PREFS_NAME = "harmony_qwen4_prefs"
        const val DEFAULT_PORT = 8080
        const val MIN_LAN_KEY_LENGTH = 24
        const val MIN_CONTEXT = 1024
        const val DEFAULT_MAX_CONTEXT = 32_768
        const val MAX_CONTEXT_LIMIT = 1_048_576

        fun clampMaxContext(tokens: Int): Int = tokens.coerceIn(MIN_CONTEXT, MAX_CONTEXT_LIMIT)

        private const val KEY_PORT = "port"
        private const val KEY_LAN_ENABLED = "lan_enabled"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_CUSTOM_EXTERNAL_DIR = "custom_external_dir"
        private const val KEY_EFFORT = "reasoning_effort"
        private const val KEY_MAX_CONTEXT = "max_context"
        private const val KEY_RAM_BUDGET_MB = "ram_budget_mb"
        private const val KEY_ENABLE_SHORTLIST = "enable_shortlist"
        private const val KEY_MOE_TIER2_MODE = "moe_tier2_mode"
        private const val KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted"
        private const val KEY_WIFI_ONLY_DL = "wifi_only_downloads"
        private const val KEY_KEEP_ENGINE_LOADED = "keep_engine_loaded"
        private const val KEY_LAST_CRASH_TS = "last_handled_crash_ts"
        private const val KEY_CACHED_CPU_FALLBACK = "cached_cpu_fallback"
        private const val KEY_ENDPOINT_MODE = "endpoint_mode"
        private const val KEY_CUSTOM_ENDPOINT_URL = "custom_endpoint_url"
        private const val KEY_CUSTOM_ENDPOINT_KEY = "custom_endpoint_api_key"
        private const val KEY_LAST_STATUS_JSON = "last_status_json"
        private const val KEY_VISION_PRESET = "vision_preset"
        private const val KEY_ACTIVE_CONV_ID = "active_conversation_id"

        fun generateApiKey(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            val sb = StringBuilder("hrm_")
            for (b in bytes) {
                sb.append(String.format("%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }

        fun validateBindConfig(bindHost: String, apiKey: String): String? {
            val isLoopback = bindHost == "127.0.0.1" || bindHost == "localhost"
            if (!isLoopback && apiKey.trim().length < MIN_LAN_KEY_LENGTH) {
                return "LAN mode (0.0.0.0) requires a Bearer API key (>= $MIN_LAN_KEY_LENGTH chars)."
            }
            return null
        }
    }
}
