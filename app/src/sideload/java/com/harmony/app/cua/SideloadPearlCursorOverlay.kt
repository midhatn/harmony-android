// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Sideload-Only floating `WindowManager` (`TYPE_APPLICATION_OVERLAY`) Pearl Cursor indicator view
 * (`AND-05`) showing live CUA target coordinates `(normX, normY)` + step label and enforcing an
 * instant `MotionEvent.deviceId > 0` user-touch kill switch!
 *
 * Strictly isolated inside `app/src/sideload/` (NEVER compiled into the Google Play AAB!).
 */
class SideloadPearlCursorOverlay(
    private val context: Context,
) {
    private val appContext: Context = context.applicationContext ?: context
    private val windowManager: WindowManager? =
        runCatching { appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
    private val mainHandler: Handler? = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()

    private var rootView: LinearLayout? = null
    private var labelView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    @Volatile
    var isAttached: Boolean = false
        private set

    fun canDrawOverlays(): Boolean =
        runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)

    private fun runOnMainThread(action: () -> Unit) {
        val looper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (looper == null || Looper.myLooper() == looper) {
            action()
        } else {
            mainHandler?.post(action)
        }
    }

    @SuppressLint("RtlHardcoded")
    fun showOrUpdate(
        state: PearlCursorOverlayState,
        screenWidthPx: Int = appContext.resources.displayMetrics.widthPixels,
        screenHeightPx: Int = appContext.resources.displayMetrics.heightPixels,
    ): Boolean {
        if (!state.visible || state.phase == PearlCursorPhase.HIDDEN) {
            hide()
            return false
        }
        val wm = windowManager ?: return false
        if (!canDrawOverlays()) return false

        val looper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (looper != null && Looper.myLooper() != looper) {
            mainHandler?.post {
                showOrUpdateOnMain(wm, state, screenWidthPx, screenHeightPx)
            }
            return true
        }
        return showOrUpdateOnMain(wm, state, screenWidthPx, screenHeightPx)
    }

    @SuppressLint("RtlHardcoded")
    private fun showOrUpdateOnMain(
        wm: WindowManager,
        state: PearlCursorOverlayState,
        screenWidthPx: Int,
        screenHeightPx: Int,
    ): Boolean {
        val (px, py) = computeOverlayPixelPosition(
            normX = state.normX,
            normY = state.normY,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
        )
        val badgeText = formatOverlayPillText(state)

        if (rootView == null) {
            val container = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = dp(12)
                val padV = dp(7)
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.argb(228, 22, 26, 38))
                    setStroke(dp(2), Color.rgb(120, 220, 255))
                }
                setOnTouchListener { _, ev ->
                    // Instant hardware user-touch kill switch (`MotionEvent.deviceId > 0`)!
                    // Also dismiss cleanly on physical tap even when phase == IDLE_READY.
                    if (handleOverlayTouchSignal(ev.deviceId, ev.actionMasked) ||
                        (ev.deviceId > 0 && ev.actionMasked == MotionEvent.ACTION_DOWN)
                    ) {
                        hide()
                        true
                    } else {
                        false
                    }
                }
            }
            val tv = TextView(appContext).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                text = badgeText
            }
            container.addView(tv)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                // Use physical Gravity.LEFT (not START) so display pixel coordinates
                // from computeOverlayPixelPosition are never horizontally mirrored in Arabic RTL.
                gravity = Gravity.TOP or Gravity.LEFT
                x = px
                y = py
            }
            val added = runCatching {
                wm.addView(container, lp)
                true
            }.getOrDefault(false)
            if (!added) return false
            rootView = container
            labelView = tv
            layoutParams = lp
            isAttached = true
            return true
        }

        labelView?.text = badgeText
        layoutParams?.let { lp ->
            lp.x = px
            lp.y = py
            runCatching { wm.updateViewLayout(rootView, lp) }
        }
        return true
    }

    fun hide() {
        runOnMainThread {
            val v = rootView ?: return@runOnMainThread
            rootView = null
            labelView = null
            layoutParams = null
            isAttached = false
            runCatching { windowManager?.removeViewImmediate(v) }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics,
        ).toInt()

    companion object {
        fun computeOverlayPixelPosition(
            normX: Int,
            normY: Int,
            screenWidthPx: Int,
            screenHeightPx: Int,
        ): Pair<Int, Int> {
            val w = screenWidthPx.coerceAtLeast(320)
            val h = screenHeightPx.coerceAtLeast(480)
            val cx = normX.coerceIn(0, 1000)
            val cy = normY.coerceIn(0, 1000)
            val px = ((cx.toLong() * (w - 48).coerceAtLeast(1).toLong()) / 1000L).toInt()
            val py = ((cy.toLong() * (h - 48).coerceAtLeast(1).toLong()) / 1000L).toInt()
            return px to py
        }

        fun formatOverlayPillText(state: PearlCursorOverlayState): String {
            val step = state.statusLabelEn.ifBlank { state.phase.wire }
            return "● Pearl (${state.normX}, ${state.normY}) · $step · Tap to Stop"
        }

        /**
         * Pure JVM-testable overlay touch kill-switch bridge: physical user touches (`deviceId > 0`)
         * trip [SideloadCuaController.onHardwareTouchSignal] immediately when `ACTING`, and dismiss
         * cleanly via [SideloadCuaController.abortActiveSession] on `ACTION_DOWN` even when `IDLE_READY`.
         */
        fun handleOverlayTouchSignal(deviceId: Int, actionMasked: Int): Boolean {
            if (deviceId <= 0) return false
            if (SideloadCuaController.onHardwareTouchSignal(deviceId = deviceId, actionMasked = actionMasked)) {
                return true
            }
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                val cursor = SideloadCuaController.uiState.value.pearlCursor
                if (cursor.visible && cursor.phase != PearlCursorPhase.HIDDEN) {
                    SideloadCuaController.abortActiveSession("overlay_tap_stop")
                    return true
                }
            }
            return false
        }
    }
}
