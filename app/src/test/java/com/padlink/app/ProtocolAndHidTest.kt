package com.padlink.app

import android.content.ClipData
import android.content.Intent
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.padlink.app.host.HostSessionService
import com.padlink.app.host.isHostExitShortcut
import com.padlink.app.net.LanDiscovery
import com.padlink.app.net.QrPairing
import com.padlink.app.protocol.EntrySnapAligner
import com.padlink.app.protocol.HidKeyMapper
import com.padlink.app.protocol.HidKeyboardState
import com.padlink.app.protocol.HostEdgeGate
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.protocol.PointerMotionProcessor
import com.padlink.app.protocol.ReturnEdgeDetector
import com.padlink.app.receiver.UhidUserService
import com.padlink.app.ui.EdgeTriggerOverlay
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.FileDescriptor

class ProtocolAndHidTest {

    @Test
    fun uhidCreate2LayoutMatchesLinuxKernelHeader() {
        val desc = PadLinkProtocol.MOUSE_REPORT_DESC
        val req = PadLinkProtocol.buildUhidCreate2Req(
            name = "PadLink Mouse",
            vendorId = 0x18D1,
            productId = 0x504C,
            reportDesc = desc,
            byteOrder = ByteOrder.LITTLE_ENDIAN
        )

        assertEquals(280 + desc.size, req.size)
        val buf = ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(PadLinkProtocol.UHID_CREATE2, buf.getInt(0))
        assertEquals(desc.size.toShort(), buf.getShort(260))
        assertEquals(PadLinkProtocol.BUS_VIRTUAL, buf.getShort(262))
        assertEquals(0x18D1, buf.getInt(264))
        assertEquals(0x504C, buf.getInt(268))
        assertEquals(0, buf.getInt(272))
        assertEquals(0, buf.getInt(276))
        assertArrayEquals(desc, req.copyOfRange(280, req.size))
    }

    @Test
    fun uhidInput2AndControlRepliesMatchLinuxKernelHeader() {
        val report = PadLinkProtocol.encodeMouseReport(
            buttons = 0x09,
            dx = -1420,
            dy = 9876,
            vscroll = 2,
            hscroll = -1
        )
        assertEquals(PadLinkProtocol.MOUSE_REPORT_SIZE, report.size)
        assertEquals(0x09, PadLinkProtocol.decodeMouseButtons(report))
        assertEquals(-1420, PadLinkProtocol.decodeMouseDx(report))
        assertEquals(9876, PadLinkProtocol.decodeMouseDy(report))

        val req = PadLinkProtocol.buildUhidInput2Req(report, ByteOrder.LITTLE_ENDIAN)
        assertEquals(6 + 7, req.size)
        val buf = ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(PadLinkProtocol.UHID_INPUT2, buf.getInt(0))
        assertEquals(7.toShort(), buf.getShort(4))
        assertArrayEquals(report, req.copyOfRange(6, req.size))

        val destroy = PadLinkProtocol.buildUhidDestroyReq(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4, destroy.size)
        assertEquals(PadLinkProtocol.UHID_DESTROY, ByteBuffer.wrap(destroy).order(ByteOrder.LITTLE_ENDIAN).getInt(0))

        val getReply = PadLinkProtocol.buildUhidGetReportReply(reqId = 42, byteOrder = ByteOrder.LITTLE_ENDIAN)
        assertEquals(12, getReply.size)
        val gBuf = ByteBuffer.wrap(getReply).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(PadLinkProtocol.UHID_GET_REPORT_REPLY, gBuf.getInt(0))
        assertEquals(42, gBuf.getInt(4))
        assertEquals(PadLinkProtocol.UHID_ERR_IO, gBuf.getShort(8))
        assertEquals(0.toShort(), gBuf.getShort(10))

        val setReply = PadLinkProtocol.buildUhidSetReportReply(reqId = 99, err = 0.toShort(), byteOrder = ByteOrder.LITTLE_ENDIAN)
        assertEquals(10, setReply.size)
        val sBuf = ByteBuffer.wrap(setReply).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(PadLinkProtocol.UHID_SET_REPORT_REPLY, sBuf.getInt(0))
        assertEquals(99, sBuf.getInt(4))
        assertEquals(0.toShort(), sBuf.getShort(8))
    }

    @Test
    fun snapReportsClampToNearestCornerAndJumpExactly() {
        // Left-top quadrant (entryX=30, entryY=400 on 3000x2000) -> clamp (-32767,-32767), jump (+30,+400)
        val (cornerTL, jumpTL) = PadLinkProtocol.computeSnapReports(30, 400, 3000, 2000)
        assertEquals(-32767, PadLinkProtocol.decodeMouseDx(cornerTL))
        assertEquals(-32767, PadLinkProtocol.decodeMouseDy(cornerTL))
        assertNotNull(jumpTL)
        assertEquals(30, PadLinkProtocol.decodeMouseDx(jumpTL!!))
        assertEquals(400, PadLinkProtocol.decodeMouseDy(jumpTL))

        // Right-bottom quadrant (entryX=2970, entryY=1600 on 3000x2000) -> clamp (+32767,+32767), jump (-29,-399)
        val (cornerRB, jumpRB) = PadLinkProtocol.computeSnapReports(2970, 1600, 3000, 2000)
        assertEquals(32767, PadLinkProtocol.decodeMouseDx(cornerRB))
        assertEquals(32767, PadLinkProtocol.decodeMouseDy(cornerRB))
        assertNotNull(jumpRB)
        assertEquals(-29, PadLinkProtocol.decodeMouseDx(jumpRB!!))
        assertEquals(-399, PadLinkProtocol.decodeMouseDy(jumpRB))

        // Exact origin needs no second jump report
        val (_, jumpZero) = PadLinkProtocol.computeSnapReports(0, 0, 3000, 2000)
        assertNull(jumpZero)
    }

    @Test
    fun edgeEnterPayloadSupportsAlignedAndLegacyFormats() {
        val aligned = PadLinkProtocol.encodeEdgeEnter(PadLinkProtocol.EDGE_LEFT, 0.5f)
        assertEquals(2, aligned.size)
        val decAligned = PadLinkProtocol.decodeEdgeEnter(aligned)
        assertEquals(PadLinkProtocol.EDGE_LEFT, decAligned.returnEdge)
        assertNotNull(decAligned.yRatio)
        assertEquals(0.5f, decAligned.yRatio!!, 0.01f)

        val legacy = PadLinkProtocol.encodeEdgeEnter(PadLinkProtocol.EDGE_RIGHT, null)
        assertEquals(1, legacy.size)
        val decLegacy = PadLinkProtocol.decodeEdgeEnter(legacy)
        assertEquals(PadLinkProtocol.EDGE_RIGHT, decLegacy.returnEdge)
        assertNull(decLegacy.yRatio)
    }

    @Test
    fun frameRoundTripPreservesTypeAndPayload() {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        val payload = "你好 PadLink".toByteArray(Charsets.UTF_8)

        PadLinkProtocol.writeFrame(out, PadLinkProtocol.MSG_CLIPBOARD, payload)
        val decoded = PadLinkProtocol.readFrame(DataInputStream(ByteArrayInputStream(baos.toByteArray())))

        assertEquals(PadLinkProtocol.MSG_CLIPBOARD, decoded.type)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun keyboardStateTracksModifiersSixKeyRolloverAndOverflowPromotion() {
        val state = HidKeyboardState()

        val ctrlDown = state.onKey(KeyEvent.KEYCODE_CTRL_LEFT, true)
        assertNotNull(ctrlDown)
        assertEquals(HidKeyMapper.MOD_LEFT_CTRL.toByte(), ctrlDown!![0])

        val cDown = state.onKey(KeyEvent.KEYCODE_C, true)
        assertNotNull(cDown)
        assertEquals(HidKeyMapper.MOD_LEFT_CTRL.toByte(), cDown!![0])
        assertEquals(0x06.toByte(), cDown[2]) // 'C' = 0x04 + 2

        // Duplicate press produces no redundant report
        assertNull(state.onKey(KeyEvent.KEYCODE_C, true))

        val cUp = state.onKey(KeyEvent.KEYCODE_C, false)
        assertNotNull(cUp)
        assertEquals(0.toByte(), cUp!![2])

        state.reset()

        // Press 7 keys: first 6 fill slots, 7th queues without redundant report
        val sevenKeys = listOf(
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_F,
            KeyEvent.KEYCODE_G
        )
        for (i in 0 until 6) {
            assertNotNull(state.onKey(sevenKeys[i], true))
        }
        // 7th key overflows 6KRO report (report unchanged -> null)
        assertNull(state.onKey(KeyEvent.KEYCODE_G, true))

        // Releasing A promotes G into the 6-key report
        val afterReleaseA = state.onKey(KeyEvent.KEYCODE_A, false)
        assertNotNull(afterReleaseA)
        val usages = (2..7).map { afterReleaseA!![it].toInt() and 0xFF }
        assertTrue(usages.contains(HidKeyMapper.toHidUsage(KeyEvent.KEYCODE_G)))
        assertFalse(usages.contains(HidKeyMapper.toHidUsage(KeyEvent.KEYCODE_A)))

        val cleared = state.reset()
        assertArrayEquals(ByteArray(PadLinkProtocol.KEYBOARD_REPORT_SIZE), cleared)
    }

    @Test
    fun inputDeviceFilterHandlesMultiModeMouseTouchpadStylusAndTouchscreen() {
        // Multi-mode Bluetooth mouse advertising SOURCE_MOUSE | SOURCE_JOYSTICK (like SPK7328)
        val multiModeMouseSource = InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_JOYSTICK
        assertTrue(InputDeviceFilter.isAllowedMouseEvent(multiModeMouseSource, MotionEvent.TOOL_TYPE_MOUSE))

        // Captured relative mouse event
        assertTrue(InputDeviceFilter.isAllowedMouseEvent(InputDevice.SOURCE_MOUSE_RELATIVE, MotionEvent.TOOL_TYPE_UNKNOWN))

        // Keyboard-folio touchpad emitting SOURCE_MOUSE with TOOL_TYPE_FINGER
        assertTrue(InputDeviceFilter.isAllowedMouseEvent(InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_FINGER))

        // Pure joystick without mouse capability must be rejected
        assertFalse(InputDeviceFilter.isAllowedMouseEvent(InputDevice.SOURCE_JOYSTICK, MotionEvent.TOOL_TYPE_MOUSE))

        // Stylus & touchscreen finger must be rejected from mouse forwarding
        assertFalse(InputDeviceFilter.isAllowedMouseEvent(InputDevice.SOURCE_STYLUS, MotionEvent.TOOL_TYPE_STYLUS))
        assertFalse(InputDeviceFilter.isAllowedMouseEvent(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER))

        // Touchscreen finger and stylus trigger instant exit back to host
        assertTrue(InputDeviceFilter.isTouchscreenOrStylusExit(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER))
        assertTrue(InputDeviceFilter.isTouchscreenOrStylusExit(InputDevice.SOURCE_STYLUS, MotionEvent.TOOL_TYPE_STYLUS))
        assertFalse(InputDeviceFilter.isTouchscreenOrStylusExit(InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE))
    }

    @Test
    fun discoveryBeaconParsesValidAndRejectsInvalid() {
        val parsed = LanDiscovery.parseBeacon("PADLINK|2|OPPO Pad 3 Pro|27189", "192.168.43.1", 1234L)
        assertNotNull(parsed)
        assertEquals("OPPO Pad 3 Pro", parsed!!.name)
        assertEquals("192.168.43.1", parsed.ip)
        assertEquals(27189, parsed.port)

        assertNull(LanDiscovery.parseBeacon("OTHER|1|foo|27189", "192.168.43.1", 1234L))
    }

    @Test
    fun qrPairingRoundTripsMultiIpAndFallbacks() {
        val uri = QrPairing.encodeUri(
            ips = listOf("192.168.43.1", "10.0.0.8"),
            port = 27189,
            name = "OPPO Pad 3 Pro"
        )
        val decoded = QrPairing.decodeUri(uri)
        assertNotNull(decoded)
        assertEquals(listOf("192.168.43.1", "10.0.0.8"), decoded!!.ips)
        assertEquals(27189, decoded.port)
        assertEquals("OPPO Pad 3 Pro", decoded.name)

        val plainIp = QrPairing.decodeUri("192.168.1.20")
        assertNotNull(plainIp)
        assertEquals(listOf("192.168.1.20"), plainIp!!.ips)
        assertEquals(PadLinkProtocol.CONTROL_PORT, plainIp.port)

        val hostPort = QrPairing.decodeUri("192.168.1.20:28000")
        assertNotNull(hostPort)
        assertEquals(28000, hostPort!!.port)

        assertNull(QrPairing.decodeUri("https://example.com"))
        assertNull(QrPairing.decodeUri("padlink://v1?ips=not_an_ip&port=27189"))
    }

    @Test
    fun returnEdgeDetectorRespectsCooldownDragDirectionAndThreshold() {
        val detector = ReturnEdgeDetector(cooldownMs = 400L, pushThreshold = 30)
        detector.onEnterRemote(PadLinkProtocol.EDGE_LEFT, nowMs = 1000L)
        detector.onEdgeHover(true)

        // Within cooldown: must not trigger even with strong push left
        assertFalse(detector.onMouseDeltaX(-50, buttonsDown = 0, nowMs = 1200L))

        // Drag protection: holding left mouse button must never trigger and clears accumulation
        assertFalse(detector.onMouseDeltaX(-20, buttonsDown = 0, nowMs = 1450L))
        assertFalse(detector.onMouseDeltaX(-60, buttonsDown = 1, nowMs = 1480L))
        assertFalse(detector.onMouseDeltaX(-15, buttonsDown = 0, nowMs = 1490L))

        // After cooldown: pushing right (into receiver screen) must not trigger
        assertFalse(detector.onMouseDeltaX(40, buttonsDown = 0, nowMs = 1500L))

        // Pushing left accumulates and cancels if user reverses
        assertFalse(detector.onMouseDeltaX(-20, buttonsDown = 0, nowMs = 1550L))
        assertFalse(detector.onMouseDeltaX(5, buttonsDown = 0, nowMs = 1560L))
        assertFalse(detector.onMouseDeltaX(-20, buttonsDown = 0, nowMs = 1570L))

        // Reaching threshold triggers exactly once
        assertTrue(detector.onMouseDeltaX(-10, buttonsDown = 0, nowMs = 1580L))
        assertFalse(detector.onMouseDeltaX(-50, buttonsDown = 0, nowMs = 1600L))

        // Re-entering on RIGHT edge works symmetrically
        detector.onEnterRemote(PadLinkProtocol.EDGE_RIGHT, nowMs = 2000L)
        detector.onEdgeHover(true)
        assertFalse(detector.onMouseDeltaX(15, buttonsDown = 0, nowMs = 2500L))
        assertTrue(detector.onMouseDeltaX(15, buttonsDown = 0, nowMs = 2520L))
    }

    @Test
    fun edgeStripCornerDeadzoneAndYRatioWorkAcrossScreenSizes() {
        // Large tablet screen (2120px height, 216px deadzone) -> strip spans [216, 1904)
        val tablet = EdgeTriggerOverlay.computeStripBounds(2120, 216)
        assertEquals(216, tablet.topY)
        assertEquals(2120 - 432, tablet.height)

        // Small window clamps deadzone to 20% of height each side
        val small = EdgeTriggerOverlay.computeStripBounds(500, 200)
        assertEquals(100, small.topY)
        assertEquals(300, small.height)

        // Y ratio maps strip midpoint to 0.5f and clamps out-of-range coordinates
        assertEquals(0.5f, EdgeTriggerOverlay.computeYRatio(tablet.height / 2f, tablet.topY, 2120), 0.01f)
        assertEquals(0f, EdgeTriggerOverlay.computeYRatio(-500f, tablet.topY, 2120), 0.001f)
        assertEquals(1f, EdgeTriggerOverlay.computeYRatio(5000f, tablet.topY, 2120), 0.001f)
    }

    @Test
    fun oppositeEdgeSwapsLeftAndRight() {
        assertEquals(PadLinkProtocol.EDGE_RIGHT, PadLinkProtocol.oppositeEdge(PadLinkProtocol.EDGE_LEFT))
        assertEquals(PadLinkProtocol.EDGE_LEFT, PadLinkProtocol.oppositeEdge(PadLinkProtocol.EDGE_RIGHT))
    }

    @Test
    fun hostCaptureActivityIsTaskIsolatedFromMainActivity() {
        val flags = HostSessionService.CAPTURE_LAUNCH_FLAGS
        assertTrue((flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue((flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0)
        assertTrue((flags and Intent.FLAG_ACTIVITY_NO_USER_ACTION) != 0)
        assertTrue((flags and Intent.FLAG_ACTIVITY_NO_ANIMATION) != 0)

        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).firstOrNull { it.exists() }
        assertNotNull("AndroidManifest.xml should exist for task-isolation regression check", manifestFile)

        val xml = manifestFile!!.readText()
        val captureBlock = Regex("<activity[^>]*android:name=\"\\.host\\.HostControlActivity\"[^>]*/>")
            .find(xml)?.value
        assertNotNull("HostControlActivity declaration must exist in AndroidManifest.xml", captureBlock)
        assertTrue(captureBlock!!.contains("android:launchMode=\"singleInstance\""))
        assertTrue(captureBlock.contains("android:taskAffinity=\"\""))
        assertTrue(captureBlock.contains("android:excludeFromRecents=\"true\""))
        assertTrue(captureBlock.contains("android:autoRemoveFromRecents=\"true\""))
    }

    @Test
    fun pointerMotionProcessorPreservesFractionalResidualsSensitivityAndScrollPolarity() {
        val proc = PointerMotionProcessor(sensitivity = 1.5f, naturalScroll = false)

        // Sub-pixel residual accumulation across two micro-moves
        val p1 = proc.onRelativeMove(0.5f, 0.5f, buttons = 0) // 0.75 -> truncated 0
        assertNull(p1)
        val p2 = proc.onRelativeMove(0.5f, 0.5f, buttons = 0) // 1.50 -> emits 1, residual 0.5
        assertNotNull(p2)
        assertEquals(1, p2!!.dx)
        assertEquals(1, p2.dy)

        // Button press with attached movement emits combined packet in one frame
        val clickMove = proc.onRelativeMove(2f, -4f, buttons = 1)
        assertNotNull(clickMove)
        assertEquals(1, clickMove!!.buttons)
        assertEquals(3, clickMove.dx)
        assertEquals(-5, clickMove.dy)

        // Standard vs natural scroll polarity
        val stdScroll = proc.onScroll(rawVScroll = 2f, rawHScroll = -1f, buttons = 1)
        assertNotNull(stdScroll)
        assertEquals(2, stdScroll!!.vscroll)
        assertEquals(-1, stdScroll.hscroll)

        proc.naturalScroll = true
        val natScroll = proc.onScroll(rawVScroll = 2f, rawHScroll = -1f, buttons = 1)
        assertNotNull(natScroll)
        assertEquals(-2, natScroll!!.vscroll)
        assertEquals(1, natScroll.hscroll)

        // Cancel clears held buttons
        val cancelled = proc.onCancel()
        assertNotNull(cancelled)
        assertEquals(0, cancelled!!.buttons)
        assertNull(proc.onCancel())
    }

    @Test
    fun pointerMotionProcessorConvertsAbsoluteTouchpadWithoutCursorJumps() {
        assertTrue(InputDeviceFilter.isAbsoluteTouchpadEvent(InputDevice.SOURCE_TOUCHPAD))
        assertFalse(InputDeviceFilter.isAbsoluteTouchpadEvent(InputDevice.SOURCE_MOUSE_RELATIVE))
        assertFalse(InputDeviceFilter.isAbsoluteTouchpadEvent(InputDevice.SOURCE_MOUSE))

        val proc = PointerMotionProcessor(sensitivity = 1.0f, naturalScroll = false)
        val scale = PointerMotionProcessor.computeTouchpadScale(2400f) // 0.5f
        assertEquals(0.5f, scale, 0.001f)

        // Finger landing at absolute (1800, 900) must NOT emit a flying cursor jump
        assertNull(proc.onTouchpadSingleDown(pointerId = 0, x = 1800f, y = 900f, buttons = 0))

        // Dragging +20, -10 on 2400-wide pad scales to +10, -5
        val move = proc.onTouchpadSingleMove(pointerId = 0, x = 1820f, y = 890f, touchpadScale = scale, buttons = 0)
        assertNotNull(move)
        assertEquals(10, move!!.dx)
        assertEquals(-5, move.dy)

        // Transitioning to 2-finger scroll anchors cleanly without jump, then scrolls
        assertNull(proc.onTouchpadTwoFingerMove(avgX = 1000f, avgY = 500f, scrollScale = 0.05f, buttons = 0))
        val scroll = proc.onTouchpadTwoFingerMove(avgX = 1000f, avgY = 460f, scrollScale = 0.05f, buttons = 0)
        assertNotNull(scroll)
        assertEquals(-2, scroll!!.vscroll)
        assertEquals(0, scroll.dx)

        // Lifting back to 1 finger re-anchors without jumping
        assertNull(proc.onTouchpadPointerReset(buttons = 0))
        assertNull(proc.onTouchpadSingleMove(pointerId = 1, x = 300f, y = 200f, touchpadScale = scale, buttons = 0))
        val afterReanchor = proc.onTouchpadSingleMove(pointerId = 1, x = 310f, y = 204f, touchpadScale = scale, buttons = 0)
        assertNotNull(afterReanchor)
        assertEquals(5, afterReanchor!!.dx)
        assertEquals(2, afterReanchor.dy)
    }

    @Test
    fun hostEdgeGatePreventsBounceBackWithoutSwallowingFreshCrossings() {
        val gate = HostEdgeGate(returnCooldownMs = 650L)

        // 1) Non-edge entry (button): first edge crossing after cooldown works immediately
        gate.onCaptureExited(nowMs = 1000L, enteredByEdge = false)
        assertFalse(gate.onEdgeHover(inEdge = true, nowMs = 1200L)) // cooldown active
        assertTrue(gate.onEdgeHover(inEdge = true, nowMs = 1700L))  // first hit works!

        // 2) Edge entry where cursor already left strip before strip saw hover: first hit works
        gate.onCaptureExited(nowMs = 2000L, enteredByEdge = true)
        assertTrue(gate.onEdgeHover(inEdge = true, nowMs = 2800L))

        // 3) Edge entry where cursor stays parked inside strip during cooldown: requires exit first
        gate.onCaptureExited(nowMs = 3000L, enteredByEdge = true)
        assertFalse(gate.onEdgeHover(inEdge = true, nowMs = 3100L)) // observed parked in cooldown
        assertFalse(gate.onEdgeHover(inEdge = true, nowMs = 3800L)) // still parked -> blocked
        assertFalse(gate.onEdgeHover(inEdge = false, nowMs = 3850L)) // user pulled away
        assertTrue(gate.onEdgeHover(inEdge = true, nowMs = 3900L))  // deliberate re-entry succeeds
    }

    @Test
    fun clipboardSyncTrackerDeduplicatesBidirectionalEchoAndAllowsManualForce() {
        val tracker = PadLinkProtocol.ClipboardSyncTracker()

        // First outgoing succeeds, immediate duplicate auto-sync is suppressed
        val first = tracker.prepareOutgoing("Hello PadLink", force = false)
        assertNotNull(first)
        assertNull(tracker.prepareOutgoing("Hello PadLink", force = false))

        // Manual force always sends even when unchanged
        assertNotNull(tracker.prepareOutgoing("Hello PadLink", force = true))

        // Receiving remote text suppresses echoing the exact same text back
        tracker.recordRemoteReceived("From Receiver")
        assertNull(tracker.prepareOutgoing("From Receiver", force = false))

        // New local copy transmits immediately
        assertNotNull(tracker.prepareOutgoing("New Local Copy", force = false))

        // Empty or oversized payload rejected
        assertNull(tracker.prepareOutgoing("", force = true))
        assertNull(tracker.prepareOutgoing("a".repeat(PadLinkProtocol.MAX_PAYLOAD_SIZE + 1), force = true))

        // Reset clears dedup memory on reconnect
        tracker.reset()
        assertNotNull(tracker.prepareOutgoing("New Local Copy", force = false))
    }

    @Test
    fun densityScaledSnapReportsPreventHighDpiOvershoot() {
        val scale = PadLinkProtocol.computeCursorPixelPerCount(density = 2.0f, pointerSpeed = 0)
        assertEquals(2.0f, scale, 0.001f)
        val fastScale = PadLinkProtocol.computeCursorPixelPerCount(density = 2.0f, pointerSpeed = 4)
        assertEquals(4.0f, fastScale, 0.001f)

        val (_, jump) = PadLinkProtocol.computeSnapReports(
            entryX = 40,
            entryY = 1000,
            screenWidth = 3000,
            screenHeight = 2000,
            pixelPerCount = scale
        )
        assertNotNull(jump)
        assertEquals(20, PadLinkProtocol.decodeMouseDx(jump!!))
        assertEquals(500, PadLinkProtocol.decodeMouseDy(jump))
    }

    @Test
    fun uhidClipboardSignatureMatcherCoversAndroid9Through15AndAidlUsesOneway() {
        val api34Get = UhidUserService.buildGetPrimaryClipArgs(
            arrayOf(String::class.java, String::class.java, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
            pkg = "com.android.shell",
            userId = 0,
            deviceId = 0
        )
        assertNotNull(api34Get)
        assertEquals(4, api34Get!!.size)
        assertEquals("com.android.shell", api34Get[0])

        val api31Get = UhidUserService.buildGetPrimaryClipArgs(
            arrayOf(String::class.java, String::class.java, Int::class.javaPrimitiveType!!),
            pkg = "com.android.shell",
            userId = 0,
            deviceId = 0
        )
        assertNotNull(api31Get)
        assertEquals(3, api31Get!!.size)

        val api34Set = UhidUserService.buildSetPrimaryClipArgs(
            arrayOf(
                ClipData::class.java,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!
            ),
            clip = null,
            pkg = "com.android.shell",
            userId = 0,
            deviceId = 0
        )
        assertNotNull(api34Set)
        assertEquals(5, api34Set!!.size)

        val aidlFile = listOf(
            File("src/main/aidl/com/padlink/app/IUhidService.aidl"),
            File("app/src/main/aidl/com/padlink/app/IUhidService.aidl")
        ).firstOrNull { it.exists() }
        assertNotNull("IUhidService.aidl must exist", aidlFile)
        val aidl = aidlFile!!.readText()
        assertTrue(aidl.contains("oneway void writeMouse(in byte[] report) = 2;"))
        assertTrue(aidl.contains("oneway void writeKeyboard(in byte[] report) = 3;"))
        assertTrue(aidl.contains("oneway void releaseAll() = 4;"))
        assertTrue(aidl.contains("String readClipboard() = 7;"))
        assertTrue(aidl.contains("boolean writeClipboard(String text) = 8;"))
    }

    @Test
    fun pointerMotionProcessorDeduplicatesSameTimestampCompanionClickDelta() {
        val proc = PointerMotionProcessor(sensitivity = 1.0f, naturalScroll = false)

        // 1000Hz mouse steady motion: two ACTION_MOVE events in the same millisecond with identical (dx, dy)
        // must BOTH be preserved (isCompanionButtonEvent = false never deduplicates moves).
        val move1 = proc.onRelativeMove(2f, -1f, buttons = 0, eventTimeMs = 900L, isCompanionButtonEvent = false)
        assertNotNull(move1)
        assertEquals(2, move1!!.dx)
        assertEquals(-1, move1.dy)

        val move2 = proc.onRelativeMove(2f, -1f, buttons = 0, eventTimeMs = 900L, isCompanionButtonEvent = false)
        assertNotNull(move2)
        assertEquals(2, move2!!.dx)
        assertEquals(-1, move2.dy)

        // Same-sync ACTION_DOWN + companion ACTION_BUTTON_PRESS share eventTime and (dx, dy): must not double-apply
        val down = proc.onRelativeMove(6f, -4f, buttons = 1, eventTimeMs = 1000L, isCompanionButtonEvent = false)
        assertNotNull(down)
        assertEquals(1, down!!.buttons)
        assertEquals(6, down.dx)
        assertEquals(-4, down.dy)

        val pressCompanion = proc.onRelativeMove(
            6f,
            -4f,
            buttons = 1,
            eventTimeMs = 1000L,
            isCompanionButtonEvent = true
        )
        assertNull(pressCompanion)

        // Same-sync ACTION_UP + companion ACTION_BUTTON_RELEASE with updated button mask suppresses
        // duplicate delta while still emitting the button-only change packet
        val releaseFirst = proc.onRelativeMove(4f, 2f, buttons = 1, eventTimeMs = 1016L, isCompanionButtonEvent = false)
        assertNotNull(releaseFirst)
        assertEquals(4, releaseFirst!!.dx)
        assertEquals(2, releaseFirst.dy)

        val releaseCompanion = proc.onRelativeMove(
            4f,
            2f,
            buttons = 0,
            eventTimeMs = 1016L,
            isCompanionButtonEvent = true
        )
        assertNotNull(releaseCompanion)
        assertEquals(0, releaseCompanion!!.buttons)
        assertEquals(0, releaseCompanion.dx)
        assertEquals(0, releaseCompanion.dy)

        // Standalone button packet at a different timestamp preserves its attached movement
        val standaloneBtnMove = proc.onRelativeMove(
            4f,
            2f,
            buttons = 2,
            eventTimeMs = 1032L,
            isCompanionButtonEvent = true
        )
        assertNotNull(standaloneBtnMove)
        assertEquals(2, standaloneBtnMove!!.buttons)
        assertEquals(4, standaloneBtnMove.dx)
        assertEquals(2, standaloneBtnMove.dy)

        // Reset clears dedup state so the same timestamp/delta is accepted in a fresh session
        proc.reset()
        val afterReset = proc.onRelativeMove(
            4f,
            2f,
            buttons = 0,
            eventTimeMs = 1032L,
            isCompanionButtonEvent = true
        )
        assertNotNull(afterReset)
        assertEquals(4, afterReset!!.dx)
        assertEquals(2, afterReset.dy)
    }

    @Test
    fun touchpadTwoFingerLiftReanchorsRemainingFingerWithoutJumpOrDroppedFrame() {
        val proc = PointerMotionProcessor(sensitivity = 1.0f, naturalScroll = false)
        val scale = PointerMotionProcessor.computeTouchpadScale(2400f) // 0.5f

        // Two-finger scroll session
        assertNull(proc.onTouchpadTwoFingerMove(avgX = 800f, avgY = 500f, scrollScale = 0.05f, buttons = 0))
        val scroll = proc.onTouchpadTwoFingerMove(avgX = 800f, avgY = 460f, scrollScale = 0.05f, buttons = 0)
        assertNotNull(scroll)
        assertEquals(-2, scroll!!.vscroll)

        // ACTION_POINTER_UP with 1 remaining finger immediately re-anchors via onTouchpadSingleDown
        assertNull(proc.onTouchpadSingleDown(pointerId = 1, x = 920f, y = 480f, buttons = 0))

        // Very first single-finger ACTION_MOVE immediately emits exact relative delta (no dropped frame, no jump)
        val firstMove = proc.onTouchpadSingleMove(pointerId = 1, x = 940f, y = 492f, touchpadScale = scale, buttons = 0)
        assertNotNull(firstMove)
        assertEquals(10, firstMove!!.dx)
        assertEquals(6, firstMove.dy)
    }

    @Test
    fun entrySnapAlignerBuffersPureMoveFlushesOnButtonOrScrollAndSupportsCancel() {
        val aligner = EntrySnapAligner()
        val jump = PadLinkProtocol.encodeMouseReport(0, dx = 30, dy = 400)

        // 1) Pure movement inside 45ms window is buffered and merged into one report on timeout
        val gen1 = aligner.beginAlign(jump)
        assertNotNull(gen1)
        assertTrue(aligner.isPending())

        val m1 = aligner.onMouseReport(PadLinkProtocol.encodeMouseReport(0, dx = 5, dy = -10))
        assertTrue(m1.reportsToSend.isEmpty())
        assertFalse(m1.cancelScheduledTimeout)

        val m2 = aligner.onMouseReport(PadLinkProtocol.encodeMouseReport(0, dx = -2, dy = 15))
        assertTrue(m2.reportsToSend.isEmpty())
        assertFalse(m2.cancelScheduledTimeout)

        // Stale generation timeout is ignored
        assertNull(aligner.onTimeout(gen1!! - 1))

        // Matching generation timeout emits single merged jump + buffered report
        val merged = aligner.onTimeout(gen1)
        assertNotNull(merged)
        assertFalse(aligner.isPending())
        assertEquals(0, PadLinkProtocol.decodeMouseButtons(merged!!))
        assertEquals(33, PadLinkProtocol.decodeMouseDx(merged))
        assertEquals(405, PadLinkProtocol.decodeMouseDy(merged))

        // Once alignment finishes, mouse reports pass straight through
        val passthrough = PadLinkProtocol.encodeMouseReport(0, dx = 7, dy = -3)
        val direct = aligner.onMouseReport(passthrough)
        assertEquals(1, direct.reportsToSend.size)
        assertFalse(direct.cancelScheduledTimeout)
        assertArrayEquals(passthrough, direct.reportsToSend[0])

        // 2) Button press during window cancels timeout and flushes [mergedMove, clickReport] in order
        val gen2 = aligner.beginAlign(PadLinkProtocol.encodeMouseReport(0, dx = 20, dy = 100))
        assertNotNull(gen2)
        assertTrue(aligner.onMouseReport(PadLinkProtocol.encodeMouseReport(0, dx = 4, dy = -5)).reportsToSend.isEmpty())

        val click = PadLinkProtocol.encodeMouseReport(1, dx = 0, dy = 0)
        val flushedOnClick = aligner.onMouseReport(click)
        assertTrue(flushedOnClick.cancelScheduledTimeout)
        assertFalse(aligner.isPending())
        assertEquals(2, flushedOnClick.reportsToSend.size)
        assertEquals(24, PadLinkProtocol.decodeMouseDx(flushedOnClick.reportsToSend[0]))
        assertEquals(95, PadLinkProtocol.decodeMouseDy(flushedOnClick.reportsToSend[0]))
        assertArrayEquals(click, flushedOnClick.reportsToSend[1])
        assertNull(aligner.onTimeout(gen2!!))

        // 3) Scroll during window also flushes immediately
        val gen3 = aligner.beginAlign(PadLinkProtocol.encodeMouseReport(0, dx = -15, dy = 50))
        assertNotNull(gen3)
        val scroll = PadLinkProtocol.encodeMouseReport(0, dx = 0, dy = 0, vscroll = -2)
        val flushedOnScroll = aligner.onMouseReport(scroll)
        assertTrue(flushedOnScroll.cancelScheduledTimeout)
        assertEquals(2, flushedOnScroll.reportsToSend.size)
        assertEquals(-15, PadLinkProtocol.decodeMouseDx(flushedOnScroll.reportsToSend[0]))
        assertEquals(50, PadLinkProtocol.decodeMouseDy(flushedOnScroll.reportsToSend[0]))
        assertArrayEquals(scroll, flushedOnScroll.reportsToSend[1])
        assertNull(aligner.onTimeout(gen3!!))

        // 4) cancel() clears pending window and buffered deltas
        val gen4 = aligner.beginAlign(PadLinkProtocol.encodeMouseReport(0, dx = 10, dy = 20))
        assertNotNull(gen4)
        aligner.onMouseReport(PadLinkProtocol.encodeMouseReport(0, dx = 8, dy = 8))
        aligner.cancel()
        assertFalse(aligner.isPending())
        assertNull(aligner.onTimeout(gen4!!))

        // Null or zero-delta jump does not enter pending state
        assertNull(aligner.beginAlign(null))
        assertNull(aligner.beginAlign(PadLinkProtocol.EMPTY_MOUSE_REPORT))
    }

    @Suppress("unused")
    private class FakeClipboardService {
        val getCalls = mutableListOf<String>()
        val setCalls = mutableListOf<String>()

        fun getPrimaryClip(pkg: String, attrTag: String?, userId: Int, deviceId: Int): Any? {
            getCalls += "4:$pkg:$userId:$deviceId"
            // Simulate AOSP ClipboardService silently returning null on package mismatch
            return if (pkg == "android") "FromColorOS15" else null
        }

        fun getPrimaryClip(pkg: String, attrTag: String?, userId: Int): Any? {
            getCalls += "3:$pkg:$userId"
            return "LegacyClip"
        }

        fun setPrimaryClip(clip: ClipData?, pkg: String, attrTag: String?, userId: Int, deviceId: Int) {
            setCalls += "5:$pkg:$userId:$deviceId"
            if (pkg == "com.android.shell") {
                throw SecurityException("package mismatch")
            }
        }

        fun setPrimaryClip(clip: ClipData?, pkg: String, attrTag: String?, userId: Int) {
            setCalls += "4:$pkg:$userId"
        }
    }

    @Test
    fun uhidClipboardOverloadSortingFallbackExtractionAndSilentNullRetryWork() {
        val fake = FakeClipboardService()

        // Methods are sorted by parameter count descending so Android 14/15 overloads match first
        val getMethods = UhidUserService.sortClipboardMethodsByArityDesc(fake.javaClass.methods, "getPrimaryClip")
        assertEquals(listOf(4, 3), getMethods.map { it.parameterTypes.size })

        val setMethods = UhidUserService.sortClipboardMethodsByArityDesc(fake.javaClass.methods, "setPrimaryClip")
        assertEquals(listOf(5, 4), setMethods.map { it.parameterTypes.size })

        // Silent null on first package candidate must NOT abort early; retries next candidate and succeeds
        val read = UhidUserService.tryReadClipboardFromService(
            svc = fake,
            pkgCandidates = arrayOf("com.android.shell", "android"),
            userId = 0,
            deviceId = 0
        ) { it as? String }
        assertEquals("FromColorOS15", read)
        assertEquals(listOf("4:com.android.shell:0:0", "4:android:0:0"), fake.getCalls)

        // Write tries 5-arg overload first and falls back to next package candidate on SecurityException
        val wrote = UhidUserService.tryWriteClipboardToService(
            svc = fake,
            clip = null,
            pkgCandidates = arrayOf("com.android.shell", "android"),
            userId = 0,
            deviceId = 0
        )
        assertTrue(wrote)
        assertEquals(listOf("5:com.android.shell:0:0", "5:android:0:0"), fake.setCalls)

        // Pure text extraction priority: plainText -> coercedText -> htmlText -> uriText + size guard
        assertEquals("plain", UhidUserService.extractClipboardText("plain", "coerced", "<b>html</b>", "https://a"))
        assertEquals("coerced", UhidUserService.extractClipboardText("", "coerced", "<b>html</b>", "https://a"))
        assertEquals("<b>html</b>", UhidUserService.extractClipboardText(null, "", "<b>html</b>", "https://a"))
        assertEquals("https://a", UhidUserService.extractClipboardText(null, null, "", "https://a"))
        assertNull(UhidUserService.extractClipboardText(null, null, null, null))
        assertNull(
            UhidUserService.extractClipboardText(
                plainText = "x".repeat(PadLinkProtocol.MAX_PAYLOAD_SIZE + 1)
            )
        )
    }

    @Test
    fun silentEdgeSwitchPreservesHostEdgeGateAntiBounceCooldown() {
        val gate = HostEdgeGate(returnCooldownMs = 650L)
        gate.onCaptureExited(nowMs = 5000L, enteredByEdge = true)

        // Cursor observed parked inside edge strip during cooldown -> arms requireExitBeforeReenter
        assertFalse(gate.onEdgeHover(inEdge = true, nowMs = 5100L))

        // Silent edge switch (EdgeTriggerOverlay.show calls hide(notifyExit = false)) does NOT emit onEdgeHover(false),
        // so cooldown anti-bounce protection stays intact even after cooldown window expires
        assertFalse(gate.onEdgeHover(inEdge = true, nowMs = 5800L))

        // Only a genuine cursor exit followed by deliberate re-entry unlocks crossing
        assertFalse(gate.onEdgeHover(inEdge = false, nowMs = 5850L))
        assertTrue(gate.onEdgeHover(inEdge = true, nowMs = 5900L))

        // Source-level regression guard verifying EdgeTriggerOverlay.show uses silent hide(notifyExit = false)
        val overlayFile = listOf(
            File("src/main/java/com/padlink/app/ui/EdgeTriggerOverlay.kt"),
            File("app/src/main/java/com/padlink/app/ui/EdgeTriggerOverlay.kt")
        ).firstOrNull { it.exists() }
        assertNotNull("EdgeTriggerOverlay.kt should exist", overlayFile)
        val src = overlayFile!!.readText()
        assertTrue(src.contains("fun hide(notifyExit: Boolean = true)"))
        assertTrue(src.contains("hide(notifyExit = false)"))
    }

    @Test
    fun continuousEdgeMovesArmOnceAndCancellationAllowsReentry() {
        val gate = HostEdgeGate()
        assertTrue(gate.onEdgeHover(true, 1000L))
        for (ms in 1001L..1100L) assertFalse(gate.onEdgeHover(true, ms))
        assertFalse(gate.onEdgeHover(false, 1101L))
        assertTrue(gate.onEdgeHover(true, 1102L))
        gate.cancelDwell()
        assertTrue(gate.onEdgeHover(true, 1103L))
        gate.onCaptureExited(1110L, enteredByEdge = true)
        assertFalse(gate.onEdgeHover(true, 1120L))
        gate.cancelDwell()
        assertFalse(gate.onEdgeHover(true, 1400L))
    }

    @Test
    fun hostEdgeGateUnlocksImmediatelyAfterExplicitExitForFastBackAndForth() {
        val gate = HostEdgeGate() // default 220ms cooldown
        gate.onCaptureExited(nowMs = 1000L, enteredByEdge = true)

        // Immediately parked at edge inside cooldown -> blocked
        assertFalse(gate.onEdgeHover(inEdge = true, nowMs = 1030L))

        // User pulls cursor out of the edge strip into host screen -> unlocks immediately
        assertFalse(gate.onEdgeHover(inEdge = false, nowMs = 1060L))

        // Immediate deliberate swipe back to edge (even before 220ms) succeeds with zero sticky wall
        assertTrue(gate.onEdgeHover(inEdge = true, nowMs = 1120L))
    }

    @Test
    fun returnEdgeDetectorTunedDefaultsAreSnappyWhileGuardingEntryAndDrag() {
        val detector = ReturnEdgeDetector() // default 140ms cooldown, 12 push threshold
        detector.onEnterRemote(PadLinkProtocol.EDGE_LEFT, nowMs = 1000L)
        detector.onEdgeHover(true)

        // Entry snap window (<140ms) is still protected while parked at edge
        assertFalse(detector.onMouseDeltaX(-40, buttonsDown = 0, nowMs = 1100L))

        // Dragging across return edge is still blocked after cooldown
        assertFalse(detector.onMouseDeltaX(-40, buttonsDown = 1, nowMs = 1180L))

        // Deliberate push after 140ms triggers snappily at 12 counts
        assertFalse(detector.onMouseDeltaX(-8, buttonsDown = 0, nowMs = 1190L))
        assertTrue(detector.onMouseDeltaX(-4, buttonsDown = 0, nowMs = 1200L))

        // Leaving the return edge clears entry cooldown early for instant deliberate return
        detector.onEnterRemote(PadLinkProtocol.EDGE_LEFT, nowMs = 2000L)
        detector.onEdgeHover(true)
        assertFalse(detector.onMouseDeltaX(-30, buttonsDown = 0, nowMs = 2030L))
        detector.onEdgeHover(false)
        detector.onEdgeHover(true)
        assertTrue(detector.onMouseDeltaX(-14, buttonsDown = 0, nowMs = 2060L))
    }

    @Test
    fun uhidClipboardCacheHitsInSingleCallAndRecoversOnFailure() {
        val fake = FakeClipboardService()
        val readCache = UhidUserService.ClipboardMethodCache()
        val writeCache = UhidUserService.ClipboardMethodCache()

        // First read discovers ("android", 4-arg) in 2 calls and caches it
        val firstRead = UhidUserService.tryReadClipboardFromService(
            svc = fake,
            pkgCandidates = arrayOf("com.android.shell", "android"),
            userId = 0,
            deviceId = 0,
            cache = readCache
        ) { it as? String }
        assertEquals("FromColorOS15", firstRead)
        assertEquals(2, fake.getCalls.size)

        // Second read hits cached (4-arg, "android") in a SINGLE call
        fake.getCalls.clear()
        val secondRead = UhidUserService.tryReadClipboardFromService(
            svc = fake,
            pkgCandidates = arrayOf("com.android.shell", "android"),
            userId = 0,
            deviceId = 0,
            cache = readCache
        ) { it as? String }
        assertEquals("FromColorOS15", secondRead)
        assertEquals(listOf("4:android:0:0"), fake.getCalls)

        // First write discovers (5-arg, "android") in 2 calls; second write hits in 1 call
        assertTrue(
            UhidUserService.tryWriteClipboardToService(
                svc = fake,
                clip = null,
                pkgCandidates = arrayOf("com.android.shell", "android"),
                userId = 0,
                deviceId = 0,
                cache = writeCache
            )
        )
        assertEquals(2, fake.setCalls.size)
        fake.setCalls.clear()
        assertTrue(
            UhidUserService.tryWriteClipboardToService(
                svc = fake,
                clip = null,
                pkgCandidates = arrayOf("com.android.shell", "android"),
                userId = 0,
                deviceId = 0,
                cache = writeCache
            )
        )
        assertEquals(listOf("5:android:0:0"), fake.setCalls)

        // Cache mismatch / failure recovers transparently via full scan
        val brokenMethod = FakeClipboardService::class.java.methods.first {
            it.name == "setPrimaryClip" && it.parameterTypes.size == 5
        }
        writeCache.put(FakeClipboardService::class.java, brokenMethod, "com.android.shell")
        fake.setCalls.clear()
        assertTrue(
            UhidUserService.tryWriteClipboardToService(
                svc = fake,
                clip = null,
                pkgCandidates = arrayOf("com.android.shell", "android"),
                userId = 0,
                deviceId = 0,
                cache = writeCache
            )
        )
        assertEquals(listOf("5:com.android.shell:0:0", "5:android:0:0"), fake.setCalls)
    }

    @Test
    fun zeroActivityOverlayCaptureAndNonBlockingReturnInvariants() {
        fun locate(rel: String): File {
            return listOf(File(rel), File("app/$rel")).first { it.exists() }
        }

        val overlayCaptureSrc = locate("src/main/java/com/padlink/app/host/HostCaptureOverlay.kt").readText()
        assertTrue(overlayCaptureSrc.contains("FLAG_ALT_FOCUSABLE_IM"))
        assertTrue(overlayCaptureSrc.contains("SOFT_INPUT_STATE_UNCHANGED"))
        assertTrue(overlayCaptureSrc.contains("onFallbackToActivity"))
        assertTrue(overlayCaptureSrc.contains("requestPointerCapture()"))

        val edgeOverlaySrc = locate("src/main/java/com/padlink/app/ui/EdgeTriggerOverlay.kt").readText()
        assertTrue(edgeOverlaySrc.contains("fun suspend(notifyExit: Boolean = true)"))

        val receiverSrc = locate("src/main/java/com/padlink/app/receiver/ReceiverService.kt").readText()
        val returnMsgIdx = receiverSrc.indexOf("PadLinkProtocol.MSG_RETURN_HOST")
        val exitSessionIdx = receiverSrc.indexOf("exitRemoteSession(output, alreadyReleased = true)")
        assertTrue("MSG_RETURN_HOST must be written before exitRemoteSession", returnMsgIdx in 1 until exitSessionIdx)
        assertTrue(receiverSrc.contains("scheduleAsyncClipboardSync"))
        assertTrue(receiverSrc.contains("scheduleAsyncClipboardWrite"))

        // Tier 1 slim zero-touch-block overlay invariants
        assertTrue(overlayCaptureSrc.contains("FLAG_NOT_TOUCH_MODAL"))
        assertTrue(overlayCaptureSrc.contains("FLAG_WATCH_OUTSIDE_TOUCH"))
        assertTrue(overlayCaptureSrc.contains("MotionEvent.ACTION_OUTSIDE"))
        assertTrue(overlayCaptureSrc.contains("upgradeToFullscreenOverlayInPlace"))
    }

    @Test
    fun copyOrCutKeyboardReportDetectionTriggersFastClipboardSync() {
        val state = HidKeyboardState()
        state.onKey(KeyEvent.KEYCODE_CTRL_LEFT, true)
        val ctrlC = state.onKey(KeyEvent.KEYCODE_C, true)!!
        assertTrue(PadLinkProtocol.isCopyOrCutKeyboardReport(ctrlC))

        state.onKey(KeyEvent.KEYCODE_C, false)
        val ctrlX = state.onKey(KeyEvent.KEYCODE_X, true)!!
        assertTrue(PadLinkProtocol.isCopyOrCutKeyboardReport(ctrlX))

        // Ctrl+Shift+C (terminal copy) also triggers fast sync
        state.onKey(KeyEvent.KEYCODE_X, false)
        state.onKey(KeyEvent.KEYCODE_SHIFT_LEFT, true)
        val ctrlShiftC = state.onKey(KeyEvent.KEYCODE_C, true)!!
        assertTrue(PadLinkProtocol.isCopyOrCutKeyboardReport(ctrlShiftC))

        // Ctrl+Alt+C or plain C or Ctrl+V must NOT trigger copy sync
        state.onKey(KeyEvent.KEYCODE_ALT_LEFT, true)
        assertFalse(PadLinkProtocol.isCopyOrCutKeyboardReport(state.buildReport()))

        state.reset()
        assertFalse(PadLinkProtocol.isCopyOrCutKeyboardReport(state.onKey(KeyEvent.KEYCODE_C, true)!!))
        state.reset()
        state.onKey(KeyEvent.KEYCODE_CTRL_RIGHT, true)
        assertFalse(PadLinkProtocol.isCopyOrCutKeyboardReport(state.onKey(KeyEvent.KEYCODE_V, true)!!))
    }

    @Test
    fun uhidClipboardCacheDoesNotRescanOverloadsForNonTextClipData() {
        val fake = FakeClipboardService()
        val cache = UhidUserService.ClipboardMethodCache()

        // Prime cache with valid text read
        assertEquals(
            "FromColorOS15",
            UhidUserService.tryReadClipboardFromService(
                svc = fake,
                pkgCandidates = arrayOf("com.android.shell", "android"),
                cache = cache
            ) { it as? String }
        )

        // Now simulate a valid non-text ClipData (e.g., copied image): extractText returns null.
        // Cached (method, pkg) returns non-null rawClip, so it must NOT rescan other overloads!
        fake.getCalls.clear()
        val nonText = UhidUserService.tryReadClipboardFromService(
            svc = fake,
            pkgCandidates = arrayOf("com.android.shell", "android"),
            cache = cache
        ) { null }
        assertNull(nonText)
        assertEquals(listOf("4:android:0:0"), fake.getCalls)
    }

    @Test
    fun edgeStripWidthSupportsNarrowHostAndWiderReceiverReturnStrip() {
        val hostPx = EdgeTriggerOverlay.computeStripWidthPx(EdgeTriggerOverlay.DEFAULT_HOST_STRIP_WIDTH_DP, density = 3f)
        val recvPx = EdgeTriggerOverlay.computeStripWidthPx(EdgeTriggerOverlay.DEFAULT_RECEIVER_RETURN_STRIP_WIDTH_DP, density = 3f)
        assertEquals(9, hostPx)
        assertEquals(15, recvPx)
        assertTrue(recvPx > hostPx)
        assertEquals(6, EdgeTriggerOverlay.computeStripWidthPx(1f, density = 1f))
        assertTrue(EdgeTriggerOverlay.DEFAULT_HOST_CORNER_DEADZONE_DP < 40f)
        assertTrue(EdgeTriggerOverlay.DEFAULT_RECEIVER_CORNER_DEADZONE_DP < EdgeTriggerOverlay.DEFAULT_HOST_CORNER_DEADZONE_DP)
    }

    @Test
    fun noBlueEdgeLineInCaptureOverlaysAndActivities() {
        fun locate(rel: String): File {
            return listOf(File(rel), File("app/$rel")).first { it.exists() }
        }
        val files = listOf(
            "src/main/java/com/padlink/app/host/HostCaptureOverlay.kt",
            "src/main/java/com/padlink/app/host/HostControlActivity.kt",
            "src/main/java/com/padlink/app/extend/DeskCapture.kt",
            "src/main/java/com/padlink/app/extend/DeskCaptureActivity.kt"
        )
        for (rel in files) {
            val src = locate(rel).readText()
            assertFalse("$rel must not contain blue line color", src.contains("#AA4D9EFF"))
            assertFalse("$rel must not contain edgeGlow", src.contains("edgeGlow"))
        }
    }

    @Test
    fun hostExitShortcutIgnoresAutoRepeatAndNonExitKeys() {
        assertTrue(isHostExitShortcut(KeyEvent.ACTION_DOWN, 0, true, true, KeyEvent.KEYCODE_Q))
        assertTrue(isHostExitShortcut(KeyEvent.ACTION_DOWN, 0, true, true, KeyEvent.KEYCODE_SPACE))
        // Holding the combo down must not call onExitRequested repeatedly.
        assertFalse(isHostExitShortcut(KeyEvent.ACTION_DOWN, 1, true, true, KeyEvent.KEYCODE_Q))
        assertFalse(isHostExitShortcut(KeyEvent.ACTION_UP, 0, true, true, KeyEvent.KEYCODE_Q))
        assertFalse(isHostExitShortcut(KeyEvent.ACTION_DOWN, 0, false, true, KeyEvent.KEYCODE_Q))
        assertFalse(isHostExitShortcut(KeyEvent.ACTION_DOWN, 0, true, false, KeyEvent.KEYCODE_Q))
        assertFalse(isHostExitShortcut(KeyEvent.ACTION_DOWN, 0, true, true, KeyEvent.KEYCODE_V))
    }

    @Test
    fun uhidDeviceOpenerClosesEveryOpenedFdOnFailure() {
        val closed = ArrayList<FileDescriptor>()
        val first = FileDescriptor()
        val second = FileDescriptor()
        var opened = 0
        val openedFds = listOf(first, second)

        // Keyboard CREATE2 write fails: both the mouse and keyboard fds must be closed.
        val writeError = runCatching {
            UhidUserService.UhidDeviceOpener.openBoth(
                open = { openedFds[opened++] },
                writeCreate = { fd, _ -> if (fd === second) throw IllegalStateException("ENODEV") },
                mouseCreate = ByteArray(4),
                keyboardCreate = ByteArray(4),
                close = { closed.add(it) }
            )
        }
        assertTrue(writeError.isFailure)
        assertEquals(listOf(first, second), closed)

        // Second open fails: the first fd must be closed.
        closed.clear()
        opened = 0
        val openError = runCatching {
            UhidUserService.UhidDeviceOpener.openBoth(
                open = { if (opened == 0) openedFds[0].also { opened++ } else throw IllegalStateException("EBUSY") },
                writeCreate = { _, _ -> },
                mouseCreate = ByteArray(4),
                keyboardCreate = ByteArray(4),
                close = { closed.add(it) }
            )
        }
        assertTrue(openError.isFailure)
        assertEquals(listOf(first), closed)

        // Success path returns both fds and closes nothing.
        closed.clear()
        opened = 0
        val (m, k) = UhidUserService.UhidDeviceOpener.openBoth(
            open = { openedFds[opened++] },
            writeCreate = { _, _ -> },
            mouseCreate = ByteArray(4),
            keyboardCreate = ByteArray(4),
            close = { closed.add(it) }
        )
        assertTrue(m === first && k === second)
        assertTrue(closed.isEmpty())
    }
}
