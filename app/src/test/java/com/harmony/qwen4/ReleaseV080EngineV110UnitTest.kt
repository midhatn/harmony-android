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
    fun appBuildGradlePinsVersionCode11AndVersionName090() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 11"))
        assertTrue(gradle.contains("versionName = \"0.9.0\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV120CommitReleaseUrlAndSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v1.2.0", json.getString("engine_release_tag"))
        assertEquals("45d6cd0ffeba9ffd19b6fb2e75c01dc277b66807", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v1.2.0",
            json.getString("engine_release_url"),
        )

        val arts = json.getJSONObject("artifacts")

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(1662552L, jni.getLong("size_bytes"))
        assertEquals("239a74e6dbfd902b4c10a47be5ca19a02bfc92df82e1d5682189bd7383b6480d", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(1168640L, v81.getLong("size_bytes"))
        assertEquals("a0a645f078e5d8fc44d795cab2cf730e0ff336df825ccd93b54719e401e900bd", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(1156416L, v79.getLong("size_bytes"))
        assertEquals("33ef6078000e349c957938c1e776e6531d4b8eb87a1b0c344a6c7cf42d261fc7", v79.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(1678952L, cli.getLong("size_bytes"))
        assertEquals("fdfca77f221e2dfa6f453994a7876047816c51c7a53b3c06e9f6196f49632b67", cli.getString("sha256"))
    }
}
