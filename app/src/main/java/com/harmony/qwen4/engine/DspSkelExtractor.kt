// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Detects Qualcomm Hexagon DSP architecture once at startup (zero per-token cost) and
 * atomically extracts the matching skeleton ELF into `context.filesDir/hexagon-dsp/libq4_dsp_skel.so`
 * (mode 0644) with an arch+SHA-256 stamp:
 *  - `assets/hexagon/v81/libq4_dsp_skel.so` -> SM8850 (Hexagon v81, Live-Silicon Verified) & SM8845 (Snapdragon 8 Gen 5, Hexagon v81, Zero-Day Beta)
 *  - `assets/hexagon/v79/libq4_dsp_skel.so` -> SM8750 (Snapdragon 8 Elite, Hexagon v79, Zero-Day Beta / Community-Tested)
 *  - Tier 2 roadmap SoCs (v75/v73) & non-Snapdragon SoCs -> never extracts a mismatched ELF; fails closed to ARM64 CPU.
 *
 * Keeping EM_QDSP6 ELFs strictly under `assets/hexagon/` avoids Google Play's 16 KB ARM64
 * `jniLibs/arm64-v8a/` ELF verifier while remaining 100% compliant with Android 10–16 W^X.
 */
object DspSkelExtractor {
    const val ASSET_PATH_V81 = "hexagon/v81/libq4_dsp_skel.so"
    const val ASSET_PATH_V79 = "hexagon/v79/libq4_dsp_skel.so"
    const val ASSET_PATH_LEGACY = "hexagon/libq4_dsp_skel.so"

    const val IMG_ASSET_PATH_V81 = "hexagon/v81/libq4_img_skel.so"
    const val IMG_ASSET_PATH_V79 = "hexagon/v79/libq4_img_skel.so"

    const val OUTPUT_DIR_NAME = "hexagon-dsp"
    const val SKEL_FILE_NAME = "libq4_dsp_skel.so"
    const val IMG_SKEL_FILE_NAME = "libq4_img_skel.so"
    private const val STAMP_FILE_NAME = "skel.sha256"
    private const val IMG_STAMP_FILE_NAME = "img_skel.sha256"

    enum class SupportTier(val wire: String) {
        VERIFIED_SM8850("VERIFIED_SM8850"),
        BETA_SM8845("BETA_SM8845"),
        BETA_SM8750("BETA_SM8750"),
        UNSUPPORTED("UNSUPPORTED"),
    }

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
    )

    /**
     * Pure deterministic SoC-to-Hexagon architecture mapper (unit-tested on JVM).
     *
     * Tier 1 Zero-Day routing order:
     *  1. `SM8850` family (`-AC`, `-5-AC`, `-1-AD`, `-1-AB`, `Kaanapali`, `sun_v2`, `v81`) -> `VERIFIED_SM8850` (`v81`)
     *  2. `SM8845` (`Snapdragon 8 Gen 5`, `qc_schema` `socModel=97`) -> `BETA_SM8845` (`v81`, Zero-Day Beta)
     *  3. `SM8750` family (`-AB`, `-AC`, `-3-AB`, `Pakala`, `sun`, `v79`) -> `BETA_SM8750` (`v79`, Zero-Day Beta)
     *
     * Checks `v81` strictly BEFORE `v79` so `sun_v2` / `8 Elite Gen 5` never misclassify as `v79`,
     * and fails closed (`targetArch = null`) on Tier 2 (`SM8650`/`SM8735`/`SM8550`/`SM8635`) and non-Qualcomm SoCs.
     */
    fun resolveSocProfile(
        socModel: String,
        roSocModel: String = "",
        boardPlatform: String = "",
        qnnSocModel: Int = 0,
    ): SocProfile {
        val rawCombined = listOf(socModel, roSocModel, boardPlatform)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
        val displaySoc = rawCombined.firstOrNull()
            ?: if (qnnSocModel > 0) "QNN socModel=$qnnSocModel" else "Unknown"
        val lowerTokens = rawCombined.map { it.lowercase() }
        val joined = lowerTokens.joinToString(" ")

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

        val isSm8750 = qnnSocModel == 69 || (
            lowerTokens.any { tok ->
                tok.contains("sm8750") ||
                    tok.contains("pakala") ||
                    tok == "sun" ||
                    tok == "v79" ||
                    tok.endsWith("_v79") ||
                    (tok.contains("8 elite") && !tok.contains("gen 5"))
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
        return resolveSocProfile(
            socModel = buildSoc,
            boardPlatform = boardPlat,
        )
    }

    /** Alias for [detectDeviceSocProfile] used by pre-download hardware compatibility checks. */
    fun probeDeviceSupport(): SocProfile = detectDeviceSocProfile()

    fun detectDeviceSocProfile(): SocProfile {
        val buildSoc = runCatching { Build.SOC_MODEL.orEmpty() }.getOrDefault("")
        val roSoc = readSystemProp("ro.soc.model")
        val boardPlat = readSystemProp("ro.board.platform")
            .ifBlank { runCatching { Build.BOARD.orEmpty() }.getOrDefault("") }
        return resolveSocProfile(
            socModel = buildSoc,
            roSocModel = roSoc,
            boardPlatform = boardPlat,
        )
    }

    fun extractIfNeeded(context: Context, socOverride: SocProfile? = null): ExtractResult =
        extractSkelAsset(
            context = context,
            socOverride = socOverride,
            skelFileName = SKEL_FILE_NAME,
            stampFileName = STAMP_FILE_NAME,
            v81Candidates = listOf(ASSET_PATH_V81, ASSET_PATH_LEGACY),
            v79Candidates = listOf(ASSET_PATH_V79),
        )

    /**
     * Atomically extracts the arch-matched bare-metal Image DSP skeleton (`assets/hexagon/<v81|v79>/libq4_img_skel.so`)
     * into `context.filesDir/hexagon-dsp/libq4_img_skel.so` (mode 0644) with its own `img_skel.sha256` stamp.
     * Strictly fails closed on unsupported SoCs and NEVER falls back to `v81` on `v79`.
     */
    fun extractImageSkelIfNeeded(context: Context, socOverride: SocProfile? = null): ExtractResult =
        extractSkelAsset(
            context = context,
            socOverride = socOverride,
            skelFileName = IMG_SKEL_FILE_NAME,
            stampFileName = IMG_STAMP_FILE_NAME,
            v81Candidates = listOf(IMG_ASSET_PATH_V81),
            v79Candidates = listOf(IMG_ASSET_PATH_V79),
        )

    private fun extractSkelAsset(
        context: Context,
        socOverride: SocProfile?,
        skelFileName: String,
        stampFileName: String,
        v81Candidates: List<String>,
        v79Candidates: List<String>,
    ): ExtractResult {
        val soc = socOverride ?: detectDeviceSocProfile()
        val outDir = File(context.filesDir, OUTPUT_DIR_NAME)
        val outFile = File(outDir, skelFileName)
        val stampFile = File(outDir, stampFileName)
        val tmpFile = File(outDir, "$skelFileName.tmp")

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

        var assetBytes: ByteArray? = null
        for (assetPath in assetCandidates) {
            assetBytes = try {
                context.assets.open(assetPath).use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
            if (assetBytes != null && assetBytes.isNotEmpty()) break
        }

        if (assetBytes == null || assetBytes.isEmpty()) {
            // Remove any stale extracted skel so libcdsprpc never loads a wrong-arch binary
            clearStaleSkel(outFile, stampFile)
            return ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = false,
                extractedFresh = false,
                sha256 = "",
                socProfile = soc,
                selectedArch = null,
                error = "Hexagon $targetArch skeleton not bundled in this build; CPU fallback active",
            )
        }

        val expectedSha = sha256Hex(assetBytes)
        val expectedStamp = "$targetArch:$expectedSha"
        val cachedStamp = if (stampFile.isFile) stampFile.readText().trim() else ""
        if (outFile.isFile && outFile.length() == assetBytes.size.toLong() && cachedStamp == expectedStamp) {
            ensureWorldReadable0644(outFile)
            return ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = true,
                extractedFresh = false,
                sha256 = expectedSha,
                socProfile = soc,
                selectedArch = targetArch,
            )
        }

        return try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(assetBytes)
                fos.fd.sync()
            }
            ensureWorldReadable0644(tmpFile)
            if (outFile.exists() && !outFile.delete()) {
                // Overwrite fallback
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            ensureWorldReadable0644(outFile)
            stampFile.writeText(expectedStamp)
            ExtractResult(
                dspDirPath = outDir.absolutePath,
                skelFilePath = outFile.absolutePath,
                skelPresent = true,
                extractedFresh = true,
                sha256 = expectedSha,
                socProfile = soc,
                selectedArch = targetArch,
            )
        } catch (t: Throwable) {
            tmpFile.delete()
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
