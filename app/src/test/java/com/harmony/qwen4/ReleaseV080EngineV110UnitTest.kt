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
    fun appBuildGradlePinsVersionCode22AndVersionName421() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 22"))
        assertTrue(gradle.contains("versionName = \"4.2.1\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV421ReleaseUrlAndAllArtifactSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v4.2.1", json.getString("engine_release_tag"))
        assertEquals("4c37a2a710c1129576347095a3ea0cee66d5611e", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.2.1",
            json.getString("engine_release_url"),
        )
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4", json.getString("model_hub"))

        val arts = json.getJSONObject("artifacts")
        assertEquals(14, arts.length())

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(4_511_232L, jni.getLong("size_bytes"))
        assertEquals("80aa9afcc522dc4208afa6b2c7b83d5951ed9aba682944d44f2c5a390eba3fe8", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(667_448L, imgJni.getLong("size_bytes"))
        assertEquals("3f62d7b077f5a11b861e0f7c01b971a2142edb77fadfb511185f832d93c22abd", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val ocrJni = arts.getJSONObject("ocr_jni_arm64")
        assertEquals("libharmony_ocr_engine.so", ocrJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so", ocrJni.getString("stage_relpath"))
        assertEquals(710_960L, ocrJni.getLong("size_bytes"))
        assertEquals("a39fca87d2fc9f18b2304882ca530908abe4f39a2d57140d0743ad98febcfa14", ocrJni.getString("sha256"))
        assertTrue(ocrJni.getBoolean("required"))

        val reflexJni = arts.getJSONObject("reflex_jni_arm64")
        assertEquals("libharmony_reflex_engine.so", reflexJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so", reflexJni.getString("stage_relpath"))
        assertEquals(137_240L, reflexJni.getLong("size_bytes"))
        assertEquals("b0fbe3edb7039ed1e98736b1a26284ea1b4988da6114b3752e8d44b4a0bdf2c2", reflexJni.getString("sha256"))
        assertTrue(reflexJni.getBoolean("required"))

        val audioJni = arts.getJSONObject("audio_jni_arm64")
        assertEquals("libharmony_audio_engine.so", audioJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_audio_engine.so", audioJni.getString("stage_relpath"))
        assertEquals(754_736L, audioJni.getLong("size_bytes"))
        assertEquals("fd4060dabf565745beef2f95e9a9662d2b640a75118fe6745ca8a757fea77fe5", audioJni.getString("sha256"))
        assertTrue(audioJni.getBoolean("required"))

        val avVideoJni = arts.getJSONObject("av_video_jni_arm64")
        assertEquals("libharmony_av_video_engine.so", avVideoJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_av_video_engine.so", avVideoJni.getString("stage_relpath"))
        assertEquals(226_472L, avVideoJni.getLong("size_bytes"))
        assertEquals("9accd43abf1f5a350bcaf096a43c90fa70d45dd570caede2e714247933591566", avVideoJni.getString("sha256"))
        assertTrue(avVideoJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(3_312_928L, v81.getLong("size_bytes"))
        assertEquals("011a53e948f361f06a05d977baabbeec8f9f788cf081f49af8366f6c778985ae", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(3_288_416L, v79.getLong("size_bytes"))
        assertEquals("0a15ea2f0a66ddfe36919655dcf087c942219321b0b5a4174f4884282f558db2", v79.getString("sha256"))

        val v85 = arts.getJSONObject("dsp_v85")
        assertEquals("libq4_dsp_skel_v85.so", v85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_dsp_skel_v85.so", v85.getString("stage_relpath"))
        assertEquals(3_313_152L, v85.getLong("size_bytes"))
        assertEquals("497186b517ec048ae288d527115d092ffc7bda6fe17dab288072637e541f5fba", v85.getString("sha256"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(902_168L, imgV81.getLong("size_bytes"))
        assertEquals("08521227203c7fadd02e791ff5bd81bd3fc972c3f1f06c1165f8e6f9213ccb78", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(897_944L, imgV79.getLong("size_bytes"))
        assertEquals("443ae253cca93bc5d3842beec87677f371eed471cec8df4c95477cc06a9e3fb0", imgV79.getString("sha256"))

        val imgV85 = arts.getJSONObject("img_dsp_v85")
        assertEquals("libq4_img_skel_v85.so", imgV85.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v85/libq4_img_skel_v85.so", imgV85.getString("stage_relpath"))
        assertEquals(902_168L, imgV85.getLong("size_bytes"))
        assertEquals("b75c350e96d14f5ecee2c916b5028bc3bcfe41c0a8aad5fc5f54b3344e89f74c", imgV85.getString("sha256"))

        val waraqaModel = arts.getJSONObject("waraqa_ocr_model")
        assertEquals("waraqa_v1_q8.q4ocr", waraqaModel.getString("filename"))
        assertEquals("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr", waraqaModel.getString("stage_relpath"))
        assertEquals(13_498_272L, waraqaModel.getLong("size_bytes"))
        assertEquals("764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a", waraqaModel.getString("sha256"))
        assertTrue(waraqaModel.getBoolean("required"))

        val dbgSyms = arts.getJSONObject("native_debug_symbols")
        assertEquals("harmony-native-debug-symbols-arm64-v8a.zip", dbgSyms.getString("filename"))
        assertEquals(1_727_722L, dbgSyms.getLong("size_bytes"))
        assertEquals("05506d8ea488e2242dfcb8c3e630d83b676843f9ac5a07ec1660c056b4163068", dbgSyms.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(4_563_848L, cli.getLong("size_bytes"))
        assertEquals("9cb51080ce72d1c199109bf7091067685312e1c54b92ac7407b6439572ce98fc", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(670_136L, imgCli.getLong("size_bytes"))
        assertEquals("7102e50a4b77697b6e4f84a7dc2c2e38388a8ec10af4770ef729f3c151fae5c5", imgCli.getString("sha256"))

        val ocrCli = json.getJSONObject("ocr_cli_reference")
        assertEquals("q4-ocr", ocrCli.getString("filename"))
        assertEquals(701_576L, ocrCli.getLong("size_bytes"))
        assertEquals("421c3773db641685879d07337c97f5e7d8b597f2958bb558bd3fa06cd8e59b8f", ocrCli.getString("sha256"))

        val reflexCli = json.getJSONObject("reflex_cli_reference")
        assertEquals("q4-reflex", reflexCli.getString("filename"))
        assertEquals(148_448L, reflexCli.getLong("size_bytes"))
        assertEquals("fdbc269ce5423efbc4b7c3f4201a5a3a04186c754fba9a9a46014d8bc5042f78", reflexCli.getString("sha256"))

        val audioCli = json.getJSONObject("audio_cli_reference")
        assertEquals("q4-audio", audioCli.getString("filename"))
        assertEquals(753_912L, audioCli.getLong("size_bytes"))
        assertEquals("d3093ee5afd54af931d28afc3eb01e82aedff4180520ad63e99a664c13f1f94e", audioCli.getString("sha256"))

        val avVideoCli = json.getJSONObject("av_video_cli_reference")
        assertEquals("q4-av-video", avVideoCli.getString("filename"))
        assertEquals(231_800L, avVideoCli.getLong("size_bytes"))
        assertEquals("3a9675c6a3986eb6f7133114443eaf8fad0c3ad10dc183f4e7eee73d9f82de55", avVideoCli.getString("sha256"))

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
