// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Play Console native debug symbol packaging, NDK resolution, staging
 * script fail-closed validation, and release workflow attestation invariants.
 */
class NativeDebugSymbolsV302UnitTest {

    private fun resolveRepoFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("..", relPath))
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not resolve repo file $relPath from ${File(".").absolutePath}")
    }

    @Test
    fun appBuildGradleConfiguresNdkResolutionFullSymbolsAndPrebuiltInjection() {
        val gradle = resolveRepoFile("app/build.gradle.kts").readText()
        assertTrue("Expected installed NDK resolver", gradle.contains("resolveInstalledNdkVersion("))
        assertTrue("Expected conditional ndkVersion assignment", gradle.contains("ndkVersion = resolvedNdkVersion"))
        assertTrue("Expected FULL release debug symbols", gradle.contains("debugSymbolLevel = \"FULL\""))
        assertTrue(
            "Expected ExtractNativeDebugMetadataTask hook",
            gradle.contains("tasks.withType<ExtractNativeDebugMetadataTask>().configureEach"),
        )
        assertTrue(
            "Expected prebuilt nativeDebugSymbols staging dir input",
            gradle.contains("src/main/nativeDebugSymbols"),
        )
    }

    @Test
    fun fetchEngineScriptsSupportFailClosedVerifiedDebugSymbolsArchive() {
        val sh = resolveRepoFile("scripts/fetch_engine.sh").readText()
        val ps1 = resolveRepoFile("scripts/fetch_engine.ps1").readText()
        for ((label, txt) in listOf("fetch_engine.sh" to sh, "fetch_engine.ps1" to ps1)) {
            assertTrue("$label must reference harmony-native-debug-symbols-arm64-v8a.zip", txt.contains("harmony-native-debug-symbols-arm64-v8a.zip"))
            assertTrue("$label must stage into app/src/main/nativeDebugSymbols", txt.contains("app/src/main/nativeDebugSymbols"))
            assertTrue("$label must validate archive member paths strictly", txt.contains(".so\\.(dbg|sym)"))
            assertTrue("$label must reject non-ELF payloads", txt.contains("Non-ELF payload"))
            assertTrue("$label must clear stale staged symbols on fallback", txt.contains("clear_staged_symbols") || txt.contains("Clear-Staged-Symbols"))
        }
    }

    @Test
    fun releaseWorkflowVerifiesBundleMetadataAndAttestsDebugSymbolsZip() {
        val releaseYml = resolveRepoFile(".github/workflows/release.yml").readText()
        assertTrue(
            "release.yml must verify BUNDLE-METADATA/com.android.tools.build.debugsymbols/",
            releaseYml.contains("BUNDLE-METADATA/com.android.tools.build.debugsymbols/"),
        )
        val zipToken = "harmony-\${RELEASE_TAG}-native-debug-symbols.zip"
        assertTrue("release.yml must stage standalone symbols zip", releaseYml.contains("dist/$zipToken"))
        assertTrue(
            "release.yml must attest standalone symbols zip",
            releaseYml.contains("dist/harmony-\${{ env.RELEASE_TAG }}-native-debug-symbols.zip"),
        )
    }

    @Test
    fun gitignoreExcludesStagedNativeDebugSymbolsAndDistOutputs() {
        val gitignore = resolveRepoFile(".gitignore").readText()
        assertTrue(gitignore.contains("app/src/main/nativeDebugSymbols/"))
        assertTrue(gitignore.contains("dist/"))
        assertTrue(gitignore.contains("*.dbg"))
        assertTrue(gitignore.contains("*.sym"))
    }
}
