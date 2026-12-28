package com.padlink.app

import android.content.ClipData
import android.content.Intent
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.padlink.app.host.HostSessionService
import com.padlink.app.net.LanDiscovery
import com.padlink.app.net.QrPairing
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
}
