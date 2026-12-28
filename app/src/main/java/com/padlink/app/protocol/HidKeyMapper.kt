package com.padlink.app.protocol

import android.view.KeyEvent

/**
 * Maps Android KeyEvent keyCodes to USB HID Usage IDs (Usage Page 0x07)
 * and maintains a 6-key rollover HID keyboard state machine.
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
    private val pressedKeys = ArrayList<Int>(6)

    val currentModifiers: Int
        get() = modifiers

    fun onKey(keyCode: Int, isDown: Boolean): ByteArray? {
        val mod = HidKeyMapper.modifierMask(keyCode)
        if (mod != 0) {
            val next = if (isDown) modifiers or mod else modifiers and mod.inv()
            if (next == modifiers) return null
            modifiers = next
            return buildReport()
        }

        val usage = HidKeyMapper.toHidUsage(keyCode)
        if (usage == 0) return null

        val changed = if (isDown) {
            if (pressedKeys.contains(usage)) {
                false
            } else {
                if (pressedKeys.size >= 6) {
                    pressedKeys.removeAt(0)
                }
                pressedKeys.add(usage)
                true
            }
        } else {
            pressedKeys.remove(usage)
        }

        return if (changed) buildReport() else null
    }

    fun reset(): ByteArray {
        modifiers = 0
        pressedKeys.clear()
        return ByteArray(PadLinkProtocol.KEYBOARD_REPORT_SIZE)
    }

    fun buildReport(): ByteArray {
        val report = ByteArray(PadLinkProtocol.KEYBOARD_REPORT_SIZE)
        report[0] = (modifiers and 0xFF).toByte()
        report[1] = 0
        for (i in pressedKeys.indices) {
            if (i < 6) {
                report[2 + i] = (pressedKeys[i] and 0xFF).toByte()
            }
        }
        return report
    }
}
