// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.system.Os
import com.harmony.qwen4.data.PngProvenanceWriter
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.ImageDitCacheMode
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.PrivateShaderCacheProvisioner
import com.harmony.qwen4.image.Flux2InpaintCanvasPlanner
import com.harmony.qwen4.image.Flux2SnapbackCompositor
import com.harmony.qwen4.image.Flux2StudioConfig
import com.harmony.qwen4.models.HarmonyBinaryValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Ephemeral `android:process=":image"` bound Service (`exported="false"`).
 *
 * Lifecycle invariant (Android 15/16 zero-`lmkd` Single-Accelerator Lease):
 * - Bound ONLY by `HarmonyEngineService` (`:engine`, the sole FGS lease holder) via
 *   `BIND_AUTO_CREATE or BIND_IMPORTANT` strictly AFTER `:engine` suspends and releases VTCM/Vulkan/DMA-BUF.
 * - Executes one image generation job, injects CRC32-verified IPTC `trainedAlgorithmicMedia` XMP
 *   provenance into the output PNG, calls `nativeImageClose()`, sends `MSG_RESULT`, and immediately
 *   invokes `Process.killProcess(Process.myPid())` so Linux reclaims 100% of Scudo heap, Vulkan KGSL
 *   VRAM, FastRPC DMA-BUF, and Hexagon VTCM in `< 50 ms`.
 */
class HarmonyImageService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancelled = AtomicBoolean(false)
    private val killingSelf = AtomicBoolean(false)
    private val nativeOpened = AtomicBoolean(false)
    private val generationCounter = AtomicLong(0L)
    private val activeGenerationId = AtomicLong(0L)
    private val activeCleanupLatch = AtomicReference<CountDownLatch?>(null)
    private var activeJob: Job? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_GENERATE -> {
                    val data = msg.data ?: Bundle.EMPTY
                    val replyTo = msg.replyTo
                    startGeneration(data, replyTo)
                }
                MSG_UPSCALE -> {
                    val data = msg.data ?: Bundle.EMPTY
                    val replyTo = msg.replyTo
                    startStandaloneUpscale(data, replyTo)
                }
                MSG_CANCEL -> {
                    cancelled.set(true)
                    HarmonyImageNative.safeImageCancel()
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        cancelled.set(true)
        HarmonyImageNative.safeImageCancel()
        activeJob?.cancel()
        val hasActiveGen = activeGenerationId.get() != 0L || activeCleanupLatch.get() != null
        scheduleSelfKill(
            delayMs = if (hasActiveGen) POST_CLEANUP_SELF_KILL_DELAY_MS else IDLE_UNBIND_SELF_KILL_DELAY_MS,
            awaitActiveCleanup = hasActiveGen,
        )
        return false
    }

    override fun onDestroy() {
        cancelled.set(true)
        HarmonyImageNative.safeImageCancel()
        activeJob?.cancel()
        // Never block the Main thread in native safeImageClose(); HarmonyImageNative defers
        // nativeImageClose() until any in-flight generation call exits cleanly (#240.3).
        Thread(
            { closeNativeIfOpened(awaitCompletion = false) },
            "harmony-img-close",
        ).apply {
            isDaemon = true
            start()
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun closeNativeIfOpened(awaitCompletion: Boolean = true) {
        if (nativeOpened.compareAndSet(true, false)) {
            runCatching { HarmonyImageNative.safeImageClose() }
        }
        if (awaitCompletion) {
            HarmonyImageNative.awaitCloseIfInProgress()
        }
    }

    private fun startGeneration(args: Bundle, replyTo: Messenger?) {
        // Reject overlapping MSG_GENERATE while busy instead of triggering a cancelled-job
        // finally { scheduleSelfKill() } race that kills the replacement job 75 ms later!
        if (activeJob?.isActive == true) {
            sendResult(
                replyTo = replyTo,
                success = false,
                outPngPath = "",
                errorMsg = "Image worker is busy with an active generation; cancel or await completion first.",
                elapsedMs = 0L,
            )
            return
        }
        cancelled.set(false)
        val myGenId = generationCounter.incrementAndGet()
        activeGenerationId.set(myGenId)
        val cleanupLatch = CountDownLatch(1)
        activeCleanupLatch.set(cleanupLatch)
        activeJob = scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            val candidateSlotFiles = LinkedHashSet<File>()
            val writtenSlotFiles = mutableListOf<File>()
            val serviceRescaledTempFiles = mutableListOf<File>()
            try {
                val ditPath = args.getString(KEY_DIT_PATH).orEmpty()
                val tePath = args.getString(KEY_TE_PATH).orEmpty()
                val vaePath = args.getString(KEY_VAE_PATH).orEmpty()
                val prompt = args.getString(KEY_PROMPT).orEmpty()
                val refImagePath = args.getString(KEY_REF_IMAGE_PATH).orEmpty()
                val outPngPath = args.getString(KEY_OUT_PNG_PATH).orEmpty()
                val batchJson = args.getString(KEY_BATCH_JSON).orEmpty()
                val modelLabel = args.getString(KEY_MODEL_LABEL).orEmpty().ifBlank { "Harmony Image Studio" }
                val width = args.getInt(KEY_WIDTH, DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION).coerceIn(256, 1536)
                val height = args.getInt(KEY_HEIGHT, DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION).coerceIn(256, 1536)
                val steps = args.getInt(KEY_STEPS, 4).coerceIn(1, 32)
                val seed = args.getLong(KEY_SEED, System.currentTimeMillis())
                val outputRgba = args.getBoolean(KEY_OUTPUT_RGBA, false)
                val layerCount = args.getInt(KEY_LAYER_COUNT, 1).coerceIn(1, 8)
                val requestedDitCacheMb = args.getInt(KEY_DIT_CACHE_MB, 0)
                val requestedEnableGpuVae = args.getBoolean(KEY_ENABLE_GPU_VAE, true)
                val rawTaef2Path = args.getString(KEY_TAEF2_PREVIEW_PATH).orEmpty().trim()
                val rawUpscalerPath = args.getString(KEY_UPSCALER_PATH).orEmpty().trim()
                val rawUpscaleFactor = args.getInt(
                    KEY_UPSCALE_FACTOR,
                    com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_NONE,
                )
                val allowedCanvasDirs = listOf(cacheDir, noBackupFilesDir, File(filesDir, "media"))
                val safeTaef2Path = rawTaef2Path.takeIf {
                    it.isNotBlank() &&
                        Flux2SnapbackCompositor.isSafeConfinedImageFile(it, allowedCanvasDirs) &&
                        HarmonyBinaryValidator.validateQ4ImgFile(File(it), requireCommercialLicense = true).let { v ->
                            v.valid && v.imgArchId == HarmonyBinaryValidator.Q4IMG_ARCH_VAE_TAEF2
                        }
                }.orEmpty()
                val safeUpscalerPath = rawUpscalerPath.takeIf {
                    it.isNotBlank() &&
                        Flux2SnapbackCompositor.isSafeConfinedImageFile(it, allowedCanvasDirs) &&
                        HarmonyBinaryValidator.validateQ4ImgFile(File(it), requireCommercialLicense = true).let { v ->
                            v.valid && v.imgArchId == HarmonyBinaryValidator.Q4IMG_ARCH_SR_QUICKSRNET_L
                        }
                }.orEmpty()
                val safeUpscaleFactor = if (safeUpscalerPath.isNotBlank() &&
                    rawUpscaleFactor == com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_4X
                ) {
                    com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_4X
                } else {
                    com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_NONE
                }
                val rawFlux2Config = Flux2StudioConfig(
                    snapbackBackgroundLock = args.getBoolean(KEY_SNAPBACK_LOCK, Flux2StudioConfig.DEFAULT_SNAPBACK_LOCK),
                    canvasImagePath = args.getString(KEY_CANVAS_IMAGE_PATH).orEmpty(),
                    maskImagePath = args.getString(KEY_MASK_IMAGE_PATH).orEmpty(),
                    denoiseStrength = args.getFloat(KEY_DENOISE_STRENGTH, 0.0f),
                    diffDiffusion = args.getBoolean(KEY_DIFF_DIFFUSION, false),
                    maskFeatherPx = args.getInt(KEY_MASK_FEATHER_PX, 0),
                    facefixEnabled = args.getBoolean(KEY_FACEFIX, false),
                    facefixDenoise = args.getFloat(KEY_FACEFIX_DENOISE, 0.0f),
                    stream2SlotEnabled = args.getBoolean(KEY_STREAM_2SLOT, false),
                    vaeTiledBpbEnabled = args.getBoolean(KEY_VAE_TILED_BPB, false),
                    vaeTilePx = args.getInt(KEY_VAE_TILE_PX, Flux2StudioConfig.DEFAULT_VAE_TILE_PX),
                    taef2PreviewPath = safeTaef2Path,
                    upscalerModelPath = safeUpscalerPath,
                    upscaleFactor = safeUpscaleFactor,
                )
                val flux2ValidationErr = rawFlux2Config.validate()
                if (flux2ValidationErr != null) {
                    sendResult(
                        replyTo = replyTo,
                        success = false,
                        outPngPath = "",
                        errorMsg = flux2ValidationErr,
                        elapsedMs = SystemClock.elapsedRealtime() - t0,
                    )
                    return@launch
                }
                val confinedCanvas = rawFlux2Config.canvasImagePath.takeIf {
                    it.isNotBlank() && Flux2SnapbackCompositor.isSafeConfinedImageFile(it, allowedCanvasDirs)
                }.orEmpty()
                if (rawFlux2Config.canvasImagePath.isNotBlank() && confinedCanvas.isBlank()) {
                    sendResult(
                        replyTo = replyTo,
                        success = false,
                        outPngPath = "",
                        errorMsg = "Rejected --canvas path outside confined app-private image directories.",
                        elapsedMs = SystemClock.elapsedRealtime() - t0,
                    )
                    return@launch
                }
                val confinedMask = if (confinedCanvas.isNotBlank()) {
                    rawFlux2Config.maskImagePath.takeIf {
                        it.isNotBlank() && Flux2SnapbackCompositor.isSafeConfinedImageFile(it, allowedCanvasDirs)
                    }.orEmpty()
                } else {
                    ""
                }
                if (rawFlux2Config.maskImagePath.isNotBlank() && confinedMask.isBlank()) {
                    sendResult(
                        replyTo = replyTo,
                        success = false,
                        outPngPath = "",
                        errorMsg = "Rejected --mask path outside confined app-private image directories.",
                        elapsedMs = SystemClock.elapsedRealtime() - t0,
                    )
                    return@launch
                }
                val flux2Config = rawFlux2Config.copy(
                    canvasImagePath = confinedCanvas,
                    maskImagePath = confinedMask,
                )
                val memTotalMb = runCatching {
                    MemoryGuard.readPhysicalMemInfo(this@HarmonyImageService).memTotalMb
                }.getOrDefault(0L)
                val baseDitCacheMb = if (flux2Config.stream2SlotEnabled) {
                    ImageDitCacheMode.PATH_A_STRICT.ditCacheMb
                } else {
                    requestedDitCacheMb
                }
                val effectiveDitCacheMb = resolveEffectiveDitCacheMb(
                    requestedDitCacheMb = baseDitCacheMb,
                    memTotalMb = memTotalMb,
                )
                val effectiveEnableGpuVae = if (effectiveDitCacheMb < 0) true else requestedEnableGpuVae

                data class SlotSpec(
                    val slotId: String,
                    val prompt: String,
                    val refPath: String,
                    val outPath: String,
                    val width: Int,
                    val height: Int,
                    val steps: Int,
                    val seed: Long,
                )

                val slots: List<SlotSpec> = if (batchJson.isNotBlank()) {
                    runCatching {
                        val arr = JSONArray(batchJson)
                        buildList {
                            for (i in 0 until arr.length().coerceAtMost(MAX_BATCH_SLOTS)) {
                                val o = arr.optJSONObject(i) ?: continue
                                val outP = o.optString("out_png_path").trim()
                                if (outP.isBlank()) continue
                                add(
                                    SlotSpec(
                                        slotId = o.optString("slot_id", "slot_${i + 1}"),
                                        prompt = o.optString("prompt"),
                                        refPath = o.optString("ref_image_path"),
                                        outPath = outP,
                                        width = o.optInt("width", width).coerceIn(256, 1536),
                                        height = o.optInt("height", height).coerceIn(256, 1536),
                                        steps = o.optInt("steps", steps).coerceIn(1, 32),
                                        seed = o.optLong("seed", seed + i),
                                    ),
                                )
                            }
                        }
                    }.getOrDefault(emptyList())
                } else if (outPngPath.isNotBlank()) {
                    listOf(SlotSpec("slot_1", prompt, refImagePath, outPngPath, width, height, steps, seed))
                } else {
                    emptyList()
                }

                if (slots.isEmpty()) {
                    sendResult(replyTo, success = false, outPngPath = "", errorMsg = "Missing output PNG path", elapsedMs = 0L)
                    return@launch
                }

                // Canonical path confinement across ALL pack weights, ref images, and output PNG slots.
                val allowedDirs = listOf(cacheDir, noBackupFilesDir, File(filesDir, "media"))
                val packPaths = listOf(ditPath, tePath, vaePath).filter { it.isNotBlank() }
                if (packPaths.isEmpty()) {
                    sendResult(
                        replyTo,
                        success = false,
                        outPngPath = "",
                        errorMsg = "Optional Image Pack is not installed yet. Download Harmony Image Studio in Models.",
                        elapsedMs = 0L,
                    )
                    return@launch
                }
                for (path in packPaths) {
                    if (!Flux2SnapbackCompositor.isSafeConfinedImageFile(path, allowedDirs)) {
                        sendResult(
                            replyTo,
                            success = false,
                            outPngPath = "",
                            errorMsg = "Rejected image pack path outside confined app directories",
                            elapsedMs = SystemClock.elapsedRealtime() - t0,
                        )
                        return@launch
                    }
                    val f = File(path)
                    val check = HarmonyBinaryValidator.validateQ4ImgFile(f, requireCommercialLicense = false)
                    if (!check.valid) {
                        sendResult(
                            replyTo,
                            success = false,
                            outPngPath = "",
                            errorMsg = check.errorMessage.ifBlank { "Invalid image pack: ${f.name}" },
                            elapsedMs = SystemClock.elapsedRealtime() - t0,
                        )
                        return@launch
                    }
                }
                for (slot in slots) {
                    if (!isSafeConfinedOutputPath(slot.outPath, allowedDirs)) {
                        sendResult(
                            replyTo,
                            success = false,
                            outPngPath = "",
                            errorMsg = "Rejected output PNG path outside confined app directories",
                            elapsedMs = SystemClock.elapsedRealtime() - t0,
                        )
                        return@launch
                    }
                    if (slot.refPath.isNotBlank() &&
                        !Flux2SnapbackCompositor.isSafeConfinedImageFile(slot.refPath, allowedDirs)
                    ) {
                        sendResult(
                            replyTo,
                            success = false,
                            outPngPath = "",
                            errorMsg = "Rejected reference image path outside confined app directories",
                            elapsedMs = SystemClock.elapsedRealtime() - t0,
                        )
                        return@launch
                    }
                }

                val effectiveW = slots.firstOrNull()?.width ?: width
                val effectiveH = slots.firstOrNull()?.height ?: height
                val effectiveFlux2Config = if (flux2Config.hasInpaintMask) {
                    Flux2InpaintCanvasPlanner.adaptCanvasAndMaskToSlotDimensions(
                        config = flux2Config,
                        slotWidth = effectiveW,
                        slotHeight = effectiveH,
                        tempDir = File(cacheDir, Flux2InpaintCanvasPlanner.STAGING_SUBDIR),
                        onCreatedTempFile = { serviceRescaledTempFiles += it },
                    ) ?: run {
                        sendResult(
                            replyTo = replyTo,
                            success = false,
                            outPngPath = "",
                            errorMsg = "Could not adapt FLUX.2 canvas/mask to ${effectiveW}x${effectiveH}.",
                            elapsedMs = SystemClock.elapsedRealtime() - t0,
                        )
                        return@launch
                    }
                } else {
                    flux2Config
                }

                val privateOclCacheDir = if (effectiveEnableGpuVae) {
                    PrivateShaderCacheProvisioner.provisionOpenClCacheDir(this@HarmonyImageService)
                } else {
                    null
                }
                applyImageRuntimeEnvironment(
                    ditCacheMb = effectiveDitCacheMb,
                    enableGpuVae = effectiveEnableGpuVae,
                    flux2Config = effectiveFlux2Config,
                    width = effectiveW,
                    height = effectiveH,
                    memTotalMb = memTotalMb,
                    oclCacheDir = privateOclCacheDir,
                )
                val skel = DspSkelExtractor.extractImageSkelIfNeeded(this@HarmonyImageService)
                val dspDir = if (skel.skelPresent) skel.dspDirPath else ""
                val openRc = HarmonyImageNative.safeImageOpen(
                    ditPath = ditPath,
                    tePath = tePath,
                    vaePath = vaePath,
                    dspLibDir = dspDir,
                )
                if (openRc != 0) {
                    val err = HarmonyImageNative.nativeLoadError?.takeIf { it.isNotBlank() }
                        ?: "Image engine native backend unavailable (rc=$openRc)"
                    sendResult(
                        replyTo,
                        success = false,
                        outPngPath = "",
                        errorMsg = err,
                        elapsedMs = SystemClock.elapsedRealtime() - t0,
                    )
                    return@launch
                }
                nativeOpened.set(true)

                val outResults = JSONArray()
                var firstOutPath = ""
                var anySuccess = false
                var lastErr = ""

                data class RawSlotOutcome(
                    val slotId: String,
                    val outFile: File,
                    val genRc: Int,
                )
                val rawSlotOutcomes = mutableListOf<RawSlotOutcome>()
                val slotStepPlan = slots.map { it.steps.coerceAtLeast(1) }.toMutableList()

                for ((slotIdx, slot) in slots.withIndex()) {
                    if (cancelled.get()) break
                    val outFile = File(slot.outPath)
                    outFile.parentFile?.mkdirs()
                    candidateSlotFiles += outFile

                    val progressCb = HarmonyImageNative.ImageProgressCallback { step, total, rgbBytes, pw, ph ->
                        val safeSlotTotal = total.coerceAtLeast(1)
                        slotStepPlan[slotIdx] = safeSlotTotal
                        val (batchStep, batchTotal) = computeBatchProgress(
                            slotSteps = slotStepPlan,
                            slotIndex = slotIdx,
                            currentSlotStep = step,
                            reportedSlotTotal = safeSlotTotal,
                        )
                        sendProgress(
                            replyTo = replyTo,
                            step = batchStep,
                            totalSteps = batchTotal,
                            previewRgbBytes = rgbBytes,
                            previewWidth = pw,
                            previewHeight = ph,
                        )
                        !cancelled.get()
                    }
                    val genRc = if (outputRgba || layerCount > 1) {
                        val layeredRc = HarmonyImageNative.safeImageGenerateLayered(
                            prompt = slot.prompt,
                            refImagePath = slot.refPath,
                            width = slot.width,
                            height = slot.height,
                            steps = slot.steps,
                            seed = slot.seed,
                            layerCount = layerCount,
                            outputRgba = outputRgba,
                            outPngPath = outFile.absolutePath,
                            callback = progressCb,
                        )
                        if (layeredRc == HarmonyImageNative.RC_UNSUPPORTED_SYMBOL && layerCount == 1) {
                            HarmonyImageNative.safeImageGenerate(
                                prompt = slot.prompt,
                                refImagePath = slot.refPath,
                                width = slot.width,
                                height = slot.height,
                                steps = slot.steps,
                                seed = slot.seed,
                                outPngPath = outFile.absolutePath,
                                callback = progressCb,
                            )
                        } else {
                            layeredRc
                        }
                    } else {
                        HarmonyImageNative.safeImageGenerate(
                            prompt = slot.prompt,
                            refImagePath = slot.refPath,
                            width = slot.width,
                            height = slot.height,
                            steps = slot.steps,
                            seed = slot.seed,
                            outPngPath = outFile.absolutePath,
                            callback = progressCb,
                        )
                    }

                    if (cancelled.get()) {
                        runCatching { outFile.delete() }
                        break
                    }
                    rawSlotOutcomes += RawSlotOutcome(slot.slotId, outFile, genRc)
                }

                // Release Hexagon VTCM / SMMU / Vulkan / DiT / VAE native allocations STRICTLY BEFORE
                // decoding PNG Bitmaps for Kotlin Snapback verification or notifying `:engine` (`#225` #2)!
                closeNativeIfOpened()

                if (cancelled.get()) {
                    cleanupAllSlotFiles(candidateSlotFiles, writtenSlotFiles)
                    sendResult(
                        replyTo = replyTo,
                        success = false,
                        outPngPath = "",
                        errorMsg = "Cancelled",
                        elapsedMs = SystemClock.elapsedRealtime() - t0,
                        cancelled = true,
                        batchResultsJson = outResults.toString(),
                    )
                    return@launch
                }

                for (raw in rawSlotOutcomes) {
                    if (cancelled.get()) {
                        cleanupAllSlotFiles(candidateSlotFiles, writtenSlotFiles)
                        sendResult(
                            replyTo = replyTo,
                            success = false,
                            outPngPath = "",
                            errorMsg = "Cancelled",
                            elapsedMs = SystemClock.elapsedRealtime() - t0,
                            cancelled = true,
                            batchResultsJson = outResults.toString(),
                        )
                        return@launch
                    }
                    val outFile = raw.outFile
                    val hasOutput = raw.genRc == 0 && outFile.isFile && outFile.length() > 8L
                    // Defense-in-depth hard zero-mask Snapback lock ONLY (featherPx = 0 so native
                    // inward feathering is never squared alpha -> alpha^2, `#225` #2), checking result!
                    val snapbackOk = if (hasOutput &&
                        effectiveFlux2Config.snapbackBackgroundLock &&
                        effectiveFlux2Config.hasInpaintMask
                    ) {
                        Flux2SnapbackCompositor.applySnapbackLockToPngFile(
                            canvasFile = File(effectiveFlux2Config.canvasImagePath),
                            editedOutFile = outFile,
                            maskFile = File(effectiveFlux2Config.maskImagePath),
                            featherPx = 0,
                        )
                    } else {
                        true
                    }

                    val okSlot = hasOutput && snapbackOk &&
                        PngProvenanceWriter.injectTrainedAlgorithmicMediaInPlace(
                            pngFile = outFile,
                            modelLabel = modelLabel,
                        )
                    if (!okSlot) {
                        runCatching { outFile.delete() }
                        lastErr = if (hasOutput && !snapbackOk) {
                            "Failed verifying Snapback background pixel lock for ${raw.slotId}"
                        } else {
                            HarmonyImageNative.nativeLoadError?.takeIf { it.isNotBlank() }
                                ?: "Image generation failed for ${raw.slotId} (rc=${raw.genRc})"
                        }
                        outResults.put(
                            JSONObject().apply {
                                put("slot_id", raw.slotId)
                                put("success", false)
                                put("error_msg", lastErr)
                            },
                        )
                    } else {
                        anySuccess = true
                        writtenSlotFiles += outFile
                        if (firstOutPath.isBlank()) firstOutPath = outFile.absolutePath
                        outResults.put(
                            JSONObject().apply {
                                put("slot_id", raw.slotId)
                                put("success", true)
                                put("out_png_path", outFile.absolutePath)
                            },
                        )
                    }
                }

                val elapsed = SystemClock.elapsedRealtime() - t0

                sendResult(
                    replyTo = replyTo,
                    success = anySuccess,
                    outPngPath = firstOutPath,
                    errorMsg = if (anySuccess) "" else lastErr.ifBlank { "Image generation failed" },
                    elapsedMs = elapsed,
                    batchResultsJson = outResults.toString(),
                )
            } catch (ce: CancellationException) {
                closeNativeIfOpened()
                cleanupAllSlotFiles(candidateSlotFiles, writtenSlotFiles)
                sendResult(
                    replyTo = replyTo,
                    success = false,
                    outPngPath = "",
                    errorMsg = "Cancelled",
                    elapsedMs = SystemClock.elapsedRealtime() - t0,
                    cancelled = true,
                )
                throw ce
            } catch (t: Throwable) {
                closeNativeIfOpened()
                cleanupAllSlotFiles(candidateSlotFiles, writtenSlotFiles)
                sendResult(
                    replyTo = replyTo,
                    success = false,
                    outPngPath = "",
                    errorMsg = t.message ?: "Unexpected image service error",
                    elapsedMs = SystemClock.elapsedRealtime() - t0,
                )
            } finally {
                closeNativeIfOpened()
                for (f in serviceRescaledTempFiles) {
                    runCatching { if (f.isFile) f.delete() }
                }
                cleanupLatch.countDown()
                activeCleanupLatch.compareAndSet(cleanupLatch, null)
                // Only self-kill if this job is still the active generation owner!
                if (activeGenerationId.compareAndSet(myGenId, 0L)) {
                    scheduleSelfKill(delayMs = POST_CLEANUP_SELF_KILL_DELAY_MS, awaitActiveCleanup = false)
                }
            }
        }
    }

    private fun startStandaloneUpscale(args: Bundle, replyTo: Messenger?) {
        if (activeJob?.isActive == true) {
            sendResult(
                replyTo = replyTo,
                success = false,
                outPngPath = "",
                errorMsg = "Image worker is busy; await active job first.",
                elapsedMs = 0L,
            )
            return
        }
        cancelled.set(false)
        val myGenId = generationCounter.incrementAndGet()
        activeGenerationId.set(myGenId)
        val cleanupLatch = CountDownLatch(1)
        activeCleanupLatch.set(cleanupLatch)
        activeJob = scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            val outFileRef = AtomicReference<File?>(null)
            try {
                val modelPath = args.getString(KEY_UPSCALER_PATH).orEmpty().trim()
                val inPngPath = args.getString(KEY_UPSCALE_IN_PNG_PATH).orEmpty().trim()
                val outPngPath = args.getString(KEY_OUT_PNG_PATH).orEmpty().trim()
                val scaleFactor = args.getInt(
                    KEY_UPSCALE_FACTOR,
                    com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_4X,
                )
                val modelLabel = args.getString(KEY_MODEL_LABEL).orEmpty().ifBlank { "Harmony Image Studio 4x" }
                val allowedDirs = listOf(cacheDir, noBackupFilesDir, File(filesDir, "media"))

                if (modelPath.isBlank() || inPngPath.isBlank() || outPngPath.isBlank()) {
                    sendResult(replyTo, false, "", "Missing upscaler model or PNG path", SystemClock.elapsedRealtime() - t0)
                    return@launch
                }
                if (!Flux2SnapbackCompositor.isSafeConfinedImageFile(modelPath, allowedDirs) ||
                    !Flux2SnapbackCompositor.isSafeConfinedImageFile(inPngPath, allowedDirs) ||
                    !isSafeConfinedOutputPath(outPngPath, allowedDirs)
                ) {
                    sendResult(replyTo, false, "", "Rejected upscaler path outside confined app directories", SystemClock.elapsedRealtime() - t0)
                    return@launch
                }
                val modelCheck = HarmonyBinaryValidator.validateQ4ImgFile(File(modelPath), requireCommercialLicense = true)
                val archOk = modelCheck.valid && modelCheck.imgArchId == HarmonyBinaryValidator.Q4IMG_ARCH_SR_QUICKSRNET_L
                if (!archOk) {
                    sendResult(
                        replyTo,
                        false,
                        "",
                        modelCheck.errorMessage.ifBlank { "Invalid commercial 4x upscaler Q4IM pack" },
                        SystemClock.elapsedRealtime() - t0,
                    )
                    return@launch
                }

                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(inPngPath, bounds)
                val dimErr = com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.validateUpscaleRequest(
                    inputWidth = bounds.outWidth,
                    inputHeight = bounds.outHeight,
                    scaleFactor = scaleFactor,
                )
                if (dimErr != null) {
                    sendResult(replyTo, false, "", dimErr, SystemClock.elapsedRealtime() - t0)
                    return@launch
                }

                val outFile = File(outPngPath)
                outFile.parentFile?.mkdirs()
                outFileRef.set(outFile)
                val rc = HarmonyImageNative.safeImageUpscale(
                    modelPath = modelPath,
                    inPngPath = inPngPath,
                    outPngPath = outFile.absolutePath,
                    scaleFactor = scaleFactor,
                )
                if (cancelled.get()) {
                    runCatching { outFile.delete() }
                    sendResult(replyTo, false, "", "Cancelled", SystemClock.elapsedRealtime() - t0, cancelled = true)
                    return@launch
                }
                val ok = rc == 0 && outFile.isFile && outFile.length() > 8L &&
                    PngProvenanceWriter.injectTrainedAlgorithmicMediaInPlace(
                        pngFile = outFile,
                        modelLabel = modelLabel,
                    )
                if (!ok) {
                    runCatching { outFile.delete() }
                    val err = HarmonyImageNative.nativeLoadError?.takeIf { it.isNotBlank() }
                        ?: "4x upscaler failed (rc=$rc)"
                    sendResult(replyTo, false, "", err, SystemClock.elapsedRealtime() - t0)
                } else {
                    sendResult(replyTo, true, outFile.absolutePath, "", SystemClock.elapsedRealtime() - t0)
                }
            } catch (ce: CancellationException) {
                outFileRef.get()?.let { runCatching { it.delete() } }
                sendResult(replyTo, false, "", "Cancelled", SystemClock.elapsedRealtime() - t0, cancelled = true)
                throw ce
            } catch (t: Throwable) {
                outFileRef.get()?.let { runCatching { it.delete() } }
                sendResult(replyTo, false, "", t.message ?: "Unexpected 4x upscaler error", SystemClock.elapsedRealtime() - t0)
            } finally {
                cleanupLatch.countDown()
                activeCleanupLatch.compareAndSet(cleanupLatch, null)
                if (activeGenerationId.compareAndSet(myGenId, 0L)) {
                    scheduleSelfKill(delayMs = POST_CLEANUP_SELF_KILL_DELAY_MS, awaitActiveCleanup = false)
                }
            }
        }
    }

    private fun sendProgress(
        replyTo: Messenger?,
        step: Int,
        totalSteps: Int,
        previewRgbBytes: ByteArray?,
        previewWidth: Int,
        previewHeight: Int,
    ) {
        val target = replyTo ?: return
        val msg = Message.obtain(null, MSG_PROGRESS).apply {
            data = Bundle().apply {
                putInt(KEY_STEP, step)
                putInt(KEY_TOTAL_STEPS, totalSteps)
                if (previewRgbBytes != null && previewRgbBytes.size <= MAX_PREVIEW_IPC_BYTES) {
                    putByteArray(KEY_PREVIEW_RGB, previewRgbBytes)
                    putInt(KEY_PREVIEW_WIDTH, previewWidth)
                    putInt(KEY_PREVIEW_HEIGHT, previewHeight)
                }
            }
        }
        runCatching { target.send(msg) }
    }

    private fun sendResult(
        replyTo: Messenger?,
        success: Boolean,
        outPngPath: String,
        errorMsg: String,
        elapsedMs: Long,
        cancelled: Boolean = false,
        batchResultsJson: String = "",
    ) {
        val target = replyTo ?: return
        val msg = Message.obtain(null, MSG_RESULT).apply {
            data = Bundle().apply {
                putBoolean(KEY_SUCCESS, success)
                putBoolean(KEY_CANCELLED, cancelled)
                putString(KEY_OUT_PNG_PATH, outPngPath)
                if (batchResultsJson.isNotBlank()) {
                    putString(KEY_BATCH_RESULTS_JSON, batchResultsJson)
                }
                putString(KEY_ERROR_MSG, errorMsg)
                putLong(KEY_ELAPSED_MS, elapsedMs)
            }
        }
        runCatching { target.send(msg) }
    }

    private fun scheduleSelfKill(delayMs: Long, awaitActiveCleanup: Boolean = false) {
        if (!killingSelf.compareAndSet(false, true)) return
        spawnDetachedSelfKill(delayMs = delayMs, awaitActiveCleanup = awaitActiveCleanup)
    }

    /**
     * Runs delayed process self-kill on a detached JVM daemon thread immune to `scope.cancel()`
     * in `onDestroy()`, waiting briefly for active cleanup (`rawSlotOutcomes` / Incognito PNGs /
     * native close) before terminating `:image` so cleanup is never aborted mid-flight (#240.3).
     */
    private fun spawnDetachedSelfKill(delayMs: Long, awaitActiveCleanup: Boolean) {
        val cleanupLatch = if (awaitActiveCleanup) activeCleanupLatch.get() else null
        Thread(
            {
                if (cleanupLatch != null) {
                    runCatching { cleanupLatch.await(ACTIVE_CLEANUP_AWAIT_MS, TimeUnit.MILLISECONDS) }
                }
                runCatching { Thread.sleep(delayMs.coerceAtLeast(0L)) }
                if (!HarmonyImageNative.hasInFlightNativeCall()) {
                    closeNativeIfOpened(awaitCompletion = true)
                }
                runCatching { stopSelf() }
                Process.killProcess(Process.myPid())
            },
            "harmony-img-selfkill",
        ).apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        const val MSG_GENERATE = 101
        const val MSG_CANCEL = 102
        const val MSG_UPSCALE = 103
        const val MSG_PROGRESS = 201
        const val MSG_RESULT = 202

        private const val MAX_PREVIEW_IPC_BYTES = 196_608 // Keep Binder transaction safely tiny
        const val MAX_BATCH_SLOTS = 2
        internal const val IDLE_UNBIND_SELF_KILL_DELAY_MS = 50L
        internal const val POST_CLEANUP_SELF_KILL_DELAY_MS = 75L
        internal const val ACTIVE_CLEANUP_AWAIT_MS = 1_500L

        const val KEY_DIT_PATH = "dit_path"
        const val KEY_TE_PATH = "te_path"
        const val KEY_VAE_PATH = "vae_path"
        const val KEY_PROMPT = "prompt"
        const val KEY_REF_IMAGE_PATH = "ref_image_path"
        const val KEY_OUT_PNG_PATH = "out_png_path"
        const val KEY_BATCH_JSON = "batch_json"
        const val KEY_BATCH_RESULTS_JSON = "batch_results_json"
        const val KEY_MODEL_LABEL = "model_label"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_STEPS = "steps"
        const val KEY_SEED = "seed"
        const val KEY_OUTPUT_RGBA = "output_rgba"
        const val KEY_LAYER_COUNT = "layer_count"
        const val KEY_DIT_CACHE_MB = "dit_cache_mb"
        const val KEY_ENABLE_GPU_VAE = "enable_gpu_vae"
        const val KEY_CANVAS_IMAGE_PATH = "flux2_canvas_image_path"
        const val KEY_MASK_IMAGE_PATH = "flux2_mask_image_path"
        const val KEY_SNAPBACK_LOCK = "flux2_snapback_lock"
        const val KEY_DENOISE_STRENGTH = "flux2_denoise_strength"
        const val KEY_DIFF_DIFFUSION = "flux2_diff_diffusion"
        const val KEY_MASK_FEATHER_PX = "flux2_mask_feather_px"
        const val KEY_FACEFIX = "flux2_facefix"
        const val KEY_FACEFIX_DENOISE = "flux2_facefix_denoise"
        const val KEY_STREAM_2SLOT = "flux2_stream_2slot"
        const val KEY_VAE_TILED_BPB = "flux2_vae_tiled_bpb"
        const val KEY_VAE_TILE_PX = "flux2_vae_tile_px"
        const val KEY_TAEF2_PREVIEW_PATH = "flux2_taef2_preview_path"
        const val KEY_UPSCALER_PATH = "flux2_upscaler_path"
        const val KEY_UPSCALE_FACTOR = "flux2_upscale_factor"
        const val KEY_UPSCALE_IN_PNG_PATH = "flux2_upscale_in_png_path"
        const val KEY_STEP = "step"

        /**
         * Live `:image` runtime environment variables consumed directly by merged engine `12e92ed`
         * (`#198`, `src_img/q4_img_jni.c:q4_img_gen_req_apply_env_overrides`, zero JNI ABI breaks).
         * On `8 GB` RAM tier phones (`6,144 .. < 10,000 MiB`), automatically passes
         * `HARMONY_IMG_DIT_CACHE_MB=-1` so Image Studio stays at `~138 MiB` VmHWM / `~1.37 GiB`
         * total system drop with Adreno OpenCL `WanVAE` enabled.
         */
        const val ENV_IMG_DIT_CACHE_MB = "HARMONY_IMG_DIT_CACHE_MB"
        const val ENV_IMG_DISABLE_GPU_VAE = "HARMONY_IMG_DISABLE_GPU_VAE"
        const val ENV_OCL_CACHE_DIR = "HARMONY_OCL_CACHE_DIR"

        /**
         * Enabled for `v4.0.0` (`ENGINE_VERSION.json` pinned to `16bea7a6c68d`, whose
         * `libharmony_image_engine.so` enforces `HARMONY_IMG_DIT_CACHE_MB` &
         * `HARMONY_IMG_DISABLE_GPU_VAE` in `src_img/q4_img_jni.c`), unlocking safe Path-A-strict
         * `8 GB` RAM Image Generation (`1,536 MiB` required RAM floor).
         */
        const val NATIVE_SUPPORTS_PATH_A_STRICT_ENV: Boolean = true

        /**
         * Pure JVM-testable `:image` required-memory resolver scoping the 8 GB Path-A-strict clamp
         * strictly to `:image` workers AND only when the bundled native `.so` enforces `HARMONY_IMG_DIT_CACHE_MB`.
         */
        fun resolveEffectiveImageRequiredMb(
            requestedRequiredMb: Long,
            isImageWorker: Boolean,
            ditCacheMb: Int,
            profileRequiredMemMb: Long,
            nativeSupportsPathAStrictEnv: Boolean = NATIVE_SUPPORTS_PATH_A_STRICT_ENV,
        ): Long = if (isImageWorker && ditCacheMb < 0 && nativeSupportsPathAStrictEnv) {
            minOf(requestedRequiredMb, profileRequiredMemMb)
        } else {
            requestedRequiredMb
        }

        /**
         * Defense-in-depth Path-A-strict resolver inside `:image`:
         * on `8 GB..10 GB` (`6,144 .. < 10,000 MiB`) devices, ALWAYS enforces `ditCacheMb = -1`
         * (`--dit-cache-mb -1`, 1.37 GiB drop / 100% bit-exact) even if a caller passed `0`.
         */
        fun resolveEffectiveDitCacheMb(
            requestedDitCacheMb: Int,
            memTotalMb: Long,
        ): Int {
            val profile = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(
                LiveMemorySnapshot.fromMb(memTotalMb = memTotalMb, memAvailMb = 0L),
            )
            return if (profile.ditCacheMode == ImageDitCacheMode.PATH_A_STRICT) {
                ImageDitCacheMode.PATH_A_STRICT.ditCacheMb
            } else {
                requestedDitCacheMb
            }
        }

        /**
         * Pure JVM-testable `:image` environment plan (forward-compatible contract awaiting
         * `v3.0.2` native `.so` sync / `q4_img_jni.c` env-var wiring; 0 JNI ABI breaks):
         * - `ditCacheMb < 0` -> `HARMONY_IMG_DIT_CACHE_MB="-1"` (Path-A-strict 2-slab UFS streaming)
         * - `ditCacheMb > 0` -> `HARMONY_IMG_DIT_CACHE_MB="<mb>"`
         * - `ditCacheMb == 0` -> unset (`null`, auto lmkd-safe RAM cache)
         * - `enableGpuVae == true` -> `HARMONY_IMG_DISABLE_GPU_VAE=null` (Adreno OpenCL `WanVAE` ON!)
         * - `enableGpuVae == false` -> `HARMONY_IMG_DISABLE_GPU_VAE="1"`
         */
        fun buildImageRuntimeEnvPlan(
            ditCacheMb: Int,
            enableGpuVae: Boolean = true,
        ): Map<String, String?> = linkedMapOf(
            ENV_IMG_DIT_CACHE_MB to when {
                ditCacheMb < 0 -> "-1"
                ditCacheMb > 0 -> ditCacheMb.toString()
                else -> null
            },
            ENV_IMG_DISABLE_GPU_VAE to if (enableGpuVae) null else "1",
        )

        /**
         * Complete `v4.2` FLUX.2 `:image` runtime environment-variable plan combining base memory
         * controls with Track 4.2-8C/8F/8G overrides (zero JNI ABI breaks). When `--stream-2slot`
         * is enabled, automatically enforces `HARMONY_IMG_DIT_CACHE_MB="-1"` (`0/N` resident).
         */
        fun buildImageRuntimeEnvPlan(
            ditCacheMb: Int,
            enableGpuVae: Boolean = true,
            flux2Config: Flux2StudioConfig?,
            width: Int = 1024,
            height: Int = 1024,
            memTotalMb: Long = 0L,
            oclCacheDir: String? = null,
        ): Map<String, String?> {
            val effDitCacheMb = if (flux2Config?.stream2SlotEnabled == true) {
                ImageDitCacheMode.PATH_A_STRICT.ditCacheMb
            } else {
                ditCacheMb
            }
            val base = LinkedHashMap(buildImageRuntimeEnvPlan(effDitCacheMb, enableGpuVae))
            val validOclDir = if (enableGpuVae && oclCacheDir != null) {
                oclCacheDir.trim().takeIf { PrivateShaderCacheProvisioner.isSafePrivateDirectoryPath(it) }
            } else {
                null
            }
            // Always emit ENV_OCL_CACHE_DIR (non-null -> setenv, null -> unsetenv) so stale
            // process env values can never survive across runs if provisioning fails or GPU VAE is disabled.
            base[ENV_OCL_CACHE_DIR] = validOclDir
            val cfg = flux2Config ?: Flux2StudioConfig(
                snapbackBackgroundLock = false,
                denoiseStrength = 0.0f,
                maskFeatherPx = 0,
                facefixDenoise = 0.0f,
            )
            base.putAll(cfg.buildRuntimeEnvPlan(width = width, height = height, memTotalMb = memTotalMb))
            return base
        }

        private fun applyImageRuntimeEnvironment(
            ditCacheMb: Int,
            enableGpuVae: Boolean,
            flux2Config: Flux2StudioConfig? = null,
            width: Int = 1024,
            height: Int = 1024,
            memTotalMb: Long = 0L,
            oclCacheDir: String? = null,
        ) {
            val plan = buildImageRuntimeEnvPlan(
                ditCacheMb = ditCacheMb,
                enableGpuVae = enableGpuVae,
                flux2Config = flux2Config,
                width = width,
                height = height,
                memTotalMb = memTotalMb,
                oclCacheDir = oclCacheDir,
            )
            for ((k, v) in plan) {
                runCatching {
                    if (v != null) Os.setenv(k, v, true) else Os.unsetenv(k)
                }
            }
        }
        const val KEY_TOTAL_STEPS = "total_steps"
        const val KEY_PREVIEW_RGB = "preview_rgb"
        const val KEY_PREVIEW_WIDTH = "preview_width"
        const val KEY_PREVIEW_HEIGHT = "preview_height"
        const val KEY_SUCCESS = "success"
        const val KEY_CANCELLED = "cancelled"
        const val KEY_ERROR_MSG = "error_msg"
        const val KEY_ELAPSED_MS = "elapsed_ms"

        /**
         * Canonical output-path confinement check for `:image` generation and 4× upscaling.
         * Ensures the target output file (even before creation or `mkdirs()`) resolves strictly
         * inside one of [allowedDirs], blocking `..` traversal, NUL bytes, and parent symlinks
         * escaping app-private storage.
         */
        internal fun isSafeConfinedOutputPath(
            rawPath: String,
            allowedDirs: List<File>,
        ): Boolean {
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty() || trimmed.contains('\u0000')) return false
            val target = File(trimmed)
            val canonicalTarget = runCatching { target.canonicalFile }.getOrNull() ?: return false
            val targetPath = canonicalTarget.path
            val allowedCanonicalPrefixes = allowedDirs.mapNotNull { dir ->
                runCatching { dir.canonicalFile.path.trimEnd(File.separatorChar) + File.separator }.getOrNull()
            }
            if (allowedCanonicalPrefixes.isEmpty()) return false
            if (allowedCanonicalPrefixes.none { prefix -> targetPath.startsWith(prefix) }) {
                return false
            }
            // Reject if target itself already exists as a directory or symlink outside allowedDirs
            if (target.exists() && target.isDirectory) return false
            return true
        }

        internal fun computeBatchProgress(
            slotSteps: List<Int>,
            slotIndex: Int,
            currentSlotStep: Int,
            reportedSlotTotal: Int,
        ): Pair<Int, Int> {
            val effectiveSlotTotal = reportedSlotTotal.coerceAtLeast(1)
            if (slotSteps.isEmpty() || slotIndex !in slotSteps.indices) {
                return currentSlotStep.coerceIn(0, effectiveSlotTotal) to effectiveSlotTotal
            }
            var completedBefore = 0
            var grandTotal = 0
            for (i in slotSteps.indices) {
                val stepsForSlot = if (i == slotIndex) effectiveSlotTotal else slotSteps[i].coerceAtLeast(1)
                if (i < slotIndex) completedBefore += stepsForSlot
                grandTotal += stepsForSlot
            }
            val safeGrandTotal = grandTotal.coerceAtLeast(1)
            val safeStep = (completedBefore + currentSlotStep.coerceIn(0, effectiveSlotTotal))
                .coerceIn(0, safeGrandTotal)
            return safeStep to safeGrandTotal
        }

        internal fun cleanupAllSlotFiles(
            candidateFiles: Collection<File>,
            writtenFiles: Collection<File>,
        ) {
            val all = LinkedHashSet<File>(candidateFiles.size + writtenFiles.size)
            all.addAll(candidateFiles)
            all.addAll(writtenFiles)
            cleanupWrittenSlotFiles(all)
        }

        internal fun cleanupWrittenSlotFiles(files: Collection<File>) {
            for (f in files) {
                runCatching { if (f.exists()) f.delete() }
            }
        }
    }
}
