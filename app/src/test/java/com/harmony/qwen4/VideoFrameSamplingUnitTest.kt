// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.MediaMetadataRetriever
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.VisionPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoFrameSamplingUnitTest {

    private fun resolveAppRoot(): File = when {
        File("src/main").isDirectory -> File(".")
        File("app/src/main").isDirectory -> File("app")
        else -> File(".")
    }

    @Test
    fun adaptiveFrameCountMatchesVisionPresetsAndClampsShortClipsToEvenBounds() {
        // Standard clips (>= 2s): FAST=8 (grid_t=4), BALANCED=12 (grid_t=6), DETAILED=16 (grid_t=8)
        for (durMs in listOf(2_000L, 4_000L, 10_000L, 45_000L)) {
            val fast = MediaEncoder.computeAdaptiveVideoSamplingPlan(durMs, VisionPreset.FAST)
            assertEquals(8, fast.frameCount)
            assertEquals(4, fast.temporalGridT)
            assertEquals(8, fast.timestampsUs.size)

            val balanced = MediaEncoder.computeAdaptiveVideoSamplingPlan(durMs, VisionPreset.BALANCED)
            assertEquals(12, balanced.frameCount)
            assertEquals(6, balanced.temporalGridT)
            assertEquals(12, balanced.timestampsUs.size)

            val detailed = MediaEncoder.computeAdaptiveVideoSamplingPlan(durMs, VisionPreset.DETAILED)
            assertEquals(16, detailed.frameCount)
            assertEquals(8, detailed.temporalGridT)
            assertEquals(16, detailed.timestampsUs.size)
        }

        // Short clips (< 2s) and malformed durations: ALWAYS even in [4, 8]
        for (durMs in listOf(0L, 250L, 800L, 999L, 1_000L, 1_400L, 1_500L, 1_999L)) {
            for (preset in VisionPreset.entries) {
                val plan = MediaEncoder.computeAdaptiveVideoSamplingPlan(durMs, preset)
                assertEquals("Frame count must always be even (dur=$durMs, preset=$preset)", 0, plan.frameCount % 2)
                assertTrue("Short clip frameCount must be in 4..8, got ${plan.frameCount}", plan.frameCount in 4..8)
                assertEquals(plan.frameCount / 2, plan.temporalGridT)
                assertEquals(plan.frameCount, plan.timestampsUs.size)
                // Strictly ascending timestamps inside [0, durationUs]
                for (i in 1 until plan.timestampsUs.size) {
                    assertTrue(plan.timestampsUs[i] > plan.timestampsUs[i - 1])
                }
            }
        }
    }

    @Test
    fun effectiveFpsAndMidpointTimestampsMatchWallClockTimeForTemporalPairs() {
        // 4.0s @ FAST (8 frames -> 2.0 fps): temporal patch 0 midpoint = 0.5s (<0.5 seconds>!)
        val plan4s = MediaEncoder.computeAdaptiveVideoSamplingPlan(4_000L, VisionPreset.FAST)
        assertEquals(2.0, plan4s.effectiveFps, 1e-6)
        assertEquals(250_000L, plan4s.timestampsUs[0])
        assertEquals(750_000L, plan4s.timestampsUs[1])
        val pair0MidSec = (plan4s.timestampsUs[0] + plan4s.timestampsUs[1]) / 2_000_000.0
        assertEquals(0.5, pair0MidSec, 1e-6)
        assertEquals((2 * 0 + 1) / plan4s.effectiveFps, pair0MidSec, 1e-6)

        // 2.0s @ DETAILED (16 frames -> 8.0 fps, NOT truncated at old 4.0 cap!)
        val plan2sHigh = MediaEncoder.computeAdaptiveVideoSamplingPlan(2_000L, VisionPreset.DETAILED)
        assertEquals(16, plan2sHigh.frameCount)
        assertEquals(8.0, plan2sHigh.effectiveFps, 1e-6)
        for (k in 0 until plan2sHigh.temporalGridT) {
            val actualMidSec = (plan2sHigh.timestampsUs[2 * k] + plan2sHigh.timestampsUs[2 * k + 1]) / 2_000_000.0
            val expectedWallSec = (2 * k + 1).toDouble() / plan2sHigh.effectiveFps
            assertEquals("Patch $k midpoint mismatch", expectedWallSec, actualMidSec, 1e-3)
        }

        // 60.0s @ BALANCED (12 frames -> 0.20 fps, NOT clamped up to old 0.25 floor!)
        val plan60s = MediaEncoder.computeAdaptiveVideoSamplingPlan(60_000L, VisionPreset.BALANCED)
        assertEquals(0.2, plan60s.effectiveFps, 1e-6)
        for (k in 0 until plan60s.temporalGridT) {
            val actualMidSec = (plan60s.timestampsUs[2 * k] + plan60s.timestampsUs[2 * k + 1]) / 2_000_000.0
            val expectedWallSec = (2 * k + 1).toDouble() / plan60s.effectiveFps
            assertEquals("Long clip patch $k midpoint mismatch", expectedWallSec, actualMidSec, 1e-3)
        }
    }

    @Test
    fun frameExtractionUsesOptionClosestSyncPrimaryAndFallsBackToClosestOnDuplicateOrFailure() {
        assertEquals(MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MediaEncoder.FRAME_EXTRACT_PRIMARY_OPTION)
        assertEquals(MediaMetadataRetriever.OPTION_CLOSEST, MediaEncoder.FRAME_EXTRACT_FALLBACK_OPTION)

        // 1) Healthy clip with unique sync keyframe: OPTION_CLOSEST_SYNC succeeds immediately, NEVER touches OPTION_CLOSEST
        val callsPrimaryOk = mutableListOf<Int?>()
        val framePrimary = MediaEncoder.extractFrameWithClosestFallback(1_250_000L) { _, opt ->
            callsPrimaryOk += opt
            if (opt == MediaMetadataRetriever.OPTION_CLOSEST_SYNC) "sync_unique_frame" else "slow_exact_frame"
        }
        assertEquals("sync_unique_frame", framePrimary)
        assertEquals(listOf<Int?>(MediaMetadataRetriever.OPTION_CLOSEST_SYNC), callsPrimaryOk)

        // 2) Short clip where OPTION_CLOSEST_SYNC collapses onto previous keyframe: falls back to OPTION_CLOSEST!
        val callsDupFallback = mutableListOf<Int?>()
        val discarded = mutableListOf<String>()
        val frameExact = MediaEncoder.extractFrameWithClosestFallback(
            timeUs = 1_500_000L,
            isDuplicateOfPrevious = { it == "dup_sync_frame" },
            releaseDiscarded = { discarded += it },
        ) { _, opt ->
            callsDupFallback += opt
            if (opt == MediaMetadataRetriever.OPTION_CLOSEST_SYNC) "dup_sync_frame" else "distinct_closest_frame"
        }
        assertEquals("distinct_closest_frame", frameExact)
        assertEquals(
            listOf<Int?>(MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MediaMetadataRetriever.OPTION_CLOSEST),
            callsDupFallback,
        )
        assertEquals(listOf("dup_sync_frame"), discarded)

        // 3) Malformed clip where OPTION_CLOSEST_SYNC returns null: cleanly falls back to OPTION_CLOSEST
        val callsFallback = mutableListOf<Int?>()
        val frameFallback = MediaEncoder.extractFrameWithClosestFallback(2_500_000L) { _, opt ->
            callsFallback += opt
            if (opt == MediaMetadataRetriever.OPTION_CLOSEST) "closest_fallback_frame" else null
        }
        assertEquals("closest_fallback_frame", frameFallback)
        assertEquals(
            listOf<Int?>(MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MediaMetadataRetriever.OPTION_CLOSEST),
            callsFallback,
        )

        // 4) Extreme fallback when both scaled options fail: attempts unscaled default (null) once
        val callsDefault = mutableListOf<Int?>()
        val frameDefault = MediaEncoder.extractFrameWithClosestFallback(3_000_000L) { _, opt ->
            callsDefault += opt
            if (opt == null) "default_unscaled_frame" else null
        }
        assertEquals("default_unscaled_frame", frameDefault)
        assertEquals(
            listOf<Int?>(MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MediaMetadataRetriever.OPTION_CLOSEST, null),
            callsDefault,
        )

        // 5) Source wiring check in MediaEncoder.kt & HarmonyViewModel.kt
        val root = resolveAppRoot()
        val encoderSrc = File(root, "src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        assertTrue(encoderSrc.contains("MediaMetadataRetriever.OPTION_CLOSEST_SYNC"))
        assertTrue(encoderSrc.contains("MediaMetadataRetriever.OPTION_CLOSEST"))
        assertTrue(encoderSrc.contains("computeAdaptiveVideoSamplingPlan"))
        val vmSrc = File(root, "src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("MediaEncoder.encodeVideoFrames("))
        assertFalse(vmSrc.contains("Extracting 4 video frames"))
    }
}
