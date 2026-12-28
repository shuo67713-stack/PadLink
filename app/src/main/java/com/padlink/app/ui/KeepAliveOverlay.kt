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
    private var layoutParams: WindowManager.LayoutParams? = null
    private var keepScreenOn: Boolean = false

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

        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val flags = if (keepScreenOn) {
            baseFlags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            baseFlags
        }

        val params = WindowManager.LayoutParams(
            1,
            1,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
        }

        return runCatching {
            windowManager.addView(view, params)
            anchorView = view
            layoutParams = params
            true
        }.getOrDefault(false)
    }

    /**
     * Dynamically keeps the receiver screen awake while actively controlled by the host,
     * and releases FLAG_KEEP_SCREEN_ON immediately upon returning so normal sleep resumes.
     */
    fun setKeepScreenOn(enabled: Boolean) {
        if (keepScreenOn == enabled) return
        keepScreenOn = enabled
        val v = anchorView ?: return
        val params = layoutParams ?: return
        params.flags = if (enabled) {
            params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        }
        runCatching { windowManager.updateViewLayout(v, params) }
    }

    fun detach() {
        keepScreenOn = false
        layoutParams = null
        val v = anchorView ?: return
        anchorView = null
        runCatching { windowManager.removeViewImmediate(v) }
    }
}
