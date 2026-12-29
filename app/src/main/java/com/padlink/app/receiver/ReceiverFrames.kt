package com.padlink.app.receiver

import com.padlink.app.protocol.PadLinkProtocol as Wire
import java.io.DataInputStream

/** Single reader per client. HID payloads are borrowed until the next read. */
internal class ReceiverFrames(private val input: DataInputStream) {
    private val mouse = Wire.Frame(Wire.MSG_MOUSE, ByteArray(Wire.MOUSE_REPORT_SIZE))
    private val keyboard = Wire.Frame(Wire.MSG_KEYBOARD, ByteArray(Wire.KEYBOARD_REPORT_SIZE))
    private val release = Wire.Frame(Wire.MSG_RELEASE_ALL, ByteArray(0))

    fun read(active: Boolean): Wire.Frame? {
        val type = input.readByte()
        val length = input.readUnsignedShort()
        val frame = when (type) {
            Wire.MSG_MOUSE -> if (active && length == mouse.payload.size) mouse else null
            Wire.MSG_KEYBOARD -> if (active && length == keyboard.payload.size) keyboard else null
            Wire.MSG_RELEASE_ALL -> release
            Wire.MSG_EDGE_ENTER -> if (length in 1..2) Wire.Frame(type, ByteArray(length)) else null
            Wire.MSG_PING, Wire.MSG_CLIPBOARD -> Wire.Frame(type, ByteArray(length))
            else -> null
        }
        if (frame == null || frame === release) {
            skipFully(length)
            return frame
        }
        input.readFully(frame.payload)
        if (type == Wire.MSG_EDGE_ENTER && frame.payload[0] != Wire.EDGE_LEFT && frame.payload[0] != Wire.EDGE_RIGHT) return null
        return frame
    }

    private fun skipFully(length: Int) {
        var left = length
        while (left > 0) {
            val skipped = input.skipBytes(left)
            if (skipped > 0) left -= skipped else {
                input.readByte() // force progress or EOF
                left--
            }
        }
    }
}
