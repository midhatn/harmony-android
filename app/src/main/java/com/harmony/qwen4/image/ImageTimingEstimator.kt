// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.image

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

data class ImageTimingKey(
    val packId: String,
    val width: Int,
    val height: Int,
    val steps: Int,
) {
    fun wireKey(): String = "${packId.trim().lowercase(Locale.ROOT)}|${width}x$height|s$steps"
}

data class ImageTimingProfile(
    val encodeMs: Double,
    val perStepMs: Double,
    val decodeMs: Double,
    val samples: Int,
) {
    fun totalMs(steps: Int): Long {
        if (!encodeMs.isFinite() || !perStepMs.isFinite() || !decodeMs.isFinite()) return 0L
        val total = encodeMs + perStepMs * steps.coerceAtLeast(1) + decodeMs
        return if (total.isFinite()) total.roundToLong().coerceAtLeast(0L) else 0L
    }
}

enum class ImageEtaStage {
    ENCODING,
    DENOISING,
    DECODING,
}

/**
 * Live Image Generation ETA Estimator persisting EWMA `(encodeMs, perStepMs, decodeMs)` per
 * `(packId, width, height, steps)` on disk (zero new deps, atomic persistence, cold-start
 * pixel-scaled priors when no prior sample exists yet).
 */
class ImageTimingEstimator(
    private val storeFile: File? = null,
    private val ewmaAlpha: Double = DEFAULT_EWMA_ALPHA,
) {
    private val lock = Any()
    private val profiles = linkedMapOf<String, ImageTimingProfile>()
    private var loaded = false

    fun recordObservation(
        key: ImageTimingKey,
        encodeMs: Double,
        perStepMs: Double,
        decodeMs: Double,
    ): ImageTimingProfile {
        if (!encodeMs.isFinite() || !perStepMs.isFinite() || !decodeMs.isFinite()) {
            return getProfileOrPrior(key)
        }
        val enc = encodeMs.coerceIn(50.0, 600_000.0)
        val step = perStepMs.coerceIn(20.0, 120_000.0)
        val dec = decodeMs.coerceIn(50.0, 300_000.0)
        val k = key.wireKey()

        synchronized(lock) {
            ensureLoadedLocked()
            val prev = profiles[k]
            val updated = if (prev == null) {
                ImageTimingProfile(enc, step, dec, samples = 1)
            } else {
                val a = ewmaAlpha.coerceIn(0.05, 0.95)
                ImageTimingProfile(
                    encodeMs = a * enc + (1.0 - a) * prev.encodeMs,
                    perStepMs = a * step + (1.0 - a) * prev.perStepMs,
                    decodeMs = a * dec + (1.0 - a) * prev.decodeMs,
                    samples = prev.samples + 1,
                )
            }
            profiles[k] = updated
            persistLocked()
            return updated
        }
    }

    fun getProfileOrPrior(key: ImageTimingKey): ImageTimingProfile {
        synchronized(lock) {
            ensureLoadedLocked()
            profiles[key.wireKey()]?.let { return it }
        }
        return defaultPrior(key)
    }

    fun estimateTotalMs(key: ImageTimingKey): Long =
        getProfileOrPrior(key).totalMs(key.steps)

    fun estimateRemainingMs(
        key: ImageTimingKey,
        stage: ImageEtaStage,
        completedSteps: Int = 0,
    ): Long {
        val prof = getProfileOrPrior(key)
        val totalSteps = key.steps.coerceAtLeast(1)
        val doneSteps = completedSteps.coerceIn(0, totalSteps)
        val remSteps = (totalSteps - doneSteps).coerceAtLeast(0)
        val remMs = when (stage) {
            ImageEtaStage.ENCODING -> prof.encodeMs + prof.perStepMs * totalSteps + prof.decodeMs
            ImageEtaStage.DENOISING -> prof.perStepMs * remSteps + prof.decodeMs
            ImageEtaStage.DECODING -> prof.decodeMs
        }
        return if (remMs.isFinite()) remMs.roundToLong().coerceAtLeast(0L) else 0L
    }

    fun formatEtaLabel(remainingMs: Long, isArabic: Boolean = false): String {
        val sec = ((remainingMs + 500L) / 1_000L).coerceAtLeast(1L)
        return if (sec >= 60L) {
            val mins = sec / 60L
            val remSec = sec % 60L
            if (isArabic) "~${mins}د ${remSec}ث" else "~${mins}m ${remSec}s left"
        } else {
            if (isArabic) "~${sec}ث متبقية" else "~${sec}s left"
        }
    }

    private fun defaultPrior(key: ImageTimingKey): ImageTimingProfile {
        val mpScale = ((key.width.toDouble() * key.height.toDouble()) / (1024.0 * 1024.0)).coerceIn(0.25, 2.5)
        val isMing = key.packId.contains("ming", ignoreCase = true)
        val encodePrior = if (isMing) 6_000.0 else 3_000.0
        val stepPrior = (if (isMing) 2_600.0 else 2_000.0) * mpScale
        val decodePrior = 2_400.0 * mpScale
        return ImageTimingProfile(encodePrior, stepPrior, decodePrior, samples = 0)
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val file = storeFile ?: return
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val obj = root.optJSONObject("profiles") ?: return@runCatching
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val p = obj.optJSONObject(k) ?: continue
                val enc = p.optDouble("encode_ms", Double.NaN)
                val step = p.optDouble("per_step_ms", Double.NaN)
                val dec = p.optDouble("decode_ms", Double.NaN)
                val n = p.optInt("samples", 0)
                if (enc.isFinite() && step.isFinite() && dec.isFinite() && n > 0) {
                    profiles[k] = ImageTimingProfile(enc, step, dec, n)
                }
            }
        }
    }

    private fun persistLocked() {
        val file = storeFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val obj = JSONObject()
            for ((k, v) in profiles) {
                obj.put(
                    k,
                    JSONObject().apply {
                        put("encode_ms", v.encodeMs)
                        put("per_step_ms", v.perStepMs)
                        put("decode_ms", v.decodeMs)
                        put("samples", v.samples)
                    },
                )
            }
            val root = JSONObject().apply {
                put("version", 1)
                put("profiles", obj)
            }
            val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(root.toString().toByteArray(Charsets.UTF_8))
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }
    }

    companion object {
        const val DEFAULT_EWMA_ALPHA: Double = 0.35
    }
}
