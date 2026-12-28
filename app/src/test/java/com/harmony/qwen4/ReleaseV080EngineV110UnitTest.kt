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
    fun appBuildGradlePinsVersionCode20AndVersionName410() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 20"))
        assertTrue(gradle.contains("versionName = \"4.1.0\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV410ReleaseUrlAndAllArtifactSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v4.1.0", json.getString("engine_release_tag"))
        assertEquals("ce2d073deafc20d478c156e0fb0473e6a786986c", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.1.0",
            json.getString("engine_release_url"),
        )
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4", json.getString("model_hub"))

        val arts = json.getJSONObject("artifacts")
        assertEquals(14, arts.length())

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(3_824_344L, jni.getLong("size_bytes"))
        assertEquals("59dca022f385fc5961aee79fd7ec6b8093e36af0339f8c3d203e6f532f9b7f29", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(524_976L, imgJni.getLong("size_bytes"))
        assertEquals("af703f3a6ff24dc09071fc4b8004e1b4f9118f5845aaf00f29f1ff0f0eb66d00", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val ocrJni = arts.getJSONObject("ocr_jni_arm64")
        assertEquals("libharmony_ocr_engine.so", ocrJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so", ocrJni.getString("stage_relpath"))
        assertEquals(596_336L, ocrJni.getLong("size_bytes"))
        assertEquals("b4bda787fb6e4e9a3f4fcf835b40daa73c3e37205cf506f855bcf7e553e0fd86", ocrJni.getString("sha256"))
        assertTrue(ocrJni.getBoolean("required"))

        val reflexJni = arts.getJSONObject("reflex_jni_arm64")
        assertEquals("libharmony_reflex_engine.so", reflexJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so", reflexJni.getString("stage_relpath"))
        assertEquals(164_776L, reflexJni.getLong("size_bytes"))
        assertEquals("39e8fc45afaf23cce349637a6f229854647a294af3bec8a3c95c69bde0242df2", reflexJni.getString("sha256"))
        assertTrue(reflexJni.getBoolean("required"))

        val audioJni = arts.getJSONObject("audio_jni_arm64")
        assertEquals("libharmony_audio_engine.so", audioJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_audio_engine.so", audioJni.getString("stage_relpath"))
        assertEquals(629_096L, audioJni.getLong("size_bytes"))
        assertEquals("2feb88206df24988f84fdc436ab61724a7287df1d429f87679432d5bfaf0580c", audioJni.getString("sha256"))
        assertTrue(audioJni.getBoolean("required"))

        val avVideoJni = arts.getJSONObject("av_video_jni_arm64")
        assertEquals("libharmony_av_video_engine.so", avVideoJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_av_video_engine.so", avVideoJni.getString("stage_relpath"))
        assertEquals(250_096L, avVideoJni.getLong("size_bytes"))
        assertEquals("095bed81f666f14ddd53beb6e23b5380c09b537059a49c8c177596b6303e36fd", avVideoJni.getString("sha256"))
        assertTrue(avVideoJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(2_975_424L, v81.getLong("size_bytes"))
        assertEquals("8124710cb2e26637d058b484b5e09f46c50e53c1ce5d3efcdd2cbe256f4e0bcf", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(2_959_136L, v79.getLong("size_bytes"))
        assertEquals("833f69d4d036e1aff6c23286b22ddf2729ca5e7682b6f24315f8a1bf60d2f588", v79.getString("sha256"))

        val v85 = arts.getJSONObject("dsp_v85")
        assertEquals("libq4_dsp_skel_v85.so", v85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_dsp_skel_v85.so", v85.getString("stage_relpath"))
        assertEquals(2_975_648L, v85.getLong("size_bytes"))
        assertEquals("594f6625a5e2f3d5e3c7c3696366011551bb71b567f5db0891c7acaec7710220", v85.getString("sha256"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(847_160L, imgV81.getLong("size_bytes"))
        assertEquals("e9a1726dc082b933154ad6a7a1c5f53d4681d76a81baf2ec2e7168112b7edf43", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(838_904L, imgV79.getLong("size_bytes"))
        assertEquals("83db21c29cf2112807a0bf5e1a65f4030b1e9530d374e0c71683f9348a08134d", imgV79.getString("sha256"))

        val imgV85 = arts.getJSONObject("img_dsp_v85")
        assertEquals("libq4_img_skel_v85.so", imgV85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_img_skel_v85.so", imgV85.getString("stage_relpath"))
        assertEquals(847_160L, imgV85.getLong("size_bytes"))
        assertEquals("576d0c75cd83dce00da0c96858ba5ca1a7837afdbf361e292e15761c9515a7f6", imgV85.getString("sha256"))

        val waraqaModel = arts.getJSONObject("waraqa_ocr_model")
        assertEquals("waraqa_v1_q8.q4ocr", waraqaModel.getString("filename"))
        assertEquals("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr", waraqaModel.getString("stage_relpath"))
        assertEquals(13_498_272L, waraqaModel.getLong("size_bytes"))
        assertEquals("764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a", waraqaModel.getString("sha256"))
        assertTrue(waraqaModel.getBoolean("required"))

        val dbgSyms = arts.getJSONObject("native_debug_symbols")
        assertEquals("harmony-native-debug-symbols-arm64-v8a.zip", dbgSyms.getString("filename"))
        assertEquals(1_675_745L, dbgSyms.getLong("size_bytes"))
        assertEquals("c0320974546d2751f7ff3b2a598fd2dfafc6c5b0fe5b1c12041688425e660b77", dbgSyms.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(3_841_456L, cli.getLong("size_bytes"))
        assertEquals("dc3126ed80823673fe6a412011d5eb6a6b4ee4f1f09402bc8dc76df37d6adb69", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(532_904L, imgCli.getLong("size_bytes"))
        assertEquals("74ad2b3be04d6dceaba0e432b6014221799aa01f326763a786ba53ed8ef1ccdf", imgCli.getString("sha256"))

        val ocrCli = json.getJSONObject("ocr_cli_reference")
        assertEquals("q4-ocr", ocrCli.getString("filename"))
        assertEquals(586_520L, ocrCli.getLong("size_bytes"))
        assertEquals("7cab7917000716fa8bbb583c31b298c79c793f5368325c91c095db84f3f8eb38", ocrCli.getString("sha256"))

        val reflexCli = json.getJSONObject("reflex_cli_reference")
        assertEquals("q4-reflex", reflexCli.getString("filename"))
        assertEquals(157_360L, reflexCli.getLong("size_bytes"))
        assertEquals("8060a4d7508f02fe69e70fcdc7a1ee966810aaa4f9c2b951833dedec7d172390", reflexCli.getString("sha256"))

        val audioCli = json.getJSONObject("audio_cli_reference")
        assertEquals("q4-audio", audioCli.getString("filename"))
        assertEquals(621_232L, audioCli.getLong("size_bytes"))
        assertEquals("8ef96ba5b0afd47516d17beda4b1e00bcce7c84351652129b767ab87edab23b4", audioCli.getString("sha256"))

        val avVideoCli = json.getJSONObject("av_video_cli_reference")
        assertEquals("q4-av-video", avVideoCli.getString("filename"))
        assertEquals(254_304L, avVideoCli.getLong("size_bytes"))
        assertEquals("75e747be0733daa7ba342a6116dfcded9c4c9b8af1e10a9dca42245d5dc1e25c", avVideoCli.getString("sha256"))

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
