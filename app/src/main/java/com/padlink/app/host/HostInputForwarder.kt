package com.padlink.app.host

import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.padlink.app.protocol.HidKeyboardState
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.MousePacket
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.protocol.PointerMotionProcessor

/**
 * Pure shortcut predicate shared with tests: Ctrl+Alt+Q/Space exits remote control
 * on a fresh key press only (auto-repeat must not fire the exit twice).
 */
internal fun isHostExitShortcut(
    action: Int,
    repeatCount: Int,
    ctrlPressed: Boolean,
    altPressed: Boolean,
    keyCode: Int
): Boolean = action == KeyEvent.ACTION_DOWN &&
    repeatCount == 0 &&
    ctrlPressed &&
    altPressed &&
    (keyCode == KeyEvent.KEYCODE_Q || keyCode == KeyEvent.KEYCODE_SPACE)

/**
 * Shared pure input-forwarding engine used by both [HostCaptureOverlay] (primary zero-Activity
 * overlay capture) and [HostControlActivity] (fallback Activity capture).
 * Guarantees identical relative mouse, touchpad, scroll, keyboard, shortcut, and release behavior.
 */
class HostInputForwarder(
    private val context: Context,
    private val isActive: () -> Boolean,
    private val onExitRequested: () -> Unit,
    private val onFeedbackMessage: (String) -> Unit
) {
    private val keyboardState = HidKeyboardState()
    private val pointerProcessor = PointerMotionProcessor()
    private var cachedTouchpadDeviceId = Int.MIN_VALUE
    private var cachedTouchpadSource = Int.MIN_VALUE
    private var cachedTouchpadScale = 1.0f

    fun syncPreferences() {
        pointerProcessor.sensitivity = HostSessionService.pointerSensitivity
        pointerProcessor.naturalScroll = HostSessionService.naturalScroll
    }

    fun invalidateDeviceCache() {
        cachedTouchpadDeviceId = Int.MIN_VALUE
        cachedTouchpadSource = Int.MIN_VALUE
    }

    fun handleCapturedPointer(event: MotionEvent) {
        if (!isActive() || !HostSessionService.isConnected) return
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

    fun handleHardwareKeyEvent(event: KeyEvent): Boolean {
        if (!isActive() || !HostSessionService.isConnected) return false
        if (InputDeviceFilter.isLocalSystemPassthroughKey(event.keyCode)) {
            return false
        }

        // Escape shortcuts: Ctrl + Alt + Q or Ctrl + Alt + Space returns immediately to host
        if (isHostExitShortcut(
                action = event.action,
                repeatCount = event.repeatCount,
                ctrlPressed = event.isCtrlPressed,
                altPressed = event.isAltPressed,
                keyCode = event.keyCode
            )
        ) {
            onExitRequested()
            return true
        }

        // Quick clipboard sync: Ctrl + Alt + V pushes host clipboard directly to receiver
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            event.isCtrlPressed &&
            event.isAltPressed &&
            event.keyCode == KeyEvent.KEYCODE_V
        ) {
            val sent = HostSessionService.sendLocalClipboard(context)
            onFeedbackMessage(if (sent) "已同步本机剪贴板到另一台" else "本机剪贴板为空")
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

    fun resetLocalState() {
        pointerProcessor.reset()
        keyboardState.reset()
    }

    fun releaseDevices() {
        pointerProcessor.reset()
        val emptyKb = keyboardState.reset()
        HostSessionService.sendFrame(PadLinkProtocol.MSG_KEYBOARD, emptyKb)
        HostSessionService.sendFrame(PadLinkProtocol.MSG_MOUSE, PadLinkProtocol.EMPTY_MOUSE_REPORT)
    }

    fun sendReleaseAll() {
        resetLocalState()
        HostSessionService.sendFrame(PadLinkProtocol.MSG_RELEASE_ALL, ByteArray(0))
    }

    private fun handleCapturedRelativeMouse(event: MotionEvent, buttons: Int) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP -> {
                val usePrimaryAxes = event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
                    event.isFromSource(InputDevice.SOURCE_TRACKBALL)
                val axisX = if (usePrimaryAxes) MotionEvent.AXIS_X else MotionEvent.AXIS_RELATIVE_X
                val axisY = if (usePrimaryAxes) MotionEvent.AXIS_Y else MotionEvent.AXIS_RELATIVE_Y
                var dx = 0f
                var dy = 0f
                if (event.pointerCount > 0) {
                    val historySize = event.historySize
                    for (i in 0 until historySize) {
                        dx += event.getHistoricalAxisValue(axisX, i)
                        dy += event.getHistoricalAxisValue(axisY, i)
                    }
                    dx += event.getAxisValue(axisX)
                    dy += event.getAxisValue(axisY)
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
                val scale = resolveTouchpadScale(event)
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
        val report = PadLinkProtocol.encodeMouseReport(
            packet.buttons,
            packet.dx,
            packet.dy,
            packet.vscroll,
            packet.hscroll
        )
        HostSessionService.sendFrame(PadLinkProtocol.MSG_MOUSE, report)
    }

    private fun resolveTouchpadScale(event: MotionEvent): Float {
        val devId = event.deviceId
        val src = event.source
        if (devId == cachedTouchpadDeviceId && src == cachedTouchpadSource) {
            return cachedTouchpadScale
        }
        val computed = PointerMotionProcessor.computeTouchpadScale(
            event.device?.getMotionRange(MotionEvent.AXIS_X, src)?.range
        )
        cachedTouchpadDeviceId = devId
        cachedTouchpadSource = src
        cachedTouchpadScale = computed
        return computed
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
}
