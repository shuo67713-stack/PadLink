package com.padlink.app.host

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.padlink.app.protocol.HidKeyboardState
import com.padlink.app.protocol.PadLinkProtocol
import kotlin.math.truncate

/**
 * 100% transparent, zero-animation pointer-capture Activity.
 * Underlying apps on the host tablet remain completely visible (just like Apple Universal Control).
 * Returns instantly to host when:
 *   1) Mouse swipes back across receiver's return edge (MSG_RETURN_HOST)
 *   2) User presses Ctrl + Alt + Q
 *   3) User taps the host touchscreen with a finger
 */
class HostControlActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_HOST_NAME = "host_name"
        const val EXTRA_CROSSING_EDGE = "crossing_edge"
    }

    private lateinit var capturePad: FrameLayout
    private lateinit var pillHint: TextView

    private val keyboardState = HidKeyboardState()
    private var residualDx = 0f
    private var residualDy = 0f
    private var residualVScroll = 0f
    private var residualHScroll = 0f
    private var lastButtons = 0
    private var exiting = false
    private var everCaptured = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (!HostSessionService.isConnected) {
            finishSilently()
            return
        }

        val targetName = intent.getStringExtra(EXTRA_HOST_NAME).orEmpty()
            .ifBlank { HostSessionService.targetDisplayName.ifBlank { "另一台平板" } }
        val crossingEdge = intent.getByteExtra(EXTRA_CROSSING_EDGE, HostSessionService.crossingEdge)

        setContentView(buildTransparentOverlayUi(targetName, crossingEdge))
        setupPointerCapture()

        HostSessionService.onRemoteReturnRequested = {
            exitToHost()
        }
    }

    private fun buildTransparentOverlayUi(targetName: String, crossingEdge: Byte): View {
        val density = resources.displayMetrics.density
        val root = FrameLayout(this).apply {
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
        pillHint = TextView(this).apply {
            text = "正在直控 $targetName · 往回划 / 点屏幕 / Ctrl+Alt+Q 切回"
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
        pillHint.postDelayed({
            if (!exiting) {
                pillHint.animate().alpha(0.18f).setDuration(400L).start()
            }
        }, 1800L)

        capturePad = root
        return root
    }

    private fun setupPointerCapture() {
        // Finger touch on the host tablet immediately returns control to the host
        capturePad.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                if (tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_STYLUS) {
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
                lastButtons = buttons
                enqueueMouse(buttons, 0, 0, 0, 0)
            }

            MotionEvent.ACTION_SCROLL -> {
                residualVScroll += event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                residualHScroll += event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                val v = consumeResidual(residualVScroll).also { residualVScroll -= it }
                val h = consumeResidual(residualHScroll).also { residualHScroll -= it }
                if (v != 0 || h != 0) {
                    enqueueMouse(lastButtons, 0, 0, v, h)
                }
            }
        }
    }

    private fun flushPointerDelta(buttons: Int) {
        lastButtons = buttons
        var dxTotal = truncate(residualDx).toInt()
        var dyTotal = truncate(residualDy).toInt()
        residualDx -= dxTotal
        residualDy -= dyTotal

        if (dxTotal == 0 && dyTotal == 0) return

        while (dxTotal != 0 || dyTotal != 0) {
            val stepX = dxTotal.coerceIn(-127, 127)
            val stepY = dyTotal.coerceIn(-127, 127)
            enqueueMouse(buttons, stepX, stepY, 0, 0)
            dxTotal -= stepX
            dyTotal -= stepY
        }
    }

    private fun consumeResidual(value: Float): Int = truncate(value).toInt().coerceIn(-127, 127)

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
        if (exiting || !HostSessionService.isConnected) return super.dispatchKeyEvent(event)

        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            return super.dispatchKeyEvent(event)
        }

        // Escape shortcut: Ctrl + Alt + Q returns immediately to host
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_Q &&
            event.isCtrlPressed &&
            event.isAltPressed
        ) {
            exitToHost()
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
        finish()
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
        if (!exiting) {
            exiting = true
            HostSessionService.onRemoteReturnRequested = null
            HostSessionService.instance?.onCaptureExited()
        }
        super.onDestroy()
    }
}
