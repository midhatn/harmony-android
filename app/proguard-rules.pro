# SPDX-License-Identifier: Apache-2.0
# Keep exact JNI entrypoints for libharmony_engine.so
-keep class com.harmony.qwen4.engine.HarmonyNative {
    native <methods>;
    public static <methods>;
}

# Keep WorkManager worker classes
-keep class com.harmony.qwen4.models.ModelDownloadWorker { *; }

# Keep OkHttp / Kotlin coroutines diagnostics safe
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
