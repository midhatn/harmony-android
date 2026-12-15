# SPDX-License-Identifier: Apache-2.0
# Keep exact JNI entrypoints and parameter/return descriptors for libharmony_engine.so
-keep,includedescriptorclasses class com.harmony.qwen4.engine.HarmonyNative {
    native <methods>;
    public static <methods>;
}

# Keep exact JNI entrypoints and step-progress callback for libharmony_image_engine.so
-keep,includedescriptorclasses class com.harmony.qwen4.service.HarmonyImageNative {
    native <methods>;
    public static <methods>;
}
-keep,includedescriptorclasses interface com.harmony.qwen4.service.HarmonyImageNative$ImageProgressCallback {
    public boolean onStepProgress(int, int, byte[], int, int);
}
-keepclassmembers,includedescriptorclasses class * implements com.harmony.qwen4.service.HarmonyImageNative$ImageProgressCallback {
    public boolean onStepProgress(int, int, byte[], int, int);
}

# Keep WorkManager worker constructor required for reflection instantiation
-keep class com.harmony.qwen4.models.ModelDownloadWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Preserve enum values()/valueOf() for persisted preference/mode enums under R8 Full Mode
-keepclassmembers enum com.harmony.qwen4.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep OkHttp / Kotlin coroutines diagnostics safe
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
