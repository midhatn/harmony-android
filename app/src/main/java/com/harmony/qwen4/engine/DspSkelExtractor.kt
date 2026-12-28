// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.os.Build
import android.os.Process
import androidx.compose.runtime.Immutable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Detects Qualcomm Hexagon DSP architecture once at startup (zero per-token cost) and
 * atomically extracts the matching skeleton ELF into `context.filesDir/hexagon-dsp/libq4_dsp_skel.so`
 * (mode 0644) with an arch+SHA-256 stamp:
 *  - `assets/hexagon/v85/libq4_dsp_skel_v85.so` + `assets/hexagon/v81/libq4_dsp_skel.so` -> SM8975 / SM8950 (Snapdragon 8 Elite Gen 6 / Extreme), future SM89xx / SM9xxx flagships, and probed Hexagon `arch >= 0x85` (atomically extracts both the native `v85` `12 MiB` VTCM skeleton and the `v81` automatic fallback with independent SHA-256 stamps, matching `q4_arch_select_skel_name()` in `src/fastrpc_bridge.c`)
 *  - `assets/hexagon/v81/libq4_dsp_skel.so` -> SM8850 (Hexagon v81, Live-Silicon Verified) and SM8845 / SM8835 (Snapdragon 8 / 8s Gen 5, Hexagon v81 Zero-Day Beta)
 *  - `assets/hexagon/v79/libq4_dsp_skel.so` -> SM8750 (Snapdragon 8 Elite, Hexagon v79, Zero-Day Beta / Community-Tested)
 *  - Tier 2 roadmap SoCs (v75/v73: SM8735/SM8650/SM8550/SM8635) & non-Snapdragon SoCs -> never extracts a mismatched ELF; fails closed to ARM64 CPU.
 *
 * Keeping EM_QDSP6 ELFs strictly under `assets/hexagon/` avoids Google Play's 16 KB ARM64
 * `jniLibs/arm64-v8a/` ELF verifier while remaining 100% compliant with Android 10–16 W^X.
 */
object DspSkelExtractor {
    const val ASSET_PATH_V85 = "hexagon/v85/libq4_dsp_skel_v85.so"
    const val ASSET_PATH_V81 = "hexagon/v81/libq4_dsp_skel.so"
    const val ASSET_PATH_V79 = "hexagon/v79/libq4_dsp_skel.so"
    const val ASSET_PATH_LEGACY = "hexagon/libq4_dsp_skel.so"

    const val IMG_ASSET_PATH_V81 = "hexagon/v81/libq4_img_skel.so"
    const val IMG_ASSET_PATH_V79 = "hexagon/v79/libq4_img_skel.so"

    const val OUTPUT_DIR_NAME = "hexagon-dsp"
    const val SKEL_FILE_NAME = "libq4_dsp_skel.so"
    const val SKEL_V85_FILE_NAME = "libq4_dsp_skel_v85.so"
    const val IMG_SKEL_FILE_NAME = "libq4_img_skel.so"
    private const val STAMP_FILE_NAME = "skel.sha256"
    private const val STAMP_V85_FILE_NAME = "skel_v85.sha256"
    private const val IMG_STAMP_FILE_NAME = "img_skel.sha256"

    private val extractLock = Any()
    private val tmpFileSequence = AtomicLong(0L)

    enum class SupportTier(val wire: String) {
        BETA_SM8975("BETA_SM8975"),
        BETA_SM8950("BETA_SM8950"),
        VERIFIED_SM8850("VERIFIED_SM8850"),
        BETA_SM8845("BETA_SM8845"),
        BETA_SM8835("BETA_SM8835"),
        BETA_FUTURE_FLAGSHIP("BETA_FUTURE_FLAGSHIP"),
        BETA_SM8750("BETA_SM8750"),
        UNSUPPORTED("UNSUPPORTED"),
    }

    // Strict word/token boundaries so substrings like "smart"/"start"/"hawaii" NEVER false-match codenames.
    // Short codename "art" is additionally gated against non-Qualcomm SoCs/model numbers (e.g. Huawei ART-L29).
    private val SM8975_HAWI_CODENAME_RE = Regex("""(?:^|[\s/_-])hawi(?:$|[\s/_-])""")
    private val SM8975_ART_BOARD_RE = Regex("""^(?:qti_)?art(?:_v\d+)?$""")
    private val NON_QUALCOMM_HINT_RE = Regex("""\b(?:mediatek|mt\d{4}|helio|dimensity|kirin|hisilicon|exynos|tensor|samsung|huawei|unisoc|spreadtrum)\b""")
    private val SM8950_CODENAME_RE = Regex("""(?:^|[\s/_-])(?:pebble|maili)(?:$|[\s/_-])""")
    private val FUTURE_SM_FLAGSHIP_RE = Regex("""(?:^|[\s/_-])sm(?:89\d\d|9\d\d\d)(?:$|[\s/_-])""")
    private val FUTURE_HEXAGON_VER_RE = Regex("""(?:^|[\s/_-])v(?:8[3-9]|9\d)(?:$|[\s/_-])""")
    private val FUTURE_ELITE_GEN_RE = Regex("""\b8(?:\s+elite(?:\s+(?:extreme|pro))?)?\s+gen\s+(?:[7-9]|1\d)\b|\b8\s+gen\s+6\b""")
    private val SM8750_NEWER_GEN_EXCLUDE_RE = Regex("""(?:\bgen\s+(?:[5-9]|1\d)\b|\bextreme\b)""")

    @Immutable
    data class SocProfile(
        val tier: SupportTier,
        val targetArch: String?,
        val detectedSoc: String,
        val badgeLabel: String,
        val betaNote: String = "",
    )

    data class ExtractResult(
        val dspDirPath: String,
        val skelFilePath: String,
        val skelPresent: Boolean,
        val extractedFresh: Boolean,
        val sha256: String,
        val socProfile: SocProfile,
        val selectedArch: String? = null,
        val error: String? = null,
        val v85SkelFilePath: String = "",
        val v85SkelPresent: Boolean = false,
        val v85Sha256: String = "",
    )

    /**
     * Exact Kotlin mirror of `q4_arch_is_v85(uint32_t arch_ver)` in `src/fastrpc_bridge.c`:
     * accepts decimal `85+` (`< 100`), raw `0x85+`, or canonical `0x8085+`.
     */
    fun isV85HexagonArch(archVer: Int): Boolean {
        if (archVer <= 0) return false
        if (archVer < 100) return archVer >= 85
        return (archVer and 0xFF) >= 0x85
    }

    /**
     * Returns `true` when the device should extract BOTH the native `v85` (`12 MiB` VTCM)
     * skeleton (`libq4_dsp_skel_v85.so`) AND the `v81` automatic fallback (`libq4_dsp_skel.so`):
     * `SM8975`, `SM8950`, `SM89xx` / `SM9xxx` future flagships, or probed Hexagon `arch >= 0x85`.
     */
    fun shouldExtractV85Skel(soc: SocProfile, probedHexagonArch: Int = 0): Boolean {
        if (isV85HexagonArch(probedHexagonArch)) return true
        return when (soc.tier) {
            SupportTier.BETA_SM8975,
            SupportTier.BETA_SM8950,
            SupportTier.BETA_FUTURE_FLAGSHIP,
            -> true
            SupportTier.VERIFIED_SM8850,
            SupportTier.BETA_SM8845,
            SupportTier.BETA_SM8835,
            SupportTier.BETA_SM8750,
            SupportTier.UNSUPPORTED,
            -> false
        }
    }

    /**
     * Pure deterministic SoC-to-Hexagon architecture mapper (unit-tested on JVM).
     *
     * Tier 1 Zero-Day routing order (checked strictly BEFORE `v79` so newer Gen 5/6/7+ never misclassify):
     *  1. `SM8975` (`8 Elite Extreme Gen 6`, `8 Elite Gen 6 Pro`, `hawi`, exact token `art`) -> `BETA_SM8975` (`v81`)
     *  2. `SM8950` (`8 Elite Gen 6`, `pebble`, `maili`) -> `BETA_SM8950` (`v81`)
     *  3. `SM8850` family (`-AC`, `-5-AC`, `-1-AD`, `-1-AB`, `Kaanapali`, `sun_v2`, `v81`) -> `VERIFIED_SM8850` (`v81`)
     *  4. `SM8845` (`Snapdragon 8 Gen 5`, `socModel=97`) -> `BETA_SM8845` (`v81`)
     *  5. `SM8835` (`Snapdragon 8s Gen 5`) -> `BETA_SM8835` (`v81`)
     *  6. Future Qualcomm flagships (`sm89xx`, `sm9xxx`, `v83`/`v85`, `8 Elite Gen 7..9`) -> `BETA_FUTURE_FLAGSHIP` (`v81`)
     *  7. `SM8750` family (`-AB`, `-AC`, `-3-AB`, `Pakala`, `sun`, `v79`) -> `BETA_SM8750` (`v79`)
     *
     * Fails closed (`targetArch = null`) on older `v75`/`v73` (`SM8735`/`SM8650`/`SM8550`/`SM8635`) and non-Qualcomm SoCs.
     */
    fun resolveSocProfile(
        socModel: String,
        roSocModel: String = "",
        boardPlatform: String = "",
        qnnSocModel: Int = 0,
        hardware: String = "",
        socManufacturer: String = "",
    ): SocProfile {
        val rawCombined = listOf(socModel, roSocModel, boardPlatform)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
        val displaySoc = rawCombined.firstOrNull()
            ?: if (qnnSocModel > 0) "QNN socModel=$qnnSocModel" else "Unknown"
        val lowerTokens = rawCombined.map { it.lowercase() }
        val joined = lowerTokens.joinToString(" ")
        val hwLower = hardware.trim().lowercase()
        val mfgLower = socManufacturer.trim().lowercase()
        val explicitlyNonQualcomm =
            (mfgLower.isNotEmpty() && !mfgLower.contains("qualcomm") && !mfgLower.contains("qti") && !mfgLower.contains("qcom")) ||
                (hwLower.isNotEmpty() && !hwLower.contains("qcom") && !hwLower.contains("qualcomm") && NON_QUALCOMM_HINT_RE.containsMatchIn(hwLower)) ||
                NON_QUALCOMM_HINT_RE.containsMatchIn(joined)
        if (explicitlyNonQualcomm) {
            return SocProfile(
                tier = SupportTier.UNSUPPORTED,
                targetArch = null,
                detectedSoc = displaySoc,
                badgeLabel = "ARM64 CPU Mode (Unsupported NPU SoC: $displaySoc)",
            )
        }
        val cleanBoard = boardPlatform.trim().lowercase()

        // 1. SM8975 (Snapdragon 8 Elite Extreme Gen 6 / Pro, Hexagon v81+ forward-compatible)
        val isSm8975 = lowerTokens.any { tok ->
            tok.contains("sm8975") ||
                (tok.contains("8 elite") && tok.contains("gen 6") && (tok.contains("extreme") || tok.contains("pro"))) ||
                SM8975_HAWI_CODENAME_RE.containsMatchIn(tok)
        } || (cleanBoard.isNotEmpty() && SM8975_ART_BOARD_RE.matches(cleanBoard))
        if (isSm8975) {
            return SocProfile(
                tier = SupportTier.BETA_SM8975,
                targetArch = "v81",
                detectedSoc = displaySoc,
                badgeLabel = "SM8975 Hexagon v81+ • Zero-Day Beta",
                betaNote = "SM8975 (Snapdragon 8 Elite Extreme Gen 6, Hexagon v81+) runs the forward-compatible v81 skeleton zero-day (Beta).",
            )
        }

        // 2. SM8950 (Snapdragon 8 Elite Gen 6, Hexagon v81+ forward-compatible)
        val isSm8950 = lowerTokens.any { tok ->
            tok.contains("sm8950") ||
                (tok.contains("8 elite gen 6") && !tok.contains("extreme") && !tok.contains("pro")) ||
                SM8950_CODENAME_RE.containsMatchIn(tok)
        }
        if (isSm8950) {
            return SocProfile(
                tier = SupportTier.BETA_SM8950,
                targetArch = "v81",
                detectedSoc = displaySoc,
                badgeLabel = "SM8950 Hexagon v81+ • Zero-Day Beta",
                betaNote = "SM8950 (Snapdragon 8 Elite Gen 6, Hexagon v81+) runs the forward-compatible v81 skeleton zero-day (Beta).",
            )
        }

        // 3. SM8850 (Snapdragon 8 Elite Gen 5, Live-Silicon Verified Hexagon v81)
        val isSm8850 = qnnSocModel == 87 || lowerTokens.any { tok ->
            tok.contains("sm8850") ||
                tok.contains("kaanapali") ||
                tok.contains("sun_v2") ||
                tok.contains("8 elite gen 5") ||
                tok == "v81" ||
                tok.endsWith("_v81")
        }
        if (isSm8850) {
            return SocProfile(
                tier = SupportTier.VERIFIED_SM8850,
                targetArch = "v81",
                detectedSoc = displaySoc,
                badgeLabel = "SM8850 Hexagon v81 • Verified",
            )
        }

        // 4. SM8845 (Snapdragon 8 Gen 5, Hexagon v81 Zero-Day Beta)
        val isSm8845 = qnnSocModel == 97 || lowerTokens.any { tok ->
            tok.contains("sm8845") ||
                tok.contains("snapdragon 8 gen 5") ||
                tok == "socmodel=97"
        }
        if (isSm8845) {
            return SocProfile(
                tier = SupportTier.BETA_SM8845,
                targetArch = "v81",
                detectedSoc = displaySoc,
                badgeLabel = "SM8845 Hexagon v81 • Zero-Day Beta",
                betaNote = "SM8845 (Snapdragon 8 Gen 5, Hexagon v81, 8 MiB VTCM, Adreno 829) runs the v81 skeleton zero-day (Beta).",
            )
        }

        // 5. SM8835 (Snapdragon 8s Gen 5, confirmed Hexagon v81 Zero-Day Beta)
        val isSm8835 = lowerTokens.any { tok ->
            tok.contains("sm8835") ||
                tok.contains("8s gen 5")
        }
        if (isSm8835) {
            return SocProfile(
                tier = SupportTier.BETA_SM8835,
                targetArch = "v81",
                detectedSoc = displaySoc,
                badgeLabel = "SM8835 Hexagon v81 • Zero-Day Beta",
                betaNote = "SM8835 (Snapdragon 8s Gen 5, Hexagon v81) runs the v81 skeleton zero-day (Beta).",
            )
        }

        // 6. Future Qualcomm Flagships (SM89xx / SM9xxx, Hexagon v83/v85+, 8 Elite Gen 7..9)
        val isFutureFlagship = lowerTokens.any { tok ->
            FUTURE_SM_FLAGSHIP_RE.containsMatchIn(tok) ||
                FUTURE_HEXAGON_VER_RE.containsMatchIn(tok) ||
                FUTURE_ELITE_GEN_RE.containsMatchIn(tok)
        }
        if (isFutureFlagship) {
            return SocProfile(
                tier = SupportTier.BETA_FUTURE_FLAGSHIP,
                targetArch = "v81",
                detectedSoc = displaySoc,
                badgeLabel = "Snapdragon Flagship Hexagon v81+ • Zero-Day Beta",
                betaNote = "Future Snapdragon flagship SoC ($displaySoc) uses the forward-compatible Hexagon v81+ skeleton zero-day (Beta; falls back safely to CPU if FastRPC probe rejects).",
            )
        }

        // 7. SM8750 (Snapdragon 8 Elite, Hexagon v79 Zero-Day Beta — strictly excludes Gen 5..9 / Extreme!)
        val isSm8750 = qnnSocModel == 69 || (
            lowerTokens.any { tok ->
                tok.contains("sm8750") ||
                    tok.contains("pakala") ||
                    tok == "sun" ||
                    tok == "v79" ||
                    tok.endsWith("_v79") ||
                    (tok.contains("8 elite") && !SM8750_NEWER_GEN_EXCLUDE_RE.containsMatchIn(tok))
            } && !joined.contains("sun_v2")
            )
        if (isSm8750) {
            return SocProfile(
                tier = SupportTier.BETA_SM8750,
                targetArch = "v79",
                detectedSoc = displaySoc,
                badgeLabel = "SM8750 Hexagon v79 • Zero-Day Beta",
                betaNote = "SM8750 (Snapdragon 8 Elite, Hexagon v79) is simulator-verified and community-tested (Zero-Day Beta).",
            )
        }

        return SocProfile(
            tier = SupportTier.UNSUPPORTED,
            targetArch = null,
            detectedSoc = displaySoc,
            badgeLabel = "ARM64 CPU Mode (Unsupported NPU SoC: $displaySoc)",
        )
    }

    /** Fast zero-I/O SoC lookup from static `android.os.Build` fields (safe on UI thread). */
    fun detectFastBuildSocProfile(): SocProfile {
        val buildSoc = runCatching { Build.SOC_MODEL.orEmpty() }.getOrDefault("")
        val boardPlat = runCatching { Build.BOARD.orEmpty() }.getOrDefault("")
        val hw = runCatching { Build.HARDWARE.orEmpty() }.getOrDefault("")
        val mfg = runCatching { Build.SOC_MANUFACTURER.orEmpty() }.getOrDefault("")
        return resolveSocProfile(
            socModel = buildSoc,
            boardPlatform = boardPlat,
            hardware = hw,
            socManufacturer = mfg,
        )
    }

    /** Alias for [detectDeviceSocProfile] used by pre-download hardware compatibility checks. */
    fun probeDeviceSupport(): SocProfile = detectDeviceSocProfile()

    fun detectDeviceSocProfile(): SocProfile {
        val buildSoc = runCatching { Build.SOC_MODEL.orEmpty() }.getOrDefault("")
        val roSoc = readSystemProp("ro.soc.model")
        val boardPlat = readSystemProp("ro.board.platform")
            .ifBlank { runCatching { Build.BOARD.orEmpty() }.getOrDefault("") }
        val hw = readSystemProp("ro.hardware")
            .ifBlank { runCatching { Build.HARDWARE.orEmpty() }.getOrDefault("") }
        val mfg = runCatching { Build.SOC_MANUFACTURER.orEmpty() }.getOrDefault("")
        return resolveSocProfile(
            socModel = buildSoc,
            roSocModel = roSoc,
            boardPlatform = boardPlat,
            hardware = hw,
            socManufacturer = mfg,
        )
    }

    fun extractIfNeeded(
        context: Context,
        socOverride: SocProfile? = null,
        probedHexagonArch: Int = 0,
    ): ExtractResult {
        val soc = socOverride ?: detectDeviceSocProfile()
        val outDir = File(context.filesDir, OUTPUT_DIR_NAME)
        return extractDspSkelsToDir(
            outDir = outDir,
            soc = soc,
            probedHexagonArch = probedHexagonArch,
            openAsset = { assetPath ->
                try {
                    context.assets.open(assetPath).use { it.readBytes() }
                } catch (_: Exception) {
                    null
                }
            },
        )
    }

    /**
     * Pure JVM-testable atomic extractor backing [extractIfNeeded].
     *
     * - On `v85+` devices (`SM8975`, `SM8950`, `SM89xx`/`SM9xxx`, or `probedHexagonArch >= 0x85`),
     *   atomically extracts BOTH `libq4_dsp_skel_v85.so` (primary `12 MiB` VTCM `v85` skel,
     *   stamped in `skel_v85.sha256`) AND `libq4_dsp_skel.so` (`v81` automatic fallback,
     *   stamped in `skel.sha256`).
     * - On `v81` (`SM8850`/`SM8845`/`SM8835`) and `v79` (`SM8750`) devices, extracts only the
     *   arch-matched `libq4_dsp_skel.so` and removes any stale `libq4_dsp_skel_v85.so`.
     * - On `UNSUPPORTED` SoCs, clears all extracted skeletons and fails closed to ARM64 CPU.
     */
    internal fun extractDspSkelsToDir(
        outDir: File,
        soc: SocProfile,
        openAsset: (String) -> ByteArray?,
        probedHexagonArch: Int = 0,
    ): ExtractResult {
        val wantsV85 = shouldExtractV85Skel(soc, probedHexagonArch)
        // When probedHexagonArch >= 0x85 on an unrecognized future board (soc.targetArch == null),
        // preserve/extract the v81 fallback skeleton alongside v85 rather than deleting it!
        val effectiveBaseSoc = if (wantsV85 && soc.targetArch == null) {
            soc.copy(targetArch = "v81")
        } else {
            soc
        }
        val baseRes = extractSingleSkelToDir(
            outDir = outDir,
            soc = effectiveBaseSoc,
            skelFileName = SKEL_FILE_NAME,
            stampFileName = STAMP_FILE_NAME,
            v81Candidates = listOf(ASSET_PATH_V81, ASSET_PATH_LEGACY),
            v79Candidates = listOf(ASSET_PATH_V79),
            openAsset = openAsset,
        )
        val v85OutFile = File(outDir, SKEL_V85_FILE_NAME)
        val v85StampFile = File(outDir, STAMP_V85_FILE_NAME)
        if (!wantsV85) {
            clearStaleSkel(v85OutFile, v85StampFile)
            return baseRes
        }

        val v85Res = extractExplicitAssetToDir(
            outDir = outDir,
            soc = soc,
            archTag = "v85",
            skelFileName = SKEL_V85_FILE_NAME,
            stampFileName = STAMP_V85_FILE_NAME,
            assetCandidates = listOf(ASSET_PATH_V85),
            openAsset = openAsset,
        )
        return baseRes.copy(
            skelPresent = baseRes.skelPresent || v85Res.skelPresent,
            extractedFresh = baseRes.extractedFresh || v85Res.extractedFresh,
            selectedArch = if (v85Res.skelPresent) "v85" else baseRes.selectedArch,
            error = if (baseRes.skelPresent || v85Res.skelPresent) null else (baseRes.error ?: v85Res.error),
            v85SkelFilePath = v85OutFile.absolutePath,
            v85SkelPresent = v85Res.skelPresent,
            v85Sha256 = v85Res.sha256,
        )
    }

    /**
     * Atomically extracts the arch-matched bare-metal Image DSP skeleton (`assets/hexagon/<v81|v79>/libq4_img_skel.so`)
     * into `context.filesDir/hexagon-dsp/libq4_img_skel.so` (mode 0644) with its own `img_skel.sha256` stamp.
     * Strictly fails closed on unsupported SoCs and NEVER falls back to `v81` on `v79`.
     */
    fun extractImageSkelIfNeeded(context: Context, socOverride: SocProfile? = null): ExtractResult =
        extractSingleSkelToDir(
            outDir = File(context.filesDir, OUTPUT_DIR_NAME),
            soc = socOverride ?: detectDeviceSocProfile(),
            skelFileName = IMG_SKEL_FILE_NAME,
            stampFileName = IMG_STAMP_FILE_NAME,
            v81Candidates = listOf(IMG_ASSET_PATH_V81),
            v79Candidates = listOf(IMG_ASSET_PATH_V79),
            openAsset = { assetPath ->
                try {
                    context.assets.open(assetPath).use { it.readBytes() }
                } catch (_: Exception) {
                    null
                }
            },
        )

    private fun extractSingleSkelToDir(
        outDir: File,
        soc: SocProfile,
        skelFileName: String,
        stampFileName: String,
        v81Candidates: List<String>,
        v79Candidates: List<String>,
        openAsset: (String) -> ByteArray?,
    ): ExtractResult {
        val outFile = File(outDir, skelFileName)
        val stampFile = File(outDir, stampFileName)
        if (!outDir.exists() && !outDir.mkdirs()) {
            return ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = false,
                extractedFresh = false,
                sha256 = "",
                socProfile = soc,
                error = "Failed to create ${outDir.absolutePath}",
            )
        }

        val targetArch = soc.targetArch
        if (targetArch == null) {
            // Never leave a stale mismatched Hexagon ELF on an unsupported SoC
            clearStaleSkel(outFile, stampFile)
            return ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = false,
                extractedFresh = false,
                sha256 = "",
                socProfile = soc,
                selectedArch = null,
                error = "Unsupported NPU SoC (${soc.detectedSoc}); using ARM64 CPU fallback",
            )
        }

        val assetCandidates = when (targetArch) {
            "v81" -> v81Candidates
            // Strict safety rule: NEVER fall back to v81 or legacy v81 ELF on SM8750 (v79)!
            "v79" -> v79Candidates
            else -> emptyList()
        }
        return extractExplicitAssetToDir(
            outDir = outDir,
            soc = soc,
            archTag = targetArch,
            skelFileName = skelFileName,
            stampFileName = stampFileName,
            assetCandidates = assetCandidates,
            openAsset = openAsset,
        )
    }

    private fun extractExplicitAssetToDir(
        outDir: File,
        soc: SocProfile,
        archTag: String,
        skelFileName: String,
        stampFileName: String,
        assetCandidates: List<String>,
        openAsset: (String) -> ByteArray?,
    ): ExtractResult = synchronized(extractLock) {
        val outFile = File(outDir, skelFileName)
        val stampFile = File(outDir, stampFileName)
        val tmpFile = uniqueTmpFile(outDir, skelFileName)
        val stampTmpFile = uniqueTmpFile(outDir, stampFileName)

        if (!outDir.exists() && !outDir.mkdirs()) {
            return@synchronized ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = false,
                extractedFresh = false,
                sha256 = "",
                socProfile = soc,
                error = "Failed to create ${outDir.absolutePath}",
            )
        }

        var assetBytes: ByteArray? = null
        for (assetPath in assetCandidates) {
            assetBytes = openAsset(assetPath)
            if (assetBytes != null && assetBytes.isNotEmpty()) break
        }

        if (assetBytes == null || assetBytes.isEmpty()) {
            // Remove any stale extracted skel so libcdsprpc never loads a wrong-arch binary
            clearStaleSkel(outFile, stampFile)
            return@synchronized ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = false,
                extractedFresh = false,
                sha256 = "",
                socProfile = soc,
                selectedArch = null,
                error = "Hexagon $archTag skeleton not bundled in this build; CPU fallback active",
            )
        }

        val expectedSha = sha256Hex(assetBytes)
        val expectedStamp = "$archTag:$expectedSha"
        val cachedStamp = if (stampFile.isFile) runCatching { stampFile.readText().trim() }.getOrDefault("") else ""
        if (outFile.isFile && outFile.length() == assetBytes.size.toLong() && cachedStamp == expectedStamp) {
            ensureWorldReadable0644(outFile)
            return@synchronized ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = true,
                extractedFresh = false,
                sha256 = expectedSha,
                socProfile = soc,
                selectedArch = archTag,
            )
        }

        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(assetBytes)
                fos.fd.sync()
            }
            ensureWorldReadable0644(tmpFile)
            replaceFileAtomically(tmpFile, outFile)
            ensureWorldReadable0644(outFile)

            FileOutputStream(stampTmpFile).use { fos ->
                fos.write(expectedStamp.toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            replaceFileAtomically(stampTmpFile, stampFile)

            ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = true,
                extractedFresh = true,
                sha256 = expectedSha,
                socProfile = soc,
                selectedArch = archTag,
            )
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            runCatching { stampTmpFile.delete() }
            ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = false,
                extractedFresh = false,
                sha256 = "",
                socProfile = soc,
                selectedArch = null,
                error = "Extraction failed: ${t.message}",
            )
        }
    }

    internal fun uniqueTmpFile(outDir: File, baseFileName: String): File {
        val pid = runCatching { Process.myPid() }.getOrDefault(0)
        val tid = System.identityHashCode(Thread.currentThread())
        val seq = tmpFileSequence.incrementAndGet()
        return File(outDir, "$baseFileName.$pid.$tid.$seq.tmp")
    }

    private fun replaceFileAtomically(tmpFile: File, destFile: File) {
        // Never unlink destFile before replacing so libcdsprpc.so never observes a missing skeleton gap!
        try {
            Files.move(
                tmpFile.toPath(),
                destFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmpFile.toPath(),
                destFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Throwable) {
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun clearStaleSkel(outFile: File, stampFile: File) {
        runCatching { if (outFile.exists()) outFile.delete() }
        runCatching { if (stampFile.exists()) stampFile.delete() }
    }

    private fun readSystemProp(key: String): String {
        // Use official bounded read-only getprop (zero hidden non-SDK reflection)
        return runCatching {
            val proc = ProcessBuilder("/system/bin/getprop", key)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(2, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ""
            }
            proc.inputStream.bufferedReader().use { it.readText().trim() }
        }.getOrDefault("")
    }

    private fun ensureWorldReadable0644(file: File) {
        file.setReadable(true, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
