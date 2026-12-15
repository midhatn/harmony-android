// SPDX-License-Identifier: Apache-2.0

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.harmony.qwen4"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.harmony.qwen4"
        minSdk = 31
        targetSdk = 36
        versionCode = 12
        versionName = "0.9.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        buildConfigField(
            "String",
            "GITHUB_REPO_URL",
            "\"https://github.com/midhatn/harmony-hexagon-v81\"",
        )
        buildConfigField(
            "String",
            "HF_BASE_URL",
            "\"https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81/resolve/main/\"",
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
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Unsigned release artifact can be signed via Play App Signing or local keystore env vars
            val ksPath = System.getenv("HARMONY_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfig = signingConfigs.create("releaseSigned") {
                    storeFile = file(ksPath)
                    storePassword = System.getenv("HARMONY_KEYSTORE_PASSWORD") ?: ""
                    keyAlias = System.getenv("HARMONY_KEY_ALIAS") ?: "harmony"
                    keyPassword = System.getenv("HARMONY_KEY_PASSWORD") ?: ""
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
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
        // Keep assets/hexagon/libq4_dsp_skel.so uncompressed for instant atomic extraction
        noCompress += listOf("so")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.window:window:1.3.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
