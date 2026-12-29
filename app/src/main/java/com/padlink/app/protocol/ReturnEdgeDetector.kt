package com.padlink.app.protocol

/**
 * Pure state machine deciding when mouse movement against the receiver's return edge
 * should seamlessly hand control back to the host tablet.
 * Includes cooldown guard and drag protection (never crosses while any mouse button is held).
 */
class ReturnEdgeDetector(
    private val cooldownMs: Long = 140L,
    private val pushThreshold: Int = 12
) {
    private var returnEdge: Byte = PadLinkProtocol.EDGE_LEFT
    private var enteredAtMs: Long = 0L
    private var atEdge: Boolean = false
    private var cooldownClearedByExit: Boolean = false
    private var pushAccum: Int = 0
    private var triggered: Boolean = false

    fun onEnterRemote(edge: Byte, nowMs: Long) {
        returnEdge = edge
        enteredAtMs = nowMs
        atEdge = false
        cooldownClearedByExit = false
        pushAccum = 0
        triggered = false
    }

    fun onEdgeHover(inEdgeZone: Boolean) {
        if (atEdge && !inEdgeZone) {
            // Cursor genuinely moved off the return edge into the receiver screen;
            // clear entry cooldown immediately so deliberate fast returns never hit a wall.
            cooldownClearedByExit = true
        }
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
        if (!cooldownClearedByExit && nowMs - enteredAtMs < cooldownMs) {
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

/**
 * Host-side edge re-entry guard after exiting remote control.
 * - Prevents immediate bounce-back when the cursor is still parked inside the edge strip
 *   during the return cooldown window.
 * - Never swallows the first crossing when the user exited from a non-edge entry (e.g. button)
 *   or already moved the cursor off the edge before the strip observed a hover.
 */
class HostEdgeGate(private val returnCooldownMs: Long = 220L) {
    private var dwellPending = false
    private var cooldownUntilMs: Long = 0L
    private var watchCooldownHover: Boolean = false
    private var requireExitBeforeReenter: Boolean = false

    fun onCaptureExited(nowMs: Long, enteredByEdge: Boolean) {
        dwellPending = false
        cooldownUntilMs = nowMs + returnCooldownMs
        watchCooldownHover = enteredByEdge
        requireExitBeforeReenter = false
    }

    /** True only on the first eligible hover. Moves must not postpone the deadline. */
    fun onEdgeHover(inEdge: Boolean, nowMs: Long): Boolean {
        if (!inEdge) {
            // Once the cursor genuinely exits the edge strip back into the host screen,
            // it can no longer bounce back accidentally; clear cooldown immediately so fast
            // back-and-forth crossings never hit a sticky wall.
            reset()
            return false
        }
        if (dwellPending) return false
        if (nowMs < cooldownUntilMs) {
            if (watchCooldownHover) {
                requireExitBeforeReenter = true
            }
            return false
        }
        watchCooldownHover = false
        dwellPending = !requireExitBeforeReenter
        return dwellPending
    }

    fun cancelDwell() { dwellPending = false }

    fun reset() {
        dwellPending = false
        cooldownUntilMs = 0L
        watchCooldownHover = false
        requireExitBeforeReenter = false
    }
}

/**
 * Result of feeding a raw HID mouse report into [EntrySnapAligner].
 * - [reportsToSend]: ordered 7-byte HID mouse reports to write to UHID immediately
 *   (empty while buffering pure movement during the 45ms velocity-reset window).
 * - [cancelScheduledTimeout]: true when an urgent button press or scroll forced an immediate
 *   flush so the caller can remove any scheduled delayed timeout callback.
 */
data class SnapMouseAction(
    val reportsToSend: List<ByteArray>,
    val cancelScheduledTimeout: Boolean = false
)

/**
 * Pure thread-safe state machine managing the 45ms async cursor-entry alignment window.
 *
 * After clamping the cursor to the nearest corner, Android's VelocityControl needs ~40-45ms
 * of silence before the scaled jump report so pointer acceleration resets cleanly.
 * - Pure mouse movement (no buttons, no scroll) arriving inside the window is accumulated
 *   instead of being sent at the corner, avoiding corner clipping and secondary overshoot.
 * - When the window expires, [onTimeout] produces a single merged report combining the
 *   scheduled jump with any buffered displacement.
 * - Any mouse button press or scroll inside the window immediately cancels the delay and
 *   flushes the merged jump+buffered displacement followed by the incoming action.
 */
class EntrySnapAligner {
    companion object {
        const val DEFAULT_VELOCITY_RESET_MS = 32L
    }

    private var generation: Int = 0
    private var pending: Boolean = false
    private var jumpDx: Int = 0
    private var jumpDy: Int = 0
    private var bufferedDx: Long = 0L
    private var bufferedDy: Long = 0L

    @Synchronized
    fun isPending(): Boolean = pending

    /**
     * Starts a new alignment window for [jumpReport], invalidating any previous window.
     * Returns a positive generation token when the caller should schedule [onTimeout],
     * or null when no jump report is required.
     */
    @Synchronized
    fun beginAlign(jumpReport: ByteArray?): Int? {
        generation++
        bufferedDx = 0L
        bufferedDy = 0L
        if (jumpReport == null || jumpReport.size != PadLinkProtocol.MOUSE_REPORT_SIZE) {
            pending = false
            jumpDx = 0
            jumpDy = 0
            return null
        }
        val dx = PadLinkProtocol.decodeMouseDx(jumpReport)
        val dy = PadLinkProtocol.decodeMouseDy(jumpReport)
        if (dx == 0 && dy == 0) {
            pending = false
            jumpDx = 0
            jumpDy = 0
            return null
        }
        jumpDx = dx
        jumpDy = dy
        pending = true
        return generation
    }

    /**
     * Feeds an incoming 7-byte HID mouse report from the host.
     * - Outside an active alignment window: forwards the report unchanged.
     * - Inside an active alignment window:
     *   - Pure movement (buttons == 0, vscroll == 0, hscroll == 0): buffers (dx, dy).
     *   - Button press or scroll: cancels the window and flushes [mergedJumpAndBuffer, report].
     */
    @Synchronized
    fun onMouseReport(report: ByteArray): SnapMouseAction {
        if (!pending) {
            return SnapMouseAction(listOf(report), cancelScheduledTimeout = false)
        }
        if (report.size != PadLinkProtocol.MOUSE_REPORT_SIZE) {
            return SnapMouseAction(emptyList(), cancelScheduledTimeout = false)
        }

        val buttons = PadLinkProtocol.decodeMouseButtons(report)
        val dx = PadLinkProtocol.decodeMouseDx(report)
        val dy = PadLinkProtocol.decodeMouseDy(report)
        val vscroll = report[5].toInt()
        val hscroll = report[6].toInt()

        if (buttons == 0 && vscroll == 0 && hscroll == 0) {
            bufferedDx += dx.toLong()
            bufferedDy += dy.toLong()
            return SnapMouseAction(emptyList(), cancelScheduledTimeout = false)
        }

        val mergedMove = buildMergedMoveLocked()
        clearPendingLocked()
        val out = if (mergedMove != null) {
            listOf(mergedMove, report)
        } else {
            listOf(report)
        }
        return SnapMouseAction(out, cancelScheduledTimeout = true)
    }

    /**
     * Invoked when the 45ms velocity-reset window expires for [expectedGeneration].
     * Returns the merged jump + buffered displacement report, or null if cancelled/superseded
     * or if the net displacement cancelled out to (0, 0).
     */
    @Synchronized
    fun onTimeout(expectedGeneration: Int): ByteArray? {
        if (!pending || expectedGeneration != generation) {
            return null
        }
        val mergedMove = buildMergedMoveLocked()
        clearPendingLocked()
        return mergedMove
    }

    /**
     * Cancels any active alignment window and clears buffered deltas.
     */
    @Synchronized
    fun cancel() {
        clearPendingLocked()
    }

    private fun buildMergedMoveLocked(): ByteArray? {
        val totalDx = clampDelta(jumpDx.toLong() + bufferedDx)
        val totalDy = clampDelta(jumpDy.toLong() + bufferedDy)
        if (totalDx == 0 && totalDy == 0) return null
        return PadLinkProtocol.encodeMouseReport(0, totalDx, totalDy)
    }

    private fun clearPendingLocked() {
        generation++
        pending = false
        jumpDx = 0
        jumpDy = 0
        bufferedDx = 0L
        bufferedDy = 0L
    }

    private fun clampDelta(value: Long): Int {
        return value.coerceIn(-32767L, 32767L).toInt()
    }
}
