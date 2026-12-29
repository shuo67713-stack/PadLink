package com.padlink.app.extend

import com.padlink.app.protocol.MousePacket
import com.padlink.app.protocol.PointerMotionProcessor

internal data class DeskPointerUpdate(
    val nx: Float,
    val ny: Float,
    val buttons: Int,
    val hScroll: Float,
    val vScroll: Float,
    val returned: Boolean,
    val cursorMoved: Boolean
)

/**
 * Pure state machine mapping host relative mouse & folio-touchpad motion onto the
 * independent extended virtual display with DPI scaling, entry anti-bounce, drag
 * protection, and symmetric edge return.
 */
internal class DeskPointerController {
    private val motion = PointerMotionProcessor()
    private var active = false
    private var left = false
    private var maxX = 1f
    private var maxY = 1f
    private var x = 0f
    private var y = 0f
    private var pixelPerCount = 1f
    private var entryZonePx = 28f
    private var returnPushThresholdPx = 18f
    private var returnGuardUntilMs = 0L
    private var leftEntryZone = false
    private var returnPushAccum = 0f
    private var lastButtons = 0

    val normalizedX: Float get() = (x / maxX).coerceIn(0f, 1f)
    val normalizedY: Float get() = (y / maxY).coerceIn(0f, 1f)
    val isActive: Boolean get() = active

    /**
     * @param center land in the middle of the extended display instead of at the
     *   matching edge. Used by non-edge entries (hotkey fling / button) where there
     *   is no crossing momentum to continue, so the cursor must not start inside the
     *   return zone and the anti-bounce guard must not apply.
     */
    fun enter(
        left: Boolean,
        yRatio: Float,
        width: Int,
        height: Int,
        pixelPerCount: Float,
        sensitivity: Float,
        naturalScroll: Boolean,
        nowMs: Long,
        center: Boolean = false
    ): Pair<Float, Float> {
        val safeW = width.coerceAtLeast(2)
        val safeH = height.coerceAtLeast(2)
        maxX = (safeW - 1).toFloat()
        maxY = (safeH - 1).toFloat()
        this.left = left
        this.pixelPerCount = if (pixelPerCount.isFinite()) pixelPerCount.coerceIn(0.5f, 8f) else 1f
        val insetPx = maxOf(8f, minOf(20f, safeW * 0.007f)).coerceAtMost(maxX * 0.25f)
        x = if (center) maxX * 0.5f else if (left) maxX - insetPx else insetPx
        val safeYRatio = if (yRatio.isFinite()) yRatio.coerceIn(0f, 1f) else 0.5f
        y = if (center) maxY * 0.5f else maxY * safeYRatio
        entryZonePx = maxOf(28f, insetPx * 2.5f)
        returnPushThresholdPx = maxOf(18f, 10f * maxOf(1f, this.pixelPerCount))
        returnGuardUntilMs = nowMs + RETURN_GUARD_MS
        leftEntryZone = center
        returnPushAccum = 0f
        lastButtons = 0
        motion.sensitivity = if (sensitivity.isFinite()) sensitivity.coerceIn(0.25f, 4f) else 1f
        motion.naturalScroll = naturalScroll
        motion.reset()
        active = true
        return normalizedX to normalizedY
    }

    fun onRelativeMove(
        rawDx: Float,
        rawDy: Float,
        buttons: Int,
        nowMs: Long,
        eventTimeMs: Long = PointerMotionProcessor.NO_EVENT_TIME,
        isCompanionButtonEvent: Boolean = false
    ): DeskPointerUpdate? {
        if (!active || !rawDx.isFinite() || !rawDy.isFinite()) return null
        val packet = motion.onRelativeMove(
            rawDx = rawDx * pixelPerCount,
            rawDy = rawDy * pixelPerCount,
            buttons = buttons and MOUSE_BUTTON_MASK,
            eventTimeMs = eventTimeMs,
            isCompanionButtonEvent = isCompanionButtonEvent
        ) ?: return null
        return applyPacket(packet, nowMs)
    }

    fun onScroll(rawVScroll: Float, rawHScroll: Float, buttons: Int): DeskPointerUpdate? {
        if (!active || !rawVScroll.isFinite() || !rawHScroll.isFinite()) return null
        val packet = motion.onScroll(rawVScroll, rawHScroll, buttons and MOUSE_BUTTON_MASK) ?: return null
        return applyPacket(packet, nowMs = Long.MAX_VALUE)
    }

    fun onTouchpadSingleDown(pointerId: Int, px: Float, py: Float, buttons: Int): DeskPointerUpdate? {
        if (!active || !px.isFinite() || !py.isFinite()) return null
        val packet = motion.onTouchpadSingleDown(pointerId, px, py, buttons and MOUSE_BUTTON_MASK) ?: return null
        return applyPacket(packet, nowMs = Long.MAX_VALUE)
    }

    fun onTouchpadSingleMove(
        pointerId: Int,
        px: Float,
        py: Float,
        touchpadScale: Float,
        buttons: Int,
        nowMs: Long
    ): DeskPointerUpdate? {
        if (!active || !px.isFinite() || !py.isFinite()) return null
        val safeScale = if (touchpadScale.isFinite()) touchpadScale.coerceIn(0.25f, 2.5f) else 1f
        val packet = motion.onTouchpadSingleMove(
            pointerId = pointerId,
            x = px,
            y = py,
            touchpadScale = safeScale * pixelPerCount,
            buttons = buttons and MOUSE_BUTTON_MASK
        ) ?: return null
        return applyPacket(packet, nowMs)
    }

    fun onTouchpadTwoFingerMove(
        avgX: Float,
        avgY: Float,
        scrollScale: Float,
        buttons: Int
    ): DeskPointerUpdate? {
        if (!active || !avgX.isFinite() || !avgY.isFinite()) return null
        val safeScale = if (scrollScale.isFinite()) scrollScale.coerceAtLeast(0.001f) else PointerMotionProcessor.TOUCHPAD_SCROLL_FACTOR
        val packet = motion.onTouchpadTwoFingerMove(avgX, avgY, safeScale, buttons and MOUSE_BUTTON_MASK) ?: return null
        return applyPacket(packet, nowMs = Long.MAX_VALUE)
    }

    fun onTouchpadPointerReset(buttons: Int): DeskPointerUpdate? {
        if (!active) return null
        val packet = motion.onTouchpadPointerReset(buttons and MOUSE_BUTTON_MASK) ?: return null
        return applyPacket(packet, nowMs = Long.MAX_VALUE)
    }

    fun onButtonsOnly(buttons: Int): DeskPointerUpdate? {
        if (!active) return null
        val packet = motion.onButtonsOnly(buttons and MOUSE_BUTTON_MASK) ?: return null
        return applyPacket(packet, nowMs = Long.MAX_VALUE)
    }

    fun onCancel(): DeskPointerUpdate? {
        if (!active) return null
        val packet = motion.onCancel()
        reset()
        return packet?.let {
            DeskPointerUpdate(normalizedX, normalizedY, 0, 0f, 0f, returned = true, cursorMoved = false)
        }
    }

    fun reset() {
        active = false
        leftEntryZone = false
        returnPushAccum = 0f
        lastButtons = 0
        motion.reset()
    }

    private fun applyPacket(packet: MousePacket, nowMs: Long): DeskPointerUpdate {
        val prevX = x
        val prevY = y
        val buttons = packet.buttons and MOUSE_BUTTON_MASK
        lastButtons = buttons

        val nextX = x + packet.dx
        val nextY = y + packet.dy

        if (packet.dx != 0) {
            val movingTowardReturn = if (left) packet.dx > 0 else packet.dx < 0
            if (!movingTowardReturn) {
                returnPushAccum = 0f
            }
            val crossingReturn = if (left) nextX > maxX else nextX < 0f
            if (crossingReturn) {
                val overshoot = if (left) nextX - maxX else -nextX
                x = if (left) maxX else 0f
                y = nextY.coerceIn(0f, maxY)
                if (buttons != 0) {
                    returnPushAccum = 0f
                } else if (!leftEntryZone && nowMs < returnGuardUntilMs) {
                    returnPushAccum = 0f
                } else {
                    returnPushAccum += overshoot
                    if (returnPushAccum >= returnPushThresholdPx) {
                        val rx = normalizedX
                        val ry = normalizedY
                        reset()
                        return DeskPointerUpdate(
                            nx = rx,
                            ny = ry,
                            buttons = 0,
                            hScroll = 0f,
                            vScroll = 0f,
                            returned = true,
                            cursorMoved = false
                        )
                    }
                }
            } else {
                x = nextX.coerceIn(0f, maxX)
                y = nextY.coerceIn(0f, maxY)
            }
            val distFromEntry = if (left) maxX - x else x
            if (distFromEntry > entryZonePx) {
                leftEntryZone = true
            }
        } else if (packet.dy != 0) {
            y = nextY.coerceIn(0f, maxY)
        }

        val moved = x != prevX || y != prevY
        return DeskPointerUpdate(
            nx = normalizedX,
            ny = normalizedY,
            buttons = buttons,
            hScroll = packet.hscroll.toFloat(),
            vScroll = packet.vscroll.toFloat(),
            returned = false,
            cursorMoved = moved
        )
    }

    companion object {
        const val RETURN_GUARD_MS = 120L
        private const val MOUSE_BUTTON_MASK = 7
    }
}
