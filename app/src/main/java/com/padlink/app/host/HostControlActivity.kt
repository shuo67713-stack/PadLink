package com.padlink.app.host

import android.content.Context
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
import com.padlink.app.protocol.PadLinkProtocol
import kotlin.math.truncate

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
    }

    private lateinit var capturePad: CaptureRootView
    private lateinit var pillHint: TextView
    private var defaultHintText: String = ""

    private var inputManager: InputManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val keyboardState = HidKeyboardState()
    private var residualDx = 0f
    private var residualDy = 0f
    private var residualVScroll = 0f
    private var residualHScroll = 0f
    private var lastButtons = 0
    private var exiting = false
    private var everCaptured = false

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

        val targetName = intent.getStringExtra(EXTRA_HOST_NAME).orEmpty()
            .ifBlank { HostSessionService.targetDisplayName.ifBlank { "另一台平板" } }
        val crossingEdge = intent.getByteExtra(EXTRA_CROSSING_EDGE, HostSessionService.crossingEdge)

        setContentView(buildTransparentOverlayUi(targetName, crossingEdge))
        setupPointerCapture()

        inputManager = getSystemService(Context.INPUT_SERVICE) as? InputManager
        inputManager?.registerInputDeviceListener(inputDeviceListener, mainHandler)

        HostSessionService.onRemoteReturnRequested = {
            exitToHost()
        }
    }

    private fun buildTransparentOverlayUi(targetName: String, crossingEdge: Byte): View {
        val density = resources.displayMetrics.density
        val root = CaptureRootView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        // Subtle 3dp edge glow bar on the crossed side (does not block screen content)
        val edgeGlow = View(this).apply {
            setBackgroundColor(Color.parseColor("#884D9EFF"))
            layoutParams = FrameLayout.LayoutParams(
                maxOf(6, (3f * density).toInt()),
                FrameLayout.LayoutParams.MATCH_PARENT,
                if (crossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
            )
        }
        root.addView(edgeGlow)

        // Compact floating pill that fades softly after 1.8s so reading/video stays clean
        val pillBg = GradientDrawable().apply {
            setColor(Color.parseColor("#B8141820"))
            cornerRadius = 20f * density
        }
        defaultHintText = "正在直控 $targetName · 往回划 / 点屏 / Ctrl+Alt+Q 切回 · Ctrl+Alt+V 发剪贴板"
        pillHint = TextView(this).apply {
            text = defaultHintText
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
        }
        root.addView(pillHint)
        schedulePillFade()

        capturePad = root
        return root
    }

    private fun schedulePillFade() {
        pillHint.animate().cancel()
        pillHint.alpha = 1f
        pillHint.postDelayed({
            if (!exiting) {
                pillHint.animate().alpha(0.16f).setDuration(400L).start()
            }
        }, 1800L)
    }

    private fun flashPillMessage(msg: String) {
        if (!::pillHint.isInitialized || exiting) return
        pillHint.text = msg
        pillHint.animate().cancel()
        pillHint.alpha = 1f
        pillHint.postDelayed({
            if (!exiting) {
                pillHint.text = defaultHintText
                pillHint.animate().alpha(0.16f).setDuration(400L).start()
            }
        }, 1400L)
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
            capturePad.requestFocus()
            capturePad.requestPointerCapture()
        } else if (everCaptured) {
            exitToHost()
        }
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        if (hasCapture) {
            everCaptured = true
        } else if (!exiting && everCaptured) {
            sendReleaseAll()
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
            if (lastButtons != 0) {
                lastButtons = 0
                enqueueMouse(0, 0, 0, 0, 0)
            }
            return
        }

        val buttons = mapButtons(event.buttonState)

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE -> {
                residualDx += event.getAxisValue(MotionEvent.AXIS_X)
                residualDy += event.getAxisValue(MotionEvent.AXIS_Y)
                flushPointerDelta(buttons)
            }

            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP -> {
                if (buttons != lastButtons) {
                    lastButtons = buttons
                    enqueueMouse(buttons, 0, 0, 0, 0)
                }
            }

            MotionEvent.ACTION_SCROLL -> {
                residualVScroll += event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                residualHScroll += event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                val v = consumeScrollResidual(residualVScroll).also { residualVScroll -= it }
                val h = consumeScrollResidual(residualHScroll).also { residualHScroll -= it }
                if (v != 0 || h != 0) {
                    enqueueMouse(lastButtons, 0, 0, v, h)
                }
            }
        }
    }

    private fun flushPointerDelta(buttons: Int) {
        val buttonsChanged = buttons != lastButtons
        lastButtons = buttons

        val dx = truncate(residualDx).toInt().coerceIn(-32767, 32767)
        val dy = truncate(residualDy).toInt().coerceIn(-32767, 32767)
        residualDx -= dx
        residualDy -= dy

        if (dx == 0 && dy == 0 && !buttonsChanged) return
        enqueueMouse(buttons, dx, dy, 0, 0)
    }

    private fun consumeScrollResidual(value: Float): Int = truncate(value).toInt().coerceIn(-127, 127)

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

    private fun sendReleaseAll() {
        lastButtons = 0
        residualDx = 0f
        residualDy = 0f
        residualVScroll = 0f
        residualHScroll = 0f
        val emptyKb = keyboardState.reset()
        HostSessionService.sendFrame(PadLinkProtocol.MSG_KEYBOARD, emptyKb)
        HostSessionService.sendFrame(PadLinkProtocol.MSG_MOUSE, PadLinkProtocol.EMPTY_MOUSE_REPORT)
        HostSessionService.sendFrame(PadLinkProtocol.MSG_RELEASE_ALL, ByteArray(0))
    }

    private fun exitToHost() {
        if (exiting) return
        exiting = true
        HostSessionService.onRemoteReturnRequested = null
        sendReleaseAll()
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
        runCatching { inputManager?.unregisterInputDeviceListener(inputDeviceListener) }
        if (!exiting) {
            exiting = true
            HostSessionService.onRemoteReturnRequested = null
            HostSessionService.instance?.onCaptureExited()
        }
        super.onDestroy()
    }
}
