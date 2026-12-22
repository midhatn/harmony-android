// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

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
import androidx.core.app.NotificationCompat
import com.harmony.qwen4.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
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
}

/**
 * Sideload-Only `MediaProjection` + `VirtualDisplay` + `ImageReader` live screen Co-Pilot service
 * (`AND-05`).
 *
 * Strictly isolated inside `app/src/sideload/` and `app/src/sideload/AndroidManifest.xml`
 * (`foregroundServiceType="mediaProjection"` — NEVER compiled into or declared in the Play AAB!).
 */
class SideloadScreenCoPilotService : Service() {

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
                enterMediaProjectionForeground()
                if (resultData == null || !startProjectionCapture(resultCode, resultData, rawW, rawH, dpi)) {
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

    private fun enterMediaProjectionForeground() {
        ensureNotificationChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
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
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_harmony)
            .setContentTitle("Harmony Screen Co-Pilot Active")
            .setContentText("Touch screen anytime for instant hardware kill switch")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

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
                    teardownCapture()
                    stopSelf()
                }
            },
            handler,
        )

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener(
            { r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (!CoPilotFramePolicy.shouldAcceptFrame(lastFrameMs.get(), now)) return@setOnImageAvailableListener
                    lastFrameMs.set(now)
                    val plane = img.planes.firstOrNull() ?: return@setOnImageAvailableListener
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = (rowStride - pixelStride * w).coerceAtLeast(0)
                    val bmpW = w + (if (pixelStride > 0) rowPadding / pixelStride else 0)
                    val rawBmp = Bitmap.createBitmap(bmpW, h, Bitmap.Config.ARGB_8888)
                    try {
                        rawBmp.copyPixelsFromBuffer(plane.buffer)
                        val cropped = if (bmpW != w) Bitmap.createBitmap(rawBmp, 0, 0, w, h) else rawBmp
                        try {
                            val baos = ByteArrayOutputStream()
                            if (cropped.compress(Bitmap.CompressFormat.JPEG, CoPilotFramePolicy.DEFAULT_JPEG_QUALITY, baos)) {
                                publishFrame(
                                    CoPilotCapturedFrame(
                                        sequence = frameSeq.incrementAndGet(),
                                        timestampMs = now,
                                        width = w,
                                        height = h,
                                        jpegBytes = baos.toByteArray(),
                                    ),
                                )
                            }
                        } finally {
                            if (cropped !== rawBmp && !cropped.isRecycled) cropped.recycle()
                        }
                    } finally {
                        if (!rawBmp.isRecycled) rawBmp.recycle()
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

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = vd
        captureThread = thread
        captureHandler = handler
        activeFlag.set(true)
        return true
    }

    private fun teardownCapture() {
        activeFlag.set(false)
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { captureThread?.quitSafely() }
        captureThread = null
        captureHandler = null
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
