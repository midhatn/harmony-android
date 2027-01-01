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
    fun appBuildGradlePinsVersionCode23AndVersionName422() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 23"))
        assertTrue(gradle.contains("versionName = \"4.2.2\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV422ReleaseUrlAndAllArtifactSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v4.2.2", json.getString("engine_release_tag"))
        assertEquals("80d322e0614e7d5310ae198e5f7c044722a016af", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.2.2",
            json.getString("engine_release_url"),
        )
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4", json.getString("model_hub"))

        val arts = json.getJSONObject("artifacts")
        assertEquals(14, arts.length())

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(4_542_736L, jni.getLong("size_bytes"))
        assertEquals("e3fed5053e42e7ea7809011b9a6d8ce71b87d8772815d0bf09926525f0ee8adb", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(670_648L, imgJni.getLong("size_bytes"))
        assertEquals("a13cda6c757e6edf90e165235522f587cf5953b72772a137737db160bda71d26", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val ocrJni = arts.getJSONObject("ocr_jni_arm64")
        assertEquals("libharmony_ocr_engine.so", ocrJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so", ocrJni.getString("stage_relpath"))
        assertEquals(716_528L, ocrJni.getLong("size_bytes"))
        assertEquals("e78ac6a04c69f8f015aa7bd9aba888898207dcc6c9b3d68fccb494252dbc2db6", ocrJni.getString("sha256"))
        assertTrue(ocrJni.getBoolean("required"))

        val reflexJni = arts.getJSONObject("reflex_jni_arm64")
        assertEquals("libharmony_reflex_engine.so", reflexJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so", reflexJni.getString("stage_relpath"))
        assertEquals(138_328L, reflexJni.getLong("size_bytes"))
        assertEquals("772e08dd66ef9299bb6f47f504347ee757bd9a49d3181bbd6b39cd3f365f9055", reflexJni.getString("sha256"))
        assertTrue(reflexJni.getBoolean("required"))

        val audioJni = arts.getJSONObject("audio_jni_arm64")
        assertEquals("libharmony_audio_engine.so", audioJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_audio_engine.so", audioJni.getString("stage_relpath"))
        assertEquals(755_344L, audioJni.getLong("size_bytes"))
        assertEquals("bceb1d235fae0b96878c386142962c2d886c291123901c11b7e7b28dc2e2cb4f", audioJni.getString("sha256"))
        assertTrue(audioJni.getBoolean("required"))

        val avVideoJni = arts.getJSONObject("av_video_jni_arm64")
        assertEquals("libharmony_av_video_engine.so", avVideoJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_av_video_engine.so", avVideoJni.getString("stage_relpath"))
        assertEquals(226_728L, avVideoJni.getLong("size_bytes"))
        assertEquals("0b9c163d49e0df88da0734523d295020a3faaf0f1e6e4e760b264257730af5fb", avVideoJni.getString("sha256"))
        assertTrue(avVideoJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(3_317_024L, v81.getLong("size_bytes"))
        assertEquals("9b2ea936c21be1cefd56db7f820c35b69d70886722c8d5011d871da54b46adc7", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(3_296_608L, v79.getLong("size_bytes"))
        assertEquals("e87ddd849d63d81f23b68c51a7cdd08c4bd3d33e273fefbb2af7662be3379724", v79.getString("sha256"))

        val v85 = arts.getJSONObject("dsp_v85")
        assertEquals("libq4_dsp_skel_v85.so", v85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_dsp_skel_v85.so", v85.getString("stage_relpath"))
        assertEquals(3_317_248L, v85.getLong("size_bytes"))
        assertEquals("d642c3bc61a3a8e4d031502e9775a6923bc4a903e1747c7063bc6df8a710d7c8", v85.getString("sha256"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(902_168L, imgV81.getLong("size_bytes"))
        assertEquals("ae90616372517b7d70f8786f57be32374f6ebbdb255fdc65f2de4c5e23894204", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(897_944L, imgV79.getLong("size_bytes"))
        assertEquals("fe7dcac39b245713618be5f09639b4f9124c410ba2533d1b3455b4872ceb419e", imgV79.getString("sha256"))

        val imgV85 = arts.getJSONObject("img_dsp_v85")
        assertEquals("libq4_img_skel_v85.so", imgV85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_img_skel_v85.so", imgV85.getString("stage_relpath"))
        assertEquals(902_168L, imgV85.getLong("size_bytes"))
        assertEquals("2f164acc1254f4be601d1debe8909af4e13646ced31c485b3fa9a42eaf8b84b4", imgV85.getString("sha256"))

        val waraqaModel = arts.getJSONObject("waraqa_ocr_model")
        assertEquals("waraqa_v1_q8.q4ocr", waraqaModel.getString("filename"))
        assertEquals("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr", waraqaModel.getString("stage_relpath"))
        assertEquals(13_498_272L, waraqaModel.getLong("size_bytes"))
        assertEquals("764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a", waraqaModel.getString("sha256"))
        assertTrue(waraqaModel.getBoolean("required"))

        val dbgSyms = arts.getJSONObject("native_debug_symbols")
        assertEquals("harmony-native-debug-symbols-arm64-v8a.zip", dbgSyms.getString("filename"))
        assertEquals(1_742_786L, dbgSyms.getLong("size_bytes"))
        assertEquals("310b25314e2a2e96556b0c85fb72c3c2eb8d6e158675d26d4762c7afa9ef7ec1", dbgSyms.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(4_595_344L, cli.getLong("size_bytes"))
        assertEquals("b093d5e2e565e7f654a0d7e7cd7995dce772a30eda0b8168938068961a77c828", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(673_528L, imgCli.getLong("size_bytes"))
        assertEquals("c79b5232a76e90bfb28dd79ffa4d79a7f7a437cdda4bffbaf8dbc8a1a0290d5b", imgCli.getString("sha256"))

        val ocrCli = json.getJSONObject("ocr_cli_reference")
        assertEquals("q4-ocr", ocrCli.getString("filename"))
        assertEquals(705_608L, ocrCli.getLong("size_bytes"))
        assertEquals("598f6303cf640c1459c3a6f5584f3006bc603b81c6b9e76383396bf0fedb60bd", ocrCli.getString("sha256"))

        val reflexCli = json.getJSONObject("reflex_cli_reference")
        assertEquals("q4-reflex", reflexCli.getString("filename"))
        assertEquals(149_088L, reflexCli.getLong("size_bytes"))
        assertEquals("6aa84711806b18108ca96ec56074dea717516bc8b59a324d551a799810392800", reflexCli.getString("sha256"))

        val audioCli = json.getJSONObject("audio_cli_reference")
        assertEquals("q4-audio", audioCli.getString("filename"))
        assertEquals(754_808L, audioCli.getLong("size_bytes"))
        assertEquals("48aabc3e24585c15bd1c8e55000c44b3e460a1e8f4573440db6d3387996c4840", audioCli.getString("sha256"))

        val avVideoCli = json.getJSONObject("av_video_cli_reference")
        assertEquals("q4-av-video", avVideoCli.getString("filename"))
        assertEquals(232_056L, avVideoCli.getLong("size_bytes"))
        assertEquals("22d9c550fa3663df6cd080615c4872316696a1fe53790a6b6d546aa2a88b9c68", avVideoCli.getString("sha256"))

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
