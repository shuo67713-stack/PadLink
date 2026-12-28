package com.padlink.app.protocol

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent

/**
 * Shared input-source filtering rules:
 * - Accepts standard mice, touchpads, and multi-mode Bluetooth/2.4G mice that also expose
 *   joystick capability flags (as long as the event itself is mouse/touchpad-sourced or TOOL_TYPE_MOUSE).
 * - Rejects stylus/eraser/touchscreen fingers from triggering pointer forwarding.
 */
object InputDeviceFilter {
    private const val SOURCE_MOUSE_LIKE = InputDevice.SOURCE_MOUSE
    private const val SOURCE_MOUSE_REL = InputDevice.SOURCE_MOUSE_RELATIVE
    private const val SOURCE_TRACKBALL = InputDevice.SOURCE_TRACKBALL
    private const val SOURCE_TOUCHPAD = InputDevice.SOURCE_TOUCHPAD
    private const val SOURCE_JOYSTICK = InputDevice.SOURCE_JOYSTICK
    private const val SOURCE_TOUCHSCREEN = InputDevice.SOURCE_TOUCHSCREEN

    fun isAllowedMouseEvent(source: Int, toolType: Int): Boolean {
        if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
            return false
        }
        val hasMouseSource = (source and SOURCE_MOUSE_LIKE) == SOURCE_MOUSE_LIKE ||
            (source and SOURCE_MOUSE_REL) == SOURCE_MOUSE_REL ||
            (source and SOURCE_TRACKBALL) == SOURCE_TRACKBALL ||
            (source and SOURCE_TOUCHPAD) == SOURCE_TOUCHPAD
        if (hasMouseSource) {
            return true
        }
        if (toolType == MotionEvent.TOOL_TYPE_FINGER) {
            return false
        }
        if (toolType == MotionEvent.TOOL_TYPE_MOUSE) {
            val isPureJoystick = (source and SOURCE_JOYSTICK) == SOURCE_JOYSTICK
            return !isPureJoystick
        }
        return false
    }

    /**
     * True when pointer-capture delivers absolute surface coordinates (folio/trackpad)
     * rather than relative mouse deltas.
     */
    fun isAbsoluteTouchpadEvent(source: Int): Boolean {
        val hasTouchpad = (source and SOURCE_TOUCHPAD) == SOURCE_TOUCHPAD
        val hasMouseRel = (source and SOURCE_MOUSE_REL) == SOURCE_MOUSE_REL
        return hasTouchpad && !hasMouseRel
    }

    fun isTouchscreenOrStylusExit(source: Int, toolType: Int): Boolean {
        if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
            return true
        }
        val isTouchscreen = (source and SOURCE_TOUCHSCREEN) == SOURCE_TOUCHSCREEN
        return isTouchscreen && toolType == MotionEvent.TOOL_TYPE_FINGER
    }

    fun isLocalSystemPassthroughKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_CAMERA,
        KeyEvent.KEYCODE_HEADSETHOOK -> true
        else -> false
    }
}

/**
 * Maps Android KeyEvent keyCodes to USB HID Usage IDs (Usage Page 0x07)
 * and maintains a 6-key rollover HID keyboard state machine with overflow tracking.
 */
object HidKeyMapper {
    const val MOD_LEFT_CTRL = 1 shl 0
    const val MOD_LEFT_SHIFT = 1 shl 1
    const val MOD_LEFT_ALT = 1 shl 2
    const val MOD_LEFT_GUI = 1 shl 3
    const val MOD_RIGHT_CTRL = 1 shl 4
    const val MOD_RIGHT_SHIFT = 1 shl 5
    const val MOD_RIGHT_ALT = 1 shl 6
    const val MOD_RIGHT_GUI = 1 shl 7

    fun modifierMask(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_CTRL_LEFT -> MOD_LEFT_CTRL
        KeyEvent.KEYCODE_SHIFT_LEFT -> MOD_LEFT_SHIFT
        KeyEvent.KEYCODE_ALT_LEFT -> MOD_LEFT_ALT
        KeyEvent.KEYCODE_META_LEFT -> MOD_LEFT_GUI
        KeyEvent.KEYCODE_CTRL_RIGHT -> MOD_RIGHT_CTRL
        KeyEvent.KEYCODE_SHIFT_RIGHT -> MOD_RIGHT_SHIFT
        KeyEvent.KEYCODE_ALT_RIGHT -> MOD_RIGHT_ALT
        KeyEvent.KEYCODE_META_RIGHT -> MOD_RIGHT_GUI
        else -> 0
    }

    /**
     * Returns USB HID Usage ID (0x04..0x65) or 0 if unmapped.
     */
    fun toHidUsage(keyCode: Int): Int = when (keyCode) {
        // Letters A-Z -> 0x04..0x1D
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 0x04 + (keyCode - KeyEvent.KEYCODE_A)

        // Top row numbers 1-9 -> 0x1E..0x26, 0 -> 0x27
        in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> 0x1E + (keyCode - KeyEvent.KEYCODE_1)
        KeyEvent.KEYCODE_0 -> 0x27

        // Control & whitespace
        KeyEvent.KEYCODE_ENTER -> 0x28
        KeyEvent.KEYCODE_ESCAPE -> 0x29
        KeyEvent.KEYCODE_DEL -> 0x2A // Backspace
        KeyEvent.KEYCODE_TAB -> 0x2B
        KeyEvent.KEYCODE_SPACE -> 0x2C

        // Punctuation & symbols
        KeyEvent.KEYCODE_MINUS -> 0x2D
        KeyEvent.KEYCODE_EQUALS -> 0x2E
        KeyEvent.KEYCODE_LEFT_BRACKET -> 0x2F
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x30
        KeyEvent.KEYCODE_BACKSLASH -> 0x31
        KeyEvent.KEYCODE_SEMICOLON -> 0x33
        KeyEvent.KEYCODE_APOSTROPHE -> 0x34
        KeyEvent.KEYCODE_GRAVE -> 0x35
        KeyEvent.KEYCODE_COMMA -> 0x36
        KeyEvent.KEYCODE_PERIOD -> 0x37
        KeyEvent.KEYCODE_SLASH -> 0x38
        KeyEvent.KEYCODE_CAPS_LOCK -> 0x39

        // Function keys F1-F12 -> 0x3A..0x45
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0x3A + (keyCode - KeyEvent.KEYCODE_F1)

        // Navigation & editing
        KeyEvent.KEYCODE_SYSRQ -> 0x46
        KeyEvent.KEYCODE_SCROLL_LOCK -> 0x47
        KeyEvent.KEYCODE_BREAK -> 0x48
        KeyEvent.KEYCODE_INSERT -> 0x49
        KeyEvent.KEYCODE_MOVE_HOME -> 0x4A
        KeyEvent.KEYCODE_PAGE_UP -> 0x4B
        KeyEvent.KEYCODE_FORWARD_DEL -> 0x4C
        KeyEvent.KEYCODE_MOVE_END -> 0x4D
        KeyEvent.KEYCODE_PAGE_DOWN -> 0x4E
        KeyEvent.KEYCODE_DPAD_RIGHT -> 0x4F
        KeyEvent.KEYCODE_DPAD_LEFT -> 0x50
        KeyEvent.KEYCODE_DPAD_DOWN -> 0x51
        KeyEvent.KEYCODE_DPAD_UP -> 0x52

        // Numpad
        KeyEvent.KEYCODE_NUM_LOCK -> 0x53
        KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 0x54
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0x55
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0x56
        KeyEvent.KEYCODE_NUMPAD_ADD -> 0x57
        KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x58
        in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_9 ->
            0x59 + (keyCode - KeyEvent.KEYCODE_NUMPAD_1)
        KeyEvent.KEYCODE_NUMPAD_0 -> 0x62
        KeyEvent.KEYCODE_NUMPAD_DOT -> 0x63
        KeyEvent.KEYCODE_MENU -> 0x65

        // Common Android Back key -> ESC on target
        KeyEvent.KEYCODE_BACK -> 0x29
        else -> 0
    }
}

class HidKeyboardState {
    private var modifiers = 0
    // Holds all currently pressed usages in press order; report emits up to 6 and promotes
    // overflow keys cleanly as slots free up.
    private val pressedKeys = ArrayList<Int>(8)
    private var lastEmittedReport = ByteArray(PadLinkProtocol.KEYBOARD_REPORT_SIZE)

    val currentModifiers: Int
        get() = modifiers

    fun onKey(keyCode: Int, isDown: Boolean): ByteArray? {
        val mod = HidKeyMapper.modifierMask(keyCode)
        if (mod != 0) {
            val next = if (isDown) modifiers or mod else modifiers and mod.inv()
            if (next == modifiers) return null
            modifiers = next
            return emitIfChanged()
        }

        val usage = HidKeyMapper.toHidUsage(keyCode)
        if (usage == 0) return null

        val changed = if (isDown) {
            if (pressedKeys.contains(usage)) {
                false
            } else {
                pressedKeys.add(usage)
                true
            }
        } else {
            pressedKeys.remove(usage)
        }

        return if (changed) emitIfChanged() else null
    }

    fun reset(): ByteArray {
        modifiers = 0
        pressedKeys.clear()
        val empty = ByteArray(PadLinkProtocol.KEYBOARD_REPORT_SIZE)
        lastEmittedReport = empty.copyOf()
        return empty
    }

    fun buildReport(): ByteArray {
        val report = ByteArray(PadLinkProtocol.KEYBOARD_REPORT_SIZE)
        report[0] = (modifiers and 0xFF).toByte()
        report[1] = 0
        val count = minOf(6, pressedKeys.size)
        for (i in 0 until count) {
            report[2 + i] = (pressedKeys[i] and 0xFF).toByte()
        }
        return report
    }

    private fun emitIfChanged(): ByteArray? {
        val next = buildReport()
        if (next.contentEquals(lastEmittedReport)) {
            return null
        }
        lastEmittedReport = next.copyOf()
        return next
    }
}
