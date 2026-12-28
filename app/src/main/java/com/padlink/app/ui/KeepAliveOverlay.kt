package com.padlink.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Invisible 1x1 non-touchable TYPE_APPLICATION_OVERLAY window for ReceiverService.
 * Elevates process priority to PERCEPTIBLE_APP_ADJ (hasOverlayUi) so aggressive ROM
 * tombstoning/cached-app freezers (e.g., ColorOS) do not freeze the background receiver link.
 * Gracefully no-ops if overlay permission is not granted.
 */
class KeepAliveOverlay(private val context: Context) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var anchorView: View? = null

    fun attach(): Boolean {
        if (anchorView != null) return true
        if (!Settings.canDrawOverlays(context)) return false

        val view = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            1,
            1,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
        }

        return runCatching {
            windowManager.addView(view, params)
            anchorView = view
            true
        }.getOrDefault(false)
    }

    fun detach() {
        val v = anchorView ?: return
        anchorView = null
        runCatching { windowManager.removeViewImmediate(v) }
    }
}
