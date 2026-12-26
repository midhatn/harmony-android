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
    fun appBuildGradlePinsVersionCode18AndVersionName400() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 18"))
        assertTrue(gradle.contains("versionName = \"4.0.0\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV400ReleaseUrlAndAllArtifactSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v4.0.0", json.getString("engine_release_tag"))
        assertEquals("16bea7a6c68d46443c16146386796d4245b42746", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.0.0",
            json.getString("engine_release_url"),
        )
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4", json.getString("model_hub"))

        val arts = json.getJSONObject("artifacts")
        assertEquals(13, arts.length())

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(3_441_424L, jni.getLong("size_bytes"))
        assertEquals("190a17546bd4e6cb9b0c2a825c1060af9a0ef45a9fbb5333d3fd5790d8766a3c", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(442_648L, imgJni.getLong("size_bytes"))
        assertEquals("be18440ef00561be83b3390e07c8dcef46a0915bccdbacd74756621916a6c63e", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val ocrJni = arts.getJSONObject("ocr_jni_arm64")
        assertEquals("libharmony_ocr_engine.so", ocrJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so", ocrJni.getString("stage_relpath"))
        assertEquals(490_288L, ocrJni.getLong("size_bytes"))
        assertEquals("fcda2cb506a17cddf5d0666fd4b7b10acc5510032c074a093abacc0602abd374", ocrJni.getString("sha256"))
        assertTrue(ocrJni.getBoolean("required"))

        val reflexJni = arts.getJSONObject("reflex_jni_arm64")
        assertEquals("libharmony_reflex_engine.so", reflexJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so", reflexJni.getString("stage_relpath"))
        assertEquals(164_296L, reflexJni.getLong("size_bytes"))
        assertEquals("cc82723c46567bc010a0b7b6da040d9e0ef29fd6485af1ca4ae58f24d36924e2", reflexJni.getString("sha256"))
        assertTrue(reflexJni.getBoolean("required"))

        val audioJni = arts.getJSONObject("audio_jni_arm64")
        assertEquals("libharmony_audio_engine.so", audioJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_audio_engine.so", audioJni.getString("stage_relpath"))
        assertEquals(552_528L, audioJni.getLong("size_bytes"))
        assertEquals("9214eb3be41d9c2eee9ae09b9386f7168f2f8a75967040036b9f027271216291", audioJni.getString("sha256"))
        assertTrue(audioJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(2_282_880L, v81.getLong("size_bytes"))
        assertEquals("66a829030dd0f4b7355c4d9d90f8e21f5777e393c49d5f8d7f741d35de27d7dc", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(2_262_464L, v79.getLong("size_bytes"))
        assertEquals("9ddfb49c18758a3d49f44dc1526a77a2b909d4aea8b3e61e0e40c251f44773bb", v79.getString("sha256"))

        val v85 = arts.getJSONObject("dsp_v85")
        assertEquals("libq4_dsp_skel_v85.so", v85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_dsp_skel_v85.so", v85.getString("stage_relpath"))
        assertEquals(2_283_072L, v85.getLong("size_bytes"))
        assertEquals("ab5ee58e73dee3dc1f5312ac8441e93ed6a66a4eed77e3e2eedc9c632448aeaa", v85.getString("sha256"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(742_488L, imgV81.getLong("size_bytes"))
        assertEquals("b892fea28fb1dff1ebe45326c505edfc0b4ac8a02d3ee62bc24d1282e8a9bc60", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(738_328L, imgV79.getLong("size_bytes"))
        assertEquals("05793f9342bee6e119dc4ce8d7bcb487f9da33a153469f96b5800ad43d3ef210", imgV79.getString("sha256"))

        val imgV85 = arts.getJSONObject("img_dsp_v85")
        assertEquals("libq4_img_skel_v85.so", imgV85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_img_skel_v85.so", imgV85.getString("stage_relpath"))
        assertEquals(742_488L, imgV85.getLong("size_bytes"))
        assertEquals("616deb679d608dea2e980f7381cc7aeb866f7dfacaa9feadeb96a50f8edc3bcb", imgV85.getString("sha256"))

        val waraqaModel = arts.getJSONObject("waraqa_ocr_model")
        assertEquals("waraqa_v1_q8.q4ocr", waraqaModel.getString("filename"))
        assertEquals("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr", waraqaModel.getString("stage_relpath"))
        assertEquals(13_498_272L, waraqaModel.getLong("size_bytes"))
        assertEquals("764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a", waraqaModel.getString("sha256"))
        assertTrue(waraqaModel.getBoolean("required"))

        val dbgSyms = arts.getJSONObject("native_debug_symbols")
        assertEquals("harmony-native-debug-symbols-arm64-v8a.zip", dbgSyms.getString("filename"))
        assertEquals(1_364_281L, dbgSyms.getLong("size_bytes"))
        assertEquals("c34f7fd1bc350087f38e07261b881735c7ced66fb25fbce220447ac557226b90", dbgSyms.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(3_457_840L, cli.getLong("size_bytes"))
        assertEquals("a9db89708f1f39a240364749c46598bb3d2e9dd93d809eeeb6202df630021882", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(450_448L, imgCli.getLong("size_bytes"))
        assertEquals("4803795454849479b4859d87c5ef4f8afc25fa6bb2cf7e09694ae065720ab9db", imgCli.getString("sha256"))

        val ocrCli = json.getJSONObject("ocr_cli_reference")
        assertEquals("q4-ocr", ocrCli.getString("filename"))
        assertEquals(480_648L, ocrCli.getLong("size_bytes"))
        assertEquals("e5984f99bf0d65ef58501d52dbb7a36d3e3ba5e2d9843960ba6fa68937306560", ocrCli.getString("sha256"))

        val reflexCli = json.getJSONObject("reflex_cli_reference")
        assertEquals("q4-reflex", reflexCli.getString("filename"))
        assertEquals(156_832L, reflexCli.getLong("size_bytes"))
        assertEquals("1452aded7eace99a748117b5076844565da75ed40907e5686de69693f38bb98e", reflexCli.getString("sha256"))

        val audioCli = json.getJSONObject("audio_cli_reference")
        assertEquals("q4-audio", audioCli.getString("filename"))
        assertEquals(544_224L, audioCli.getLong("size_bytes"))
        assertEquals("220fead6cb2d39adf82715a01faa7505b2c17b6cd70a861c45091a0c04cd514f", audioCli.getString("sha256"))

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
