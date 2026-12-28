package com.padlink.app.protocol

/**
 * Pure state machine deciding when mouse movement against the receiver's return edge
 * should seamlessly hand control back to the host tablet.
 * Includes cooldown guard and drag protection (never crosses while any mouse button is held).
 */
class ReturnEdgeDetector(
    private val cooldownMs: Long = 400L,
    private val pushThreshold: Int = 28
) {
    private var returnEdge: Byte = PadLinkProtocol.EDGE_LEFT
    private var enteredAtMs: Long = 0L
    private var atEdge: Boolean = false
    private var pushAccum: Int = 0
    private var triggered: Boolean = false

    fun onEnterRemote(edge: Byte, nowMs: Long) {
        returnEdge = edge
        enteredAtMs = nowMs
        atEdge = false
        pushAccum = 0
        triggered = false
    }

    fun onEdgeHover(inEdgeZone: Boolean) {
        atEdge = inEdgeZone
        if (!inEdgeZone) {
            pushAccum = 0
        }
    }

    /**
     * Feed signed horizontal mouse delta and active button mask from a HID mouse report.
     * Returns true once when the user intentionally pushes across the return edge while not dragging.
     */
    fun onMouseDeltaX(dx: Int, buttonsDown: Int = 0, nowMs: Long): Boolean {
        if (triggered || !atEdge) return false
        if (buttonsDown != 0) {
            // Drag protection: holding any mouse button never triggers edge return
            pushAccum = 0
            return false
        }
        if (nowMs - enteredAtMs < cooldownMs) {
            pushAccum = 0
            return false
        }

        val towardReturn = when (returnEdge) {
            PadLinkProtocol.EDGE_LEFT -> -dx
            PadLinkProtocol.EDGE_RIGHT -> dx
            else -> 0
        }

        if (towardReturn > 0) {
            pushAccum += towardReturn
            if (pushAccum >= pushThreshold) {
                triggered = true
                pushAccum = 0
                return true
            }
        } else if (towardReturn < 0) {
            // Moving back into receiver screen cancels push intent
            pushAccum = 0
        }
        return false
    }
}
