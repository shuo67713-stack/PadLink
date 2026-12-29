package com.padlink.app.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Single source of truth for PadLink wire framing, HID descriptors, and Linux UHID packets.
 * Pure HID input + clipboard + edge signaling only (zero screen sharing / zero video stream).
 */
object PadLinkProtocol {
    const val CONTROL_PORT = 27189
    const val DISCOVERY_PORT = 27190
    const val DISCOVERY_MAGIC = "PADLINK"
    const val PROTOCOL_VERSION = 2

    const val MSG_MOUSE: Byte = 0x01
    const val MSG_KEYBOARD: Byte = 0x02
    const val MSG_CLIPBOARD: Byte = 0x03
    const val MSG_PING: Byte = 0x04
    const val MSG_PONG: Byte = 0x05
    const val MSG_RELEASE_ALL: Byte = 0x06
    const val MSG_EDGE_ENTER: Byte = 0x07
    const val MSG_RETURN_HOST: Byte = 0x08

    const val EDGE_LEFT: Byte = 1
    const val EDGE_RIGHT: Byte = 2

    fun oppositeEdge(edge: Byte): Byte = if (edge == EDGE_LEFT) EDGE_RIGHT else EDGE_LEFT

    // 7-byte 16-bit relative mouse report: [buttons, dx_lo, dx_hi, dy_lo, dy_hi, vscroll, hscroll]
    const val MOUSE_REPORT_SIZE = 7
    const val KEYBOARD_REPORT_SIZE = 8
    const val MAX_PAYLOAD_SIZE = 65535

    // Linux include/uapi/linux/uhid.h
    const val UHID_DESTROY = 1
    const val UHID_GET_REPORT = 9
    const val UHID_GET_REPORT_REPLY = 10
    const val UHID_CREATE2 = 11
    const val UHID_INPUT2 = 12
    const val UHID_SET_REPORT = 13
    const val UHID_SET_REPORT_REPLY = 14
    const val UHID_ERR_IO: Short = 5
    const val BUS_VIRTUAL: Short = 0x06

    const val VENDOR_ID = 0x18D1
    const val PRODUCT_ID_MOUSE = 0x504C
    const val PRODUCT_ID_KEYBOARD = 0x504D

    /**
     * 5-button, 16-bit relative X/Y (-32767..32767), vertical + horizontal wheel USB HID mouse descriptor.
     * Report format (7 bytes): [buttons, dx_lo, dx_hi, dy_lo, dy_hi, vscroll, hscroll]
     */
    val MOUSE_REPORT_DESC: ByteArray = byteArrayOf(
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x02,       // Usage (Mouse)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x09, 0x01,       // Usage (Pointer)
        0xA1.toByte(), 0x00, // Collection (Physical)
        0x05, 0x09,       // Usage Page (Buttons)
        0x19, 0x01,       // Usage Minimum (1)
        0x29, 0x05,       // Usage Maximum (5)
        0x15, 0x00,       // Logical Minimum (0)
        0x25, 0x01,       // Logical Maximum (1)
        0x95.toByte(), 0x05, // Report Count (5)
        0x75, 0x01,       // Report Size (1)
        0x81.toByte(), 0x02, // Input (Data, Variable, Absolute)
        0x95.toByte(), 0x01, // Report Count (1)
        0x75, 0x03,       // Report Size (3)
        0x81.toByte(), 0x01, // Input (Constant) padding
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x30,       // Usage (X)
        0x09, 0x31,       // Usage (Y)
        0x16, 0x01, 0x80.toByte(), // Logical Minimum (-32767)
        0x26, 0xFF.toByte(), 0x7F, // Logical Maximum (32767)
        0x95.toByte(), 0x02, // Report Count (2)
        0x75, 0x10,       // Report Size (16)
        0x81.toByte(), 0x06, // Input (Data, Variable, Relative)
        0x09, 0x38,       // Usage (Wheel)
        0x15, 0x81.toByte(), // Logical Minimum (-127)
        0x25, 0x7F,       // Logical Maximum (127)
        0x95.toByte(), 0x01, // Report Count (1)
        0x75, 0x08,       // Report Size (8)
        0x81.toByte(), 0x06, // Input (Data, Variable, Relative)
        0x05, 0x0C,       // Usage Page (Consumer)
        0x0A, 0x38, 0x02, // Usage (AC Pan / horizontal scroll)
        0x15, 0x81.toByte(), // Logical Minimum (-127)
        0x25, 0x7F,       // Logical Maximum (127)
        0x95.toByte(), 0x01, // Report Count (1)
        0x75, 0x08,       // Report Size (8)
        0x81.toByte(), 0x06, // Input (Data, Variable, Relative)
        0xC0.toByte(),    // End Collection
        0xC0.toByte()     // End Collection
    )

    /**
     * Standard 8-byte boot-compatible 6-key rollover keyboard descriptor.
     * Report format: [modifiers, 0x00, k0, k1, k2, k3, k4, k5]
     */
    val KEYBOARD_REPORT_DESC: ByteArray = byteArrayOf(
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x06,       // Usage (Keyboard)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x05, 0x07,       // Usage Page (Key Codes)
        0x19, 0xE0.toByte(), // Usage Minimum (224)
        0x29, 0xE7.toByte(), // Usage Maximum (231)
        0x15, 0x00,       // Logical Minimum (0)
        0x25, 0x01,       // Logical Maximum (1)
        0x75, 0x01,       // Report Size (1)
        0x95.toByte(), 0x08, // Report Count (8)
        0x81.toByte(), 0x02, // Input (Data, Variable, Absolute)
        0x75, 0x08,       // Report Size (8)
        0x95.toByte(), 0x01, // Report Count (1)
        0x81.toByte(), 0x01, // Input (Constant) reserved
        0x05, 0x08,       // Usage Page (LEDs)
        0x19, 0x01,       // Usage Minimum (1)
        0x29, 0x05,       // Usage Maximum (5)
        0x75, 0x01,       // Report Size (1)
        0x95.toByte(), 0x05, // Report Count (5)
        0x91.toByte(), 0x02, // Output (Data, Variable, Absolute)
        0x75, 0x03,       // Report Size (3)
        0x95.toByte(), 0x01, // Report Count (1)
        0x91.toByte(), 0x01, // Output (Constant) padding
        0x05, 0x07,       // Usage Page (Key Codes)
        0x19, 0x00,       // Usage Minimum (0)
        0x29, 0x65,       // Usage Maximum (101)
        0x15, 0x00,       // Logical Minimum (0)
        0x25, 0x65,       // Logical Maximum (101)
        0x75, 0x08,       // Report Size (8)
        0x95.toByte(), 0x06, // Report Count (6)
        0x81.toByte(), 0x00, // Input (Data, Array)
        0xC0.toByte()     // End Collection
    )

    val EMPTY_MOUSE_REPORT = ByteArray(MOUSE_REPORT_SIZE)
    val EMPTY_KEYBOARD_REPORT = ByteArray(KEYBOARD_REPORT_SIZE)

    data class Frame(val type: Byte, val payload: ByteArray)

    data class EdgeEnterPayload(val returnEdge: Byte, val yRatio: Float?)

    fun writeFrame(out: DataOutputStream, type: Byte, payload: ByteArray) {
        writeFrameNoFlush(out, type, payload)
        out.flush()
    }

    fun writeFrameNoFlush(out: DataOutputStream, type: Byte, payload: ByteArray) {
        require(payload.size <= MAX_PAYLOAD_SIZE) { "Payload too large: ${payload.size}" }
        out.writeByte(type.toInt())
        out.writeShort(payload.size)
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
    }

    /**
     * Losslessly merges two consecutive 7-byte HID mouse reports when their button masks are
     * identical and the summed axes fit within HID limits (int16 dx/dy, int8 vscroll/hscroll).
     * Never merges across button transitions so click/release coordinates remain exact.
     * Returns null when the two reports must stay separate.
     */
    fun tryCoalesceMouseReports(first: ByteArray, second: ByteArray): ByteArray? {
        if (first.size != MOUSE_REPORT_SIZE || second.size != MOUSE_REPORT_SIZE) return null
        val btn1 = decodeMouseButtons(first)
        val btn2 = decodeMouseButtons(second)
        if (btn1 != btn2) return null

        val dx = decodeMouseDx(first) + decodeMouseDx(second)
        val dy = decodeMouseDy(first) + decodeMouseDy(second)
        val vs = first[5].toInt() + second[5].toInt()
        val hs = first[6].toInt() + second[6].toInt()

        if (dx !in -32767..32767 || dy !in -32767..32767 || vs !in -127..127 || hs !in -127..127) {
            return null
        }
        return encodeMouseReport(btn1, dx, dy, vs, hs)
    }

    /**
     * Returns true when an 8-byte HID keyboard report represents Ctrl+C or Ctrl+X (without Alt/GUI),
     * used on the receiver to trigger an immediate low-latency clipboard pre-sync.
     */
    fun isCopyOrCutKeyboardReport(report: ByteArray): Boolean {
        if (report.size != KEYBOARD_REPORT_SIZE) return false
        val mods = report[0].toInt() and 0xFF
        val hasCtrl = (mods and (HidKeyMapper.MOD_LEFT_CTRL or HidKeyMapper.MOD_RIGHT_CTRL)) != 0
        val hasOtherDisallowed = (mods and (
            HidKeyMapper.MOD_LEFT_ALT or HidKeyMapper.MOD_RIGHT_ALT or
                HidKeyMapper.MOD_LEFT_GUI or HidKeyMapper.MOD_RIGHT_GUI
            )) != 0
        if (!hasCtrl || hasOtherDisallowed) return false
        for (i in 2 until KEYBOARD_REPORT_SIZE) {
            val usage = report[i].toInt() and 0xFF
            // HID Usage Page 0x07: 'C' = 0x06, 'X' = 0x1B
            if (usage == 0x06 || usage == 0x1B) return true
        }
        return false
    }

    fun readFrame(input: DataInputStream): Frame {
        val type = input.readByte()
        val len = input.readUnsignedShort()
        val payload = ByteArray(len)
        if (len > 0) {
            input.readFully(payload)
        }
        return Frame(type, payload)
    }

    fun encodeMouseReport(
        buttons: Int,
        dx: Int,
        dy: Int,
        vscroll: Int = 0,
        hscroll: Int = 0
    ): ByteArray {
        val clampedDx = dx.coerceIn(-32767, 32767)
        val clampedDy = dy.coerceIn(-32767, 32767)
        return byteArrayOf(
            (buttons and 0x1F).toByte(),
            (clampedDx and 0xFF).toByte(),
            ((clampedDx ushr 8) and 0xFF).toByte(),
            (clampedDy and 0xFF).toByte(),
            ((clampedDy ushr 8) and 0xFF).toByte(),
            vscroll.coerceIn(-127, 127).toByte(),
            hscroll.coerceIn(-127, 127).toByte()
        )
    }

    fun decodeMouseButtons(report: ByteArray): Int {
        if (report.isEmpty()) return 0
        return report[0].toInt() and 0x1F
    }

    fun decodeMouseDx(report: ByteArray): Int {
        if (report.size < MOUSE_REPORT_SIZE) return 0
        val lo = report[1].toInt() and 0xFF
        val hi = report[2].toInt() and 0xFF
        return ((hi shl 8) or lo).toShort().toInt()
    }

    fun decodeMouseDy(report: ByteArray): Int {
        if (report.size < MOUSE_REPORT_SIZE) return 0
        val lo = report[3].toInt() and 0xFF
        val hi = report[4].toInt() and 0xFF
        return ((hi shl 8) or lo).toShort().toInt()
    }

    /**
     * Encodes MSG_EDGE_ENTER. If yRatio is provided (0f..1f), appends a 2nd byte so the
     * receiver can align the incoming cursor at the matching edge height.
     */
    fun encodeEdgeEnter(returnEdge: Byte, yRatio: Float? = null): ByteArray {
        if (yRatio == null) return byteArrayOf(returnEdge)
        val q = (yRatio.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255).toByte()
        return byteArrayOf(returnEdge, q)
    }

    fun decodeEdgeEnter(payload: ByteArray): EdgeEnterPayload {
        val edge = if (payload.isNotEmpty() && payload[0] == EDGE_RIGHT) EDGE_RIGHT else EDGE_LEFT
        val ratio = if (payload.size >= 2) (payload[1].toInt() and 0xFF) / 255f else null
        return EdgeEnterPayload(edge, ratio)
    }

    /**
     * Estimates Android CursorInputMapper pixels moved per raw HID count from display density
     * and system pointer_speed (-7..+7), preventing high-DPI cursor overshoot on edge entry.
     */
    fun computeCursorPixelPerCount(density: Float, pointerSpeed: Int = 0): Float {
        val safeDensity = density.coerceAtLeast(1f)
        val clampedSpeed = pointerSpeed.coerceIn(-7, 7)
        val speedFactor = 2.0.pow(clampedSpeed / 4.0).toFloat()
        return (safeDensity * speedFactor).coerceIn(0.5f, 8.0f)
    }

    /**
     * Nearest-corner hardware clamp + density-scaled jump reports for cursor entry alignment
     * (caller waits ~45ms asynchronously between the two reports so Android VelocityControl resets).
     */
    fun computeSnapReports(
        entryX: Int,
        entryY: Int,
        screenWidth: Int,
        screenHeight: Int,
        pixelPerCount: Float = 1f
    ): Pair<ByteArray, ByteArray?> {
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)
        val tx = entryX.coerceIn(0, w - 1)
        val ty = entryY.coerceIn(0, h - 1)
        val scale = pixelPerCount.coerceAtLeast(0.1f)

        val snapRight = tx > w / 2
        val snapBottom = ty > h / 2

        val cornerDx = if (snapRight) 32767 else -32767
        val cornerDy = if (snapBottom) 32767 else -32767
        val cornerReport = encodeMouseReport(0, cornerDx, cornerDy)

        val rawRemX = if (snapRight) tx - (w - 1) else tx
        val rawRemY = if (snapBottom) ty - (h - 1) else ty
        val remX = (rawRemX / scale).roundToInt().coerceIn(-32767, 32767)
        val remY = (rawRemY / scale).roundToInt().coerceIn(-32767, 32767)
        val jumpReport = if (remX != 0 || remY != 0) {
            encodeMouseReport(0, remX, remY)
        } else {
            null
        }
        return cornerReport to jumpReport
    }

    /**
     * Thread-safe deduplicator for bidirectional automatic clipboard sync so identical text
     * never ping-pongs across edges while manual force-sends always transmit.
     */
    class ClipboardSyncTracker {
        private var lastSyncedText: String? = null

        @Synchronized
        fun reset() {
            lastSyncedText = null
        }

        @Synchronized
        fun recordRemoteReceived(text: String) {
            if (text.isNotEmpty()) {
                lastSyncedText = text
            }
        }

        @Synchronized
        fun prepareOutgoing(text: String?, force: Boolean = false): ByteArray? {
            if (text.isNullOrEmpty()) return null
            if (!force && text == lastSyncedText) return null
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            if (bytes.size > MAX_PAYLOAD_SIZE) return null
            lastSyncedText = text
            return bytes
        }
    }

    fun encodeLong(value: Long): ByteArray {
        return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array()
    }

    fun decodeLong(bytes: ByteArray): Long {
        require(bytes.size == 8) { "Expected 8 bytes for Long" }
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).long
    }

    /**
     * Exact packed layout of struct uhid_event { __u32 type; struct uhid_create2_req create2; }.
     * Header before rd_data is exactly 280 bytes (4 + 128 + 64 + 64 + 2 + 2 + 4 + 4 + 4 + 4).
     */
    fun buildUhidCreate2Req(
        name: String,
        vendorId: Int,
        productId: Int,
        reportDesc: ByteArray,
        byteOrder: ByteOrder = ByteOrder.nativeOrder()
    ): ByteArray {
        val buf = ByteBuffer.allocate(280 + reportDesc.size).order(byteOrder)
        buf.putInt(UHID_CREATE2)

        val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
        buf.put(nameBytes, 0, minOf(nameBytes.size, 127))

        val physBytes = "padlink/uhid".toByteArray(StandardCharsets.US_ASCII)
        buf.position(4 + 128)
        buf.put(physBytes, 0, minOf(physBytes.size, 63))

        val uniqBytes = "padlink-${productId.toString(16)}".toByteArray(StandardCharsets.US_ASCII)
        buf.position(4 + 128 + 64)
        buf.put(uniqBytes, 0, minOf(uniqBytes.size, 63))

        // Offset 4 + 128 (name) + 64 (phys) + 64 (uniq) = 260
        buf.position(260)
        buf.putShort(reportDesc.size.toShort())
        buf.putShort(BUS_VIRTUAL)
        buf.putInt(vendorId)
        buf.putInt(productId)
        buf.putInt(0) // version
        buf.putInt(0) // country
        buf.put(reportDesc)
        return buf.array()
    }

    /**
     * Exact packed layout of struct uhid_event { __u32 type; struct uhid_input2_req input2; }.
     * Header is 6 bytes (4-byte type + 2-byte size) followed by raw HID input report.
     */
    fun buildUhidInput2Req(
        report: ByteArray,
        byteOrder: ByteOrder = ByteOrder.nativeOrder()
    ): ByteArray {
        val buf = ByteBuffer.allocate(6 + report.size).order(byteOrder)
        buf.putInt(UHID_INPUT2)
        buf.putShort(report.size.toShort())
        buf.put(report)
        return buf.array()
    }

    fun buildUhidDestroyReq(byteOrder: ByteOrder = ByteOrder.nativeOrder()): ByteArray {
        return ByteBuffer.allocate(4).order(byteOrder).putInt(UHID_DESTROY).array()
    }

    /**
     * Exact packed layout of struct uhid_event { __u32 type; struct uhid_get_report_reply_req; } (size=0).
     */
    fun buildUhidGetReportReply(
        reqId: Int,
        err: Short = UHID_ERR_IO,
        byteOrder: ByteOrder = ByteOrder.nativeOrder()
    ): ByteArray {
        return ByteBuffer.allocate(12).order(byteOrder)
            .putInt(UHID_GET_REPORT_REPLY)
            .putInt(reqId)
            .putShort(err)
            .putShort(0.toShort())
            .array()
    }

    /**
     * Exact packed layout of struct uhid_event { __u32 type; struct uhid_set_report_reply_req; }.
     */
    fun buildUhidSetReportReply(
        reqId: Int,
        err: Short = 0.toShort(),
        byteOrder: ByteOrder = ByteOrder.nativeOrder()
    ): ByteArray {
        return ByteBuffer.allocate(10).order(byteOrder)
            .putInt(UHID_SET_REPORT_REPLY)
            .putInt(reqId)
            .putShort(err)
            .array()
    }
}
