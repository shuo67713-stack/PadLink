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
import android.widget.Toast
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.PadLinkProtocol

/**
 * 3-tier zero-Activity persistent TYPE_APPLICATION_OVERLAY pointer & keyboard capture engine:
 *
 * - Tier 1 (Slim Edge Overlay, default): mounts a tiny 3dp x MATCH_PARENT edge strip with
 *   FLAG_NOT_TOUCH_MODAL | FLAG_WATCH_OUTSIDE_TOUCH | FLAG_ALT_FOCUSABLE_IM.
 *   Benefits: ~10KB surface instead of ~24MB fullscreen transparent layer, zero Activity
 *   onPause/onResume, zero SurfaceFlinger fullscreen overdraw, AND touching the host screen
 *   passes straight through to the host app on the VERY FIRST tap while instantly releasing
 *   pointer capture back to the host.
 * - Tier 2 (Fullscreen Transparent Overlay): if a ROM requires a larger window for pointer
 *   capture, seamlessly upgrades in-place to fullscreen overlay (still zero Activity hitch).
 * - Tier 3 (Activity Fallback): if a ROM denies overlay pointer capture altogether, invokes
 *   [onFallbackToActivity] so [HostSessionService] transparently falls back to [HostControlActivity].
 */
class HostCaptureOverlay(
    private val context: Context,
    private val onCaptureExited: () -> Unit,
    private val onFallbackToActivity: () -> Unit
) {
    enum class CaptureTier(val label: String) {
        SLIM_EDGE("极速无遮挡悬浮捕获"),
        FULLSCREEN_OVERLAY("无打断悬浮捕获")
    }

    companion object {
        private const val CAPTURE_RETRY_MS = 65L
        private const val SLIM_PROBE_TIMEOUT_MS = 320L
        private const val FULLSCREEN_PROBE_TIMEOUT_MS = 360L
        private const val CONFIRMED_TIMEOUT_MS = 1200L
        private const val SLIM_STRIP_WIDTH_DP = 3f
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

    private var currentTier: CaptureTier = CaptureTier.SLIM_EDGE
    private var slimSupportedConfirmed = false
    private var slimRejected = false
    private var fullscreenSupportedConfirmed = false
    private var currentCrossingEdge: Byte = PadLinkProtocol.EDGE_RIGHT

    private val inputForwarder = HostInputForwarder(
        context = context,
        isActive = { active },
        onExitRequested = { deactivate(fromRemoteReturn = false) },
        onFeedbackMessage = { msg -> showFeedbackMessage(msg) }
    )

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            inputForwarder.invalidateDeviceCache()
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            inputForwarder.invalidateDeviceCache()
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            inputForwarder.invalidateDeviceCache()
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
        if (currentTier == CaptureTier.SLIM_EDGE && !slimSupportedConfirmed) {
            // Tier 1 slim strip not granted capture on this ROM: upgrade in-place to Tier 2
            slimRejected = true
            upgradeToFullscreenOverlayInPlace()
            return@Runnable
        }
        if (!fullscreenSupportedConfirmed && !slimSupportedConfirmed) {
            // Neither overlay tier obtained capture: hand off seamlessly to Activity fallback
            deactivateSilentlyForFallback()
            onFallbackToActivity()
        } else {
            // Confirmed tier had a transient hitch: cancel this crossing cleanly without permanent downgrade
            deactivate(fromRemoteReturn = false)
        }
    }

    private val pillHideRunnable = Runnable {
        val pill = pillHint ?: return@Runnable
        if (active) {
            pill.animate()
                .alpha(0f)
                .setDuration(260L)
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
            glow.animate().alpha(0.22f).setDuration(420L).start()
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
                if (currentTier == CaptureTier.SLIM_EDGE) {
                    slimSupportedConfirmed = true
                } else {
                    fullscreenSupportedConfirmed = true
                }
                mainHandler.removeCallbacks(captureRetryRunnable)
                mainHandler.removeCallbacks(captureTimeoutRunnable)
            } else if (everCaptured) {
                deactivate(fromRemoteReturn = false)
            }
        }
    }

    fun isActive(): Boolean = active

    fun currentTierLabel(): String = currentTier.label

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
                FrameLayout.LayoutParams.MATCH_PARENT,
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
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    // User tapped host screen outside our slim edge strip: the tap passes directly
                    // to the underlying host app (zero swallowed tap) while we immediately release.
                    val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                    if (everCaptured || InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                        deactivate(fromRemoteReturn = false)
                    }
                    true
                }

                MotionEvent.ACTION_DOWN -> {
                    val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                    if (InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                        deactivate(fromRemoteReturn = false)
                        return@setOnTouchListener true
                    }
                    root.requestFocus()
                    root.requestPointerCapture()
                    true
                }

                else -> true
            }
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
        currentCrossingEdge = crossingEdge
        currentTier = if (slimRejected) CaptureTier.FULLSCREEN_OVERLAY else CaptureTier.SLIM_EDGE
        inputForwarder.resetLocalState()
        inputForwarder.syncPreferences()

        updateEdgeGlow(crossingEdge)
        if (!HostSessionService.hasShownCaptureHint) {
            HostSessionService.hasShownCaptureHint = true
            showFeedbackMessage(
                "直控 $targetName · 往回划 / 点屏直达 / Ctrl+Alt+Q 切回",
                durationMs = 1900L
            )
        } else {
            pillHint?.visibility = View.GONE
        }

        root.visibility = View.VISIBLE
        val updated = runCatching {
            windowManager.updateViewLayout(root, buildActiveLayoutParams(currentTier, crossingEdge))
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

        val timeoutMs = when {
            currentTier == CaptureTier.SLIM_EDGE && slimSupportedConfirmed -> CONFIRMED_TIMEOUT_MS
            currentTier == CaptureTier.SLIM_EDGE -> SLIM_PROBE_TIMEOUT_MS
            fullscreenSupportedConfirmed -> CONFIRMED_TIMEOUT_MS
            else -> FULLSCREEN_PROBE_TIMEOUT_MS
        }
        mainHandler.postDelayed(captureTimeoutRunnable, timeoutMs)
        return true
    }

    private fun upgradeToFullscreenOverlayInPlace() {
        val root = rootView ?: run {
            deactivateSilentlyForFallback()
            onFallbackToActivity()
            return
        }
        currentTier = CaptureTier.FULLSCREEN_OVERLAY
        everFocused = false
        everCaptured = false
        updateEdgeGlow(currentCrossingEdge)
        val updated = runCatching {
            windowManager.updateViewLayout(root, buildActiveLayoutParams(currentTier, currentCrossingEdge))
            true
        }.getOrDefault(false)
        if (!updated) {
            deactivateSilentlyForFallback()
            onFallbackToActivity()
            return
        }
        root.requestFocus()
        if (root.hasWindowFocus()) {
            everFocused = true
            root.requestPointerCapture()
            mainHandler.removeCallbacks(captureRetryRunnable)
            mainHandler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
        }
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        mainHandler.postDelayed(captureTimeoutRunnable, FULLSCREEN_PROBE_TIMEOUT_MS)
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
        val density = context.resources.displayMetrics.density
        val desiredWidth = if (currentTier == CaptureTier.SLIM_EDGE) {
            FrameLayout.LayoutParams.MATCH_PARENT
        } else {
            maxOf(4, (2f * density).toInt())
        }
        val desiredGravity = if (crossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
        val params = glow.layoutParams as? FrameLayout.LayoutParams
        if (params != null && (params.gravity != desiredGravity || params.width != desiredWidth)) {
            params.gravity = desiredGravity
            params.width = desiredWidth
            glow.layoutParams = params
        }
        glow.animate().cancel()
        glow.alpha = 0.85f
        mainHandler.removeCallbacks(edgeGlowDimRunnable)
        mainHandler.postDelayed(edgeGlowDimRunnable, 550L)
    }

    private fun showFeedbackMessage(msg: String, durationMs: Long = 1200L) {
        if (!active) return
        if (currentTier == CaptureTier.SLIM_EDGE) {
            // Slim edge strip is 3dp wide; display lightweight non-focusable Toast without
            // allocating a fullscreen surface.
            runCatching { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
            return
        }
        val pill = pillHint ?: return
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

    private fun buildActiveLayoutParams(tier: CaptureTier, crossingEdge: Byte): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        val isSlim = tier == CaptureTier.SLIM_EDGE
        val width = if (isSlim) {
            maxOf(6, (SLIM_STRIP_WIDTH_DP * density).toInt())
        } else {
            WindowManager.LayoutParams.MATCH_PARENT
        }
        val baseFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val flags = if (isSlim) {
            baseFlags or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        } else {
            baseFlags
        }
        val edgeGravity = if (isSlim) {
            Gravity.TOP or if (crossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
        } else {
            Gravity.TOP or Gravity.LEFT
        }
        return WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = edgeGravity
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
}
