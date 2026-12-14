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
    fun appBuildGradlePinsVersionCode10AndVersionName080() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 10"))
        assertTrue(gradle.contains("versionName = \"0.8.0\""))
        assertTrue(gradle.contains("enableSplit = false"))
    }

    @Test
    fun engineVersionManifestPinsExactEngineV110CommitReleaseUrlAndSha256s() {
        val json = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        assertEquals("v1.1.0", json.getString("engine_release_tag"))
        assertEquals("f0caa285720ca0c5a5eccaf2db2978cb2b592969", json.getString("engine_commit"))
        assertEquals(
            "https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v1.1.0",
            json.getString("engine_release_url"),
        )

        val arts = json.getJSONObject("artifacts")

        val jni = arts.getJSONObject("jni_arm64")
        assertEquals("libharmony_engine.so", jni.getString("filename"))
        assertEquals("app/src/main/jniLibs/arm64-v8a/libharmony_engine.so", jni.getString("stage_relpath"))
        assertEquals(1270616L, jni.getLong("size_bytes"))
        assertEquals("3ef5f897f355593227abe72b81ecbb24a4335e52475d42fee99618ec75b4b7de", jni.getString("sha256"))
        assertTrue(jni.getBoolean("required"))

        val v81 = arts.getJSONObject("dsp_v81")
        assertEquals("libq4_dsp_skel.so", v81.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v81/libq4_dsp_skel.so", v81.getString("stage_relpath"))
        assertEquals(1168544L, v81.getLong("size_bytes"))
        assertEquals("40ea6b65ed9b46d35eb692383839858e588a7422ab64a0698a8c9793c3106db4", v81.getString("sha256"))
        assertTrue(v81.getBoolean("required"))

        val v79 = arts.getJSONObject("dsp_v79")
        assertEquals("libq4_dsp_skel_v79.so", v79.getString("filename"))
        assertEquals("app/src/main/assets/hexagon/v79/libq4_dsp_skel.so", v79.getString("stage_relpath"))
        assertEquals(1156320L, v79.getLong("size_bytes"))
        assertEquals("eca4800f9fe227e08870797d44b7942c4a1e0a8bb386084aaf62583ec618b565", v79.getString("sha256"))

        val cli = json.getJSONObject("cli_reference")
        assertEquals("q4-npu", cli.getString("filename"))
        assertEquals(1286552L, cli.getLong("size_bytes"))
        assertEquals("4ccd8919b72a57355754da28a70d186ac911815ac203e7c58544deea2dd4e9fe", cli.getString("sha256"))
    }
}
