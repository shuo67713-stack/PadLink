package com.padlink.app

import android.view.KeyEvent
import com.padlink.app.net.LanDiscovery
import com.padlink.app.net.QrPairing
import com.padlink.app.protocol.HidKeyMapper
import com.padlink.app.protocol.HidKeyboardState
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.protocol.ReturnEdgeDetector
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
    fun uhidInput2LayoutMatchesLinuxKernelHeader() {
        val report = PadLinkProtocol.encodeMouseReport(buttons = 1, dx = 12, dy = -7, vscroll = 1, hscroll = 0)
        val req = PadLinkProtocol.buildUhidInput2Req(report, ByteOrder.LITTLE_ENDIAN)

        assertEquals(6 + 5, req.size)
        val buf = ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(PadLinkProtocol.UHID_INPUT2, buf.getInt(0))
        assertEquals(5.toShort(), buf.getShort(4))
        assertArrayEquals(report, req.copyOfRange(6, req.size))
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
    fun keyboardStateTracksModifiersAndSixKeyRollover() {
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

        val cleared = state.reset()
        assertArrayEquals(ByteArray(PadLinkProtocol.KEYBOARD_REPORT_SIZE), cleared)
    }

    @Test
    fun discoveryBeaconParsesValidAndRejectsInvalid() {
        val parsed = LanDiscovery.parseBeacon("PADLINK|1|OPPO Pad 3 Pro|27189", "192.168.43.1", 1234L)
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
    fun returnEdgeDetectorRespectsCooldownDirectionAndThreshold() {
        val detector = ReturnEdgeDetector(cooldownMs = 400L, pushThreshold = 30)
        detector.onEnterRemote(PadLinkProtocol.EDGE_LEFT, nowMs = 1000L)
        detector.onEdgeHover(true)

        // Within cooldown: must not trigger even with strong push left
        assertFalse(detector.onMouseDeltaX(-50, nowMs = 1200L))

        // After cooldown: pushing right (into receiver screen) must not trigger
        assertFalse(detector.onMouseDeltaX(40, nowMs = 1500L))

        // Pushing left accumulates and cancels if user reverses
        assertFalse(detector.onMouseDeltaX(-20, nowMs = 1550L))
        assertFalse(detector.onMouseDeltaX(5, nowMs = 1560L))
        assertFalse(detector.onMouseDeltaX(-20, nowMs = 1570L))

        // Reaching threshold triggers exactly once
        assertTrue(detector.onMouseDeltaX(-10, nowMs = 1580L))
        assertFalse(detector.onMouseDeltaX(-50, nowMs = 1600L))

        // Re-entering on RIGHT edge works symmetrically
        detector.onEnterRemote(PadLinkProtocol.EDGE_RIGHT, nowMs = 2000L)
        detector.onEdgeHover(true)
        assertFalse(detector.onMouseDeltaX(15, nowMs = 2500L))
        assertTrue(detector.onMouseDeltaX(15, nowMs = 2520L))
    }

    @Test
    fun oppositeEdgeSwapsLeftAndRight() {
        assertEquals(PadLinkProtocol.EDGE_RIGHT, PadLinkProtocol.oppositeEdge(PadLinkProtocol.EDGE_LEFT))
        assertEquals(PadLinkProtocol.EDGE_LEFT, PadLinkProtocol.oppositeEdge(PadLinkProtocol.EDGE_RIGHT))
    }
}
