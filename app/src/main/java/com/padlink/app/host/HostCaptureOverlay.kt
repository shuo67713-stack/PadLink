package com.padlink.app.host

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.PadLinkProtocol

/**
 * Zero-Activity persistent TYPE_APPLICATION_OVERLAY pointer & keyboard capture engine.
 *
 * Unlike launching a transparent Activity (which triggers onPause/onResume on the user's active
 * host app, pauses videos/games, disrupts split-screen/IME, and incurs ~150-350ms task launch
 * hitch on every crossing), this overlay stays mounted in WindowManager in an invisible 0x0
 * non-focusable/non-touchable idle state and flips to focusable capture via a single
 * updateViewLayout() call (~5-15ms, zero Activity lifecycle disruption).
 *
 * Self-verifying safety: if a ROM/device does not grant pointer capture to an overlay window
 * within [FIRST_PROBE_TIMEOUT_MS] on first activation, it cleanly deactivates and invokes
 * [onFallbackToActivity] so [HostSessionService] transparently falls back to [HostControlActivity].
 */
class HostCaptureOverlay(
    private val context: Context,
    private val onCaptureExited: () -> Unit,
    private val onFallbackToActivity: () -> Unit
) {
    companion object {
        private const val CAPTURE_RETRY_MS = 80L
        private const val FIRST_PROBE_TIMEOUT_MS = 380L
        private const val CONFIRMED_TIMEOUT_MS = 1200L
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: CaptureOverlayRootView? = null
    private var edgeGlow: View? = null
    private var pillHint: TextView? = null
    private var attached = false
    private var active = false
    private var everFocused = false
    private var everCaptured = false
    private var hostClipSynced = false
    private var confirmedSupported = false

    private val inputForwarder = HostInputForwarder(
        context = context,
        isActive = { active },
        onExitRequested = { deactivate(fromRemoteReturn = false) },
        onFeedbackMessage = { msg -> flashPillMessage(msg) }
    )

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = Unit
        override fun onInputDeviceChanged(deviceId: Int) = Unit
        override fun onInputDeviceRemoved(deviceId: Int) {
            if (active && HostSessionService.isConnected) {
                inputForwarder.sendReleaseAll()
            }
        }
    }

    private val captureRetryRunnable = Runnable {
        val v = rootView ?: return@Runnable
        if (active && !everCaptured && v.hasWindowFocus()) {
            v.requestFocus()
            v.requestPointerCapture()
        }
    }

    private val captureTimeoutRunnable = Runnable {
        if (!active || everCaptured) return@Runnable
        if (!confirmedSupported) {
            // First-time probe failed on this ROM: hand off seamlessly to Activity fallback
            deactivateSilentlyForFallback()
            onFallbackToActivity()
        } else {
            deactivate(fromRemoteReturn = false)
        }
    }

    private val pillHideRunnable = Runnable {
        val pill = pillHint ?: return@Runnable
        if (active) {
            pill.animate()
                .alpha(0f)
                .setDuration(280L)
                .withEndAction {
                    if (pillHint === pill) {
                        pill.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private val edgeGlowDimRunnable = Runnable {
        val glow = edgeGlow ?: return@Runnable
        if (active) {
            glow.animate().alpha(0.22f).setDuration(450L).start()
        }
    }

    private inner class CaptureOverlayRootView(ctx: Context) : FrameLayout(ctx) {
        override fun onCheckIsTextEditor(): Boolean = false

        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            if (inputForwarder.handleHardwareKeyEvent(event)) return true
            return super.dispatchKeyEventPreIme(event)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (inputForwarder.handleHardwareKeyEvent(event)) return true
            return super.dispatchKeyEvent(event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!active) return
            if (hasWindowFocus) {
                everFocused = true
                // Acquire pointer capture FIRST so clipboard IPC never stalls switching
                requestFocus()
                requestPointerCapture()
                if (!hostClipSynced) {
                    hostClipSynced = true
                    mainHandler.post {
                        if (active) {
                            HostSessionService.sendLocalClipboard(context, force = false)
                            HostSessionService.flushPendingRemoteClipboard(context)
                        }
                    }
                }
                if (!everCaptured) {
                    mainHandler.removeCallbacks(captureRetryRunnable)
                    mainHandler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
                }
            } else if (everCaptured || everFocused) {
                deactivate(fromRemoteReturn = false)
            }
        }

        override fun onPointerCaptureChanged(hasCapture: Boolean) {
            super.onPointerCaptureChanged(hasCapture)
            if (!active) return
            if (hasCapture) {
                everCaptured = true
                confirmedSupported = true
                mainHandler.removeCallbacks(captureRetryRunnable)
                mainHandler.removeCallbacks(captureTimeoutRunnable)
            } else if (everCaptured) {
                deactivate(fromRemoteReturn = false)
            }
        }
    }

    fun isActive(): Boolean = active

    fun attach(): Boolean {
        if (attached && rootView != null) return true
        if (!Settings.canDrawOverlays(context)) return false

        val density = context.resources.displayMetrics.density
        val root = CaptureOverlayRootView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            visibility = View.GONE
        }

        val glow = View(context).apply {
            setBackgroundColor(Color.parseColor("#AA4D9EFF"))
            alpha = 0.85f
            layoutParams = FrameLayout.LayoutParams(
                maxOf(4, (2f * density).toInt()),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.RIGHT
            )
        }
        root.addView(glow)

        val pillBg = GradientDrawable().apply {
            setColor(Color.parseColor("#B8141820"))
            cornerRadius = 18f * density
        }
        val pill = TextView(context).apply {
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            background = pillBg
            val padH = (14f * density).toInt()
            val padV = (6f * density).toInt()
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = (14f * density).toInt()
            }
            visibility = View.GONE
        }
        root.addView(pill)

        root.setOnTouchListener { _, event ->
            if (!active) return@setOnTouchListener false
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                if (InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                    deactivate(fromRemoteReturn = false)
                    return@setOnTouchListener true
                }
                root.requestFocus()
                root.requestPointerCapture()
            }
            true
        }

        root.setOnCapturedPointerListener { _, event ->
            inputForwarder.handleCapturedPointer(event)
            true
        }

        val added = runCatching {
            windowManager.addView(root, buildIdleLayoutParams())
            true
        }.getOrDefault(false)

        if (!added) return false

        rootView = root
        edgeGlow = glow
        pillHint = pill
        attached = true
        runCatching { inputManager?.registerInputDeviceListener(inputDeviceListener, mainHandler) }
        return true
    }

    fun activate(targetName: String, crossingEdge: Byte): Boolean {
        if (!attach()) return false
        val root = rootView ?: return false

        mainHandler.removeCallbacksAndMessages(null)
        active = true
        everFocused = false
        everCaptured = false
        hostClipSynced = false
        inputForwarder.resetLocalState()
        inputForwarder.syncPreferences()

        updateEdgeGlow(crossingEdge)
        if (!HostSessionService.hasShownCaptureHint) {
            HostSessionService.hasShownCaptureHint = true
            flashPillMessage(
                "直控 $targetName · 往回划 / 点屏 / Ctrl+Alt+Q 切回（无打断模式）",
                durationMs = 2000L
            )
        } else {
            pillHint?.visibility = View.GONE
        }

        root.visibility = View.VISIBLE
        val updated = runCatching {
            windowManager.updateViewLayout(root, buildActiveLayoutParams())
            true
        }.getOrDefault(false)

        if (!updated) {
            active = false
            root.visibility = View.GONE
            return false
        }

        root.requestFocus()
        if (root.hasWindowFocus()) {
            everFocused = true
            root.requestPointerCapture()
            if (!hostClipSynced) {
                hostClipSynced = true
                mainHandler.post {
                    if (active) {
                        HostSessionService.sendLocalClipboard(context, force = false)
                        HostSessionService.flushPendingRemoteClipboard(context)
                    }
                }
            }
            mainHandler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
        }

        val timeoutMs = if (confirmedSupported) CONFIRMED_TIMEOUT_MS else FIRST_PROBE_TIMEOUT_MS
        mainHandler.postDelayed(captureTimeoutRunnable, timeoutMs)
        return true
    }

    fun deactivate(fromRemoteReturn: Boolean = false) {
        if (!active) return
        active = false
        everFocused = false
        everCaptured = false
        mainHandler.removeCallbacksAndMessages(null)

        if (fromRemoteReturn) {
            inputForwarder.resetLocalState()
        } else {
            inputForwarder.sendReleaseAll()
        }

        val root = rootView
        if (root != null) {
            runCatching {
                if (root.hasPointerCapture()) {
                    root.releasePointerCapture()
                }
            }
            root.clearFocus()
            edgeGlow?.animate()?.cancel()
            pillHint?.animate()?.cancel()
            pillHint?.visibility = View.GONE
            root.visibility = View.GONE
            runCatching { windowManager.updateViewLayout(root, buildIdleLayoutParams()) }
        }

        onCaptureExited()
    }

    private fun deactivateSilentlyForFallback() {
        active = false
        everFocused = false
        everCaptured = false
        mainHandler.removeCallbacksAndMessages(null)
        inputForwarder.resetLocalState()
        val root = rootView
        if (root != null) {
            runCatching {
                if (root.hasPointerCapture()) {
                    root.releasePointerCapture()
                }
            }
            root.clearFocus()
            root.visibility = View.GONE
            runCatching { windowManager.updateViewLayout(root, buildIdleLayoutParams()) }
        }
    }

    fun detach() {
        mainHandler.removeCallbacksAndMessages(null)
        if (active) {
            active = false
            inputForwarder.sendReleaseAll()
        } else {
            inputForwarder.resetLocalState()
        }
        runCatching { inputManager?.unregisterInputDeviceListener(inputDeviceListener) }
        val root = rootView
        rootView = null
        edgeGlow = null
        pillHint = null
        attached = false
        if (root != null) {
            runCatching {
                if (root.hasPointerCapture()) {
                    root.releasePointerCapture()
                }
            }
            runCatching { windowManager.removeViewImmediate(root) }
        }
    }

    private fun updateEdgeGlow(crossingEdge: Byte) {
        val glow = edgeGlow ?: return
        val params = glow.layoutParams as? FrameLayout.LayoutParams
        val desiredGravity = if (crossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
        if (params != null && params.gravity != desiredGravity) {
            params.gravity = desiredGravity
            glow.layoutParams = params
        }
        glow.animate().cancel()
        glow.alpha = 0.85f
        mainHandler.removeCallbacks(edgeGlowDimRunnable)
        mainHandler.postDelayed(edgeGlowDimRunnable, 550L)
    }

    private fun flashPillMessage(msg: String, durationMs: Long = 1200L) {
        val pill = pillHint ?: return
        if (!active) return
        mainHandler.removeCallbacks(pillHideRunnable)
        pill.animate().cancel()
        pill.text = msg
        pill.alpha = 0.94f
        pill.visibility = View.VISIBLE
        mainHandler.postDelayed(pillHideRunnable, durationMs)
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun buildIdleLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            0,
            0,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
    }

    private fun buildActiveLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            // FLAG_ALT_FOCUSABLE_IM without FLAG_NOT_FOCUSABLE tells WMS this focused window
            // does NOT need an IME, so the host app's soft keyboard/layout stays undisturbed.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
}
