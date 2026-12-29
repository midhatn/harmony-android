// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.SharedPreferences
import com.harmony.qwen4.agent.AgentRecoverySettings
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.VoiceNpuStatusResolver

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
 * Lightweight SharedPreferences configuration shared across UI and :engine startup intents.
 */
class HarmonyPreferences(context: Context) {
    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secretVault: SecureKeyVault by lazy { SecureKeyVault(appContext) }

    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var localApiServerEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOCAL_API_SERVER_ENABLED, DEFAULT_LOCAL_API_SERVER_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_LOCAL_API_SERVER_ENABLED, value).apply()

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
        get() = readProtectedSecret(vaultKey = VAULT_KEY_LOCAL_API_KEY, legacyPrefKey = KEY_API_KEY)
        set(value) = writeProtectedSecret(vaultKey = VAULT_KEY_LOCAL_API_KEY, legacyPrefKey = KEY_API_KEY, rawValue = value)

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

    var apiHubKeepAwake: Boolean
        get() = prefs.getBoolean(KEY_API_HUB_KEEP_AWAKE, DEFAULT_API_HUB_KEEP_AWAKE)
        set(value) = prefs.edit().putBoolean(KEY_API_HUB_KEEP_AWAKE, value).apply()

    var mcpServerEnabled: Boolean
        get() = prefs.getBoolean(KEY_MCP_SERVER_ENABLED, DEFAULT_MCP_SERVER_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_MCP_SERVER_ENABLED, value).apply()

    var mcpServerPort: Int
        get() = prefs.getInt(KEY_MCP_SERVER_PORT, DEFAULT_MCP_SERVER_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_MCP_SERVER_PORT, value.coerceIn(1024, 65535)).apply()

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
        get() = readProtectedSecret(vaultKey = VAULT_KEY_CUSTOM_ENDPOINT_KEY, legacyPrefKey = KEY_CUSTOM_ENDPOINT_KEY)
        set(value) = writeProtectedSecret(vaultKey = VAULT_KEY_CUSTOM_ENDPOINT_KEY, legacyPrefKey = KEY_CUSTOM_ENDPOINT_KEY, rawValue = value)

    var appFunctionsEnabled: Boolean
        get() = prefs.getBoolean(KEY_APP_FUNCTIONS_ENABLED, DEFAULT_APP_FUNCTIONS_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_APP_FUNCTIONS_ENABLED, value).apply()

    private fun readProtectedSecret(vaultKey: String, legacyPrefKey: String): String {
        val vaulted = runCatching { secretVault.getSecret(vaultKey) }.getOrDefault("")
        if (vaulted.isNotBlank()) {
            // Scrub any leftover legacy plaintext entry from harmony_qwen4_prefs.xml
            if (prefs.contains(legacyPrefKey)) {
                prefs.edit().remove(legacyPrefKey).apply()
            }
            return vaulted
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
            runCatching { secretVault.clearSecret(vaultKey) }
            prefs.edit().remove(legacyPrefKey).apply()
            return
        }
        val storedInVault = runCatching { secretVault.putSecret(vaultKey, clean) }.getOrDefault(false)
        if (storedInVault) {
            prefs.edit().remove(legacyPrefKey).apply()
        } else {
            // Only fallback if hardware Keystore is completely unavailable (e.g., broken OEM HAL)
            prefs.edit().putString(legacyPrefKey, clean).apply()
        }
    }

    var lastEngineStatusJson: String
        get() = prefs.getString(KEY_LAST_STATUS_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_STATUS_JSON, value).apply()

    var visionPresetName: String
        get() = prefs.getString(KEY_VISION_PRESET, VisionPreset.BALANCED.name) ?: VisionPreset.BALANCED.name
        set(value) = prefs.edit().putString(KEY_VISION_PRESET, value).apply()

    var hybridArabicVisionGrounding: Boolean
        get() = prefs.getBoolean(KEY_HYBRID_ARABIC_VISION_GROUNDING, DEFAULT_HYBRID_ARABIC_VISION_GROUNDING)
        set(value) = prefs.edit().putBoolean(KEY_HYBRID_ARABIC_VISION_GROUNDING, value).apply()

    var selectedWaraqaOcrPackWire: String
        get() = prefs.getString(KEY_SELECTED_WARAQA_OCR_PACK, "day_one_v1") ?: "day_one_v1"
        set(value) = prefs.edit().putString(KEY_SELECTED_WARAQA_OCR_PACK, value.trim().ifBlank { "day_one_v1" }).apply()

    // GAP-A09 (nuqta-ocr#6): opt-in Uthmani -> Imla'i orthographic normalization in libharmony_ocr_engine.so
    var ocrUthmaniNormalizeEnabled: Boolean
        get() = prefs.getBoolean(KEY_OCR_UTHMANI_NORMALIZE, DEFAULT_OCR_UTHMANI_NORMALIZE)
        set(value) = prefs.edit().putBoolean(KEY_OCR_UTHMANI_NORMALIZE, value).apply()

    var arabicTypographyHarmonizerEnabled: Boolean
        get() = prefs.getBoolean(KEY_ARABIC_TYPOGRAPHY_HARMONIZER, DEFAULT_ARABIC_TYPOGRAPHY_HARMONIZER)
        set(value) = prefs.edit().putBoolean(KEY_ARABIC_TYPOGRAPHY_HARMONIZER, value).apply()

    // v4.1 Live Arabic Auto-Tashkeel (TashkeelKitab-Harmony) mode & COLR/CPAL palette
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

    var mingPromptEnhanceEnabled: Boolean
        get() = prefs.getBoolean(KEY_MING_PROMPT_ENHANCE, DEFAULT_MING_PROMPT_ENHANCE)
        set(value) = prefs.edit().putBoolean(KEY_MING_PROMPT_ENHANCE, value).apply()

    var imageTransparentRgbaEnabled: Boolean
        get() = prefs.getBoolean(KEY_IMAGE_TRANSPARENT_RGBA, DEFAULT_IMAGE_TRANSPARENT_RGBA)
        set(value) = prefs.edit().putBoolean(KEY_IMAGE_TRANSPARENT_RGBA, value).apply()

    var flux2SnapbackLockEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLUX2_SNAPBACK_LOCK, DEFAULT_FLUX2_SNAPBACK_LOCK)
        set(value) = prefs.edit().putBoolean(KEY_FLUX2_SNAPBACK_LOCK, value).apply()

    var flux2FacefixEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLUX2_FACEFIX, DEFAULT_FLUX2_FACEFIX)
        set(value) = prefs.edit().putBoolean(KEY_FLUX2_FACEFIX, value).apply()

    var flux2Stream2SlotEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLUX2_STREAM_2SLOT, DEFAULT_FLUX2_STREAM_2SLOT)
        set(value) = prefs.edit().putBoolean(KEY_FLUX2_STREAM_2SLOT, value).apply()

    var flux2VaeTiledBpbEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLUX2_VAE_TILED_BPB, DEFAULT_FLUX2_VAE_TILED_BPB)
        set(value) = prefs.edit().putBoolean(KEY_FLUX2_VAE_TILED_BPB, value).apply()

    var flux2VaeTilePx: Int
        get() = com.harmony.qwen4.image.Flux2StudioConfig.clampVaeTilePx(
            prefs.getInt(KEY_FLUX2_VAE_TILE_PX, DEFAULT_FLUX2_VAE_TILE_PX),
        )
        set(value) = prefs.edit().putInt(
            KEY_FLUX2_VAE_TILE_PX,
            com.harmony.qwen4.image.Flux2StudioConfig.clampVaeTilePx(value),
        ).apply()

    var flux2DiffDiffusionEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLUX2_DIFF_DIFFUSION, DEFAULT_FLUX2_DIFF_DIFFUSION)
        set(value) = prefs.edit().putBoolean(KEY_FLUX2_DIFF_DIFFUSION, value).apply()

    var agentRestartRecoveryEnabled: Boolean
        get() = prefs.getBoolean(
            AgentRecoverySettings.PREF_KEY_AGENT_RESTART_RECOVERY,
            AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY,
        )
        set(value) = prefs.edit().putBoolean(AgentRecoverySettings.PREF_KEY_AGENT_RESTART_RECOVERY, value).apply()

    var neuralVoiceTtsEnabled: Boolean
        get() = prefs.getBoolean(KEY_NEURAL_VOICE_TTS_ENABLED, DEFAULT_NEURAL_VOICE_TTS_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_NEURAL_VOICE_TTS_ENABLED, value).apply()

    var ttsVoiceQualityModeWire: String
        get() = prefs.getString(KEY_TTS_VOICE_QUALITY_MODE, TtsVoiceQualityMode.CONVERSATIONAL_10.wire)
            ?: TtsVoiceQualityMode.CONVERSATIONAL_10.wire
        set(value) = prefs.edit().putString(KEY_TTS_VOICE_QUALITY_MODE, value).apply()

    // V8 Supertonic-3 (model_kind=5, 44.1 kHz) steps: 5 (Fast default) vs 8 (High Quality in DevOps)
    var supertonic3Steps: Int
        get() = clampSupertonic3Steps(prefs.getInt(KEY_SUPERTONIC3_STEPS, DEFAULT_SUPERTONIC3_STEPS))
        set(value) = prefs.edit().putInt(KEY_SUPERTONIC3_STEPS, clampSupertonic3Steps(value)).apply()

    // V8 Engine Intelligence & Fastpath knobs (all toggleable cleanly inside Developer Options)
    var v8ReflexFastpathEnabled: Boolean
        get() = prefs.getBoolean(KEY_V8_REFLEX_FASTPATH, DEFAULT_V8_REFLEX_FASTPATH)
        set(value) = prefs.edit().putBoolean(KEY_V8_REFLEX_FASTPATH, value).apply()

    var v8AutoEffortEnabled: Boolean
        get() = prefs.getBoolean(KEY_V8_AUTO_EFFORT, DEFAULT_V8_AUTO_EFFORT)
        set(value) = prefs.edit().putBoolean(KEY_V8_AUTO_EFFORT, value).apply()

    var v8NoiseGateEnabled: Boolean
        get() = prefs.getBoolean(KEY_V8_NOISE_GATE, DEFAULT_V8_NOISE_GATE)
        set(value) = prefs.edit().putBoolean(KEY_V8_NOISE_GATE, value).apply()

    var v8NotesDbEnabled: Boolean
        get() = prefs.getBoolean(KEY_V8_NOTES_DB, DEFAULT_V8_NOTES_DB)
        set(value) = prefs.edit().putBoolean(KEY_V8_NOTES_DB, value).apply()

    // Harmony v4.1 Developer & Engine Tools controls (strictly inside Developer Options)
    var moeCacheMode: MoeCacheMode
        get() = parseMoeCacheMode(prefs.getString(KEY_MOE_CACHE_MODE, DEFAULT_MOE_CACHE_MODE.wire))
        set(value) = prefs.edit().putString(KEY_MOE_CACHE_MODE, value.wire).apply()

    var aceColdMissSkipEnabled: Boolean
        get() = prefs.getBoolean(KEY_ACE_COLD_MISS_SKIP, DEFAULT_ACE_COLD_MISS_SKIP)
        set(value) = prefs.edit().putBoolean(KEY_ACE_COLD_MISS_SKIP, value).apply()

    var voiceHexagonNpuOffloadEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_HEXAGON_NPU_OFFLOAD, DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_HEXAGON_NPU_OFFLOAD, value).apply()

    // Harmony v4.2 HorizonKV v0.5.1 + Ephemeral AEAD + [q4:perf] Strict Gate (Developer Options ONLY)
    var horizonKvRefreshMode: HorizonKvRefreshMode
        get() = HorizonKvRefreshMode.fromWire(prefs.getString(KEY_HORIZON_KV_REFRESH_MODE, DEFAULT_HORIZON_KV_REFRESH_MODE.wire))
        set(value) = prefs.edit().putString(KEY_HORIZON_KV_REFRESH_MODE, value.wire).apply()

    var kvAeadEncryptionEnabled: Boolean
        get() = prefs.getBoolean(KEY_KV_AEAD_ENCRYPTION, DEFAULT_KV_AEAD_ENCRYPTION)
        set(value) = prefs.edit().putBoolean(KEY_KV_AEAD_ENCRYPTION, value).apply()

    var strictFastPathEnabled: Boolean
        get() = prefs.getBoolean(KEY_STRICT_FASTPATH, DEFAULT_STRICT_FASTPATH)
        set(value) = prefs.edit().putBoolean(KEY_STRICT_FASTPATH, value).apply()

    var fullDuplexMicConsentAccepted: Boolean
        get() = prefs.getBoolean(KEY_FULL_DUPLEX_MIC_CONSENT, false)
        set(value) = prefs.edit().putBoolean(KEY_FULL_DUPLEX_MIC_CONSENT, value).apply()

    var recordAudioPermissionRequested: Boolean
        get() = prefs.getBoolean(KEY_RECORD_AUDIO_PERM_REQUESTED, false)
        set(value) = prefs.edit().putBoolean(KEY_RECORD_AUDIO_PERM_REQUESTED, value).apply()

    var postNotificationsPermissionRequested: Boolean
        get() = prefs.getBoolean(KEY_POST_NOTIFICATIONS_PERM_REQUESTED, false)
        set(value) = prefs.edit().putBoolean(KEY_POST_NOTIFICATIONS_PERM_REQUESTED, value).apply()

    // SAF voice-note / interview transcription style: false = clean (default), true = verbatim (",verbatim")
    var audioNoteVerbatimMode: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_NOTE_VERBATIM_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_AUDIO_NOTE_VERBATIM_MODE, value).apply()

    // Selected built-in synthetic voice preset for Audar-TTS-V1-Flash (demo_male_1..3, demo_female_1..3)
    var neuralVoicePresetId: String
        get() = NeuralVoicePreset.fromId(prefs.getString(KEY_NEURAL_VOICE_PRESET, NeuralVoicePreset.DEFAULT.id)).id
        set(value) = prefs.edit().putString(KEY_NEURAL_VOICE_PRESET, NeuralVoicePreset.fromId(value).id).apply()

    // AUD-01 opt-in Media-Friendly Mic Mode (VOICE_RECOGNITION + AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK + pause-mic-during-TTS)
    var mediaFriendlyMicMode: Boolean
        get() = prefs.getBoolean(KEY_MEDIA_FRIENDLY_MIC_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_MEDIA_FRIENDLY_MIC_MODE, value).apply()

    var activeConversationId: String
        get() = prefs.getString(KEY_ACTIVE_CONV_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_CONV_ID, value).apply()

    // V1.1 / v0.4.0 Wave-13B / 14C-1 / 15B engine knobs (0 JNI ABI changes)
    var swiftOverlayEnabled: Boolean
        get() = prefs.getBoolean(KEY_SWIFT_OVERLAY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SWIFT_OVERLAY_ENABLED, value).apply()

    var prefixCacheRamSlots: Int
        get() = clampPrefixCacheRamSlots(prefs.getInt(KEY_PREFIX_CACHE_RAM_SLOTS, PREFIX_RAM_SLOTS_AUTO))
        set(value) = prefs.edit().putInt(KEY_PREFIX_CACHE_RAM_SLOTS, clampPrefixCacheRamSlots(value)).apply()

    var moeTopK: Int
        get() = clampMoeTopK(prefs.getInt(KEY_MOE_TOP_K, DEFAULT_MOE_TOP_K))
        set(value) = prefs.edit().putInt(KEY_MOE_TOP_K, clampMoeTopK(value)).apply()

    var prefillGpuShare: Int
        get() = clampPrefillGpuShare(prefs.getInt(KEY_PREFILL_GPU_SHARE, DEFAULT_PREFILL_GPU_SHARE))
        set(value) = prefs.edit().putInt(KEY_PREFILL_GPU_SHARE, clampPrefillGpuShare(value)).apply()

    var draftAdaptiveEnabled: Boolean
        get() = prefs.getBoolean(KEY_DRAFT_ADAPTIVE_ENABLED, DEFAULT_DRAFT_ADAPTIVE)
        set(value) = prefs.edit().putBoolean(KEY_DRAFT_ADAPTIVE_ENABLED, value).apply()

    var draftTreeEnabled: Boolean
        get() = prefs.getBoolean(KEY_DRAFT_TREE_ENABLED, DEFAULT_DRAFT_TREE)
        set(value) = prefs.edit().putBoolean(KEY_DRAFT_TREE_ENABLED, value).apply()

    var typingPrewarmEnabled: Boolean
        get() = prefs.getBoolean(KEY_TYPING_PREWARM_ENABLED, DEFAULT_TYPING_PREWARM)
        set(value) = prefs.edit().putBoolean(KEY_TYPING_PREWARM_ENABLED, value).apply()

    var stateCacheEnabled: Boolean
        get() = prefs.getBoolean(KEY_STATE_CACHE_ENABLED, DEFAULT_STATE_CACHE_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_STATE_CACHE_ENABLED, value).apply()

    var selectedImagePackId: String
        get() = prefs.getString(KEY_SELECTED_IMAGE_PACK_ID, DEFAULT_IMAGE_PACK_ID)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_IMAGE_PACK_ID
        set(value) = prefs.edit().putString(KEY_SELECTED_IMAGE_PACK_ID, value.trim().ifBlank { DEFAULT_IMAGE_PACK_ID }).apply()

    var twoPassPrefillEnabled: Boolean
        get() = prefs.getBoolean(KEY_TWO_PASS_PREFILL_ENABLED, DEFAULT_TWO_PASS_PREFILL)
        set(value) = prefs.edit().putBoolean(KEY_TWO_PASS_PREFILL_ENABLED, value).apply()

    var showPerformanceStats: Boolean
        get() = prefs.getBoolean(KEY_SHOW_PERFORMANCE_STATS, DEFAULT_SHOW_PERFORMANCE_STATS)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_PERFORMANCE_STATS, value).apply()

    var rsiPresetName: String
        get() = prefs.getString(KEY_RSI_PRESET, RsiPreset.OFF.name) ?: RsiPreset.OFF.name
        set(value) = prefs.edit().putString(KEY_RSI_PRESET, value).apply()

    var v4MigrationDismissed: Boolean
        get() = prefs.getBoolean(KEY_V4_MIGRATION_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_V4_MIGRATION_DISMISSED, value).apply()

    // Bring Your Own Model (BYOM — locked bundled engine only; zero engine .so override keys!)
    var customProfilesJson: String
        get() = prefs.getString(KEY_CUSTOM_PROFILES_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_PROFILES_JSON, value).apply()

    var activeCustomProfileId: String
        get() = prefs.getString(KEY_ACTIVE_CUSTOM_PROFILE_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_CUSTOM_PROFILE_ID, value.trim()).apply()

    // Personalization & Live Voice (Claude Styles + ChatGPT Custom Instructions + TTS speed)
    var responseStyleName: String
        get() = prefs.getString(KEY_RESPONSE_STYLE, ResponseStyle.NATURAL.name) ?: ResponseStyle.NATURAL.name
        set(value) = prefs.edit().putString(KEY_RESPONSE_STYLE, ResponseStyle.fromName(value).name).apply()

    var customInstructions: String
        get() = prefs.getString(KEY_CUSTOM_INSTRUCTIONS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_INSTRUCTIONS, clampCustomInstructions(value)).apply()

    var ttsSpeechRate: Float
        get() = clampSpeechRate(prefs.getFloat(KEY_TTS_SPEECH_RATE, DEFAULT_TTS_SPEECH_RATE))
        set(value) = prefs.edit().putFloat(KEY_TTS_SPEECH_RATE, clampSpeechRate(value)).apply()

    // Optional Custom Search Endpoint / BYO SearXNG Instance URL (100% free self-hosted)
    var customSearchEndpoint: String
        get() = prefs.getString(KEY_CUSTOM_SEARCH_ENDPOINT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_SEARCH_ENDPOINT, value.trim()).apply()

    var searxngUrl: String
        get() = (prefs.getString(KEY_SEARXNG_URL, null) ?: customSearchEndpoint).trim()
        set(value) {
            val clean = value.trim()
            prefs.edit()
                .putString(KEY_SEARXNG_URL, clean)
                .putString(KEY_CUSTOM_SEARCH_ENDPOINT, clean)
                .apply()
        }

    // Free zero-key JS Markdown Reader (r.jina.ai) automatic SPA fallback (default ON when Web Research is consented)
    var jsMarkdownReaderEnabled: Boolean
        get() = prefs.getBoolean(KEY_JS_MARKDOWN_READER_ENABLED, DEFAULT_JS_MARKDOWN_READER_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_JS_MARKDOWN_READER_ENABLED, value).apply()

    // Hybrid Web Search Provider (Auto: Tavily primary -> DuckDuckGo fallback; or Tavily / DuckDuckGo)
    var webSearchProvider: WebSearchProvider
        get() = WebSearchProvider.fromName(
            prefs.getString(KEY_WEB_SEARCH_PROVIDER, DEFAULT_WEB_SEARCH_PROVIDER.name)
                ?: DEFAULT_WEB_SEARCH_PROVIDER.name,
        )
        set(value) = prefs.edit().putString(KEY_WEB_SEARCH_PROVIDER, value.name).apply()

    var tavilySearchDepth: String
        get() = clampTavilySearchDepth(prefs.getString(KEY_TAVILY_SEARCH_DEPTH, DEFAULT_TAVILY_SEARCH_DEPTH) ?: DEFAULT_TAVILY_SEARCH_DEPTH)
        set(value) = prefs.edit().putString(KEY_TAVILY_SEARCH_DEPTH, clampTavilySearchDepth(value)).apply()

    // Opt-in toggle allowing Serial Agents (/team) to run pre-plan web grounding when Web Research consent is accepted (strictly OFF by default so Agent Team stays offline)
    var serialTeamWebEnabled: Boolean
        get() = prefs.getBoolean(KEY_SERIAL_TEAM_WEB_ENABLED, DEFAULT_SERIAL_TEAM_WEB_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_SERIAL_TEAM_WEB_ENABLED, value).apply()

    // First-time prominent disclosure consents (Play Store transparency — all default false)
    var cameraConsentAccepted: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_CONSENT, DEFAULT_CAMERA_CONSENT)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_CONSENT, value).apply()

    var voiceConsentAccepted: Boolean
        get() = prefs.getBoolean(KEY_VOICE_CONSENT, DEFAULT_VOICE_CONSENT)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_CONSENT, value).apply()

    // Explicit opt-in consent to route voice audio to Android's system speech servers when an
    // offline speech pack is unavailable (strictly OFF by default, ALWAYS overridden in Incognito!)
    var voiceOnlineFallbackConsented: Boolean
        get() = prefs.getBoolean(KEY_VOICE_ONLINE_FALLBACK_CONSENT, DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_ONLINE_FALLBACK_CONSENT, value).apply()

    var webResearchConsentAccepted: Boolean
        get() = prefs.getBoolean(KEY_WEB_RESEARCH_CONSENT, DEFAULT_WEB_RESEARCH_CONSENT)
        set(value) = prefs.edit().putBoolean(KEY_WEB_RESEARCH_CONSENT, value).apply()

    // Appearance & Per-App Language (both default to SYSTEM!)
    var themeMode: ThemeMode
        get() = ThemeMode.fromName(prefs.getString(KEY_THEME_MODE, DEFAULT_THEME_MODE.name) ?: DEFAULT_THEME_MODE.name)
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.name).apply()

    var appLanguage: AppLanguage
        get() = AppLanguage.fromName(prefs.getString(KEY_APP_LANGUAGE, DEFAULT_APP_LANGUAGE.name) ?: DEFAULT_APP_LANGUAGE.name)
        set(value) = prefs.edit().putString(KEY_APP_LANGUAGE, value.name).apply()

    // On-device Memory & Rules toggles (100% local, zero cloud sync)
    var memoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_ENABLED, DEFAULT_MEMORY_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_MEMORY_ENABLED, value).apply()

    var memoryAutoLearn: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_AUTO_LEARN, DEFAULT_MEMORY_AUTO_LEARN)
        set(value) = prefs.edit().putBoolean(KEY_MEMORY_AUTO_LEARN, value).apply()

    fun resetFeatureConsents() {
        prefs.edit()
            .putBoolean(KEY_CAMERA_CONSENT, DEFAULT_CAMERA_CONSENT)
            .putBoolean(KEY_VOICE_CONSENT, DEFAULT_VOICE_CONSENT)
            .putBoolean(KEY_VOICE_ONLINE_FALLBACK_CONSENT, DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT)
            .putBoolean(KEY_WEB_RESEARCH_CONSENT, DEFAULT_WEB_RESEARCH_CONSENT)
            .putBoolean(KEY_FULL_DUPLEX_MIC_CONSENT, false)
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
        const val DEFAULT_MCP_SERVER_PORT = 8081
        const val DEFAULT_MCP_SERVER_ENABLED = false
        const val DEFAULT_LOCAL_API_SERVER_ENABLED = false
        const val DEFAULT_APP_FUNCTIONS_ENABLED = true
        const val MIN_LAN_KEY_LENGTH = 24
        const val MIN_CONTEXT = 1024
        const val DEFAULT_MAX_CONTEXT = 32_768
        const val MAX_CONTEXT_LIMIT = 1_048_576
        const val PREFIX_RAM_SLOTS_AUTO = -1
        const val MAX_PREFIX_RAM_SLOTS = 2
        const val DEFAULT_MOE_TOP_K = 8
        const val HIGH_REASONING_MOE_TOP_K = 16
        const val MIN_MEM_TOTAL_FOR_TOP16_MB = 14_500L // 16 GB physical DRAM floor (~14.5 GiB kernel MemTotal)
        const val DEFAULT_PREFILL_GPU_SHARE = 55
        const val MAX_PREFILL_GPU_SHARE = 80
        val PREFILL_GPU_SHARE_PRESETS: List<Int> = listOf(0, 35, 50, 55, 65)
        const val DEFAULT_DRAFT_ADAPTIVE = false
        const val DEFAULT_DRAFT_TREE = true
        const val DEFAULT_TYPING_PREWARM = true
        const val DEFAULT_STATE_CACHE_ENABLED = true
        const val DEFAULT_STATE_CACHE_MAX_MB = 2048
        const val DEFAULT_STATE_CACHE_MAX_MB_128GB = 1024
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
        const val DEFAULT_NEURAL_VOICE_TTS_ENABLED = true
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
        const val DEFAULT_SUPERTONIC3_STEPS = 5
        const val HQ_SUPERTONIC3_STEPS = 8
        const val DEFAULT_V8_REFLEX_FASTPATH = true
        const val DEFAULT_V8_AUTO_EFFORT = true
        const val DEFAULT_V8_NOISE_GATE = true
        const val DEFAULT_V8_NOTES_DB = true
        val DEFAULT_MOE_CACHE_MODE: MoeCacheMode = MoeCacheMode.LOSSLESS
        const val DEFAULT_ACE_COLD_MISS_SKIP = false
        const val DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD =
            VoiceNpuStatusResolver.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD
        val DEFAULT_HORIZON_KV_REFRESH_MODE: HorizonKvRefreshMode = HorizonKvRefreshMode.DEFAULT
        const val DEFAULT_KV_AEAD_ENCRYPTION = true
        const val DEFAULT_STRICT_FASTPATH = false

        fun parseMoeCacheMode(raw: String?): MoeCacheMode = MoeCacheMode.fromWire(raw)

        fun clampSupertonic3Steps(steps: Int): Int =
            if (steps >= HQ_SUPERTONIC3_STEPS) HQ_SUPERTONIC3_STEPS else DEFAULT_SUPERTONIC3_STEPS

        /**
         * Resolves effective V8 Auto-Effort enablement: ON when user selected `"auto"` effort OR
         * explicitly enabled Auto-Effort in Developer Options (unless reasoning is explicitly `"off"`).
         */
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

        /**
         * Dynamic storage-gated default-ON evaluation for `.q4state` v2:
         * enabled when user preference is ON AND free storage meets the `>= 4 GiB` floor
         * (only negative `availableBytes < 0L` means unknown stats; `0L` is a full disk and fails closed).
         */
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

        private const val KEY_PORT = "port"
        private const val KEY_LOCAL_API_SERVER_ENABLED = "local_api_server_enabled"
        private const val KEY_LAN_ENABLED = "lan_enabled"
        private const val KEY_API_KEY = "api_key"
        private const val VAULT_KEY_LOCAL_API_KEY = "local_api_key"
        private const val VAULT_KEY_CUSTOM_ENDPOINT_KEY = "custom_endpoint_api_key"
        private const val KEY_APP_FUNCTIONS_ENABLED = "app_functions_enabled"
        private const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_SELECTED_ENGRAM = "selected_engram_file"
        private const val KEY_ONBOARDING_DISMISSED = "onboarding_dismissed"
        private const val KEY_CUSTOM_EXTERNAL_DIR = "custom_external_dir"
        private const val KEY_EFFORT = "reasoning_effort"
        private const val KEY_MAX_CONTEXT = "max_context"
        private const val KEY_RAM_BUDGET_MB = "ram_budget_mb"
        private const val KEY_ENABLE_SHORTLIST = "enable_shortlist"
        private const val KEY_MOE_TIER2_MODE = "moe_tier2_mode"
        private const val KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted"
        private const val KEY_WIFI_ONLY_DL = "wifi_only_downloads"
        private const val KEY_KEEP_ENGINE_LOADED = "keep_engine_loaded"
        private const val KEY_API_HUB_KEEP_AWAKE = "api_hub_keep_awake"
        private const val KEY_MCP_SERVER_ENABLED = "mcp_server_enabled"
        private const val KEY_MCP_SERVER_PORT = "mcp_server_port"
        private const val KEY_LAST_CRASH_TS = "last_handled_crash_ts"
        private const val KEY_CACHED_CPU_FALLBACK = "cached_cpu_fallback"
        private const val KEY_ENDPOINT_MODE = "endpoint_mode"
        private const val KEY_CUSTOM_ENDPOINT_URL = "custom_endpoint_url"
        private const val KEY_CUSTOM_ENDPOINT_KEY = "custom_endpoint_api_key"
        private const val KEY_LAST_STATUS_JSON = "last_status_json"
        private const val KEY_VISION_PRESET = "vision_preset"
        private const val KEY_HYBRID_ARABIC_VISION_GROUNDING = "hybrid_arabic_vision_grounding"
        private const val KEY_SELECTED_WARAQA_OCR_PACK = "selected_waraqa_ocr_pack"
        private const val KEY_OCR_UTHMANI_NORMALIZE = "ocr_uthmani_normalize"
        private const val KEY_ARABIC_TYPOGRAPHY_HARMONIZER = "arabic_typography_harmonizer"
        private const val KEY_AUTO_TASHKEEL_MODE = "v41_auto_tashkeel_mode"
        private const val KEY_AUTO_TASHKEEL_PALETTE = "v41_auto_tashkeel_palette"
        private const val KEY_MING_PROMPT_ENHANCE = "ming_prompt_enhance"
        private const val KEY_IMAGE_TRANSPARENT_RGBA = "image_transparent_rgba"
        private const val KEY_FLUX2_SNAPBACK_LOCK = "v42_flux2_snapback_lock"
        private const val KEY_FLUX2_FACEFIX = "v42_flux2_facefix"
        private const val KEY_FLUX2_STREAM_2SLOT = "v42_flux2_stream_2slot"
        private const val KEY_FLUX2_VAE_TILED_BPB = "v42_flux2_vae_tiled_bpb"
        private const val KEY_FLUX2_VAE_TILE_PX = "v42_flux2_vae_tile_px"
        private const val KEY_FLUX2_DIFF_DIFFUSION = "v42_flux2_diff_diffusion"
        private const val KEY_ACTIVE_CONV_ID = "active_conversation_id"
        private const val KEY_SWIFT_OVERLAY_ENABLED = "swift_overlay_enabled"
        private const val KEY_PREFIX_CACHE_RAM_SLOTS = "prefix_cache_ram_slots"
        private const val KEY_MOE_TOP_K = "moe_top_k"
        private const val KEY_PREFILL_GPU_SHARE = "prefill_gpu_share"
        private const val KEY_RSI_PRESET = "rsi_preset"
        private const val KEY_V4_MIGRATION_DISMISSED = "v4_migration_dismissed"
        private const val KEY_CUSTOM_PROFILES_JSON = "custom_profiles_json"
        private const val KEY_ACTIVE_CUSTOM_PROFILE_ID = "active_custom_profile_id"
        private const val KEY_DRAFT_ADAPTIVE_ENABLED = "draft_adaptive_enabled"
        private const val KEY_DRAFT_TREE_ENABLED = "draft_tree_enabled"
        private const val KEY_TYPING_PREWARM_ENABLED = "typing_prewarm_enabled"
        private const val KEY_STATE_CACHE_ENABLED = "state_cache_enabled"
        private const val KEY_SELECTED_IMAGE_PACK_ID = "selected_image_pack_id"
        private const val KEY_TWO_PASS_PREFILL_ENABLED = "two_pass_prefill_enabled"
        private const val KEY_SHOW_PERFORMANCE_STATS = "show_performance_stats"
        private const val KEY_RESPONSE_STYLE = "response_style"
        private const val KEY_CUSTOM_INSTRUCTIONS = "custom_instructions"
        private const val KEY_TTS_SPEECH_RATE = "tts_speech_rate"
        private const val KEY_NEURAL_VOICE_TTS_ENABLED = "neural_voice_tts_enabled"
        private const val KEY_TTS_VOICE_QUALITY_MODE = "tts_voice_quality_mode"
        private const val KEY_SUPERTONIC3_STEPS = "v8_supertonic3_steps"
        private const val KEY_V8_REFLEX_FASTPATH = "v8_reflex_fastpath_enabled"
        private const val KEY_V8_AUTO_EFFORT = "v8_auto_effort_enabled"
        private const val KEY_V8_NOISE_GATE = "v8_noise_gate_enabled"
        private const val KEY_V8_NOTES_DB = "v8_notes_db_enabled"
        private const val KEY_MOE_CACHE_MODE = "v41_moe_cache_mode"
        private const val KEY_ACE_COLD_MISS_SKIP = "v41_ace_cold_miss_skip_enabled"
        private const val KEY_VOICE_HEXAGON_NPU_OFFLOAD = "v41_voice_hexagon_npu_offload"
        private const val KEY_HORIZON_KV_REFRESH_MODE = "v42_horizon_kv_refresh_mode"
        private const val KEY_KV_AEAD_ENCRYPTION = "v42_kv_aead_encryption_enabled"
        private const val KEY_STRICT_FASTPATH = "v42_strict_fastpath_enabled"
        private const val KEY_FULL_DUPLEX_MIC_CONSENT = "full_duplex_mic_consent_accepted"
        private const val KEY_RECORD_AUDIO_PERM_REQUESTED = "record_audio_permission_requested"
        private const val KEY_POST_NOTIFICATIONS_PERM_REQUESTED = "post_notifications_permission_requested"
        private const val KEY_AUDIO_NOTE_VERBATIM_MODE = "audio_note_verbatim_mode"
        private const val KEY_NEURAL_VOICE_PRESET = "neural_voice_preset"
        private const val KEY_MEDIA_FRIENDLY_MIC_MODE = "media_friendly_mic_mode"
        private const val KEY_CUSTOM_SEARCH_ENDPOINT = "custom_search_endpoint"
        private const val KEY_SEARXNG_URL = "searxng_url"
        private const val KEY_JS_MARKDOWN_READER_ENABLED = "js_markdown_reader_enabled"
        private const val KEY_WEB_SEARCH_PROVIDER = "web_search_provider"
        private const val KEY_TAVILY_SEARCH_DEPTH = "tavily_search_depth"
        private const val KEY_SERIAL_TEAM_WEB_ENABLED = "serial_team_web_enabled"
        private const val KEY_CAMERA_CONSENT = "camera_consent_accepted"
        private const val KEY_VOICE_CONSENT = "voice_consent_accepted"
        private const val KEY_VOICE_ONLINE_FALLBACK_CONSENT = "voice_online_fallback_consented"
        private const val KEY_WEB_RESEARCH_CONSENT = "web_research_consent_accepted"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_MEMORY_ENABLED = "memory_enabled"
        private const val KEY_MEMORY_AUTO_LEARN = "memory_auto_learn"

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
