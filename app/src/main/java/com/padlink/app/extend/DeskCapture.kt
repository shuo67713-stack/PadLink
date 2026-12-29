package com.padlink.app.extend

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.padlink.app.protocol.HostEdgeGate
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.ui.EdgeTriggerOverlay
import java.io.Closeable

/**
 * Invisible, zero-blue-line 3-tier pointer & keyboard capture engine for the extended desktop.
 * - Tier 1: persistent 3dp transparent slim edge overlay (touch passes straight through host app).
 * - Tier 2: in-place upgrade to transparent fullscreen overlay if a ROM declines slim capture.
 * - Tier 3: transparent zero-animation [DeskCaptureActivity] fallback.
 */
internal class DeskCapture(
    private val ctx: Context,
    private val input: DisplayInput,
    initialLeft: Boolean,
    private val hideCursor: () -> Unit,
    private val status: (String) -> Unit,
    private val onHotkey: (Int) -> Unit = {}
) : Closeable {

    private enum class CaptureTier {
        SLIM_EDGE,
        FULLSCREEN_OVERLAY,
        ACTIVITY
    }

    companion object {
        private const val EDGE_DWELL_MS = 4L
        private const val RETURN_COOLDOWN_MS = 180L
        private const val CAPTURE_RETRY_MS = 20L
        private const val SLIM_PROBE_TIMEOUT_MS = 180L
        private const val FULLSCREEN_PROBE_TIMEOUT_MS = 220L
        private const val CONFIRMED_TIMEOUT_MS = 1200L
        private const val SLIM_STRIP_WIDTH_DP = 3f

        @Volatile
        internal var activeForActivity: DeskCapture? = null
            private set
    }

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val gate = HostEdgeGate(RETURN_COOLDOWN_MS)

    @Volatile private var left = initialLeft
    private var side: Byte = if (initialLeft) PadLinkProtocol.EDGE_LEFT else PadLinkProtocol.EDGE_RIGHT
    private var rootView: CaptureRootView? = null
    private var attached = false
    private var active = false
    private var everFocused = false
    private var everCaptured = false
    private var closed = false
    private var enteredByEdge = false
    private var entryY = 0.5f

    private var currentTier = CaptureTier.SLIM_EDGE
    private var slimSupportedConfirmed = false
    private var slimRejected = false
    private var fullscreenSupportedConfirmed = false
    private var overlayCaptureSupported = true
    internal var onActivityExitRequested: (() -> Unit)? = null
    internal val isCapturing: Boolean get() = active

    private val enterRunnable = Runnable { capture(entryY, fromEdge = true) }

    private val strip = EdgeTriggerOverlay(
        context = ctx,
        stripWidthDp = EdgeTriggerOverlay.DEFAULT_HOST_STRIP_WIDTH_DP,
        cornerDeadzoneDp = EdgeTriggerOverlay.DEFAULT_HOST_CORNER_DEADZONE_DP
    ) { inside, ratio ->
        if (!closed && !active) {
            if (!inside) {
                handler.removeCallbacks(enterRunnable)
            } else {
                entryY = ratio
            }
            if (gate.onEdgeHover(inside, SystemClock.uptimeMillis())) {
                handler.postDelayed(enterRunnable, EDGE_DWELL_MS)
            }
        }
    }

    private val captureRetryRunnable = object : Runnable {
        override fun run() {
            val v = rootView ?: return
            if (active && currentTier != CaptureTier.ACTIVITY && !everCaptured && v.hasWindowFocus()) {
                v.requestFocus()
                v.requestPointerCapture()
                handler.postDelayed(this, CAPTURE_RETRY_MS)
            }
        }
    }

    private val captureTimeoutRunnable = Runnable {
        if (!active || everCaptured || currentTier == CaptureTier.ACTIVITY) return@Runnable
        if (currentTier == CaptureTier.SLIM_EDGE && !slimSupportedConfirmed) {
            slimRejected = true
            upgradeToFullscreenOverlayInPlace()
            return@Runnable
        }
        if (!fullscreenSupportedConfirmed && !slimSupportedConfirmed) {
            overlayCaptureSupported = false
            deactivateOverlaySilently()
            launchActivityFallback()
        } else {
            exit()
        }
    }

    private inner class CaptureRootView(context: Context) : FrameLayout(context) {
        override fun onCheckIsTextEditor(): Boolean = false

        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            if (handleKeyEvent(event)) return true
            return super.dispatchKeyEventPreIme(event)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (handleKeyEvent(event)) return true
            return super.dispatchKeyEvent(event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!active || currentTier == CaptureTier.ACTIVITY) return
            if (hasWindowFocus) {
                everFocused = true
                requestFocus()
                requestPointerCapture()
                if (!everCaptured) {
                    handler.removeCallbacks(captureRetryRunnable)
                    handler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
                }
            } else if (everCaptured || everFocused) {
                exit()
            }
        }

        override fun onPointerCaptureChange(hasCapture: Boolean) {
            super.onPointerCaptureChange(hasCapture)
            if (!active || currentTier == CaptureTier.ACTIVITY) return
            if (hasCapture) {
                everCaptured = true
                if (currentTier == CaptureTier.SLIM_EDGE) {
                    slimSupportedConfirmed = true
                } else {
                    fullscreenSupportedConfirmed = true
                }
                handler.removeCallbacks(captureRetryRunnable)
                handler.removeCallbacks(captureTimeoutRunnable)
                input.enter(this@DeskCapture.left, entryY, center = !enteredByEdge)
            } else if (everCaptured) {
                exit()
            }
        }
    }

    fun show() {
        if (closed || active) return
        input.onReturn = { exit() }
        if (Settings.canDrawOverlays(ctx)) {
            strip.show(side)
            if (overlayCaptureSupported) {
                attachOverlay()
            }
        } else {
            status("未开悬浮窗权限：可点击「键鼠进入第二屏」或开启悬浮窗实现无缝边缘划屏")
        }
    }

    fun setLeftEdge(newLeft: Boolean) {
        if (left == newLeft) return
        left = newLeft
        side = if (newLeft) PadLinkProtocol.EDGE_LEFT else PadLinkProtocol.EDGE_RIGHT
        handler.removeCallbacks(enterRunnable)
        gate.cancelDwell()
        if (!closed && !active && Settings.canDrawOverlays(ctx)) {
            strip.show(side)
        }
    }

    fun refreshGeometry() {
        handler.removeCallbacks(enterRunnable)
        gate.cancelDwell()
        if (!closed && !active && Settings.canDrawOverlays(ctx)) {
            strip.refreshGeometry()
        }
    }

    fun capture(ratio: Float = 0.5f, fromEdge: Boolean = false) {
        if (closed || active) return
        handler.removeCallbacks(enterRunnable)
        gate.cancelDwell()
        if (!input.ready) {
            status("扩展输入未就绪，请检查主控 Shizuku 授权")
            return
        }
        entryY = if (ratio.isFinite()) ratio.coerceIn(0f, 1f) else 0.5f
        enteredByEdge = fromEdge
        active = true
        everFocused = false
        everCaptured = false
        input.onReturn = { exit() }
        strip.suspend(notifyExit = false)

        if (overlayCaptureSupported && Settings.canDrawOverlays(ctx) && attachOverlay()) {
            val root = rootView
            if (root != null) {
                currentTier = if (slimRejected) CaptureTier.FULLSCREEN_OVERLAY else CaptureTier.SLIM_EDGE
                root.visibility = View.VISIBLE
                val updated = runCatching {
                    wm.updateViewLayout(root, buildActiveLayoutParams(currentTier))
                    true
                }.getOrDefault(false)
                if (updated) {
                    root.requestFocus()
                    if (root.hasWindowFocus()) {
                        everFocused = true
                        root.requestPointerCapture()
                        handler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
                    }
                    val timeoutMs = when {
                        currentTier == CaptureTier.SLIM_EDGE && slimSupportedConfirmed -> CONFIRMED_TIMEOUT_MS
                        currentTier == CaptureTier.SLIM_EDGE -> SLIM_PROBE_TIMEOUT_MS
                        fullscreenSupportedConfirmed -> CONFIRMED_TIMEOUT_MS
                        else -> FULLSCREEN_PROBE_TIMEOUT_MS
                    }
                    handler.postDelayed(captureTimeoutRunnable, timeoutMs)
                    return
                }
            }
        }
        launchActivityFallback()
    }

    internal fun onActivityCaptured(hasCapture: Boolean) {
        if (!active || currentTier != CaptureTier.ACTIVITY) return
        if (hasCapture) {
            everCaptured = true
            input.enter(left, entryY, center = !enteredByEdge)
        } else if (everCaptured) {
            exit()
        }
    }

    internal fun handlePointerEvent(event: MotionEvent): Boolean {
        if (!active) return false
        return input.pointer(event)
    }

    internal fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!active) return false
        if (InputDeviceFilter.isLocalSystemPassthroughKey(event.keyCode)) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed && event.isAltPressed) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_SPACE -> {
                    exit()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.repeatCount == 0) onHotkey(EvdevHotkeyEngine.HOTKEY_FLING_RIGHT)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.repeatCount == 0) onHotkey(EvdevHotkeyEngine.HOTKEY_FLING_LEFT)
                    return true
                }
                KeyEvent.KEYCODE_M -> {
                    if (event.repeatCount == 0) onHotkey(EvdevHotkeyEngine.HOTKEY_FLING_TOGGLE)
                    return true
                }
            }
        }
        return input.key(event)
    }

    internal fun handleOutsideOrTouchExit(event: MotionEvent): Boolean {
        if (!active) return false
        val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        return when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                if (everCaptured || InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                    exit()
                }
                true
            }
            MotionEvent.ACTION_DOWN -> {
                if (InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                    exit()
                }
                true
            }
            else -> true
        }
    }

    internal fun onActivityPausedOrDestroyed() {
        if (active && currentTier == CaptureTier.ACTIVITY) {
            exit()
        }
    }

    private fun attachOverlay(): Boolean {
        if (attached && rootView != null) return true
        if (!Settings.canDrawOverlays(ctx)) return false

        val root = CaptureRootView(ctx).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            visibility = View.GONE
            setOnTouchListener { view, event ->
                if (!active) return@setOnTouchListener false
                val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                    !InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)
                ) {
                    view.requestFocus()
                    view.requestPointerCapture()
                    true
                } else {
                    handleOutsideOrTouchExit(event)
                }
            }
            setOnCapturedPointerListener { _, event -> handlePointerEvent(event) }
        }

        val added = runCatching {
            wm.addView(root, buildIdleLayoutParams())
            true
        }.getOrDefault(false)
        if (!added) return false

        rootView = root
        attached = true
        return true
    }

    private fun upgradeToFullscreenOverlayInPlace() {
        val root = rootView ?: run {
            overlayCaptureSupported = false
            deactivateOverlaySilently()
            launchActivityFallback()
            return
        }
        currentTier = CaptureTier.FULLSCREEN_OVERLAY
        everFocused = false
        everCaptured = false
        val updated = runCatching {
            wm.updateViewLayout(root, buildActiveLayoutParams(currentTier))
            true
        }.getOrDefault(false)
        if (!updated) {
            overlayCaptureSupported = false
            deactivateOverlaySilently()
            launchActivityFallback()
            return
        }
        root.requestFocus()
        if (root.hasWindowFocus()) {
            everFocused = true
            root.requestPointerCapture()
            handler.removeCallbacks(captureRetryRunnable)
            handler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
        }
        handler.removeCallbacks(captureTimeoutRunnable)
        handler.postDelayed(captureTimeoutRunnable, FULLSCREEN_PROBE_TIMEOUT_MS)
    }

    private fun deactivateOverlaySilently() {
        handler.removeCallbacks(captureRetryRunnable)
        handler.removeCallbacks(captureTimeoutRunnable)
        val root = rootView ?: return
        runCatching {
            if (root.hasPointerCapture()) root.releasePointerCapture()
        }
        root.clearFocus()
        root.visibility = View.GONE
        runCatching { wm.updateViewLayout(root, buildIdleLayoutParams()) }
    }

    private fun launchActivityFallback() {
        if (closed) {
            active = false
            return
        }
        currentTier = CaptureTier.ACTIVITY
        everFocused = false
        everCaptured = false
        activeForActivity = this
        val launch = Intent(ctx, DeskCaptureActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }
        runCatching { ctx.startActivity(launch) }.onFailure {
            activeForActivity = null
            active = false
            status("无法启动捕获窗口，请检查系统权限")
            if (!closed) show()
        }
    }

    internal fun exit() {
        if (!active) return
        active = false
        everFocused = false
        everCaptured = false
        handler.removeCallbacks(captureRetryRunnable)
        handler.removeCallbacks(captureTimeoutRunnable)
        handler.removeCallbacks(enterRunnable)

        input.release()
        hideCursor()

        if (activeForActivity === this) {
            activeForActivity = null
            onActivityExitRequested?.invoke()
            onActivityExitRequested = null
        }

        val root = rootView
        if (root != null) {
            runCatching {
                if (root.hasPointerCapture()) root.releasePointerCapture()
            }
            root.clearFocus()
            root.visibility = View.GONE
            runCatching { wm.updateViewLayout(root, buildIdleLayoutParams()) }
        }

        gate.onCaptureExited(SystemClock.uptimeMillis(), enteredByEdge = enteredByEdge)
        if (!closed) show()
    }

    override fun close() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        exit()
        strip.hide(notifyExit = false)
        val root = rootView
        rootView = null
        attached = false
        if (root != null) {
            runCatching {
                if (root.hasPointerCapture()) root.releasePointerCapture()
            }
            runCatching { wm.removeViewImmediate(root) }
        }
        input.onReturn = null
    }

    private fun overlayWindowType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun buildIdleLayoutParams(): WindowManager.LayoutParams = WindowManager.LayoutParams(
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

    private fun buildActiveLayoutParams(tier: CaptureTier): WindowManager.LayoutParams {
        val density = ctx.resources.displayMetrics.density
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
        return WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (isSlim && !left) Gravity.RIGHT else Gravity.LEFT
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
}
