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
    fun appBuildGradlePinsVersionCode17AndVersionName301() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 17"))
        assertTrue(gradle.contains("versionName = \"3.0.1\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV301ReleaseUrlAndAllElevenArtifactSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v3.0.1", json.getString("engine_release_tag"))
        assertEquals("9c089387e99fbd8ea0574a2df28e8833a0784012", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v3.0.1",
            json.getString("engine_release_url"),
        )

        val arts = json.getJSONObject("artifacts")
        assertEquals(11, arts.length())

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(2709600L, jni.getLong("size_bytes"))
        assertEquals("7907f64280f9d8d3d75f0039790af8919d56d670e3f9584b2fb8216f86afd86a", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(392240L, imgJni.getLong("size_bytes"))
        assertEquals("694afba95251e048579638b364c8aa940ce13baa2e1f8fae735ee3b21c2c8a22", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val ocrJni = arts.getJSONObject("ocr_jni_arm64")
        assertEquals("libharmony_ocr_engine.so", ocrJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so", ocrJni.getString("stage_relpath"))
        assertEquals(314896L, ocrJni.getLong("size_bytes"))
        assertEquals("fc5fca55a9d12c1512145f4c14832ce4642afc03eec555701be8149d18ef3dd1", ocrJni.getString("sha256"))
        assertTrue(ocrJni.getBoolean("required"))

        val reflexJni = arts.getJSONObject("reflex_jni_arm64")
        assertEquals("libharmony_reflex_engine.so", reflexJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so", reflexJni.getString("stage_relpath"))
        assertEquals(108360L, reflexJni.getLong("size_bytes"))
        assertEquals("2672599c94b8fa23e0d1a23f13ddc1f7856eef0c13eed3db454eda3514832b38", reflexJni.getString("sha256"))
        assertTrue(reflexJni.getBoolean("required"))

        val audioJni = arts.getJSONObject("audio_jni_arm64")
        assertEquals("libharmony_audio_engine.so", audioJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_audio_engine.so", audioJni.getString("stage_relpath"))
        assertEquals(232496L, audioJni.getLong("size_bytes"))
        assertEquals("1474fbc54a6ad5b8b6777a64c2032827b16a02be87c757a9e0ea882df4f54643", audioJni.getString("sha256"))
        assertTrue(audioJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(1818848L, v81.getLong("size_bytes"))
        assertEquals("61476417c35b863075a81f33d81d7ad773cf37c61e8649c58e33c4decbf36134", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(1802496L, v79.getLong("size_bytes"))
        assertEquals("3f369da354b287d631f828212da375d7127082f2b8f6e576797fd68ea5d14d7d", v79.getString("sha256"))

        val v85 = arts.getJSONObject("dsp_v85")
        assertEquals("libq4_dsp_skel_v85.so", v85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_dsp_skel_v85.so", v85.getString("stage_relpath"))
        assertEquals(1819040L, v85.getLong("size_bytes"))
        assertEquals("7c9c1a5993f90f3d079ddb1921b5868445e2585bb1834d19f52924518c0350f1", v85.getString("sha256"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(700056L, imgV81.getLong("size_bytes"))
        assertEquals("4cfb594a3355c68b13882d370b53a8a90d7b531fa5a6cf6e54c668999cc41777", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(695896L, imgV79.getLong("size_bytes"))
        assertEquals("2dad024b80914ff5ae9ca6efd431b44505255f4f8c892fe5a87be47a1a4aec6b", imgV79.getString("sha256"))

        val waraqaModel = arts.getJSONObject("waraqa_ocr_model")
        assertEquals("waraqa_v1_q8.q4ocr", waraqaModel.getString("filename"))
        assertEquals("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr", waraqaModel.getString("stage_relpath"))
        assertEquals(13498272L, waraqaModel.getLong("size_bytes"))
        assertEquals("764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a", waraqaModel.getString("sha256"))
        assertTrue(waraqaModel.getBoolean("required"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(2728584L, cli.getLong("size_bytes"))
        assertEquals("c7a488157d3f856987f48e28e175324f237b8241e94272aabf74b484fd606f1f", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(400344L, imgCli.getLong("size_bytes"))
        assertEquals("4255cbb419d404ea9399c02373f37ac816cc7189d4e6e94fde77e3823df43f62", imgCli.getString("sha256"))

        val ocrCli = json.getJSONObject("ocr_cli_reference")
        assertEquals("q4-ocr", ocrCli.getString("filename"))
        assertEquals(313672L, ocrCli.getLong("size_bytes"))
        assertEquals("4a3aa03de5eb7b1cfc3c144fb3618fbe1787fb71ad48f6c16014aa88ba2795b0", ocrCli.getString("sha256"))

        val reflexCli = json.getJSONObject("reflex_cli_reference")
        assertEquals("q4-reflex", reflexCli.getString("filename"))
        assertEquals(101296L, reflexCli.getLong("size_bytes"))
        assertEquals("7df603cc3f20833c66e3e5b1d40af3d64a988b1685656f182cb5ecc9ca71d4a8", reflexCli.getString("sha256"))

        val audioCli = json.getJSONObject("audio_cli_reference")
        assertEquals("q4-audio", audioCli.getString("filename"))
        assertEquals(225816L, audioCli.getLong("size_bytes"))
        assertEquals("e665ccd7f10b54baf9b4afd8eb37926079c95183ed55ce82ec4eec5e647a5a3f", audioCli.getString("sha256"))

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
