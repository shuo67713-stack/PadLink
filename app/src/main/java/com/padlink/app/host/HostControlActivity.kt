package com.padlink.app.host

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.padlink.app.protocol.HidKeyboardState
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.MousePacket
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.protocol.PointerMotionProcessor

/**
 * 100% transparent, zero-animation pointer-capture Activity (zero screen sharing).
 * Underlying apps on the host tablet remain completely visible (like Apple Universal Control).
 * - Intercepts physical keyboard via root view dispatchKeyEventPreIme so host IME cannot eat keys.
 * - Accepts standard & multi-mode Bluetooth mice/touchpads via InputDeviceFilter.
 * - Watches InputManager for hardware unplug/disconnect to prevent stuck keys or dragged buttons.
 * - Returns instantly to host on:
 *     1) Swiping back across receiver's return edge (MSG_RETURN_HOST)
 *     2) Ctrl + Alt + Q or Ctrl + Alt + Space
 *     3) Tapping the host touchscreen with a finger or stylus
 * - Ctrl + Alt + V pushes host clipboard directly to the remote tablet without leaving control mode.
 */
class HostControlActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_HOST_NAME = "host_name"
        const val EXTRA_CROSSING_EDGE = "crossing_edge"
        private const val CAPTURE_RETRY_MS = 160L
        private const val CAPTURE_ACQUIRE_TIMEOUT_MS = 1800L
    }

    private lateinit var capturePad: CaptureRootView
    private lateinit var edgeGlow: View
    private lateinit var pillHint: TextView

    private var inputManager: InputManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val keyboardState = HidKeyboardState()
    private val pointerProcessor = PointerMotionProcessor()
    private var exiting = false
    private var everFocused = false
    private var everCaptured = false
    private var hostClipSynced = false
    private var currentTargetName = "另一台平板"
    private var currentCrossingEdge: Byte = PadLinkProtocol.EDGE_RIGHT

    private val captureRetryRunnable = Runnable {
        if (!exiting && !everCaptured && hasWindowFocus() && ::capturePad.isInitialized) {
            capturePad.requestFocus()
            capturePad.requestPointerCapture()
        }
    }

    private val captureTimeoutRunnable = Runnable {
        if (!exiting && !everCaptured) {
            exitToHost()
        }
    }

    private val pillHideRunnable = Runnable {
        if (!exiting && ::pillHint.isInitialized) {
            pillHint.animate()
                .alpha(0f)
                .setDuration(320L)
                .withEndAction {
                    if (!exiting && ::pillHint.isInitialized) {
                        pillHint.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private val edgeGlowDimRunnable = Runnable {
        if (!exiting && ::edgeGlow.isInitialized) {
            edgeGlow.animate().alpha(0.22f).setDuration(550L).start()
        }
    }

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = Unit
        override fun onInputDeviceChanged(deviceId: Int) = Unit
        override fun onInputDeviceRemoved(deviceId: Int) {
            if (!exiting && HostSessionService.isConnected) {
                sendReleaseAll()
            }
        }
    }

    /**
     * Root view that catches hardware key events in dispatchKeyEventPreIme before host IMEs
     * (Sogou/Gboard/ColorOS IME) can intercept or compose physical Bluetooth keyboard input.
     */
    private inner class CaptureRootView(context: Context) : FrameLayout(context) {
        override fun onCheckIsTextEditor(): Boolean = false

        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            if (handleHardwareKeyEvent(event)) return true
            return super.dispatchKeyEventPreIme(event)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        if (!HostSessionService.isConnected) {
            finishSilently()
            return
        }

        refreshSessionConfig(intent)

        setContentView(buildTransparentOverlayUi(currentTargetName, currentCrossingEdge))
        setupPointerCapture()
        mainHandler.postDelayed(captureTimeoutRunnable, CAPTURE_ACQUIRE_TIMEOUT_MS)

        inputManager = getSystemService(Context.INPUT_SERVICE) as? InputManager
        inputManager?.registerInputDeviceListener(inputDeviceListener, mainHandler)

        HostSessionService.onRemoteReturnRequested = {
            exitToHost(fromRemoteReturn = true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        disableTransitions()

        if (!HostSessionService.isConnected) {
            finishSilently()
            return
        }

        mainHandler.removeCallbacksAndMessages(null)
        exiting = false
        everFocused = false
        everCaptured = false
        hostClipSynced = false
        resetLocalInputState()

        refreshSessionConfig(intent)
        updateEdgeGlowForCurrentEdge()

        if (!HostSessionService.hasShownCaptureHint) {
            HostSessionService.hasShownCaptureHint = true
            flashPillMessage(
                "直控 $currentTargetName · 往回划 / 点屏 / Ctrl+Alt+Q 切回（双向剪贴板已开启）",
                durationMs = 2000L
            )
        }

        HostSessionService.onRemoteReturnRequested = {
            exitToHost(fromRemoteReturn = true)
        }

        mainHandler.postDelayed(captureTimeoutRunnable, CAPTURE_ACQUIRE_TIMEOUT_MS)
        if (hasWindowFocus() && ::capturePad.isInitialized) {
            everFocused = true
            if (!hostClipSynced) {
                hostClipSynced = true
                HostSessionService.sendLocalClipboard(this, force = false)
            }
            if (capturePad.hasPointerCapture()) {
                everCaptured = true
                mainHandler.removeCallbacks(captureTimeoutRunnable)
            } else {
                capturePad.requestFocus()
                capturePad.requestPointerCapture()
                mainHandler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
            }
        }
    }

    private fun refreshSessionConfig(sourceIntent: Intent?) {
        currentTargetName = sourceIntent?.getStringExtra(EXTRA_HOST_NAME).orEmpty()
            .ifBlank { HostSessionService.targetDisplayName.ifBlank { "另一台平板" } }
        currentCrossingEdge = sourceIntent?.getByteExtra(EXTRA_CROSSING_EDGE, HostSessionService.crossingEdge)
            ?: HostSessionService.crossingEdge
        pointerProcessor.sensitivity = HostSessionService.pointerSensitivity
        pointerProcessor.naturalScroll = HostSessionService.naturalScroll
    }

    private fun updateEdgeGlowForCurrentEdge() {
        if (!::edgeGlow.isInitialized) return
        val params = edgeGlow.layoutParams as? FrameLayout.LayoutParams
        val desiredGravity = if (currentCrossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
        if (params != null && params.gravity != desiredGravity) {
            params.gravity = desiredGravity
            edgeGlow.layoutParams = params
        }
        edgeGlow.animate().cancel()
        edgeGlow.alpha = 0.85f
        mainHandler.removeCallbacks(edgeGlowDimRunnable)
        mainHandler.postDelayed(edgeGlowDimRunnable, 650L)
    }

    private fun buildTransparentOverlayUi(targetName: String, crossingEdge: Byte): View {
        val density = resources.displayMetrics.density
        val root = CaptureRootView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        // Ultra-subtle 2dp edge glow that dims softly so frequent crossings stay clean and unobtrusive
        edgeGlow = View(this).apply {
            setBackgroundColor(Color.parseColor("#AA4D9EFF"))
            alpha = 0.85f
            layoutParams = FrameLayout.LayoutParams(
                maxOf(4, (2f * density).toInt()),
                FrameLayout.LayoutParams.MATCH_PARENT,
                if (crossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
            )
        }
        root.addView(edgeGlow)
        mainHandler.postDelayed(edgeGlowDimRunnable, 650L)

        // Compact floating pill shown only on the first crossing per session (or on manual feedback)
        val pillBg = GradientDrawable().apply {
            setColor(Color.parseColor("#B8141820"))
            cornerRadius = 18f * density
        }
        pillHint = TextView(this).apply {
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
        root.addView(pillHint)

        if (!HostSessionService.hasShownCaptureHint) {
            HostSessionService.hasShownCaptureHint = true
            flashPillMessage("直控 $targetName · 往回划 / 点屏 / Ctrl+Alt+Q 切回（双向剪贴板已开启）", durationMs = 2000L)
        }

        capturePad = root
        return root
    }

    private fun flashPillMessage(msg: String, durationMs: Long = 1200L) {
        if (!::pillHint.isInitialized || exiting) return
        mainHandler.removeCallbacks(pillHideRunnable)
        pillHint.animate().cancel()
        pillHint.text = msg
        pillHint.alpha = 0.94f
        pillHint.visibility = View.VISIBLE
        mainHandler.postDelayed(pillHideRunnable, durationMs)
    }

    private fun setupPointerCapture() {
        // Finger or stylus touch on the host touchscreen immediately returns control to the host
        capturePad.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                if (InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                    exitToHost()
                    return@setOnTouchListener true
                }
                // Mouse click before capture acquired: request capture
                capturePad.requestFocus()
                capturePad.requestPointerCapture()
            }
            true
        }

        capturePad.setOnCapturedPointerListener { _, event ->
            handleCapturedPointer(event)
            true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (exiting) return
        if (hasFocus) {
            everFocused = true
            if (!hostClipSynced) {
                hostClipSynced = true
                HostSessionService.sendLocalClipboard(this, force = false)
            }
            capturePad.requestFocus()
            capturePad.requestPointerCapture()
            if (!everCaptured) {
                mainHandler.removeCallbacks(captureRetryRunnable)
                mainHandler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
            }
        } else if (everCaptured || everFocused) {
            exitToHost()
        }
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        if (hasCapture) {
            everCaptured = true
            mainHandler.removeCallbacks(captureRetryRunnable)
            mainHandler.removeCallbacks(captureTimeoutRunnable)
        } else if (!exiting && everCaptured) {
            exitToHost()
        }
    }

    override fun onPause() {
        super.onPause()
        if (!exiting) {
            exitToHost()
        }
    }

    private fun handleCapturedPointer(event: MotionEvent) {
        if (exiting || !HostSessionService.isConnected) return
        val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        if (!InputDeviceFilter.isAllowedMouseEvent(event.source, tool)) return

        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            pointerProcessor.onCancel()?.let(::emitMousePacket)
            return
        }

        val buttons = mapButtons(event.buttonState)
        if (InputDeviceFilter.isAbsoluteTouchpadEvent(event.source)) {
            handleCapturedTouchpad(event, buttons)
        } else {
            handleCapturedRelativeMouse(event, buttons)
        }
    }

    private fun handleCapturedRelativeMouse(event: MotionEvent, buttons: Int) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP -> {
                var dx = 0f
                var dy = 0f
                if (event.pointerCount > 0) {
                    val historySize = event.historySize
                    for (i in 0 until historySize) {
                        dx += event.getHistoricalAxisValue(MotionEvent.AXIS_X, i)
                        dy += event.getHistoricalAxisValue(MotionEvent.AXIS_Y, i)
                    }
                    dx += event.getAxisValue(MotionEvent.AXIS_X)
                    dy += event.getAxisValue(MotionEvent.AXIS_Y)
                }
                val isCompanionButtonEvent =
                    event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS ||
                        event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE
                pointerProcessor.onRelativeMove(
                    dx,
                    dy,
                    buttons,
                    event.eventTime,
                    isCompanionButtonEvent = isCompanionButtonEvent
                )?.let(::emitMousePacket)
            }

            MotionEvent.ACTION_SCROLL -> {
                handleScrollEvent(event, buttons)
            }
        }
    }

    private fun handleCapturedTouchpad(event: MotionEvent, buttons: Int) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.pointerCount > 0) {
                    pointerProcessor.onTouchpadSingleDown(
                        event.getPointerId(0),
                        event.getX(0),
                        event.getY(0),
                        buttons
                    )?.let(::emitMousePacket)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val scale = PointerMotionProcessor.computeTouchpadScale(
                    event.device?.getMotionRange(MotionEvent.AXIS_X, event.source)?.range
                )
                when (event.pointerCount) {
                    1 -> pointerProcessor.onTouchpadSingleMove(
                        event.getPointerId(0),
                        event.getX(0),
                        event.getY(0),
                        scale,
                        buttons
                    )?.let(::emitMousePacket)

                    2 -> {
                        val avgX = (event.getX(0) + event.getX(1)) * 0.5f
                        val avgY = (event.getY(0) + event.getY(1)) * 0.5f
                        pointerProcessor.onTouchpadTwoFingerMove(
                            avgX,
                            avgY,
                            scale * PointerMotionProcessor.TOUCHPAD_SCROLL_FACTOR,
                            buttons
                        )?.let(::emitMousePacket)
                    }

                    else -> pointerProcessor.onTouchpadPointerReset(buttons)?.let(::emitMousePacket)
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2) {
                    val remainIndex = if (event.actionIndex == 0) 1 else 0
                    pointerProcessor.onTouchpadSingleDown(
                        event.getPointerId(remainIndex),
                        event.getX(remainIndex),
                        event.getY(remainIndex),
                        buttons
                    )?.let(::emitMousePacket)
                } else {
                    pointerProcessor.onTouchpadPointerReset(buttons)?.let(::emitMousePacket)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_UP -> {
                pointerProcessor.onTouchpadPointerReset(buttons)?.let(::emitMousePacket)
            }

            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                pointerProcessor.onButtonsOnly(buttons)?.let(::emitMousePacket)
            }

            MotionEvent.ACTION_SCROLL -> {
                handleScrollEvent(event, buttons)
            }
        }
    }

    private fun handleScrollEvent(event: MotionEvent, buttons: Int) {
        var vscroll = 0f
        var hscroll = 0f
        if (event.pointerCount > 0) {
            val historySize = event.historySize
            for (i in 0 until historySize) {
                vscroll += event.getHistoricalAxisValue(MotionEvent.AXIS_VSCROLL, i)
                hscroll += event.getHistoricalAxisValue(MotionEvent.AXIS_HSCROLL, i)
            }
            vscroll += event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            hscroll += event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        }
        pointerProcessor.onScroll(vscroll, hscroll, buttons)?.let(::emitMousePacket)
    }

    private fun emitMousePacket(packet: MousePacket) {
        enqueueMouse(packet.buttons, packet.dx, packet.dy, packet.vscroll, packet.hscroll)
    }

    private fun mapButtons(buttonState: Int): Int {
        var mask = 0
        if (buttonState and MotionEvent.BUTTON_PRIMARY != 0) mask = mask or (1 shl 0)
        if (buttonState and MotionEvent.BUTTON_SECONDARY != 0) mask = mask or (1 shl 1)
        if (buttonState and MotionEvent.BUTTON_TERTIARY != 0) mask = mask or (1 shl 2)
        if (buttonState and MotionEvent.BUTTON_BACK != 0) mask = mask or (1 shl 3)
        if (buttonState and MotionEvent.BUTTON_FORWARD != 0) mask = mask or (1 shl 4)
        return mask
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (handleHardwareKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun handleHardwareKeyEvent(event: KeyEvent): Boolean {
        if (exiting || !HostSessionService.isConnected) return false
        if (InputDeviceFilter.isLocalSystemPassthroughKey(event.keyCode)) {
            return false
        }

        // Escape shortcuts: Ctrl + Alt + Q or Ctrl + Alt + Space returns immediately to host
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.isCtrlPressed &&
            event.isAltPressed &&
            (event.keyCode == KeyEvent.KEYCODE_Q || event.keyCode == KeyEvent.KEYCODE_SPACE)
        ) {
            exitToHost()
            return true
        }

        // Quick clipboard sync: Ctrl + Alt + V pushes host clipboard directly to receiver
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            event.isCtrlPressed &&
            event.isAltPressed &&
            event.keyCode == KeyEvent.KEYCODE_V
        ) {
            val sent = HostSessionService.sendLocalClipboard(this)
            flashPillMessage(if (sent) "已同步本机剪贴板到另一台" else "本机剪贴板为空")
            return true
        }

        val isDown = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return true
        }
        if (isDown && event.repeatCount > 0) {
            return true
        }

        val report = keyboardState.onKey(event.keyCode, isDown)
        if (report != null) {
            HostSessionService.sendFrame(PadLinkProtocol.MSG_KEYBOARD, report)
        }
        return true
    }

    private fun enqueueMouse(buttons: Int, dx: Int, dy: Int, vscroll: Int, hscroll: Int) {
        val report = PadLinkProtocol.encodeMouseReport(buttons, dx, dy, vscroll, hscroll)
        HostSessionService.sendFrame(PadLinkProtocol.MSG_MOUSE, report)
    }

    private fun resetLocalInputState() {
        pointerProcessor.reset()
        keyboardState.reset()
    }

    private fun sendReleaseAll() {
        pointerProcessor.reset()
        val emptyKb = keyboardState.reset()
        HostSessionService.sendFrame(PadLinkProtocol.MSG_KEYBOARD, emptyKb)
        HostSessionService.sendFrame(PadLinkProtocol.MSG_MOUSE, PadLinkProtocol.EMPTY_MOUSE_REPORT)
        HostSessionService.sendFrame(PadLinkProtocol.MSG_RELEASE_ALL, ByteArray(0))
    }

    private fun exitToHost(fromRemoteReturn: Boolean = false) {
        if (exiting) return
        exiting = true
        mainHandler.removeCallbacksAndMessages(null)
        HostSessionService.onRemoteReturnRequested = null
        if (fromRemoteReturn) {
            resetLocalInputState()
        } else {
            sendReleaseAll()
        }
        runCatching {
            if (::capturePad.isInitialized && capturePad.hasPointerCapture()) {
                capturePad.releasePointerCapture()
            }
        }
        HostSessionService.instance?.onCaptureExited()
        finishSilently()
    }

    private fun finishSilently() {
        finishAndRemoveTask()
        disableTransitions()
    }

    @Suppress("DEPRECATION")
    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { inputManager?.unregisterInputDeviceListener(inputDeviceListener) }
        if (!exiting) {
            exiting = true
            HostSessionService.onRemoteReturnRequested = null
            sendReleaseAll()
            HostSessionService.instance?.onCaptureExited()
        }
        super.onDestroy()
    }
}
