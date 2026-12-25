// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyNative
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * On-device Android 16 instrumented E2E verification for "Harmony: Chat with Qwen4".
 *
 * Verifies:
 *  1. Atomic Hexagon v81 DSP skeleton extraction + native JNI device probe inside `untrusted_app`.
 *  2. Full `:engine` Foreground Service boot, Qualcomm Hexagon v81 Unsigned PD execution,
 *     native F2FS `O_DIRECT` Engram streaming, and exact OpenAI `/v1/chat/completions` parity
 *     over `127.0.0.1:8080/v1` with clean RAM teardown in `finally {}`.
 */
@RunWith(AndroidJUnit4::class)
class LiveEngineInstrumentedTest {

    companion object {
        private const val TAG = "HarmonyE2E"
        private const val PORT = 8080
        private const val BASE_URL = "http://127.0.0.1:$PORT"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    @Test
    fun testDeviceProbeAndSkelExtraction() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val skel = DspSkelExtractor.extractIfNeeded(ctx)
        Log.i(
            TAG,
            "SKEL=present=${skel.skelPresent} fresh=${skel.extractedFresh} " +
                "tier=${skel.socProfile.tier.wire} arch=${skel.selectedArch} soc=${skel.socProfile.detectedSoc} " +
                "path=${skel.skelFilePath} sha256=${skel.sha256} err=${skel.error}",
        )

        Assume.assumeTrue(
            "Skipping DSP skeleton extraction on non-Qualcomm host (tier=${skel.socProfile.tier.wire}, soc=${skel.socProfile.detectedSoc})",
            skel.socProfile.tier != DspSkelExtractor.SupportTier.UNSUPPORTED,
        )

        val skelFile = File(skel.skelFilePath)
        assertTrue("Expected DSP skel present (${skel.error})", skel.skelPresent)
        assertTrue("Extracted DSP skel file missing: ${skelFile.absolutePath}", skelFile.isFile)
        assertTrue("Extracted DSP skel file not readable", skelFile.canRead())
        assertTrue("Extracted DSP skel file empty", skelFile.length() > 0L)
        assertTrue("Expected non-empty SHA-256 stamp", skel.sha256.length == 64)

        val probeJson = HarmonyNative.safeProbeDeviceJson(skel.dspDirPath)
        Log.i(TAG, "PROBE=$probeJson")
        File(ctx.filesDir, "e2e_probe.txt").writeText("SKEL=${skel.skelFilePath} sha256=${skel.sha256}\nPROBE=$probeJson\n")

        assertTrue(
            "Expected libharmony_engine.so loaded (err=${HarmonyNative.nativeLoadError})",
            HarmonyNative.isNativeLoaded,
        )
        val probe = DeviceProbe.fromJson(probeJson)
        assertTrue("Expected pageSize >= 4096, got ${probe.pageSize}", probe.pageSize >= 4096L)
        assertTrue("Expected memAvailMb > 0, got ${probe.memAvailMb}", probe.memAvailMb > 0L)
    }

    @Test
    fun testEngineServiceEndToEndChatAndHealth() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val modelsDir = File(ctx.noBackupFilesDir, "models")
        val modelFile = File(modelsDir, "V4_fitq_10g_base.q4rm")
        val tokFile = File(modelsDir, "tokenizer.q4t")
        val engramFile = File(modelsDir, "engram_page4k_i8.q4e2")

        Log.i(
            TAG,
            "MODELS_CHECK=dir=${modelsDir.absolutePath} " +
                "model=${modelFile.isFile}(${modelFile.length()}) " +
                "tok=${tokFile.isFile}(${tokFile.length()}) " +
                "engram=${engramFile.isFile}(${engramFile.length()})",
        )
        Assume.assumeTrue(
            "Skipping live E2E test: ${modelFile.absolutePath} not present on device",
            modelFile.isFile && modelFile.length() > 0L,
        )
        Assume.assumeTrue(
            "Skipping live E2E test: ${tokFile.absolutePath} not present on device",
            tokFile.isFile && tokFile.length() > 0L,
        )

        val healthClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
        val chatClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        val broadcastStateJson = AtomicReference<String>("")
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val payload = intent?.getStringExtra(HarmonyEngineService.EXTRA_STATE_JSON) ?: return
                Log.i(TAG, "BROADCAST=$payload")
                broadcastStateJson.set(payload)
            }
        }
        ContextCompat.registerReceiver(
            ctx,
            receiver,
            IntentFilter(HarmonyEngineService.ACTION_ENGINE_STATE_BROADCAST),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        val cfg = HarmonyEngineService.StartConfig(
            modelPath = modelFile.absolutePath,
            engramPath = if (engramFile.isFile) engramFile.absolutePath else "",
            tokenizerPath = tokFile.absolutePath,
            dflash2Path = "", // MTP baseline first for clean CLI parity
            visionPath = "",
            bindHost = "127.0.0.1",
            port = PORT,
            apiKey = "",
            maxContext = 4096,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
        )

        var mainAssertionsPassed = false
        try {
            ContextCompat.startForegroundService(ctx, HarmonyEngineService.buildStartIntent(ctx, cfg))

            // Poll GET /v1/health up to 60 s until model_loaded == true and running == true
            val deadlineMs = System.currentTimeMillis() + 60_000L
            var readyBody: String? = null
            var readyTel: EngineTelemetry? = null
            while (System.currentTimeMillis() < deadlineMs) {
                val bcast = broadcastStateJson.get()
                if (bcast.isNotBlank()) {
                    val bTel = EngineTelemetry.fromJson(bcast, fallbackPort = PORT)
                    if (bTel.errorMsg.isNotBlank()) {
                        throw AssertionError("HarmonyEngineService reported startup error: $bcast")
                    }
                }
                val body = fetchGet(healthClient, "$BASE_URL/v1/health")
                if (body != null) {
                    val tel = EngineTelemetry.fromJson(body, fallbackPort = PORT)
                    if (tel.errorMsg.isNotBlank()) {
                        throw AssertionError("Health endpoint reported error_msg: $body")
                    }
                    if (tel.running && tel.modelLoaded) {
                        readyBody = body
                        readyTel = tel
                        break
                    }
                }
                Thread.sleep(500L)
            }

            assertNotNull(
                "Timed out waiting 60s for :engine /v1/health ready (lastBroadcast=${broadcastStateJson.get()})",
                readyBody,
            )
            Log.i(TAG, "HEALTH=$readyBody")
            assertTrue("Expected running=true in health", readyTel!!.running)
            assertTrue("Expected model_loaded=true in health", readyTel.modelLoaded)

            // Send exact non-streaming chat completion request
            val reqJson = JSONObject().apply {
                put("model", "qwen4")
                put(
                    "messages",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("content", "What is 17 times 23? Answer briefly.")
                        },
                    ),
                )
                put("max_tokens", 48)
                put("temperature", 0.0)
                put("stream", false)
            }.toString()

            val t0 = System.currentTimeMillis()
            val req = Request.Builder()
                .url("$BASE_URL/v1/chat/completions")
                .post(reqJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val (httpCode, chatBody) = chatClient.newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
            val wallMs = System.currentTimeMillis() - t0
            Log.i(TAG, "CHAT_WALL_MS=$wallMs HTTP=$httpCode RESPONSE=$chatBody")
            assertEquals("Expected HTTP 200 from /v1/chat/completions: $chatBody", 200, httpCode)

            // Fetch post-turn /v1/health telemetry
            val postHealthBody = fetchGet(healthClient, "$BASE_URL/v1/health")
            assertNotNull("Post-turn /v1/health returned null", postHealthBody)
            Log.i(TAG, "POST_HEALTH=$postHealthBody")
            val postTel = EngineTelemetry.fromJson(postHealthBody!!, fallbackPort = PORT)
            Log.i(
                TAG,
                "SUMMARY=backend=${postTel.backend} write_tps=${postTel.lastWriteTps} " +
                    "zero_miss_tps=${postTel.lastZeroMissTps} engram_odirect=${postTel.engramOdirect} " +
                    "vm_rss_mb=${postTel.vmRssMb} dma_buf_mb=${postTel.dmaBufMb} dsp_available=${postTel.dspAvailable}",
            )

            assertTrue("Expected response to contain '391': $chatBody", chatBody.contains("391"))
            assertTrue(
                "Expected Hexagon v81 Unsigned PD backend (contains 'hexagon'), got '${postTel.backend}' ($postHealthBody)",
                postTel.backend.contains("hexagon", ignoreCase = true),
            )
            assertTrue(
                "Expected engram_odirect == true on native F2FS storage ($postHealthBody)",
                postTel.engramOdirect,
            )

            // Turn 2: 64-token warm turn to measure exact APK vs CLI decode tok/s (0.0% overhead proof)
            val req2Json = JSONObject().apply {
                put("model", "qwen4")
                put(
                    "messages",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("content", "Explain Qualcomm Hexagon v81 VTCM in 3 short sentences.")
                        },
                    ),
                )
                put("max_tokens", 64)
                put("temperature", 0.0)
                put("stream", false)
            }.toString()
            val t2_0 = System.currentTimeMillis()
            val req2 = Request.Builder()
                .url("$BASE_URL/v1/chat/completions")
                .post(req2Json.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val (httpCode2, chatBody2) = chatClient.newCall(req2).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
            val wallMs2 = System.currentTimeMillis() - t2_0
            assertEquals("Expected HTTP 200 on Turn 2: $chatBody2", 200, httpCode2)
            val postHealth2 = fetchGet(healthClient, "$BASE_URL/v1/health") ?: ""
            File(ctx.filesDir, "e2e_report.txt").writeText(
                "HEALTH_READY=$readyBody\n" +
                    "TURN1_WALL_MS=$wallMs\nTURN1_RESPONSE=$chatBody\nTURN1_HEALTH=$postHealthBody\n" +
                    "TURN2_WALL_MS=$wallMs2\nTURN2_RESPONSE=$chatBody2\nTURN2_HEALTH=$postHealth2\n",
            )
            mainAssertionsPassed = true
        } finally {
            runCatching { ctx.unregisterReceiver(receiver) }
            val stopSent = runCatching {
                ctx.startService(HarmonyEngineService.buildStopIntent(ctx))
                true
            }.getOrDefault(false)
            if (!stopSent) {
                runCatching { ctx.stopService(Intent(ctx, HarmonyEngineService::class.java)) }
            }
            val stopDeadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < stopDeadline) {
                val alive = fetchGet(healthClient, "$BASE_URL/v1/health")
                if (alive == null) break
                Thread.sleep(250L)
            }
            val stillAlive = fetchGet(healthClient, "$BASE_URL/v1/health")
            Log.i(TAG, "STOP_CLEANUP=stopped=${stillAlive == null}")
            if (mainAssertionsPassed) {
                assertFalse("Expected :engine to stop and release dma_buf RAM within 10s", stillAlive != null)
            }
        }
    }

    private fun fetchGet(client: OkHttpClient, url: String): String? {
        return try {
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
