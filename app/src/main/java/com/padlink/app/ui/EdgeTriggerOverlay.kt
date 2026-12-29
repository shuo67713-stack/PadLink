package com.padlink.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.PadLinkProtocol

data class EdgeStripBounds(
    val topY: Int,
    val height: Int
)

/**
 * Thin completely transparent edge strip using TYPE_APPLICATION_OVERLAY.
 * - Excludes top & bottom corner deadzones so corner buttons/gestures are never intercepted
 *   and never trigger accidental edge crossing.
 * - Blocks triggering while any mouse button is held (drag protection).
 * - Reports normalized vertical crossing position (yRatio in 0..1) for smooth cursor entry alignment.
 */
class EdgeTriggerOverlay(
    private val context: Context,
    private val stripWidthDp: Float = DEFAULT_HOST_STRIP_WIDTH_DP,
    private val cornerDeadzoneDp: Float = DEFAULT_HOST_CORNER_DEADZONE_DP,
    private val onHoverStateChanged: (inEdge: Boolean, yRatio: Float) -> Unit
) {
    companion object {
        const val DEFAULT_HOST_STRIP_WIDTH_DP = 3f
        const val DEFAULT_RECEIVER_RETURN_STRIP_WIDTH_DP = 5f
        const val DEFAULT_HOST_CORNER_DEADZONE_DP = 24f
        const val DEFAULT_RECEIVER_CORNER_DEADZONE_DP = 12f

        fun computeStripWidthPx(stripWidthDp: Float, density: Float): Int {
            val safeDp = stripWidthDp.coerceIn(2f, 16f)
            val safeDensity = density.coerceAtLeast(1f)
            return maxOf(6, (safeDp * safeDensity).toInt())
        }

        /**
         * Pure geometry helper: excludes top & bottom corners (clamped to <= 20% height each)
         * so corner UI elements (close buttons, quick settings, navigation corners) stay untouched.
         */
        fun computeStripBounds(screenHeightPx: Int, desiredDeadzonePx: Int): EdgeStripBounds {
            val h = screenHeightPx.coerceAtLeast(1)
            val maxDeadzone = (h * 0.20f).toInt()
            val dead = desiredDeadzonePx.coerceIn(0, maxDeadzone)
            val stripHeight = (h - 2 * dead).coerceAtLeast(1)
            return EdgeStripBounds(topY = dead, height = stripHeight)
        }

        /**
         * Pure helper converting local strip Y into normalized [0f, 1f] screen height ratio.
         */
        fun computeYRatio(localY: Float, stripTopY: Int, screenHeightPx: Int): Float {
            val h = screenHeightPx.coerceAtLeast(1).toFloat()
            val screenY = stripTopY + localY
            return (screenY / h).coerceIn(0f, 1f)
        }

        /**
         * Resilient 3-tier screen size lookup safe from non-visual Service contexts across OEMs.
         */
        @Suppress("DEPRECATION")
        fun getScreenSize(context: Context): Pair<Int, Int> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = runCatching {
                    val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                    wm?.maximumWindowMetrics?.bounds
                }.getOrNull()
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            }

            val realSize = runCatching {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                if (display != null) {
                    val pt = Point()
                    display.getRealSize(pt)
                    if (pt.x > 0 && pt.y > 0) pt.x to pt.y else null
                } else {
                    null
                }
            }.getOrNull()
            if (realSize != null) return realSize

            val metrics = context.resources.displayMetrics
            return metrics.widthPixels.coerceAtLeast(320) to metrics.heightPixels.coerceAtLeast(240)
        }
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var stripView: View? = null
    private var currentEdge: Byte = PadLinkProtocol.EDGE_RIGHT
    private var currentBounds = EdgeStripBounds(0, 1)
    private var currentScreenHeight = 1
    private var suspended = false

    fun isAttached(): Boolean = stripView != null && !suspended

    fun show(edge: Byte): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        val existing = stripView
        if (existing != null && currentEdge == edge) {
            suspended = false
            existing.visibility = View.VISIBLE
            refreshGeometry()
            return true
        }
        if (existing != null) {
            // Edge switched while attached: update in place silently without addView/removeView churn
            currentEdge = edge
            suspended = false
            existing.visibility = View.VISIBLE
            refreshGeometry()
            return true
        }
        hide(notifyExit = false)

        currentEdge = edge
        suspended = false
        val params = buildLayoutParams(edge)

        val view = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnHoverListener { _, event ->
                if (suspended) return@setOnHoverListener false
                val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                if (!InputDeviceFilter.isAllowedMouseEvent(event.source, tool)) {
                    return@setOnHoverListener false
                }
                // Host-side drag protection: holding any mouse button never crosses edges
                if (event.buttonState != 0) {
                    onHoverStateChanged(false, 0.5f)
                    return@setOnHoverListener false
                }
                when (event.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER,
                    MotionEvent.ACTION_HOVER_MOVE -> {
                        val yRatio = computeYRatio(event.y, currentBounds.topY, currentScreenHeight)
                        onHoverStateChanged(true, yRatio)
                        true
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        onHoverStateChanged(false, 0.5f)
                        true
                    }
                    else -> false
                }
            }
        }

        return runCatching {
            windowManager.addView(view, params)
            stripView = view
            true
        }.getOrDefault(false)
    }

    fun refreshGeometry() {
        val v = stripView ?: return
        val params = if (suspended) buildSuspendedLayoutParams() else buildLayoutParams(currentEdge)
        runCatching { windowManager.updateViewLayout(v, params) }
    }

    /**
     * Suspends hover detection in <1ms without destroying the underlying WindowManager surface,
     * eliminating SurfaceFlinger/InputChannel addView/removeView churn on rapid edge crossings.
     */
    fun suspend(notifyExit: Boolean = true) {
        val v = stripView ?: return
        if (suspended) return
        suspended = true
        v.visibility = View.GONE
        runCatching { windowManager.updateViewLayout(v, buildSuspendedLayoutParams()) }
        if (notifyExit) {
            onHoverStateChanged(false, 0.5f)
        }
    }

    fun hide(notifyExit: Boolean = true) {
        val v = stripView ?: return
        stripView = null
        suspended = false
        runCatching { windowManager.removeViewImmediate(v) }
        if (notifyExit) {
            onHoverStateChanged(false, 0.5f)
        }
    }

    private fun buildSuspendedLayoutParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            0,
            0,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
        }
    }

    private fun buildLayoutParams(edge: Byte): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        val widthPx = computeStripWidthPx(stripWidthDp, density)
        val deadzonePx = (cornerDeadzoneDp.coerceAtLeast(0f) * density).toInt()
        val (_, screenH) = getScreenSize(context)
        currentScreenHeight = screenH
        currentBounds = computeStripBounds(screenH, deadzonePx)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        return WindowManager.LayoutParams(
            widthPx,
            currentBounds.height,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (edge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
            y = currentBounds.topY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
}
