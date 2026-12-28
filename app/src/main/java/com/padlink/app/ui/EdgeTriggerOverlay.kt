package com.padlink.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.padlink.app.protocol.PadLinkProtocol

/**
 * Thin completely transparent edge strip using TYPE_APPLICATION_OVERLAY.
 * Does not steal focus or block normal interaction; listens only to mouse/trackpad hover
 * when the pointer hits the physical screen boundary.
 */
class EdgeTriggerOverlay(
    private val context: Context,
    private val onHoverStateChanged: (inEdge: Boolean) -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var stripView: View? = null
    private var currentEdge: Byte = PadLinkProtocol.EDGE_RIGHT

    fun isAttached(): Boolean = stripView != null

    fun show(edge: Byte): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        if (stripView != null && currentEdge == edge) return true
        hide()

        currentEdge = edge
        val density = context.resources.displayMetrics.density
        val widthPx = maxOf(10, (6f * density).toInt())

        val view = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnHoverListener { _, event ->
                val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                    return@setOnHoverListener false
                }
                when (event.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER,
                    MotionEvent.ACTION_HOVER_MOVE -> {
                        onHoverStateChanged(true)
                        true
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        onHoverStateChanged(false)
                        true
                    }
                    else -> false
                }
            }
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (edge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
        }

        return runCatching {
            windowManager.addView(view, params)
            stripView = view
            true
        }.getOrDefault(false)
    }

    fun hide() {
        val v = stripView ?: return
        stripView = null
        runCatching { windowManager.removeViewImmediate(v) }
        onHoverStateChanged(false)
    }
}
