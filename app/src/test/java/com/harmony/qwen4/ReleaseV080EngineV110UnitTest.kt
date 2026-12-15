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
    fun appBuildGradlePinsVersionCode12AndVersionName091() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 12"))
        assertTrue(gradle.contains("versionName = \"0.9.1\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV130CommitReleaseUrlAndSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v1.3.0", json.getString("engine_release_tag"))
        assertEquals("de95e42d6de051a01dbacee149f3255e988a616e", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v1.3.0",
            json.getString("engine_release_url"),
        )

        val arts = json.getJSONObject("artifacts")

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(1693456L, jni.getLong("size_bytes"))
        assertEquals("417d39086e69f110d26c8f6df3851548e066d66870b065ce22c178b84bcb8cee", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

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

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(1724352L, cli.getLong("size_bytes"))
        assertEquals("56f877ad4278546966773ace9aa4f12b0d92881886d698cf2f9b47832d6a8ddb", cli.getString("sha256"))
    }
}
