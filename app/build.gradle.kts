// SPDX-License-Identifier: Apache-2.0

import com.android.build.gradle.internal.tasks.ExtractNativeDebugMetadataTask
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

private fun parseVersionParts(version: String): List<Int>? {
    val match = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(version.trim()) ?: return null
    return listOf(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
}

private fun readInstalledNdkRevision(dir: File): String? {
    if (!dir.isDirectory || !File(dir, "toolchains/llvm/prebuilt").isDirectory) return null
    val propsFile = File(dir, "source.properties")
    if (propsFile.isFile) {
        val props = Properties()
        propsFile.inputStream().use { props.load(it) }
        val rev = props.getProperty("Pkg.Revision")?.trim()
        if (!rev.isNullOrBlank() && parseVersionParts(rev) != null) return rev
    }
    return dir.name.takeIf { parseVersionParts(it) != null }
}

private fun resolveInstalledNdkVersion(rootDir: File, explicitProp: String?): String? {
    val explicit = explicitProp?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("HARMONY_NDK_VERSION")?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) return explicit

    for (envName in listOf("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK_LATEST_HOME")) {
        val envPath = System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        readInstalledNdkRevision(File(envPath))?.let { return it }
    }

    val sdkCandidates = mutableListOf<File>()
    val localProps = File(rootDir, "local.properties")
    if (localProps.isFile) {
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { sdkCandidates += File(it) }
    }
    for (envName in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() }?.let { sdkCandidates += File(it) }
    }

    val installed = sdkCandidates
        .asSequence()
        .map { File(it, "ndk") }
        .filter { it.isDirectory }
        .flatMap { it.listFiles()?.asSequence() ?: emptySequence() }
        .mapNotNull { dir -> readInstalledNdkRevision(dir)?.let { rev -> rev to parseVersionParts(rev)!! } }
        .sortedWith(
            compareByDescending<Pair<String, List<Int>>> { it.second[0] }
                .thenByDescending { it.second[1] }
                .thenByDescending { it.second[2] },
        )
        .firstOrNull()
    return installed?.first
}

val resolvedNdkVersion: String? = resolveInstalledNdkVersion(
    rootDir = rootProject.rootDir,
    explicitProp = project.findProperty("harmony.ndkVersion") as? String,
)

android {
    namespace = "com.harmony.qwen4"
    compileSdk = 36
    if (resolvedNdkVersion != null) {
        ndkVersion = resolvedNdkVersion
    }

    defaultConfig {
        applicationId = "com.harmony.qwen4"
        minSdk = 31
        targetSdk = 36
        versionCode = 23
        versionName = "4.2.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += "-DTILAWA_NATIVE_SEARCH=ON"
            }
        }

        buildConfigField(
            "String",
            "GITHUB_REPO_URL",
            "\"https://github.com/midhatn/harmony-hexagon-v81\"",
        )
        buildConfigField(
            "String",
            "HF_BASE_URL",
            "\"https://huggingface.co/MidhatN/Harmony-v4/resolve/main/\"",
        )
    }

    flavorDimensions += listOf("distribution")
    productFlavors {
        create("play") {
            dimension = "distribution"
            applicationId = "com.harmony.qwen4"
            buildConfigField("boolean", "ALLOW_SIDELOAD_EXTERNAL_STORAGE", "false")
            buildConfigField("String", "FLAVOR_LABEL", "\"play\"")
        }
        create("sideload") {
            dimension = "distribution"
            applicationId = "com.harmony.qwen4.direct"
            versionNameSuffix = "-direct"
            buildConfigField("boolean", "ALLOW_SIDELOAD_EXTERNAL_STORAGE", "true")
            buildConfigField("String", "FLAVOR_LABEL", "\"sideload\"")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo {
                include = false
            }
            ndk {
                debugSymbolLevel = "FULL"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Release signing configured strictly via env vars or Gradle -P properties (NEVER hardcoded or committed)
            fun signingOpt(name: String): String? =
                System.getenv(name)?.takeIf { it.isNotBlank() }
                    ?: (project.findProperty(name) as? String)?.takeIf { it.isNotBlank() }

            val ksPath = signingOpt("HARMONY_KEYSTORE_FILE") ?: signingOpt("HARMONY_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfig = signingConfigs.create("releaseSigned") {
                    storeFile = file(ksPath)
                    storePassword = signingOpt("HARMONY_KEYSTORE_PASSWORD") ?: ""
                    keyAlias = signingOpt("HARMONY_KEY_ALIAS") ?: "harmony"
                    keyPassword = signingOpt("HARMONY_KEY_PASSWORD") ?: ""
                    enableV1Signing = false
                    enableV2Signing = true
                    enableV3Signing = true
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/tilawa/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    bundle {
        language {
            // Keep values-ar in every Play AAB install so in-app English/Arabic switching works on all devices
            enableSplit = false
        }
        density {
            enableSplit = true
        }
        abi {
            enableSplit = true
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        jniLibs {
            // Mandatory for Android 15/16 16 KB page-aligned uncompressed .so mapping
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "DebugProbesKt.bin",
                "META-INF/*.version",
            )
        }
    }

    androidResources {
        // Keep Hexagon DSP skeletons uncompressed for fast extraction (waraqa_v1_q8.q4ocr unbundled in v5.0)
        noCompress += listOf("so")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Rewrite ART Baseline Profile rules through R8 minification & pack startup classes into primary classes.dex
    experimentalProperties["android.experimental.art-profile-r8-rewriting"] = true
    experimentalProperties["android.experimental.r8.dex-startup-optimization"] = true
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

composeCompiler {
    if (project.findProperty("harmony.composeMetrics")?.toString().equals("true", ignoreCase = true)) {
        val metricsDir = layout.buildDirectory.dir("compose_compiler")
        reportsDestination.set(metricsDir)
        metricsDestination.set(metricsDir)
    }
}

val prebuiltNativeDebugSymbolsDir: File = layout.projectDirectory.dir("src/main/nativeDebugSymbols").asFile

val nonDebugPackagingTaskNames = LinkedHashSet<String>()
androidComponents.onVariants { variant ->
    if (!variant.buildType.equals("debug", ignoreCase = true)) {
        val cap = variant.name.replaceFirstChar { it.uppercase(Locale.ROOT) }
        nonDebugPackagingTaskNames += "merge${cap}JniLibFolders"
        nonDebugPackagingTaskNames += "merge${cap}Assets"
        nonDebugPackagingTaskNames += "package${cap}"
        nonDebugPackagingTaskNames += "package${cap}Bundle"
        nonDebugPackagingTaskNames += "bundle${cap}"
        nonDebugPackagingTaskNames += "assemble${cap}"
    }
}

val explicitRequireAllStaged: Boolean? = (
    project.findProperty("harmony.requireAllStagedEngineArtifacts")
        ?: project.findProperty("harmony.requireStagedEngine")
    )?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
    when {
        raw.equals("true", ignoreCase = true) -> true
        raw.equals("false", ignoreCase = true) -> false
        else -> throw GradleException(
            "Invalid boolean value for harmony.requireAllStagedEngineArtifacts / harmony.requireStagedEngine: '$raw' (expected 'true' or 'false')",
        )
    }
}

val requireAllStagedProp = objects.property(Boolean::class.java).convention(false)
val releaseGraphTasksProp = objects.listProperty(String::class.java).convention(emptyList())

gradle.taskGraph.whenReady {
    val matchedReleaseTasks = allTasks
        .asSequence()
        .filter { it.project.path == project.path && it.name in nonDebugPackagingTaskNames }
        .map { it.name }
        .distinct()
        .sorted()
        .toList()
    releaseGraphTasksProp.set(matchedReleaseTasks)
    requireAllStagedProp.set(explicitRequireAllStaged ?: matchedReleaseTasks.isNotEmpty())
}

val verifyStagedEngineSha256 = tasks.register("verifyStagedEngineSha256") {
    group = "verification"
    description = "Verifies every staged native .so and .q4ocr binary against ENGINE_VERSION.json before packaging."

    val repoRootDir = rootProject.rootDir
    val rootManifestFile = File(repoRootDir, "ENGINE_VERSION.json")
    val srcRootDir = layout.projectDirectory.dir("src").asFile
    val variantSourceDirs = listOf(
        "main",
        "play",
        "sideload",
        "debug",
        "release",
        "playDebug",
        "playRelease",
        "sideloadDebug",
        "sideloadRelease",
    )
    val jniLibsDirs = variantSourceDirs.map { File(srcRootDir, "$it/jniLibs") }
    val assetsDirs = variantSourceDirs.map { File(srcRootDir, "$it/assets") }

    inputs.property("requireAllStaged", requireAllStagedProp)
    inputs.file(rootManifestFile).withPathSensitivity(PathSensitivity.RELATIVE)
    for (dir in jniLibsDirs) {
        inputs.files(fileTree(dir) { include("**/*.so", "**/*.q4ocr") })
            .optional()
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    for (dir in assetsDirs) {
        inputs.files(fileTree(dir) { include("**/*.so", "**/*.q4ocr", "ENGINE_VERSION.json") })
            .optional()
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }

    doLast {
        val requireAllStaged = requireAllStagedProp.get()
        val matchedReleaseTasks = releaseGraphTasksProp.get()
        if (!requireAllStaged && matchedReleaseTasks.isNotEmpty()) {
            logger.warn(
                "[verifyStagedEngineSha256] WARNING: Missing-required staged binary check explicitly bypassed while non-debug packaging tasks are in graph: ${matchedReleaseTasks.joinToString(", ")}",
            )
        }

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65_536)
            file.inputStream().use { inp ->
                while (true) {
                    val read = inp.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { b -> String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF) }
        }

        val stagedFiles = buildList {
            for (dir in jniLibsDirs + assetsDirs) {
                if (!dir.isDirectory) continue
                dir.walkTopDown()
                    .filter { f ->
                        f.isFile && (
                            f.name.endsWith(".so", ignoreCase = true) ||
                                f.name.endsWith(".q4ocr", ignoreCase = true)
                            )
                    }
                    .forEach { add(it) }
            }
        }.sortedBy { it.relativeTo(repoRootDir).invariantSeparatorsPath }

        val assetsManifestFiles = assetsDirs
            .map { File(it, "ENGINE_VERSION.json") }
            .filter { it.isFile }

        if (stagedFiles.isEmpty() && assetsManifestFiles.isEmpty() && !requireAllStaged) {
            logger.lifecycle(
                "[verifyStagedEngineSha256] No staged native .so / .q4ocr binaries present; skipping SHA-256 gate (source-only / CI build).",
            )
            return@doLast
        }

        if (!rootManifestFile.isFile) {
            throw GradleException("Missing ENGINE_VERSION.json at ${rootManifestFile.path}")
        }
        val parsed = JsonSlurper().parse(rootManifestFile) as? Map<*, *>
            ?: throw GradleException("Malformed ENGINE_VERSION.json: expected root JSON object")
        val releaseTag = parsed["engine_release_tag"]?.toString()?.trim().orEmpty()
        val artifacts = parsed["artifacts"] as? Map<*, *>
            ?: throw GradleException("Malformed ENGINE_VERSION.json: missing 'artifacts' object")

        val hex64Regex = Regex("^[0-9a-f]{64}$")
        data class ExpectedStagedBinary(
            val key: String,
            val sha256: String,
            val sizeBytes: Long,
            val required: Boolean,
        )

        val expectedByRelPath = LinkedHashMap<String, ExpectedStagedBinary>()
        val failures = mutableListOf<String>()

        for ((rawKey, rawVal) in artifacts) {
            val key = rawKey?.toString()?.trim().orEmpty()
            val art = rawVal as? Map<*, *> ?: continue
            val stageRel = art["stage_relpath"]?.toString()?.trim()?.replace('\\', '/').orEmpty()
            if (!stageRel.endsWith(".so", ignoreCase = true) && !stageRel.endsWith(".q4ocr", ignoreCase = true)) {
                continue
            }
            val sha = art["sha256"]?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (!hex64Regex.matches(sha)) {
                failures += "Malformed sha256 in ENGINE_VERSION.json for artifact '$key' ($stageRel)"
                continue
            }
            val sizeBytes = (art["size_bytes"] as? Number)?.toLong() ?: -1L
            val required = art["required"] as? Boolean ?: false
            expectedByRelPath[stageRel] = ExpectedStagedBinary(
                key = key,
                sha256 = sha,
                sizeBytes = sizeBytes,
                required = required,
            )
        }

        if (assetsManifestFiles.isNotEmpty()) {
            val rootSha = sha256Hex(rootManifestFile)
            for (assetsManifestFile in assetsManifestFiles) {
                val assetsSha = sha256Hex(assetsManifestFile)
                if (rootSha != assetsSha) {
                    val rel = assetsManifestFile.relativeTo(repoRootDir).invariantSeparatorsPath
                    failures += "Stale $rel (sha256=$assetsSha != root sha256=$rootSha)"
                }
            }
        }

        val presentRelPaths = HashSet<String>()
        for (stagedFile in stagedFiles) {
            val relPath = stagedFile.relativeTo(repoRootDir).invariantSeparatorsPath
            presentRelPaths += relPath
            val expected = expectedByRelPath[relPath]
            if (expected == null) {
                failures += "Unexpected staged native binary not pinned in ENGINE_VERSION.json: $relPath"
                continue
            }
            val actualSize = stagedFile.length()
            val actualSha = sha256Hex(stagedFile)
            if (expected.sizeBytes > 0L && actualSize != expected.sizeBytes) {
                failures += "Size mismatch for $relPath (${expected.key}): expected ${expected.sizeBytes} B, actual $actualSize B (sha256=$actualSha)"
            } else if (actualSha != expected.sha256) {
                failures += "SHA-256 mismatch for $relPath (${expected.key}): expected ${expected.sha256}, actual $actualSha"
            }
        }

        val missingRequired = expectedByRelPath.entries
            .filter { (relPath, expected) -> expected.required && relPath !in presentRelPaths }

        if (requireAllStaged) {
            for ((relPath, expected) in missingRequired) {
                failures += "Missing required staged native binary (${expected.key}): $relPath"
            }
        } else if (missingRequired.isNotEmpty()) {
            logger.warn(
                "[verifyStagedEngineSha256] Skipping missing-required check for ${missingRequired.size} required native binary(ies) (requireAllStaged=false, non-release build or explicit opt-out).",
            )
        }

        if (failures.isNotEmpty()) {
            throw GradleException(
                "Staged native engine SHA-256 verification FAILED (${failures.size} error(s)) against ENGINE_VERSION.json ($releaseTag):\n - " +
                    failures.joinToString("\n - "),
            )
        }

        logger.lifecycle(
            "[verifyStagedEngineSha256] Verified ${stagedFiles.size} staged native binary file(s) against ENGINE_VERSION.json (tag=$releaseTag, requireAllStaged=$requireAllStaged).",
        )
    }
}

tasks.matching { task ->
    task.name.startsWith("merge") &&
        (task.name.endsWith("JniLibFolders") || task.name.endsWith("Assets"))
}.configureEach {
    dependsOn(verifyStagedEngineSha256)
}

tasks.withType<ExtractNativeDebugMetadataTask>().configureEach {
    inputs.files(fileTree(prebuiltNativeDebugSymbolsDir))
        .optional()
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stagedDir = prebuiltNativeDebugSymbolsDir
    val outDirProp = outputDir
    doLast {
        if (!stagedDir.isDirectory) return@doLast
        val targetRoot = outDirProp.get().asFile
        val abiDirs = stagedDir.listFiles()?.filter { it.isDirectory } ?: return@doLast
        var injected = 0
        for (abiDir in abiDirs) {
            val symbolFiles = abiDir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".so.dbg") || it.name.endsWith(".so.sym"))
            } ?: continue
            if (symbolFiles.isEmpty()) continue
            val destAbiDir = File(targetRoot, abiDir.name)
            destAbiDir.mkdirs()
            for (symFile in symbolFiles) {
                val baseLib = symFile.name.removeSuffix(".dbg").removeSuffix(".sym")
                val altExt = if (symFile.name.endsWith(".dbg")) ".sym" else ".dbg"
                File(destAbiDir, "$baseLib$altExt").delete()
                symFile.copyTo(File(destAbiDir, symFile.name), overwrite = true)
                injected += 1
            }
        }
        if (injected > 0) {
            logger.lifecycle(
                "[harmony-debug-symbols] Injected $injected prebuilt engine symbol file(s) into ${targetRoot.path}",
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.window:window:1.5.1")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    // Official Google AI Edge LiteRT 2.5.0 (Apache-2.0, 16 KB PT_LOAD aligned, arm64-v8a via abiFilters,
    // 0 GMS/Firebase deps) — sole permitted external ML runtime, strictly for Tilawa v3.2.0 Quran Hifz.
    implementation("com.google.ai.edge.litert:litert:2.5.0")
    // Zero-CAMERA Google Play Services QR code scanner (Play flavor ONLY; 0 CAMERA permission in Play manifest,
    // and ZERO GMS / ML Kit / Firebase / DataTransport modules in the sideload APK!).
    "playImplementation"("com.google.android.gms:play-services-code-scanner:16.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")

    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
