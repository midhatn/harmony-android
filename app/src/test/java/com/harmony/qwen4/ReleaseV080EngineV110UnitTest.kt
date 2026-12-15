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
    fun appBuildGradlePinsVersionCode13AndVersionName100() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 13"))
        assertTrue(gradle.contains("versionName = \"1.0.0\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV140CommitReleaseUrlAndAllSixSoSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v1.4.0", json.getString("engine_release_tag"))
        assertEquals("8b6c0540c577469cb0a0911e75b39683cdb337b5", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v1.4.0",
            json.getString("engine_release_url"),
        )

        val arts = json.getJSONObject("artifacts")

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(1723192L, jni.getLong("size_bytes"))
        assertEquals("d4657143a3498170cfc1bc213cd6d1f95845415708977d827f01be72f4ec7ac3", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val imgJni = arts.getJSONObject("img_jni_arm64")
        assertEquals("libharmony_image_engine.so", imgJni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_image_engine.so", imgJni.getString("stage_relpath"))
        assertEquals(67064L, imgJni.getLong("size_bytes"))
        assertEquals("093d4ad9342c6dc9323c836d1dc53954a0ee0f30b103366860c75733abb2b214", imgJni.getString("sha256"))
        assertTrue(imgJni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(1210656L, v81.getLong("size_bytes"))
        assertEquals("77406b27ae71de65749ed2880f9e16f541b0e4fd6346d3c7f2abfa41b266f77f", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(1202496L, v79.getLong("size_bytes"))
        assertEquals("1207e63b57e19a4e26a342d7d3016adf02f47912b4b40e05762d793da0770b18", v79.getString("sha256"))

        val imgV81 = arts.getJSONObject("img_dsp_v81")
        assertEquals("libq4_img_skel.so", imgV81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_img_skel.so", imgV81.getString("stage_relpath"))
        assertEquals(364344L, imgV81.getLong("size_bytes"))
        assertEquals("f8f2442975cedba58d1274d9eb143b239d8b4719daad2941bd612aa2f7742558", imgV81.getString("sha256"))
        assertTrue(imgV81.getBoolean("required"))

        val imgV79 = arts.getJSONObject("img_dsp_v79")
        assertEquals("libq4_img_skel_v79.so", imgV79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_img_skel.so", imgV79.getString("stage_relpath"))
        assertEquals(364312L, imgV79.getLong("size_bytes"))
        assertEquals("ffa6e392779e254701a232652724d40413ef6ff665e99a95f4e04bc5e5bb88ec", imgV79.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(1756984L, cli.getLong("size_bytes"))
        assertEquals("2eb8c6e9c9471aab1c5ed2191389237ae03da3dcf31b08075095c447c4291f1d", cli.getString("sha256"))

        val imgCli = json.getJSONObject("img_cli_reference")
        assertEquals("q4-img", imgCli.getString("filename"))
        assertEquals(66408L, imgCli.getLong("size_bytes"))
        assertEquals("d8d9372364bc891dee5512efeb87c29ed5a414ee934166bf3b6fe7563a6494b7", imgCli.getString("sha256"))

        // Confirm HarmonyImageService extracts arch-matched libq4_img_skel.so via DspSkelExtractor
        val imgSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyImageService.kt").readText()
        assertTrue(imgSvcSrc.contains("DspSkelExtractor.extractImageSkelIfNeeded("))
        val extractorSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/DspSkelExtractor.kt").readText()
        assertTrue(extractorSrc.contains("hexagon/v81/libq4_img_skel.so"))
        assertTrue(extractorSrc.contains("hexagon/v79/libq4_img_skel.so"))
        val proguard = resolveAppFile("proguard-rules.pro").readText()
        assertTrue(proguard.contains("com.harmony.qwen4.service.HarmonyImageNative"))
        assertTrue(proguard.contains("onStepProgress(int, int, byte[], int, int)"))
    }
}
