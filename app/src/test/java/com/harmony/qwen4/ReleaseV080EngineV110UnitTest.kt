// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun appBuildGradlePinsVersionCode24AndVersionName500() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 24"))
        assertTrue(gradle.contains("versionName = \"5.0.0\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV500ReleaseUrlAndAllArtifactSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v5.0.0", json.getString("engine_release_tag"))
        assertEquals("36deff031bc65f950c41e49f4f0c4ae97432efce", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v5.0.0",
            json.getString("engine_release_url"),
        )
        assertEquals("https://huggingface.co/MidhatN/Harmony-v5", json.getString("model_hub"))

        val arts = json.getJSONObject("artifacts")
        assertEquals(12, arts.length())
        assertFalse("Purged v4 reflex_jni_arm64 must not be present in v5.0.0 ENGINE_VERSION.json", arts.has("reflex_jni_arm64"))
        assertFalse("Purged v4 waraqa_ocr_model must not be present in v5.0.0 ENGINE_VERSION.json", arts.has("waraqa_ocr_model"))
        assertFalse("Purged v4 reflex_cli_reference must not be present in v5.0.0 ENGINE_VERSION.json", json.has("reflex_cli_reference"))

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(4_145_040L, jni.getLong("size_bytes"))
        assertEquals("31522b6f96bf91410fd6f224cfd479de0a842779c6c876942ebcd56e826dbe3f", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(588_360L, imgJni.getLong("size_bytes"))
        assertEquals("ba50ddc1cb8e7fc5273a8a9c0d04d07e94f2912cbdd98347adadfd99b186ae75", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val ocrJni = arts.getJSONObject("ocr_jni_arm64")
        assertEquals("libharmony_ocr_engine.so", ocrJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so", ocrJni.getString("stage_relpath"))
        assertEquals(426_808L, ocrJni.getLong("size_bytes"))
        assertEquals("60c20075816a23e945481d248239f09ac2d7befd3daa1f875b4832550e67dcbe", ocrJni.getString("sha256"))
        assertTrue(ocrJni.getBoolean("required"))

        val audioJni = arts.getJSONObject("audio_jni_arm64")
        assertEquals("libharmony_audio_engine.so", audioJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_audio_engine.so", audioJni.getString("stage_relpath"))
        assertEquals(482_264L, audioJni.getLong("size_bytes"))
        assertEquals("42a59db61a300c08e02856b629189864e04f1d94a2224e369d940c3bb1319f92", audioJni.getString("sha256"))
        assertTrue(audioJni.getBoolean("required"))

        val avVideoJni = arts.getJSONObject("av_video_jni_arm64")
        assertEquals("libharmony_av_video_engine.so", avVideoJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_av_video_engine.so", avVideoJni.getString("stage_relpath"))
        assertEquals(227_328L, avVideoJni.getLong("size_bytes"))
        assertEquals("93969a1139a3950acf21f973a4a9eff0835b47387e1f74342959fc8ae6e73e20", avVideoJni.getString("sha256"))
        assertTrue(avVideoJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(3_105_632L, v81.getLong("size_bytes"))
        assertEquals("cd9c2142bd4e38a8673e7a7329a098b7c4fe0bd4b19cc33d5b1e790acd7e9999", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(3_081_120L, v79.getLong("size_bytes"))
        assertEquals("fb8ffbd6cda07a6a79a6c8efe2795f39ce7a2e3dbf5b83403fa7fd1db6d3f413", v79.getString("sha256"))
        assertTrue(v79.getBoolean("required"))

        val v85 = arts.getJSONObject("dsp_v85")
        assertEquals("libq4_dsp_skel_v85.so", v85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_dsp_skel_v85.so", v85.getString("stage_relpath"))
        assertEquals(3_105_856L, v85.getLong("size_bytes"))
        assertEquals("75e24a91781c9d27048d91b714c0b714ea60f81e71cd80e125d7eedaf1721ae6", v85.getString("sha256"))
        assertTrue(v85.getBoolean("required"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(837_144L, imgV81.getLong("size_bytes"))
        assertEquals("d26551684e3ac29a5473adf43dfcc42184a5eeb612425c11893c2a9335abcec8", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(832_952L, imgV79.getLong("size_bytes"))
        assertEquals("67ecb2e578dea4ca80512e3d961240b909cea272bbc258d2292ab1246976faa4", imgV79.getString("sha256"))
        assertTrue(imgV79.getBoolean("required"))

        val imgV85 = arts.getJSONObject("img_dsp_v85")
        assertEquals("libq4_img_skel_v85.so", imgV85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_img_skel_v85.so", imgV85.getString("stage_relpath"))
        assertEquals(837_144L, imgV85.getLong("size_bytes"))
        assertEquals("7baea196dbddfdbdf9f9d87c68411283023b0e3d1bba2147e4fa797a71035247", imgV85.getString("sha256"))
        assertTrue(imgV85.getBoolean("required"))

        val dbgSyms = arts.getJSONObject("native_debug_symbols")
        assertEquals("harmony-native-debug-symbols-arm64-v8a.zip", dbgSyms.getString("filename"))
        assertEquals(1_375_901L, dbgSyms.getLong("size_bytes"))
        assertEquals("84c66520cfd06aa8109bc263c16c31d3af2c4be735104a7d3ccbf782231450e4", dbgSyms.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(4_192_600L, cli.getLong("size_bytes"))
        assertEquals("58eab5f627a3cbcdc223d366d1db21ed9631449e2d3310ff54a8c88e592190bd", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(603_432L, imgCli.getLong("size_bytes"))
        assertEquals("2d1d9defb5471639118e335b5f1f077f95adae9df456c21d53c43ca20fdd3f59", imgCli.getString("sha256"))

        val ocrCli = json.getJSONObject("ocr_cli_reference")
        assertEquals("q4-ocr", ocrCli.getString("filename"))
        assertEquals(422_192L, ocrCli.getLong("size_bytes"))
        assertEquals("e48479bfe80c14943df657a6c26487d67a63291ba24c5300e6a763b5fa22d22b", ocrCli.getString("sha256"))

        val audioCli = json.getJSONObject("audio_cli_reference")
        assertEquals("q4-audio", audioCli.getString("filename"))
        assertEquals(463_328L, audioCli.getLong("size_bytes"))
        assertEquals("5893960841920a93c125be45e984a638abe2a2bf5b4d1d909aadfa2a65825590", audioCli.getString("sha256"))

        val avVideoCli = json.getJSONObject("av_video_cli_reference")
        assertEquals("q4-av-video", avVideoCli.getString("filename"))
        assertEquals(232_640L, avVideoCli.getLong("size_bytes"))
        assertEquals("b874cd3db2ec69fb4654053bf5e8fbac84f57964c95c3784c8e9cbcf101b0fed", avVideoCli.getString("sha256"))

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
