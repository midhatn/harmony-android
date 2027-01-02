// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.SharedPreferences
import com.harmony.qwen4.agent.AgentRecoverySettings
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import org.json.JSONObject

enum class ThemeMode {
    SYSTEM,
    DARK,
    LIGHT;

    companion object {
        fun fromName(raw: String): ThemeMode =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: SYSTEM
    }
}

enum class AppLanguage {
    SYSTEM,
    ENGLISH,
    ARABIC;

    companion object {
        fun fromName(raw: String): AppLanguage =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: SYSTEM

        fun isArabicLocaleTag(localeTag: String): Boolean {
            val norm = localeTag.trim().lowercase().replace('_', '-')
            return norm == "ar" || norm.startsWith("ar-")
        }
    }
}

enum class WebSearchProvider {
    AUTO,
    DUCKDUCKGO,
    SEARXNG,
    TAVILY;

    companion object {
        fun fromName(raw: String): WebSearchProvider =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: AUTO
    }
}

/**
 * Pruned Harmony v5.0 SharedPreferences store (`93 -> 25` `KEY_*` keys) with seamless read-through
 * migration from legacy v4.x keys and hardware-backed `SecureKeyVault` secret storage.
 */
class HarmonyPreferences(context: Context) {
    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secretVault: SecureKeyVault by lazy { SecureKeyVault(appContext) }

    // --- Consolidated JSON feature/consent store (KEY_FEATURE_FLAGS_JSON) ---
    @Synchronized
    private fun readFlagsObj(): JSONObject {
        val raw = prefs.getString(KEY_FEATURE_FLAGS_JSON, "").orEmpty().trim()
        if (raw.isEmpty()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    @Synchronized
    private fun writeFlag(name: String, value: Any) {
        val obj = readFlagsObj()
        obj.put(name, value)
        prefs.edit().putString(KEY_FEATURE_FLAGS_JSON, obj.toString()).apply()
    }

    private fun getBoolFlag(name: String, default: Boolean, legacyKey: String = name): Boolean {
        val obj = readFlagsObj()
        if (obj.has(name)) return obj.optBoolean(name, default)
        if (prefs.contains(legacyKey)) return prefs.getBoolean(legacyKey, default)
        return default
    }

    private fun getIntFlag(name: String, default: Int, legacyKey: String = name): Int {
        val obj = readFlagsObj()
        if (obj.has(name)) return obj.optInt(name, default)
        if (prefs.contains(legacyKey)) return prefs.getInt(legacyKey, default)
        return default
    }

    private fun getLongFlag(name: String, default: Long, legacyKey: String = name): Long {
        val obj = readFlagsObj()
        if (obj.has(name)) return obj.optLong(name, default)
        if (prefs.contains(legacyKey)) return prefs.getLong(legacyKey, default)
        return default
    }

    private fun getStringFlag(name: String, default: String, legacyKey: String = name): String {
        val obj = readFlagsObj()
        if (obj.has(name)) return obj.optString(name, default)
        if (prefs.contains(legacyKey)) return prefs.getString(legacyKey, default) ?: default
        return default
    }

    // --- Network & Local OpenAI /v1 API (in-app @me McpLocalServer dropped in v5.0) ---
    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var localApiServerEnabled: Boolean
        get() = getBoolFlag("local_api_server_enabled", DEFAULT_LOCAL_API_SERVER_ENABLED)
        set(value) = writeFlag("local_api_server_enabled", value)

    var lanEnabled: Boolean
        get() = prefs.getBoolean(KEY_LAN_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_LAN_ENABLED, value).apply()

    var localApiLanAccess: Boolean
        get() = lanEnabled
        set(value) {
            lanEnabled = value
        }

    val bindHost: String
        get() = if (localApiServerEnabled && lanEnabled) {
            LocalApiServerConfig.LAN_BIND_HOST
        } else {
            LocalApiServerConfig.LOOPBACK_HOST
        }

    val effectiveServiceApiKey: String
        get() = if (localApiServerEnabled) apiKey.trim() else ""

    var apiKey: String
        get() = readProtectedSecret(vaultKey = VAULT_KEY_LOCAL_API_KEY, legacyPrefKey = "api_key")
        set(value) = writeProtectedSecret(vaultKey = VAULT_KEY_LOCAL_API_KEY, legacyPrefKey = "api_key", rawValue = value)

    var selectedModelFile: String
        get() = prefs.getString(KEY_SELECTED_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SELECTED_MODEL, value).apply()

    var selectedEngramFile: String
        get() = prefs.getString(KEY_SELECTED_ENGRAM, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SELECTED_ENGRAM, value.trim()).apply()

    var onboardingDismissed: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DISMISSED, DEFAULT_ONBOARDING_DISMISSED)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_DISMISSED, value).apply()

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
        get() = getIntFlag("ram_budget_mb", 0)
        set(value) = writeFlag("ram_budget_mb", value.coerceAtLeast(0))

    var enableShortlist: Boolean
        get() = getBoolFlag("enable_shortlist", true)
        set(value) = writeFlag("enable_shortlist", value)

    var moeTier2Mode: String
        get() = getStringFlag("moe_tier2_mode", "dma40")
        set(value) = writeFlag("moe_tier2_mode", value)

    var disclaimerAccepted: Boolean
        get() = prefs.getBoolean(KEY_DISCLAIMER_ACCEPTED, false)
        set(value) = prefs.edit().putBoolean(KEY_DISCLAIMER_ACCEPTED, value).apply()

    var wifiOnlyDownloads: Boolean
        get() = getBoolFlag("wifi_only_downloads", true)
        set(value) = writeFlag("wifi_only_downloads", value)

    var keepEngineLoaded: Boolean
        get() = getBoolFlag("keep_engine_loaded", false)
        set(value) = writeFlag("keep_engine_loaded", value)

    var apiHubKeepAwake: Boolean
        get() = getBoolFlag("api_hub_keep_awake", DEFAULT_API_HUB_KEEP_AWAKE)
        set(value) = writeFlag("api_hub_keep_awake", value)

    var lastHandledCrashTimestampMs: Long
        get() = getLongFlag("last_handled_crash_ts", 0L)
        set(value) = writeFlag("last_handled_crash_ts", value)

    var cachedCpuFallback: Boolean
        get() = getBoolFlag("cached_cpu_fallback", false)
        set(value) = writeFlag("cached_cpu_fallback", value)

    var endpointModeName: String
        get() = prefs.getString(KEY_ENDPOINT_MODE, "LOCAL_NPU") ?: "LOCAL_NPU"
        set(value) = prefs.edit().putString(KEY_ENDPOINT_MODE, value).apply()

    var customEndpointUrl: String
        get() = prefs.getString(KEY_CUSTOM_ENDPOINT_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_ENDPOINT_URL, value.trim()).apply()

    var customEndpointApiKey: String
        get() = readProtectedSecret(vaultKey = VAULT_KEY_CUSTOM_ENDPOINT_KEY, legacyPrefKey = "custom_endpoint_api_key")
        set(value) = writeProtectedSecret(vaultKey = VAULT_KEY_CUSTOM_ENDPOINT_KEY, legacyPrefKey = "custom_endpoint_api_key", rawValue = value)

    private val inMemoryFallbackSecrets = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun readProtectedSecret(vaultKey: String, legacyPrefKey: String): String {
        val vaulted = runCatching { secretVault.getSecret(vaultKey) }.getOrDefault("")
        if (vaulted.isNotBlank()) {
            inMemoryFallbackSecrets.remove(vaultKey)
            if (prefs.contains(legacyPrefKey)) {
                prefs.edit().remove(legacyPrefKey).apply()
            }
            return vaulted
        }
        val inMem = inMemoryFallbackSecrets[vaultKey]
        if (!inMem.isNullOrBlank()) {
            if (prefs.contains(legacyPrefKey)) {
                prefs.edit().remove(legacyPrefKey).apply()
            }
            return inMem
        }
        val legacy = prefs.getString(legacyPrefKey, "")?.trim().orEmpty()
        if (legacy.isNotEmpty()) {
            val migrated = runCatching { secretVault.putSecret(vaultKey, legacy) }.getOrDefault(false)
            if (migrated) {
                prefs.edit().remove(legacyPrefKey).apply()
            }
        }
        return legacy
    }

    private fun writeProtectedSecret(vaultKey: String, legacyPrefKey: String, rawValue: String) {
        val clean = rawValue.trim()
        if (clean.isEmpty()) {
            inMemoryFallbackSecrets.remove(vaultKey)
            runCatching { secretVault.clearSecret(vaultKey) }
            prefs.edit().remove(legacyPrefKey).apply()
            return
        }
        val storedInVault = runCatching { secretVault.putSecret(vaultKey, clean) }.getOrDefault(false)
        // Never persist plaintext secrets into SharedPreferences XML on Keystore failure;
        // retain only in volatile process memory if hardware vault is transiently unavailable.
        prefs.edit().remove(legacyPrefKey).apply()
        if (storedInVault) {
            inMemoryFallbackSecrets.remove(vaultKey)
        } else {
            inMemoryFallbackSecrets[vaultKey] = clean
        }
    }

    var lastEngineStatusJson: String
        get() = getStringFlag("last_status_json", "")
        set(value) = writeFlag("last_status_json", value)

    var visionPresetName: String
        get() = prefs.getString(KEY_VISION_PRESET, VisionPreset.BALANCED.name) ?: VisionPreset.BALANCED.name
        set(value) = prefs.edit().putString(KEY_VISION_PRESET, value).apply()

    var hybridArabicVisionGrounding: Boolean
        get() = getBoolFlag("hybrid_arabic_vision_grounding", DEFAULT_HYBRID_ARABIC_VISION_GROUNDING)
        set(value) = writeFlag("hybrid_arabic_vision_grounding", value)

    // Consolidated Harmony v5.0 single pure-C11 OCR pack (waraqa_turath_h96_q8.q4ocr)
    var selectedWaraqaOcrPackWire: String
        get() = "turath_h96_pro"
        set(_) = Unit

    // GAP-A09 (nuqta-ocr#6): opt-in Uthmani -> Imla'i orthographic normalization
    var ocrUthmaniNormalizeEnabled: Boolean
        get() = prefs.getBoolean(KEY_OCR_UTHMANI_NORMALIZE, DEFAULT_OCR_UTHMANI_NORMALIZE)
        set(value) = prefs.edit().putBoolean(KEY_OCR_UTHMANI_NORMALIZE, value).apply()

    // Founder-Locked Keep: Arabic Typography Overlay Harmonizer (In-App Image Studio)
    var arabicTypographyHarmonizerEnabled: Boolean
        get() = getBoolFlag("arabic_typography_harmonizer", DEFAULT_ARABIC_TYPOGRAPHY_HARMONIZER)
        set(value) = writeFlag("arabic_typography_harmonizer", value)

    var autoTashkeelModeWire: String
        get() = com.harmony.qwen4.arabic.AutoTashkeelMode.fromWire(
            prefs.getString(KEY_AUTO_TASHKEEL_MODE, DEFAULT_AUTO_TASHKEEL_MODE.wire),
        ).wire
        set(value) = prefs.edit()
            .putString(KEY_AUTO_TASHKEEL_MODE, com.harmony.qwen4.arabic.AutoTashkeelMode.fromWire(value).wire)
            .apply()

    var autoTashkeelPaletteWire: String
        get() = com.harmony.qwen4.arabic.TashkeelPaletteChoice.fromWire(
            prefs.getString(KEY_AUTO_TASHKEEL_PALETTE, DEFAULT_AUTO_TASHKEEL_PALETTE.wire),
        ).wire
        set(value) = prefs.edit()
            .putString(KEY_AUTO_TASHKEEL_PALETTE, com.harmony.qwen4.arabic.TashkeelPaletteChoice.fromWire(value).wire)
            .apply()

    // Founder-Locked Keep: In-App FLUX.2-klein-4B Image Studio knobs
    var mingPromptEnhanceEnabled: Boolean
        get() = getBoolFlag("ming_prompt_enhance", DEFAULT_MING_PROMPT_ENHANCE)
        set(value) = writeFlag("ming_prompt_enhance", value)

    var imageTransparentRgbaEnabled: Boolean
        get() = getBoolFlag("image_transparent_rgba", DEFAULT_IMAGE_TRANSPARENT_RGBA)
        set(value) = writeFlag("image_transparent_rgba", value)

    var flux2SnapbackLockEnabled: Boolean
        get() = getBoolFlag("v42_flux2_snapback_lock", DEFAULT_FLUX2_SNAPBACK_LOCK)
        set(value) = writeFlag("v42_flux2_snapback_lock", value)

    var flux2FacefixEnabled: Boolean
        get() = getBoolFlag("v42_flux2_facefix", DEFAULT_FLUX2_FACEFIX)
        set(value) = writeFlag("v42_flux2_facefix", value)

    var flux2Stream2SlotEnabled: Boolean
        get() = getBoolFlag("v42_flux2_stream_2slot", DEFAULT_FLUX2_STREAM_2SLOT)
        set(value) = writeFlag("v42_flux2_stream_2slot", value)

    var flux2VaeTiledBpbEnabled: Boolean
        get() = getBoolFlag("v42_flux2_vae_tiled_bpb", DEFAULT_FLUX2_VAE_TILED_BPB)
        set(value) = writeFlag("v42_flux2_vae_tiled_bpb", value)

    var flux2VaeTilePx: Int
        get() = com.harmony.qwen4.image.Flux2StudioConfig.clampVaeTilePx(
            getIntFlag("v42_flux2_vae_tile_px", DEFAULT_FLUX2_VAE_TILE_PX),
        )
        set(value) = writeFlag(
            "v42_flux2_vae_tile_px",
            com.harmony.qwen4.image.Flux2StudioConfig.clampVaeTilePx(value),
        )

    var flux2DiffDiffusionEnabled: Boolean
        get() = getBoolFlag("v42_flux2_diff_diffusion", DEFAULT_FLUX2_DIFF_DIFFUSION)
        set(value) = writeFlag("v42_flux2_diff_diffusion", value)

    // Harmony v5.0 PR-3: TAEF2 live step preview + 4x Image Studio upscaler (stored inside KEY_FEATURE_FLAGS_JSON)
    var flux2Taef2PreviewEnabled: Boolean
        get() = getBoolFlag("v5_flux2_taef2_preview", DEFAULT_FLUX2_TAEF2_PREVIEW)
        set(value) = writeFlag("v5_flux2_taef2_preview", value)

    var flux2UpscalerChoice: com.harmony.qwen4.image.ImageUpscalerModelChoice
        get() = com.harmony.qwen4.image.ImageUpscalerModelChoice.fromWire(
            getStringFlag("v5_flux2_upscaler_choice", DEFAULT_FLUX2_UPSCALER_CHOICE.wire),
        )
        set(value) = writeFlag("v5_flux2_upscaler_choice", value.wire)

    var flux2AutoUpscale4xEnabled: Boolean
        get() = getBoolFlag("v5_flux2_auto_upscale_4x", DEFAULT_FLUX2_AUTO_UPSCALE_4X)
        set(value) = writeFlag("v5_flux2_auto_upscale_4x", value)

    // Harmony v5.0 PR-3: Offline ASR selector (TinyASR 12-dialect AR / Cohere 2.0 Nano) + 10ms CTC timestamps + hotwords
    var preferredAsrEngine: OfflineAsrEnginePreference
        get() = OfflineAsrEnginePreference.fromWire(
            getStringFlag("v5_preferred_asr_engine", DEFAULT_PREFERRED_ASR_ENGINE.wire),
        )
        set(value) = writeFlag("v5_preferred_asr_engine", value.wire)

    var asrWordTimestampsEnabled: Boolean
        get() = getBoolFlag("v5_asr_word_timestamps", DEFAULT_ASR_WORD_TIMESTAMPS)
        set(value) = writeFlag("v5_asr_word_timestamps", value)

    var asrHotwordPreset: AsrHotwordPreset
        get() = AsrHotwordPreset.fromWire(
            getStringFlag("v5_asr_hotword_preset", DEFAULT_ASR_HOTWORD_PRESET.wire),
        )
        set(value) = writeFlag("v5_asr_hotword_preset", value.wire)

    var asrCustomHotwords: String
        get() = AsrHotwordPolicy.clampCustomHotwordsInput(
            getStringFlag("v5_asr_custom_hotwords", ""),
        )
        set(value) = writeFlag("v5_asr_custom_hotwords", AsrHotwordPolicy.clampCustomHotwordsInput(value))

    var agentRestartRecoveryEnabled: Boolean
        get() = getBoolFlag(
            AgentRecoverySettings.PREF_KEY_AGENT_RESTART_RECOVERY,
            AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY,
        )
        set(value) = writeFlag(AgentRecoverySettings.PREF_KEY_AGENT_RESTART_RECOVERY, value)

    var neuralVoiceTtsEnabled: Boolean
        get() = getBoolFlag("neural_voice_tts_enabled", DEFAULT_NEURAL_VOICE_TTS_ENABLED)
        set(value) = writeFlag("neural_voice_tts_enabled", value)

    var ttsVoiceQualityModeWire: String
        get() = getStringFlag("tts_voice_quality_mode", TtsVoiceQualityMode.CONVERSATIONAL_10.wire)
        set(value) = writeFlag("tts_voice_quality_mode", value)

    var v8AutoEffortEnabled: Boolean
        get() = getBoolFlag("v8_auto_effort_enabled", DEFAULT_V8_AUTO_EFFORT)
        set(value) = writeFlag("v8_auto_effort_enabled", value)

    var v8NoiseGateEnabled: Boolean
        get() = getBoolFlag("v8_noise_gate_enabled", DEFAULT_V8_NOISE_GATE)
        set(value) = writeFlag("v8_noise_gate_enabled", value)

    var moeCacheMode: MoeCacheMode
        get() = parseMoeCacheMode(getStringFlag("v41_moe_cache_mode", DEFAULT_MOE_CACHE_MODE.wire))
        set(value) = writeFlag("v41_moe_cache_mode", value.wire)

    var aceColdMissSkipEnabled: Boolean
        get() = getBoolFlag("v41_ace_cold_miss_skip_enabled", DEFAULT_ACE_COLD_MISS_SKIP)
        set(value) = writeFlag("v41_ace_cold_miss_skip_enabled", value)

    // Voice Hexagon HMX (`dsp/q4_audio_hmx.*`) removed in v5.0 -> permanently OFF
    var voiceHexagonNpuOffloadEnabled: Boolean
        get() = false
        set(_) = Unit

    var horizonKvRefreshMode: HorizonKvRefreshMode
        get() = HorizonKvRefreshMode.fromWire(
            getStringFlag("v42_horizon_kv_refresh_mode", DEFAULT_HORIZON_KV_REFRESH_MODE.wire),
        )
        set(value) = writeFlag("v42_horizon_kv_refresh_mode", value.wire)

    var kvAeadEncryptionEnabled: Boolean
        get() = getBoolFlag("v42_kv_aead_encryption_enabled", DEFAULT_KV_AEAD_ENCRYPTION)
        set(value) = writeFlag("v42_kv_aead_encryption_enabled", value)

    var strictFastPathEnabled: Boolean
        get() = getBoolFlag("v42_strict_fastpath_enabled", DEFAULT_STRICT_FASTPATH)
        set(value) = writeFlag("v42_strict_fastpath_enabled", value)

    var fullDuplexMicConsentAccepted: Boolean
        get() = getBoolFlag("full_duplex_mic_consent_accepted", false)
        set(value) = writeFlag("full_duplex_mic_consent_accepted", value)

    var recordAudioPermissionRequested: Boolean
        get() = getBoolFlag("record_audio_permission_requested", false)
        set(value) = writeFlag("record_audio_permission_requested", value)

    var postNotificationsPermissionRequested: Boolean
        get() = getBoolFlag("post_notifications_permission_requested", false)
        set(value) = writeFlag("post_notifications_permission_requested", value)

    var audioNoteVerbatimMode: Boolean
        get() = getBoolFlag("audio_note_verbatim_mode", false)
        set(value) = writeFlag("audio_note_verbatim_mode", value)

    var neuralVoicePresetId: String
        get() = NeuralVoicePreset.fromId(getStringFlag("neural_voice_preset", NeuralVoicePreset.DEFAULT.id)).id
        set(value) = writeFlag("neural_voice_preset", NeuralVoicePreset.fromId(value).id)

    var mediaFriendlyMicMode: Boolean
        get() = getBoolFlag("media_friendly_mic_mode", false)
        set(value) = writeFlag("media_friendly_mic_mode", value)

    var activeConversationId: String
        get() = prefs.getString(KEY_ACTIVE_CONV_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_CONV_ID, value).apply()

    var swiftOverlayEnabled: Boolean
        get() = getBoolFlag("swift_overlay_enabled", false)
        set(value) = writeFlag("swift_overlay_enabled", value)

    var prefixCacheRamSlots: Int
        get() = clampPrefixCacheRamSlots(getIntFlag("prefix_cache_ram_slots", PREFIX_RAM_SLOTS_AUTO))
        set(value) = writeFlag("prefix_cache_ram_slots", clampPrefixCacheRamSlots(value))

    var moeTopK: Int
        get() = clampMoeTopK(getIntFlag("moe_top_k", DEFAULT_MOE_TOP_K))
        set(value) = writeFlag("moe_top_k", clampMoeTopK(value))

    var prefillGpuShare: Int
        get() = clampPrefillGpuShare(getIntFlag("prefill_gpu_share", DEFAULT_PREFILL_GPU_SHARE))
        set(value) = writeFlag("prefill_gpu_share", clampPrefillGpuShare(value))

    var draftAdaptiveEnabled: Boolean
        get() = getBoolFlag("draft_adaptive_enabled", DEFAULT_DRAFT_ADAPTIVE)
        set(value) = writeFlag("draft_adaptive_enabled", value)

    var draftTreeEnabled: Boolean
        get() = getBoolFlag("draft_tree_enabled", DEFAULT_DRAFT_TREE)
        set(value) = writeFlag("draft_tree_enabled", value)

    var typingPrewarmEnabled: Boolean
        get() = getBoolFlag("typing_prewarm_enabled", DEFAULT_TYPING_PREWARM)
        set(value) = writeFlag("typing_prewarm_enabled", value)

    var stateCacheEnabled: Boolean
        get() = getBoolFlag("state_cache_enabled", DEFAULT_STATE_CACHE_ENABLED)
        set(value) = writeFlag("state_cache_enabled", value)

    var selectedImagePackId: String
        get() = DEFAULT_IMAGE_PACK_ID
        set(_) = Unit

    var twoPassPrefillEnabled: Boolean
        get() = getBoolFlag("two_pass_prefill_enabled", DEFAULT_TWO_PASS_PREFILL)
        set(value) = writeFlag("two_pass_prefill_enabled", value)

    var showPerformanceStats: Boolean
        get() = getBoolFlag("show_performance_stats", DEFAULT_SHOW_PERFORMANCE_STATS)
        set(value) = writeFlag("show_performance_stats", value)

    var rsiPresetName: String
        get() = getStringFlag("rsi_preset", RsiPreset.OFF.name)
        set(value) = writeFlag("rsi_preset", value)

    var v4MigrationDismissed: Boolean
        get() = getBoolFlag("v4_migration_dismissed", false)
        set(value) = writeFlag("v4_migration_dismissed", value)

    var customProfilesJson: String
        get() = prefs.getString(KEY_CUSTOM_PROFILES_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_PROFILES_JSON, value).apply()

    var activeCustomProfileId: String
        get() = prefs.getString(KEY_ACTIVE_CUSTOM_PROFILE_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_CUSTOM_PROFILE_ID, value.trim()).apply()

    var responseStyleName: String
        get() = prefs.getString(KEY_RESPONSE_STYLE, ResponseStyle.NATURAL.name) ?: ResponseStyle.NATURAL.name
        set(value) = prefs.edit().putString(KEY_RESPONSE_STYLE, ResponseStyle.fromName(value).name).apply()

    var customInstructions: String
        get() = prefs.getString(KEY_CUSTOM_INSTRUCTIONS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_INSTRUCTIONS, clampCustomInstructions(value)).apply()

    var ttsSpeechRate: Float
        get() = clampSpeechRate(prefs.getFloat(KEY_TTS_SPEECH_RATE, DEFAULT_TTS_SPEECH_RATE))
        set(value) = prefs.edit().putFloat(KEY_TTS_SPEECH_RATE, clampSpeechRate(value)).apply()

    var customSearchEndpoint: String
        get() = searxngUrl
        set(value) {
            searxngUrl = value
        }

    var searxngUrl: String
        get() = (prefs.getString(KEY_SEARXNG_URL, null)
            ?: prefs.getString("custom_search_endpoint", "")
            ?: "").trim()
        set(value) = prefs.edit().putString(KEY_SEARXNG_URL, value.trim()).apply()

    var jsMarkdownReaderEnabled: Boolean
        get() = getBoolFlag("js_markdown_reader_enabled", DEFAULT_JS_MARKDOWN_READER_ENABLED)
        set(value) = writeFlag("js_markdown_reader_enabled", value)

    var webSearchProvider: WebSearchProvider
        get() = WebSearchProvider.fromName(
            getStringFlag("web_search_provider", DEFAULT_WEB_SEARCH_PROVIDER.name),
        )
        set(value) = writeFlag("web_search_provider", value.name)

    var tavilySearchDepth: String
        get() = clampTavilySearchDepth(getStringFlag("tavily_search_depth", DEFAULT_TAVILY_SEARCH_DEPTH))
        set(value) = writeFlag("tavily_search_depth", clampTavilySearchDepth(value))

    var serialTeamWebEnabled: Boolean
        get() = getBoolFlag("serial_team_web_enabled", DEFAULT_SERIAL_TEAM_WEB_ENABLED)
        set(value) = writeFlag("serial_team_web_enabled", value)

    var cameraConsentAccepted: Boolean
        get() = getBoolFlag("camera_consent_accepted", DEFAULT_CAMERA_CONSENT)
        set(value) = writeFlag("camera_consent_accepted", value)

    var voiceConsentAccepted: Boolean
        get() = getBoolFlag("voice_consent_accepted", DEFAULT_VOICE_CONSENT)
        set(value) = writeFlag("voice_consent_accepted", value)

    var voiceOnlineFallbackConsented: Boolean
        get() = getBoolFlag("voice_online_fallback_consented", DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT)
        set(value) = writeFlag("voice_online_fallback_consented", value)

    var webResearchConsentAccepted: Boolean
        get() = getBoolFlag("web_research_consent_accepted", DEFAULT_WEB_RESEARCH_CONSENT)
        set(value) = writeFlag("web_research_consent_accepted", value)

    var themeMode: ThemeMode
        get() = ThemeMode.fromName(prefs.getString(KEY_THEME_MODE, DEFAULT_THEME_MODE.name) ?: DEFAULT_THEME_MODE.name)
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.name).apply()

    var appLanguage: AppLanguage
        get() = AppLanguage.fromName(prefs.getString(KEY_APP_LANGUAGE, DEFAULT_APP_LANGUAGE.name) ?: DEFAULT_APP_LANGUAGE.name)
        set(value) = prefs.edit().putString(KEY_APP_LANGUAGE, value.name).apply()

    var memoryEnabled: Boolean
        get() = getBoolFlag("memory_enabled", DEFAULT_MEMORY_ENABLED)
        set(value) = writeFlag("memory_enabled", value)

    var memoryAutoLearn: Boolean
        get() = getBoolFlag("memory_auto_learn", DEFAULT_MEMORY_AUTO_LEARN)
        set(value) = writeFlag("memory_auto_learn", value)

    @Synchronized
    fun resetFeatureConsents() {
        val obj = readFlagsObj()
        obj.put("camera_consent_accepted", DEFAULT_CAMERA_CONSENT)
        obj.put("voice_consent_accepted", DEFAULT_VOICE_CONSENT)
        obj.put("voice_online_fallback_consented", DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT)
        obj.put("web_research_consent_accepted", DEFAULT_WEB_RESEARCH_CONSENT)
        obj.put("full_duplex_mic_consent_accepted", false)
        prefs.edit()
            .putString(KEY_FEATURE_FLAGS_JSON, obj.toString())
            .remove("camera_consent_accepted")
            .remove("voice_consent_accepted")
            .remove("voice_online_fallback_consented")
            .remove("web_research_consent_accepted")
            .remove("full_duplex_mic_consent_accepted")
            .apply()
    }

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
        const val DEFAULT_LOCAL_API_SERVER_ENABLED = false
        const val MIN_LAN_KEY_LENGTH = 24
        const val MIN_CONTEXT = 1024
        const val DEFAULT_MAX_CONTEXT = 32_768
        const val MAX_CONTEXT_LIMIT = 1_048_576
        const val PREFIX_RAM_SLOTS_AUTO = -1
        const val MAX_PREFIX_RAM_SLOTS = 2
        const val DEFAULT_MOE_TOP_K = 8
        const val HIGH_REASONING_MOE_TOP_K = 16
        const val MIN_MEM_TOTAL_FOR_TOP16_MB = 14_500L
        const val DEFAULT_PREFILL_GPU_SHARE = 55
        const val MAX_PREFILL_GPU_SHARE = 80
        val PREFILL_GPU_SHARE_PRESETS: List<Int> = listOf(0, 35, 50, 55, 65)
        const val DEFAULT_DRAFT_ADAPTIVE = false
        const val DEFAULT_DRAFT_TREE = true
        const val DEFAULT_TYPING_PREWARM = true
        const val DEFAULT_STATE_CACHE_ENABLED = true
        const val DEFAULT_STATE_CACHE_MAX_MB = 2048
        const val STATE_CACHE_MIN_FREE_BYTES: Long = 4L * 1024L * 1024L * 1024L
        const val DEFAULT_IMAGE_PACK_ID = "flux2_klein_4b_qmax"
        const val DEFAULT_TWO_PASS_PREFILL = true
        const val DEFAULT_TWO_PASS_K_SUPER = 2048
        const val DEFAULT_SHOW_PERFORMANCE_STATS = false
        const val DEFAULT_API_HUB_KEEP_AWAKE = false
        const val DEFAULT_CAMERA_CONSENT = false
        const val DEFAULT_VOICE_CONSENT = false
        const val DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT = false
        const val DEFAULT_WEB_RESEARCH_CONSENT = false
        val DEFAULT_THEME_MODE: ThemeMode = ThemeMode.SYSTEM
        val DEFAULT_APP_LANGUAGE: AppLanguage = AppLanguage.SYSTEM
        val DEFAULT_WEB_SEARCH_PROVIDER: WebSearchProvider = WebSearchProvider.AUTO
        const val DEFAULT_TAVILY_SEARCH_DEPTH = "basic"
        const val DEFAULT_SERIAL_TEAM_WEB_ENABLED = false
        const val DEFAULT_JS_MARKDOWN_READER_ENABLED = true
        const val DEFAULT_ONBOARDING_DISMISSED = false
        const val DEFAULT_MEMORY_ENABLED = true
        const val DEFAULT_MEMORY_AUTO_LEARN = true
        const val DEFAULT_HYBRID_ARABIC_VISION_GROUNDING = true
        const val DEFAULT_OCR_UTHMANI_NORMALIZE = false
        const val DEFAULT_NEURAL_VOICE_TTS_ENABLED = false
        const val DEFAULT_ARABIC_TYPOGRAPHY_HARMONIZER = true
        val DEFAULT_AUTO_TASHKEEL_MODE: com.harmony.qwen4.arabic.AutoTashkeelMode =
            com.harmony.qwen4.arabic.AutoTashkeelMode.OFF
        val DEFAULT_AUTO_TASHKEEL_PALETTE: com.harmony.qwen4.arabic.TashkeelPaletteChoice =
            com.harmony.qwen4.arabic.TashkeelPaletteChoice.AUTO
        const val DEFAULT_MING_PROMPT_ENHANCE = true
        const val DEFAULT_IMAGE_TRANSPARENT_RGBA = false
        const val DEFAULT_FLUX2_SNAPBACK_LOCK = true
        const val DEFAULT_FLUX2_FACEFIX = false
        const val DEFAULT_FLUX2_STREAM_2SLOT = false
        const val DEFAULT_FLUX2_VAE_TILED_BPB = false
        const val DEFAULT_FLUX2_VAE_TILE_PX = 0
        const val DEFAULT_FLUX2_DIFF_DIFFUSION = false
        const val DEFAULT_FLUX2_TAEF2_PREVIEW = true
        val DEFAULT_FLUX2_UPSCALER_CHOICE: com.harmony.qwen4.image.ImageUpscalerModelChoice =
            com.harmony.qwen4.image.ImageUpscalerModelChoice.DEFAULT
        const val DEFAULT_FLUX2_AUTO_UPSCALE_4X = false
        val DEFAULT_PREFERRED_ASR_ENGINE: OfflineAsrEnginePreference = OfflineAsrEnginePreference.DEFAULT
        const val DEFAULT_ASR_WORD_TIMESTAMPS = true
        val DEFAULT_ASR_HOTWORD_PRESET: AsrHotwordPreset = AsrHotwordPreset.DEFAULT
        const val DEFAULT_V8_AUTO_EFFORT = true
        const val DEFAULT_V8_NOISE_GATE = true
        val DEFAULT_MOE_CACHE_MODE: MoeCacheMode = MoeCacheMode.LOSSLESS
        // Harmony v5.0 Rule-1 Silicon Default: Q4AC-GSP + Auto PD-LRU (native q4_engine_attach_ace_gsp
        // auto-enables PD-LRU kappa=2.5 when Q4_ACE_GSP_PATH is verified & Q4_CECAR_MODE is unset;
        // fail-closed OFF when no verified GSP table is on disk, AR ACE hard-off, Sacred Quran b=0 locked).
        const val DEFAULT_ACE_COLD_MISS_SKIP = true
        const val DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD =
            VoiceNpuStatusResolver.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD
        val DEFAULT_HORIZON_KV_REFRESH_MODE: HorizonKvRefreshMode = HorizonKvRefreshMode.DEFAULT
        const val DEFAULT_KV_AEAD_ENCRYPTION = true
        const val DEFAULT_STRICT_FASTPATH = false

        fun parseMoeCacheMode(raw: String?): MoeCacheMode = MoeCacheMode.fromWire(raw)

        fun resolveEffectiveV8AutoEffort(
            reasoningEffort: String,
            prefAutoEffortEnabled: Boolean,
        ): Boolean {
            val norm = reasoningEffort.trim().lowercase(java.util.Locale.ROOT)
            if (norm == "auto") return true
            if (norm == "off" || norm == "none") return false
            return prefAutoEffortEnabled
        }

        fun clampTavilySearchDepth(raw: String): String =
            if (raw.trim().equals("advanced", ignoreCase = true)) "advanced" else DEFAULT_TAVILY_SEARCH_DEPTH

        fun maskApiKey(rawKey: String): String = SecureKeyVault.maskApiKey(rawKey)
        const val DEFAULT_TTS_SPEECH_RATE = 1.0f
        const val MIN_TTS_SPEECH_RATE = 0.85f
        const val MAX_TTS_SPEECH_RATE = 1.5f
        const val MAX_CUSTOM_INSTRUCTIONS_CHARS = 1500
        val TTS_SPEECH_RATE_PRESETS: List<Float> = listOf(0.85f, 1.0f, 1.25f, 1.5f)
        const val TYPING_PREWARM_DEBOUNCE_MS = 350L
        const val TYPING_PREWARM_MIN_CHARS = 24

        fun clampSpeechRate(rate: Float): Float =
            if (rate.isNaN() || rate.isInfinite()) DEFAULT_TTS_SPEECH_RATE
            else rate.coerceIn(MIN_TTS_SPEECH_RATE, MAX_TTS_SPEECH_RATE)

        fun nextSpeechRate(current: Float): Float = when {
            current < 0.95f -> 1.0f
            current < 1.15f -> 1.25f
            current < 1.40f -> 1.5f
            else -> 0.85f
        }

        fun formatSpeechRate(rate: Float): String {
            val r = clampSpeechRate(rate)
            return when {
                kotlin.math.abs(r - 0.85f) < 0.03f -> "0.85×"
                kotlin.math.abs(r - 1.0f) < 0.03f -> "1.0×"
                kotlin.math.abs(r - 1.25f) < 0.03f -> "1.25×"
                kotlin.math.abs(r - 1.5f) < 0.03f -> "1.5×"
                else -> String.format(java.util.Locale.US, "%.2f×", r)
            }
        }

        fun clampCustomInstructions(raw: String): String =
            raw.trim().take(MAX_CUSTOM_INSTRUCTIONS_CHARS)

        fun clampTwoPassKSuper(kSuper: Int): Int = when (kSuper) {
            512, 1024, 2048 -> kSuper
            else -> DEFAULT_TWO_PASS_K_SUPER
        }

        fun clampStateCacheMaxMb(maxMb: Int): Int = maxMb.coerceIn(64, 16_384)

        fun isEffectiveStateCacheEnabled(prefEnabled: Boolean, availableBytes: Long): Boolean {
            if (!prefEnabled) return false
            if (availableBytes < 0L) return true
            return availableBytes >= STATE_CACHE_MIN_FREE_BYTES
        }

        fun clampMaxContext(tokens: Int): Int = tokens.coerceIn(MIN_CONTEXT, MAX_CONTEXT_LIMIT)

        fun clampPrefixCacheRamSlots(slots: Int): Int =
            if (slots < 0) PREFIX_RAM_SLOTS_AUTO else slots.coerceIn(0, MAX_PREFIX_RAM_SLOTS)

        fun clampMoeTopK(topK: Int): Int =
            if (topK == HIGH_REASONING_MOE_TOP_K) HIGH_REASONING_MOE_TOP_K else DEFAULT_MOE_TOP_K

        fun isTop16Allowed(memTotalMb: Long): Boolean = memTotalMb >= MIN_MEM_TOTAL_FOR_TOP16_MB

        fun resolveEffectiveMoeTopK(requestedTopK: Int, memTotalMb: Long): Int =
            if (clampMoeTopK(requestedTopK) == HIGH_REASONING_MOE_TOP_K && isTop16Allowed(memTotalMb)) {
                HIGH_REASONING_MOE_TOP_K
            } else {
                DEFAULT_MOE_TOP_K
            }

        fun clampPrefillGpuShare(pct: Int): Int = pct.coerceIn(0, MAX_PREFILL_GPU_SHARE)

        // Hardware Keystore vault keys (zero plaintext SharedPreferences storage for secrets)
        private const val VAULT_KEY_LOCAL_API_KEY = "local_api_key"
        private const val VAULT_KEY_CUSTOM_ENDPOINT_KEY = "custom_endpoint_api_key"

        // Exactly 25 persisted SharedPreferences keys (pruned from 93 in Harmony v5.0)
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_ONBOARDING_DISMISSED = "onboarding_dismissed"
        private const val KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted"
        private const val KEY_ACTIVE_CONV_ID = "active_conversation_id"
        private const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_SELECTED_ENGRAM = "selected_engram_file"
        private const val KEY_CUSTOM_EXTERNAL_DIR = "custom_external_dir"
        private const val KEY_CUSTOM_PROFILES_JSON = "custom_profiles_json"
        private const val KEY_ACTIVE_CUSTOM_PROFILE_ID = "active_custom_profile_id"
        private const val KEY_EFFORT = "reasoning_effort"
        private const val KEY_MAX_CONTEXT = "max_context"
        private const val KEY_VISION_PRESET = "vision_preset"
        private const val KEY_OCR_UTHMANI_NORMALIZE = "ocr_uthmani_normalize"
        private const val KEY_AUTO_TASHKEEL_MODE = "v41_auto_tashkeel_mode"
        private const val KEY_AUTO_TASHKEEL_PALETTE = "v41_auto_tashkeel_palette"
        private const val KEY_RESPONSE_STYLE = "response_style"
        private const val KEY_CUSTOM_INSTRUCTIONS = "custom_instructions"
        private const val KEY_TTS_SPEECH_RATE = "tts_speech_rate"
        private const val KEY_PORT = "port"
        private const val KEY_LAN_ENABLED = "lan_enabled"
        private const val KEY_ENDPOINT_MODE = "endpoint_mode"
        private const val KEY_CUSTOM_ENDPOINT_URL = "custom_endpoint_url"
        private const val KEY_SEARXNG_URL = "searxng_url"
        private const val KEY_FEATURE_FLAGS_JSON = "v5_feature_flags_json"

        fun generateApiKey(): String = LocalApiServerConfig.generateBearerToken256()

        fun validateBindConfig(bindHost: String, apiKey: String): String? {
            val isLoopback = bindHost == "127.0.0.1" || bindHost == "localhost"
            if (!isLoopback && apiKey.trim().length < MIN_LAN_KEY_LENGTH) {
                return "LAN mode (0.0.0.0) requires a Bearer API key (>= $MIN_LAN_KEY_LENGTH chars)."
            }
            return null
        }
    }
}
