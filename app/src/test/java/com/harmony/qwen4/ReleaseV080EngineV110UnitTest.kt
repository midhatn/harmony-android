// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReleaseV080EngineV110UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun appBuildGradlePinsVersionCode21AndVersionName420() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 21"))
        assertTrue(gradle.contains("versionName = \"4.2.0\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV420ReleaseUrlAndAllArtifactSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v4.2.0", json.getString("engine_release_tag"))
        assertEquals("5de81ff5c49c177f52a31462b842913e6da1831b", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.2.0",
            json.getString("engine_release_url"),
        )
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4", json.getString("model_hub"))

        val arts = json.getJSONObject("artifacts")
        assertEquals(14, arts.length())

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(3_248_248L, jni.getLong("size_bytes"))
        assertEquals("d4ad4513ee78e3c16cf69600e4041e9af158cc4b71f77a65dc93301a961ad78f", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(532_976L, imgJni.getLong("size_bytes"))
        assertEquals("c80e5b509a5da2ac1eaf28f7d800b98c9457a0ca8606f28fc061473f7714246f", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val ocrJni = arts.getJSONObject("ocr_jni_arm64")
        assertEquals("libharmony_ocr_engine.so", ocrJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so", ocrJni.getString("stage_relpath"))
        assertEquals(577_744L, ocrJni.getLong("size_bytes"))
        assertEquals("67350a6cd92e9544aacbffb2f6fa46965da7b3cc6092a5e68a0ba4b343a9c4cf", ocrJni.getString("sha256"))
        assertTrue(ocrJni.getBoolean("required"))

        val reflexJni = arts.getJSONObject("reflex_jni_arm64")
        assertEquals("libharmony_reflex_engine.so", reflexJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so", reflexJni.getString("stage_relpath"))
        assertEquals(124_464L, reflexJni.getLong("size_bytes"))
        assertEquals("2f064cbf3222c7db7dcf80b3e8c069c3d8e3b97db9d06b5be9c7f7c19c439a26", reflexJni.getString("sha256"))
        assertTrue(reflexJni.getBoolean("required"))

        val audioJni = arts.getJSONObject("audio_jni_arm64")
        assertEquals("libharmony_audio_engine.so", audioJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_audio_engine.so", audioJni.getString("stage_relpath"))
        assertEquals(620_736L, audioJni.getLong("size_bytes"))
        assertEquals("16fd57567560e82a3eb819aa390d51da0e8e9c4f716ddd6c8a60d1c6e183940d", audioJni.getString("sha256"))
        assertTrue(audioJni.getBoolean("required"))

        val avVideoJni = arts.getJSONObject("av_video_jni_arm64")
        assertEquals("libharmony_av_video_engine.so", avVideoJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_av_video_engine.so", avVideoJni.getString("stage_relpath"))
        assertEquals(184_448L, avVideoJni.getLong("size_bytes"))
        assertEquals("7c3385d0b7d13782d7825e5b0d86b0a96bdc78168b1e973593a66de6211ca943", avVideoJni.getString("sha256"))
        assertTrue(avVideoJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(3_028_352L, v81.getLong("size_bytes"))
        assertEquals("3ba1c0461566b48818d635662d169620150af4b69e4290041e42e83836aaf2ef", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(3_007_968L, v79.getLong("size_bytes"))
        assertEquals("72df1706033f5590a9e1551dae0e20efa6158aa22205efa8611e8fabea659fc7", v79.getString("sha256"))

        val v85 = arts.getJSONObject("dsp_v85")
        assertEquals("libq4_dsp_skel_v85.so", v85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_dsp_skel_v85.so", v85.getString("stage_relpath"))
        assertEquals(3_028_576L, v85.getLong("size_bytes"))
        assertEquals("525a32362f5f2dc80e2ce137741383486dd5013711877b0279197a8c100f189a", v85.getString("sha256"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(863_768L, imgV81.getLong("size_bytes"))
        assertEquals("8a8ffe2447853474a30473b3045f566361fdc9935179e1ac1f5211c53174afe9", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(859_608L, imgV79.getLong("size_bytes"))
        assertEquals("0e9e04a3411fed287fb155312fb41c9d1980ea1587e81bc40828750417bb424e", imgV79.getString("sha256"))

        val imgV85 = arts.getJSONObject("img_dsp_v85")
        assertEquals("libq4_img_skel_v85.so", imgV85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_img_skel_v85.so", imgV85.getString("stage_relpath"))
        assertEquals(863_768L, imgV85.getLong("size_bytes"))
        assertEquals("d00aaf85b67e7726550d0b92195ccda777a10c547e4f54ad85e3f313331a21a4", imgV85.getString("sha256"))

        val waraqaModel = arts.getJSONObject("waraqa_ocr_model")
        assertEquals("waraqa_v1_q8.q4ocr", waraqaModel.getString("filename"))
        assertEquals("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr", waraqaModel.getString("stage_relpath"))
        assertEquals(13_498_272L, waraqaModel.getLong("size_bytes"))
        assertEquals("764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a", waraqaModel.getString("sha256"))
        assertTrue(waraqaModel.getBoolean("required"))

        val dbgSyms = arts.getJSONObject("native_debug_symbols")
        assertEquals("harmony-native-debug-symbols-arm64-v8a.zip", dbgSyms.getString("filename"))
        assertEquals(1_802_649L, dbgSyms.getLong("size_bytes"))
        assertEquals("9f12aac0bb58183571e55823352b3037b6ae36e9537d79c467da3a795c78f1c2", dbgSyms.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(4_106_080L, cli.getLong("size_bytes"))
        assertEquals("b4898a5c59f20ab97bf72e83679517d03fed647476d4945c04da81676010ed21", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(604_208L, imgCli.getLong("size_bytes"))
        assertEquals("6ef9bc1e6b9dd32ce5e4d01aff6734940f2739d0bbe5a864c4479cb3779c63c4", imgCli.getString("sha256"))

        val ocrCli = json.getJSONObject("ocr_cli_reference")
        assertEquals("q4-ocr", ocrCli.getString("filename"))
        assertEquals(593_304L, ocrCli.getLong("size_bytes"))
        assertEquals("7f05df9139e582c92f81f956a3bd94f9963bf504b7842bdcba088218ead92c74", ocrCli.getString("sha256"))

        val reflexCli = json.getJSONObject("reflex_cli_reference")
        assertEquals("q4-reflex", reflexCli.getString("filename"))
        assertEquals(157_424L, reflexCli.getLong("size_bytes"))
        assertEquals("455dd7d0efcddb48afb2c26493dcc72a9034d6ab10b3b4e1515b7ba361ed1f0d", reflexCli.getString("sha256"))

        val audioCli = json.getJSONObject("audio_cli_reference")
        assertEquals("q4-audio", audioCli.getString("filename"))
        assertEquals(689_464L, audioCli.getLong("size_bytes"))
        assertEquals("4ad66f119000d69ab1f726f93b5510b15239f98e75d9fa20f9f15380ef363810", audioCli.getString("sha256"))

        val avVideoCli = json.getJSONObject("av_video_cli_reference")
        assertEquals("q4-av-video", avVideoCli.getString("filename"))
        assertEquals(258_272L, avVideoCli.getLong("size_bytes"))
        assertEquals("5aba1056061a52a68084c184001586e61902dc10323d5446cf14081a6532176d", avVideoCli.getString("sha256"))

        // Confirm app/src/main/assets/ENGINE_VERSION.json mirrors root ENGINE_VERSION.json verbatim
        val assetsEv = resolveAppFile("src/main/assets/ENGINE_VERSION.json")
        assertTrue("Bundled assets/ENGINE_VERSION.json must exist", assetsEv.isFile)
        assertEquals(resolveRepoFile("ENGINE_VERSION.json").readText(), assetsEv.readText())

        // Confirm HarmonyImageService extracts arch-matched libq4_img_skel.so via DspSkelExtractor
        val imgSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyImageService.kt").readText()
        assertTrue(imgSvcSrc.contains("DspSkelExtractor.extractImageSkelIfNeeded("))
        val extractorSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/DspSkelExtractor.kt").readText()
        assertTrue(extractorSrc.contains("hexagon/v81/libq4_img_skel.so"))
        assertTrue(extractorSrc.contains("hexagon/v79/libq4_img_skel.so"))
        val proguard = resolveAppFile("proguard-rules.pro").readText()
        assertTrue(proguard.contains("com.harmony.qwen4.service.HarmonyImageNative"))
        assertTrue(proguard.contains("onStepProgress(int, int, byte[], int, int)"))
        assertTrue(proguard.contains("com.harmony.qwen4.ocr.WaraqaNativeBridge"))
    }
}
