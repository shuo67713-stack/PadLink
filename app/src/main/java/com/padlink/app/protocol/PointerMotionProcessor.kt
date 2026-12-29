package com.padlink.app.protocol

import kotlin.math.truncate

data class MousePacket(
    val buttons: Int,
    val dx: Int,
    val dy: Int,
    val vscroll: Int,
    val hscroll: Int
)

/**
 * Pure pointer-capture motion translator supporting:
 * - Relative mice with fractional residual preservation, configurable sensitivity, and scroll polarity.
 * - Absolute keyboard-folio touchpads (SOURCE_TOUCHPAD) converted cleanly into relative movement
 *   and two-finger scrolling without cursor jumps on finger landing or finger-count transitions.
 */
class PointerMotionProcessor(
    var sensitivity: Float = 1.0f,
    var naturalScroll: Boolean = false
) {
    companion object {
        const val TOUCHPAD_SCROLL_FACTOR = 0.035f
        const val NO_EVENT_TIME = Long.MIN_VALUE
        private const val TOUCHPAD_REF_WIDTH = 1200f

        fun computeTouchpadScale(axisXRange: Float?): Float {
            if (axisXRange == null || axisXRange <= 0f) return 1.0f
            return (TOUCHPAD_REF_WIDTH / axisXRange).coerceIn(0.25f, 2.5f)
        }
    }

    private var residualDx = 0f
    private var residualDy = 0f
    private var residualVScroll = 0f
    private var residualHScroll = 0f
    private var lastButtons = 0
    private var lastRelEventTimeMs = NO_EVENT_TIME
    private var lastRelRawDx = 0f
    private var lastRelRawDy = 0f

    private var tpActivePointerId = -1
    private var tpLastX = 0f
    private var tpLastY = 0f
    private var tpTwoFingerActive = false
    private var tpLastAvgX = 0f
    private var tpLastAvgY = 0f

    @JvmOverloads
    fun onRelativeMove(
        rawDx: Float,
        rawDy: Float,
        buttons: Int,
        eventTimeMs: Long = NO_EVENT_TIME,
        isCompanionButtonEvent: Boolean = false
    ): MousePacket? {
        if (eventTimeMs != NO_EVENT_TIME) {
            if (isCompanionButtonEvent &&
                (rawDx != 0f || rawDy != 0f) &&
                eventTimeMs == lastRelEventTimeMs &&
                rawDx == lastRelRawDx &&
                rawDy == lastRelRawDy
            ) {
                return onButtonsOnly(buttons)
            }
            if (rawDx != 0f || rawDy != 0f) {
                lastRelEventTimeMs = eventTimeMs
                lastRelRawDx = rawDx
                lastRelRawDy = rawDy
            }
        } else {
            lastRelEventTimeMs = NO_EVENT_TIME
            lastRelRawDx = 0f
            lastRelRawDy = 0f
        }
        val scale = sensitivity.coerceIn(0.25f, 4.0f)
        residualDx += rawDx * scale
        residualDy += rawDy * scale
        return flushPointerDelta(buttons)
    }

    fun onButtonsOnly(buttons: Int): MousePacket? {
        if (buttons == lastButtons) return null
        lastButtons = buttons
        return MousePacket(buttons, 0, 0, 0, 0)
    }

    fun onScroll(rawVScroll: Float, rawHScroll: Float, buttons: Int): MousePacket? {
        val sign = if (naturalScroll) -1f else 1f
        residualVScroll += rawVScroll * sign
        residualHScroll += rawHScroll * sign

        val v = truncate(residualVScroll).toInt().coerceIn(-127, 127)
        val h = truncate(residualHScroll).toInt().coerceIn(-127, 127)
        residualVScroll -= v
        residualHScroll -= h

        val buttonsChanged = buttons != lastButtons
        lastButtons = buttons
        if (v == 0 && h == 0 && !buttonsChanged) return null
        return MousePacket(buttons, 0, 0, v, h)
    }

    fun onTouchpadSingleDown(pointerId: Int, x: Float, y: Float, buttons: Int): MousePacket? {
        tpActivePointerId = pointerId
        tpLastX = x
        tpLastY = y
        tpTwoFingerActive = false
        return onButtonsOnly(buttons)
    }

    fun onTouchpadSingleMove(
        pointerId: Int,
        x: Float,
        y: Float,
        touchpadScale: Float,
        buttons: Int
    ): MousePacket? {
        if (tpActivePointerId != pointerId || tpTwoFingerActive) {
            tpActivePointerId = pointerId
            tpLastX = x
            tpLastY = y
            tpTwoFingerActive = false
            return onButtonsOnly(buttons)
        }
        val dx = (x - tpLastX) * touchpadScale
        val dy = (y - tpLastY) * touchpadScale
        tpLastX = x
        tpLastY = y
        return onRelativeMove(dx, dy, buttons)
    }

    fun onTouchpadTwoFingerMove(
        avgX: Float,
        avgY: Float,
        scrollScale: Float,
        buttons: Int
    ): MousePacket? {
        if (!tpTwoFingerActive) {
            tpTwoFingerActive = true
            tpActivePointerId = -1
            tpLastAvgX = avgX
            tpLastAvgY = avgY
            return onButtonsOnly(buttons)
        }
        val dx = (avgX - tpLastAvgX) * scrollScale
        val dy = (avgY - tpLastAvgY) * scrollScale
        tpLastAvgX = avgX
        tpLastAvgY = avgY
        return onScroll(dy, -dx, buttons)
    }

    fun onTouchpadPointerReset(buttons: Int): MousePacket? {
        tpActivePointerId = -1
        tpTwoFingerActive = false
        return onButtonsOnly(buttons)
    }

    fun onCancel(): MousePacket? {
        val hadButtons = lastButtons != 0
        reset()
        return if (hadButtons) MousePacket(0, 0, 0, 0, 0) else null
    }

    fun reset() {
        residualDx = 0f
        residualDy = 0f
        residualVScroll = 0f
        residualHScroll = 0f
        lastButtons = 0
        lastRelEventTimeMs = NO_EVENT_TIME
        lastRelRawDx = 0f
        lastRelRawDy = 0f
        tpActivePointerId = -1
        tpTwoFingerActive = false
    }

    private fun flushPointerDelta(buttons: Int): MousePacket? {
        val buttonsChanged = buttons != lastButtons
        lastButtons = buttons

        val dx = truncate(residualDx).toInt().coerceIn(-32767, 32767)
        val dy = truncate(residualDy).toInt().coerceIn(-32767, 32767)
        residualDx -= dx
        residualDy -= dy

        if (dx == 0 && dy == 0 && !buttonsChanged) return null
        return MousePacket(buttons, dx, dy, 0, 0)
    }
}
