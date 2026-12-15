// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.ModelDownloadListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Handle returned when triggering an Android on-device speech pack download.
 * Calling [dispose] safely releases any bound [SpeechRecognizer] instance on the main thread.
 */
class OfflineDownloadHandle internal constructor(
    private val cleanup: () -> Unit,
) {
    fun dispose() {
        cleanup()
    }
}

/**
 * Main-thread Android API 31–36 wrapper for zero-`RECORD_AUDIO` offline speech pack detection,
 * in-place on-device pack download triggers, and OEM Settings fallback navigation.
 *
 * Zero `RECORD_AUDIO` permission is ever required because AOSP only enforces microphone permission
 * inside `SpeechRecognizer.startListening()` — never for `isOnDeviceRecognitionAvailable`,
 * `createOnDeviceSpeechRecognizer`, `checkRecognitionSupport`, or `triggerModelDownload`.
 */
object OfflineSpeechController {
    const val DEFAULT_CHECK_TIMEOUT_MS = 3_000L
    private const val API33_DOWNLOAD_UNBIND_GRACE_MS = 3_000L

    /**
     * Checks whether Android's on-device speech pack for the target language family is installed,
     * downloading, downloadable, or unverifiable.
     *
     * Always executes `SpeechRecognizer` calls on `Dispatchers.Main.immediate`, enforces a defensive
     * timeout, and guarantees `recognizer.destroy()` in every completion, timeout, or cancellation path.
     */
    suspend fun checkOfflinePack(
        context: Context,
        isArabicUi: Boolean,
        timeoutMs: Long = DEFAULT_CHECK_TIMEOUT_MS,
    ): OfflinePackCheckResult = withContext(Dispatchers.Main.immediate) {
        val targetTag = OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = isArabicUi)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return@withContext OfflinePackCheckResult(
                state = OfflinePackState.UNVERIFIABLE,
                matchedLanguageTag = null,
                targetLanguageTag = targetTag,
            )
        }

        val onDeviceAvailable = runCatching {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }.getOrDefault(false)
        if (!onDeviceAvailable) {
            return@withContext OfflinePackCheckResult(
                state = OfflinePackState.UNVERIFIABLE,
                matchedLanguageTag = null,
                targetLanguageTag = targetTag,
            )
        }

        val recognizer = runCatching {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }.getOrNull() ?: return@withContext OfflinePackCheckResult(
            state = OfflinePackState.UNVERIFIABLE,
            matchedLanguageTag = null,
            targetLanguageTag = targetTag,
        )

        val destroyed = AtomicBoolean(false)
        val safeDestroy = {
            if (destroyed.compareAndSet(false, true)) {
                runCatching { recognizer.destroy() }
            }
        }

        try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<OfflinePackCheckResult> { cont ->
                    val completed = AtomicBoolean(false)
                    val mainExecutor = ContextCompat.getMainExecutor(context)
                    val queryIntent = OfflineSpeechPolicy.buildModelCheckIntent(targetTag)

                    val callback = object : RecognitionSupportCallback {
                        override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                            if (completed.compareAndSet(false, true)) {
                                val classified = OfflineSpeechPolicy.classifySupportLists(
                                    targetLanguageTag = targetTag,
                                    installedLanguages = recognitionSupport.installedOnDeviceLanguages,
                                    pendingLanguages = recognitionSupport.pendingOnDeviceLanguages,
                                    supportedLanguages = recognitionSupport.supportedOnDeviceLanguages,
                                )
                                if (cont.isActive) cont.resume(classified)
                            }
                        }

                        override fun onError(error: Int) {
                            if (completed.compareAndSet(false, true)) {
                                val fallback = OfflinePackCheckResult(
                                    state = OfflinePackState.UNVERIFIABLE,
                                    matchedLanguageTag = null,
                                    targetLanguageTag = targetTag,
                                    errorCode = error,
                                )
                                if (cont.isActive) cont.resume(fallback)
                            }
                        }
                    }

                    try {
                        recognizer.checkRecognitionSupport(queryIntent, mainExecutor, callback)
                    } catch (_: Throwable) {
                        if (completed.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(
                                OfflinePackCheckResult(
                                    state = OfflinePackState.UNVERIFIABLE,
                                    matchedLanguageTag = null,
                                    targetLanguageTag = targetTag,
                                ),
                            )
                        }
                    }
                }
            } ?: OfflinePackCheckResult(
                state = OfflinePackState.UNVERIFIABLE,
                matchedLanguageTag = null,
                targetLanguageTag = targetTag,
            )
        } finally {
            safeDestroy()
        }
    }

    /**
     * Triggers an on-device speech model download on Android 13 (API 33) and Android 14+ (API 34+
     * with live [ModelDownloadListener] progress callbacks). Falls back cleanly to Android Settings
     * when on API 31–32 or if the system speech provider rejects programmatic download.
     */
    @MainThread
    fun triggerOfflinePackDownload(
        context: Context,
        languageTag: String,
        onProgress: (Int) -> Unit,
        onScheduled: () -> Unit,
        onSuccess: () -> Unit,
        onFallbackToSettings: (Int?) -> Unit,
    ): OfflineDownloadHandle {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onFallbackToSettings(null)
            return OfflineDownloadHandle {}
        }

        val onDeviceAvailable = runCatching {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }.getOrDefault(false)
        if (!onDeviceAvailable) {
            onFallbackToSettings(null)
            return OfflineDownloadHandle {}
        }

        val recognizer = runCatching {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }.getOrNull()
        if (recognizer == null) {
            onFallbackToSettings(null)
            return OfflineDownloadHandle {}
        }

        val mainHandler = Handler(Looper.getMainLooper())
        val destroyed = AtomicBoolean(false)
        val safeDestroy: () -> Unit = {
            if (destroyed.compareAndSet(false, true)) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    runCatching { recognizer.destroy() }
                } else {
                    mainHandler.post { runCatching { recognizer.destroy() } }
                }
            }
        }

        val downloadIntent = OfflineSpeechPolicy.buildModelCheckIntent(languageTag)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val mainExecutor = ContextCompat.getMainExecutor(context)
            val listener = object : ModelDownloadListener {
                override fun onProgress(completedPercent: Int) {
                    onProgress(completedPercent.coerceIn(0, 100))
                }

                override fun onSuccess() {
                    safeDestroy()
                    onSuccess()
                }

                override fun onScheduled() {
                    safeDestroy()
                    onScheduled()
                }

                override fun onError(error: Int) {
                    safeDestroy()
                    onFallbackToSettings(error)
                }
            }
            val launched = runCatching {
                recognizer.triggerModelDownload(downloadIntent, mainExecutor, listener)
            }.isSuccess
            if (!launched) {
                safeDestroy()
                onFallbackToSettings(null)
                return OfflineDownloadHandle {}
            }
            return OfflineDownloadHandle(safeDestroy)
        }

        // Android 13 (API 33): fire-and-forget triggerModelDownload; allow binder IPC dispatch before unbinding.
        val launchedApi33 = runCatching {
            recognizer.triggerModelDownload(downloadIntent)
        }.isSuccess
        if (!launchedApi33) {
            safeDestroy()
            onFallbackToSettings(null)
            return OfflineDownloadHandle {}
        }
        mainHandler.postDelayed({ safeDestroy() }, API33_DOWNLOAD_UNBIND_GRACE_MS)
        onScheduled()
        return OfflineDownloadHandle(safeDestroy)
    }

    /**
     * Opens the device's offline speech recognition settings using an OEM-resilient fallback cascade,
     * catching [ActivityNotFoundException] and [SecurityException] cleanly at every step.
     */
    fun openOfflineSpeechSettings(context: Context): Boolean {
        for (target in OfflineSpeechPolicy.settingsFallbackCascade()) {
            val intent = target.toIntent()
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // Try next OEM Settings target
            } catch (_: SecurityException) {
                // OEM marked internal activity non-exported; try next target
            } catch (_: Throwable) {
                // Try next target defensively
            }
        }
        return false
    }
}
