package com.padlink.app.extend

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure evdev shortcut decoding, capability filtering, and modifier state machine.
 * Zero Android dependencies so it runs directly inside JVM unit tests.
 */
internal object EvdevHotkeyEngine {
    const val HOTKEY_FLING_RIGHT = 1
    const val HOTKEY_FLING_LEFT = 2
    const val HOTKEY_FLING_TOGGLE = 3

    const val EV_KEY = 1

    const val KEY_LEFTCTRL = 29
    const val KEY_RIGHTCTRL = 97
    const val KEY_LEFTALT = 56
    const val KEY_RIGHTALT = 100
    const val KEY_LEFT = 105
    const val KEY_RIGHT = 106
    const val KEY_M = 50

    const val DEFAULT_COOLDOWN_MS = 350L

    /**
     * Resolves whether a hotkey moves a task to the secondary display (true)
     * or restores a task back to the default display (false).
     */
    fun resolveFlingDirection(
        action: Int,
        crossingEdgeIsLeft: Boolean,
        currentlyOnSecondary: Boolean
    ): Boolean = when (action) {
        HOTKEY_FLING_RIGHT -> !crossingEdgeIsLeft
        HOTKEY_FLING_LEFT -> crossingEdgeIsLeft
        HOTKEY_FLING_TOGGLE -> !currentlyOnSecondary
        else -> !currentlyOnSecondary
    }

    /**
     * Checks `/sys/class/input/eventN/device/capabilities/key` hex words (MSB word first, LSB word last).
     * Opens only devices advertising Ctrl + Alt + (M | Left | Right).
     */
    fun isKeyboardKeyCapabilities(capText: String, wordBits: Int): Boolean {
        val tokens = capText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        val effectiveBits = if (tokens.any { it.length > 8 }) 64 else if (wordBits >= 64) 64 else 32
        val words = ArrayList<Long>(tokens.size)
        for (tok in tokens) {
            val value = try {
                java.lang.Long.parseUnsignedLong(tok, 16)
            } catch (_: NumberFormatException) {
                return false
            }
            words.add(value)
        }
        val hasCtrl = hasKeyBit(words, effectiveBits, KEY_LEFTCTRL) || hasKeyBit(words, effectiveBits, KEY_RIGHTCTRL)
        val hasAlt = hasKeyBit(words, effectiveBits, KEY_LEFTALT) || hasKeyBit(words, effectiveBits, KEY_RIGHTALT)
        val hasTrigger = hasKeyBit(words, effectiveBits, KEY_M) ||
            hasKeyBit(words, effectiveBits, KEY_LEFT) ||
            hasKeyBit(words, effectiveBits, KEY_RIGHT)
        return hasCtrl && hasAlt && hasTrigger
    }

    internal fun hasKeyBit(words: List<Long>, wordBits: Int, keyCode: Int): Boolean {
        if (keyCode < 0 || wordBits <= 0) return false
        val wordIndexFromLsb = keyCode / wordBits
        val listIndex = words.size - 1 - wordIndexFromLsb
        if (listIndex < 0 || listIndex >= words.size) return false
        val bit = keyCode % wordBits
        return (words[listIndex] ushr bit) and 1L != 0L
    }
}

/**
 * Zero-allocation streaming decoder for Linux `struct input_event` records.
 * Handles 64-bit (24B) and 32-bit (16B) layouts, partial reads, and batched reads.
 */
internal class EvdevEventDecoder(
    is64Bit: Boolean,
    byteOrder: ByteOrder = ByteOrder.nativeOrder()
) {
    val recordSize = if (is64Bit) 24 else 16
    private val typeOffset = if (is64Bit) 16 else 8
    private val codeOffset = typeOffset + 2
    private val valueOffset = typeOffset + 4

    private val pending = ByteArray(recordSize)
    private val pendingBuf = ByteBuffer.wrap(pending).order(byteOrder)
    private var pendingLen = 0
    private val order = byteOrder

    fun accept(buf: ByteArray, length: Int, emit: (type: Int, code: Int, value: Int) -> Unit) {
        if (length <= 0) return
        val safeLen = minOf(length, buf.size)
        var offset = 0

        if (pendingLen > 0) {
            val need = recordSize - pendingLen
            val copy = minOf(need, safeLen)
            System.arraycopy(buf, 0, pending, pendingLen, copy)
            pendingLen += copy
            offset += copy
            if (pendingLen < recordSize) return
            val type = pendingBuf.getShort(typeOffset).toInt() and 0xFFFF
            val code = pendingBuf.getShort(codeOffset).toInt() and 0xFFFF
            val value = pendingBuf.getInt(valueOffset)
            pendingLen = 0
            emit(type, code, value)
        }

        val inputBuf = ByteBuffer.wrap(buf, 0, safeLen).order(order)
        while (offset + recordSize <= safeLen) {
            val type = inputBuf.getShort(offset + typeOffset).toInt() and 0xFFFF
            val code = inputBuf.getShort(offset + codeOffset).toInt() and 0xFFFF
            val value = inputBuf.getInt(offset + valueOffset)
            offset += recordSize
            emit(type, code, value)
        }

        val rem = safeLen - offset
        if (rem > 0) {
            System.arraycopy(buf, offset, pending, 0, rem)
            pendingLen = rem
        }
    }

    fun reset() {
        pendingLen = 0
    }
}

/**
 * Tracks Ctrl/Alt modifiers per evdev device so disconnecting a Bluetooth keyboard
 * never leaves modifiers stuck, and emits debounced hotkey actions on fresh presses.
 */
internal class EvdevHotkeyState(
    private val cooldownMs: Long = EvdevHotkeyEngine.DEFAULT_COOLDOWN_MS
) {
    private val deviceModifiers = HashMap<String, Int>()
    private var lastTriggerMs = Long.MIN_VALUE / 2

    fun onDeviceRemoved(deviceId: String) {
        deviceModifiers.remove(deviceId)
    }

    fun reset() {
        deviceModifiers.clear()
        lastTriggerMs = Long.MIN_VALUE / 2
    }

    fun onKeyEvent(deviceId: String, type: Int, code: Int, value: Int, nowMs: Long): Int {
        if (type != EvdevHotkeyEngine.EV_KEY) return 0

        val modBit = when (code) {
            EvdevHotkeyEngine.KEY_LEFTCTRL -> MOD_LCTRL
            EvdevHotkeyEngine.KEY_RIGHTCTRL -> MOD_RCTRL
            EvdevHotkeyEngine.KEY_LEFTALT -> MOD_LALT
            EvdevHotkeyEngine.KEY_RIGHTALT -> MOD_RALT
            else -> 0
        }
        if (modBit != 0) {
            val cur = deviceModifiers[deviceId] ?: 0
            val next = if (value != 0) cur or modBit else cur and modBit.inv()
            if (next == 0) deviceModifiers.remove(deviceId) else deviceModifiers[deviceId] = next
            return 0
        }

        // Only fire on fresh key press (value == 1); ignore release (0) and auto-repeat (2).
        if (value != 1) return 0
        val action = when (code) {
            EvdevHotkeyEngine.KEY_RIGHT -> EvdevHotkeyEngine.HOTKEY_FLING_RIGHT
            EvdevHotkeyEngine.KEY_LEFT -> EvdevHotkeyEngine.HOTKEY_FLING_LEFT
            EvdevHotkeyEngine.KEY_M -> EvdevHotkeyEngine.HOTKEY_FLING_TOGGLE
            else -> return 0
        }

        var combined = 0
        for (mask in deviceModifiers.values) {
            combined = combined or mask
        }
        val ctrlHeld = (combined and (MOD_LCTRL or MOD_RCTRL)) != 0
        val altHeld = (combined and (MOD_LALT or MOD_RALT)) != 0
        if (!ctrlHeld || !altHeld) return 0
        if (nowMs - lastTriggerMs < cooldownMs) return 0

        lastTriggerMs = nowMs
        return action
    }

    private companion object {
        const val MOD_LCTRL = 1 shl 0
        const val MOD_RCTRL = 1 shl 1
        const val MOD_LALT = 1 shl 2
        const val MOD_RALT = 1 shl 3
    }
}
