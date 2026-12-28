// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.harmony.qwen4.R
import com.harmony.qwen4.service.HarmonyNotificationPrivacy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable JPEG frame snapshot produced by [SideloadScreenCoPilotService] for Harmony's Vision/CUA loop.
 */
data class CoPilotCapturedFrame(
    val sequence: Long,
    val timestampMs: Long,
    val width: Int,
    val height: Int,
    val jpegBytes: ByteArray,
)

/**
 * Pure JVM-testable frame throttling & privacy sizing policy for Sideload Screen Co-Pilot.
 */
object CoPilotFramePolicy {
    const val MAX_CAPTURE_SIDE_PX: Int = 1280
    const val MIN_FRAME_INTERVAL_MS: Long = 500L // max 2 FPS to stay thermal/RAM-friendly
    const val DEFAULT_JPEG_QUALITY: Int = 80

    fun computeBoundedDimensions(
        rawWidth: Int,
        rawHeight: Int,
        maxSide: Int = MAX_CAPTURE_SIDE_PX,
    ): Pair<Int, Int> {
        val w = rawWidth.coerceAtLeast(64)
        val h = rawHeight.coerceAtLeast(64)
        val longest = maxOf(w, h)
        if (longest <= maxSide) return w to h
        val scale = maxSide.toDouble() / longest.toDouble()
        val outW = (w * scale).toInt().coerceIn(64, maxSide) and 0xFFFFFFFE.toInt()
        val outH = (h * scale).toInt().coerceIn(64, maxSide) and 0xFFFFFFFE.toInt()
        return outW.coerceAtLeast(64) to outH.coerceAtLeast(64)
    }

    fun shouldAcceptFrame(lastTimestampMs: Long, nowMs: Long, minIntervalMs: Long = MIN_FRAME_INTERVAL_MS): Boolean =
        lastTimestampMs <= 0L || (nowMs - lastTimestampMs) >= minIntervalMs

    /**
     * Copies an Android `ImageReader` RGBA_8888 plane row-by-row into a tightly packed
     * `width * height * 4` byte array, preventing GPU `rowStride` crashes when `rowPadding` is not
     * a multiple of `pixelStride` or when the final row omits trailing padding bytes.
     */
    fun packRgbaRowsTightly(
        planeBuffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int,
    ): ByteArray? {
        if (width <= 0 || height <= 0 || pixelStride < 4 || rowStride < width * pixelStride) return null
        val rowBytesOut = width.toLong() * 4L
        val totalOutLong = rowBytesOut * height.toLong()
        if (totalOutLong <= 0L || totalOutLong > 64L * 1024L * 1024L) return null
        val src = planeBuffer.duplicate()
        val limit = src.limit()
        val lastRowEnd = (height - 1).toLong() * rowStride.toLong() + (width - 1).toLong() * pixelStride.toLong() + 4L
        if (lastRowEnd > limit.toLong()) return null

        val out = ByteArray(totalOutLong.toInt())
        val rowLen = width * 4
        if (pixelStride == 4) {
            for (y in 0 until height) {
                src.position(y * rowStride)
                src.get(out, y * rowLen, rowLen)
            }
        } else {
            var dst = 0
            for (y in 0 until height) {
                val rowBase = y * rowStride
                for (x in 0 until width) {
                    val p = rowBase + x * pixelStride
                    out[dst++] = src.get(p)
                    out[dst++] = src.get(p + 1)
                    out[dst++] = src.get(p + 2)
                    out[dst++] = src.get(p + 3)
                }
            }
        }
        return out
    }
}

/**
 * Sideload-Only `MediaProjection` + `VirtualDisplay` + `ImageReader` live screen Co-Pilot service
 * (`AND-05`).
 *
 * Strictly isolated inside `app/src/sideload/` and `app/src/sideload/AndroidManifest.xml`
 * (`foregroundServiceType="mediaProjection"` — NEVER compiled into or declared in the Play AAB!).
 */
class SideloadScreenCoPilotService : Service() {

    private val captureLock = Any()
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val lastFrameMs = AtomicLong(0L)
    private val frameSeq = AtomicLong(0L)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_COPILOT -> {
                teardownCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_COPILOT -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val rawW = intent.getIntExtra(EXTRA_WIDTH, 720)
                val rawH = intent.getIntExtra(EXTRA_HEIGHT, 1280)
                val dpi = intent.getIntExtra(EXTRA_DPI, 320).coerceIn(120, 640)
                // Validate MediaProjection consent BEFORE calling startForeground(MEDIA_PROJECTION)
                // so Android 14-16 does not throw SecurityException on missing/invalid consent.
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    teardownCapture()
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!enterMediaProjectionForeground()) {
                    teardownCapture()
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!startProjectionCapture(resultCode, resultData, rawW, rawH, dpi)) {
                    teardownCapture()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        teardownCapture()
        super.onDestroy()
    }

    private fun enterMediaProjectionForeground(): Boolean {
        ensureNotificationChannel()
        val notif = buildNotification()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        }.getOrDefault(false)
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Harmony Screen Co-Pilot (Sideload)",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "User-consented live screen capture for Sideload OS-Wide CUA."
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val publicVersion = HarmonyNotificationPrivacy.buildRedactedCompatPublicVersion(
            context = this,
            channelId = CHANNEL_ID,
            smallIconRes = R.drawable.ic_tile_harmony,
            title = HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN,
            text = HarmonyNotificationPrivacy.PUBLIC_COPILOT_TEXT_EN,
            ongoing = true,
            category = NotificationCompat.CATEGORY_SERVICE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_harmony)
            .setContentTitle("Harmony Screen Co-Pilot Active")
            .setContentText("Touch screen anytime for instant hardware kill switch")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
    }

    private fun startProjectionCapture(
        resultCode: Int,
        resultData: Intent,
        rawW: Int,
        rawH: Int,
        dpi: Int,
    ): Boolean {
        teardownCapture()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return false
        val projection = runCatching { mpm.getMediaProjection(resultCode, resultData) }.getOrNull() ?: return false
        val (w, h) = CoPilotFramePolicy.computeBoundedDimensions(rawW, rawH)
        val thread = HandlerThread("harmony_screen_copilot").apply { start() }
        val handler = Handler(thread.looper)

        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    teardownCapture(fromProjectionCallback = true)
                    Handler(Looper.getMainLooper()).post {
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                        stopSelf()
                    }
                }
            },
            handler,
        )

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener(
            { r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val nowMono = SystemClock.elapsedRealtime()
                    if (!CoPilotFramePolicy.shouldAcceptFrame(lastFrameMs.get(), nowMono)) return@setOnImageAvailableListener
                    lastFrameMs.set(nowMono)
                    val frameW = img.width
                    val frameH = img.height
                    if (frameW <= 0 || frameH <= 0) return@setOnImageAvailableListener
                    val plane = img.planes.firstOrNull() ?: return@setOnImageAvailableListener
                    val packed = CoPilotFramePolicy.packRgbaRowsTightly(
                        planeBuffer = plane.buffer,
                        width = frameW,
                        height = frameH,
                        pixelStride = plane.pixelStride,
                        rowStride = plane.rowStride,
                    ) ?: return@setOnImageAvailableListener
                    val bmp = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
                    try {
                        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
                        val baos = ByteArrayOutputStream()
                        if (bmp.compress(Bitmap.CompressFormat.JPEG, CoPilotFramePolicy.DEFAULT_JPEG_QUALITY, baos)) {
                            publishFrame(
                                CoPilotCapturedFrame(
                                    sequence = frameSeq.incrementAndGet(),
                                    timestampMs = System.currentTimeMillis(),
                                    width = frameW,
                                    height = frameH,
                                    jpegBytes = baos.toByteArray(),
                                ),
                            )
                        }
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                } finally {
                    runCatching { img.close() }
                }
            },
            handler,
        )

        val vd = runCatching {
            projection.createVirtualDisplay(
                "harmony_copilot_capture",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
        }.getOrNull() ?: run {
            runCatching { reader.close() }
            runCatching { projection.stop() }
            runCatching { thread.quitSafely() }
            return false
        }

        synchronized(captureLock) {
            mediaProjection = projection
            imageReader = reader
            virtualDisplay = vd
            captureThread = thread
            captureHandler = handler
            lastFrameMs.set(0L)
            activeFlag.set(true)
        }
        return true
    }

    private fun teardownCapture(fromProjectionCallback: Boolean = false) {
        val vd: VirtualDisplay?
        val reader: ImageReader?
        val projection: MediaProjection?
        val thread: HandlerThread?
        synchronized(captureLock) {
            activeFlag.set(false)
            vd = virtualDisplay
            virtualDisplay = null
            reader = imageReader
            imageReader = null
            projection = mediaProjection
            mediaProjection = null
            thread = captureThread
            captureThread = null
            captureHandler = null
            lastFrameMs.set(0L)
        }
        runCatching { vd?.release() }
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { reader?.close() }
        if (!fromProjectionCallback) {
            runCatching { projection?.stop() }
        }
        runCatching { thread?.quitSafely() }
        _latestFrame.value = null
    }

    companion object {
        const val CHANNEL_ID: String = "harmony_sideload_copilot"
        const val NOTIF_ID: Int = 4812
        const val ACTION_START_COPILOT: String = "com.harmony.app.cua.ACTION_START_COPILOT"
        const val ACTION_STOP_COPILOT: String = "com.harmony.app.cua.ACTION_STOP_COPILOT"
        const val EXTRA_RESULT_CODE: String = "extra_mp_result_code"
        const val EXTRA_RESULT_DATA: String = "extra_mp_result_data"
        const val EXTRA_WIDTH: String = "extra_mp_width"
        const val EXTRA_HEIGHT: String = "extra_mp_height"
        const val EXTRA_DPI: String = "extra_mp_dpi"

        private val activeFlag = AtomicBoolean(false)
        private val _latestFrame = MutableStateFlow<CoPilotCapturedFrame?>(null)
        val latestFrame: StateFlow<CoPilotCapturedFrame?> = _latestFrame.asStateFlow()

        val isCapturing: Boolean get() = activeFlag.get()

        internal fun publishFrame(frame: CoPilotCapturedFrame) {
            _latestFrame.value = frame
        }

        internal fun clearLatestFrame() {
            activeFlag.set(false)
            _latestFrame.value = null
        }

        fun buildStopIntent(context: Context): Intent =
            Intent(context, SideloadScreenCoPilotService::class.java).apply {
                action = ACTION_STOP_COPILOT
            }
    }
}
