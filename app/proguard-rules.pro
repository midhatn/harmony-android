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

# Keep exact JNI entrypoints and 50 Hz streaming PCM callback for libharmony_audio_engine.so
-keep,includedescriptorclasses class com.harmony.qwen4.service.HarmonyAudioNative {
    native <methods>;
    public static <methods>;
}
-keep,includedescriptorclasses interface com.harmony.qwen4.service.PcmChunkCallback {
    public boolean onPcmChunk(short[], int, boolean);
}
-keepclassmembers,includedescriptorclasses class * implements com.harmony.qwen4.service.PcmChunkCallback {
    public boolean onPcmChunk(short[], int, boolean);
}
-keep,includedescriptorclasses interface com.harmony.qwen4.service.AsrPartialCallback {
    public boolean onPartial(java.lang.String, boolean);
}
-keepclassmembers,includedescriptorclasses class * implements com.harmony.qwen4.service.AsrPartialCallback {
    public boolean onPartial(java.lang.String, boolean);
}

# Keep exact JNI entrypoints for libharmony_av_video_engine.so (v4.1 Audio-Visual Video Pack)
-keep,includedescriptorclasses class com.harmony.qwen4.service.HarmonyAvVideoNative {
    native <methods>;
    public static <methods>;
}

# Keep exact JNI entrypoints for Day-One bundled libharmony_ocr_engine.so (Waraqa v1 Arabic OCR,
# including additive nativeSetUthmaniNormalize and waraqa#26 nativeExportSearchablePdf)
-keep,includedescriptorclasses class com.harmony.qwen4.ocr.WaraqaNativeBridge {
    native <methods>;
    public static <methods>;
}

# Keep exact JNI entrypoints and host callback for in-tree libtilawa.so (QuickJS + C Fbank + native search)
-keep,includedescriptorclasses class com.harmony.qwen4.quran.TilawaQuickJs {
    native <methods>;
    private java.lang.Object host(java.lang.String, java.lang.String, java.nio.ByteBuffer[]);
}

# Keep @JavascriptInterface bridge for visible in-app PageController Browser CUA under R8
-keepclassmembers class com.harmony.qwen4.ui.LiveBrowserCuaJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep WorkManager worker constructor required for reflection instantiation
-keep class com.harmony.qwen4.models.ModelDownloadWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Defense-in-depth keep for system-instantiated JobService
-keep class com.harmony.qwen4.models.ModelTransferJobService {
    public <init>();
}

# Preserve enum values()/valueOf() for persisted preference/mode enums under R8 Full Mode
-keepclassmembers enum com.harmony.qwen4.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Strip verbose/debug logging from hot release codepaths (preserves Log.i/w/e diagnostics)
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# Keep OkHttp / Kotlin coroutines diagnostics safe
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
