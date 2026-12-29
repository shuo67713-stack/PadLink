package com.padlink.app

import com.padlink.app.host.SessionWriter
import com.padlink.app.protocol.PadLinkProtocol as Wire
import com.padlink.app.receiver.ReceiverFrames
import org.junit.Assert.*
import org.junit.Test
import java.io.*

class SessionIoTest {
    @Test(timeout = 10000) fun continuousMixedInputAcrossBatchBoundaries() {
        val writer = SessionWriter {}
        val bytes = object : ByteArrayOutputStream() {
            var flushes = 0
            override fun flush() {
                // One initial heartbeat and eight full batches per run.
                if (++flushes == 9) writer.close()
            }
        }
        fun sample(i: Int) = when (i % 8) {
            0 -> Wire.Frame(Wire.MSG_KEYBOARD, byteArrayOf(0, 0, 4, 0, 0, 0, 0, 0))
            1 -> Wire.Frame(Wire.MSG_KEYBOARD, Wire.EMPTY_KEYBOARD_REPORT)
            else -> Wire.Frame(Wire.MSG_MOUSE, Wire.encodeMouseReport(i and 1, i, -i))
        }
        repeat(256) {
            val frame = sample(it)
            assertTrue(writer.offer(frame.type, frame.payload))
        }
        writer.run(DataOutputStream(bytes))
        val stream = DataInputStream(bytes.toByteArray().inputStream())
        val reader = ReceiverFrames(stream)
        assertEquals(Wire.MSG_PING, reader.read(true)!!.type)
        repeat(256) {
            val expected = sample(it)
            val actual = reader.read(true)!!
            assertEquals(expected.type, actual.type)
            assertArrayEquals(expected.payload, actual.payload)
        }
        assertEquals(-1, stream.read())
    }

    @Test fun batchPreservesEverySampleAndFlushesOnce() {
        val writer = SessionWriter {}
        val bytes = object : ByteArrayOutputStream() {
            var flushes = 0
            override fun flush() { flushes++ }
        }
        val samples = listOf(
            Wire.encodeMouseReport(1, 0, 0), Wire.encodeMouseReport(1, 12, 0),
            Wire.encodeMouseReport(1, -12, 0), Wire.encodeMouseReport(0, 0, 0),
            Wire.encodeMouseReport(0, 0, 0, 1), Wire.encodeMouseReport(0, 0, 0, -1)
        )
        for (sample in samples.drop(1)) assertTrue(writer.offer(Wire.MSG_MOUSE, sample))
        writer.writeBatch(DataOutputStream(bytes), Wire.Frame(Wire.MSG_MOUSE, samples.first()))
        assertEquals(1, bytes.flushes)
        val input = DataInputStream(bytes.toByteArray().inputStream())
        for (sample in samples) assertArrayEquals(sample, Wire.readFrame(input).payload)
        assertEquals(-1, input.read())
    }

    @Test fun overloadClosesOnlyTheAffectedSession() {
        var closed = 0
        val writer = SessionWriter { closed++ }
        repeat(256) { assertTrue(writer.offer(Wire.MSG_MOUSE, Wire.EMPTY_MOUSE_REPORT)) }
        assertFalse(writer.offer(Wire.MSG_KEYBOARD, Wire.EMPTY_KEYBOARD_REPORT))
        writer.close()
        assertEquals(1, closed)
        assertFalse(writer.offer(Wire.MSG_MOUSE, Wire.EMPTY_MOUSE_REPORT))
        assertTrue(SessionWriter {}.offer(Wire.MSG_MOUSE, Wire.EMPTY_MOUSE_REPORT))
    }

    @Test fun lateInputAndBadLengthsCannotDesynchronizeTheNextEntry() {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        Wire.writeFrame(out, Wire.MSG_MOUSE, Wire.EMPTY_MOUSE_REPORT)
        Wire.writeFrame(out, Wire.MSG_KEYBOARD, Wire.EMPTY_KEYBOARD_REPORT)
        Wire.writeFrame(out, Wire.MSG_EDGE_ENTER, byteArrayOf(9))
        Wire.writeFrame(out, Wire.MSG_EDGE_ENTER, Wire.encodeEdgeEnter(Wire.EDGE_RIGHT))
        Wire.writeFrame(out, Wire.MSG_MOUSE, ByteArray(500))
        Wire.writeFrame(out, Wire.MSG_MOUSE, Wire.encodeMouseReport(0, 11, 3))
        Wire.writeFrame(out, Wire.MSG_MOUSE, Wire.encodeMouseReport(0, -9, 1))
        val input = object : ByteArrayInputStream(bytes.toByteArray()) {
            override fun skip(n: Long) = 0L
        }
        val reader = ReceiverFrames(DataInputStream(input))
        repeat(3) { assertNull(reader.read(false)) }
        assertEquals(Wire.MSG_EDGE_ENTER, reader.read(false)!!.type)
        assertNull(reader.read(true))
        val mouse = reader.read(true)!!
        assertEquals(11, Wire.decodeMouseDx(mouse.payload))
        assertSame(mouse, reader.read(true))
        assertEquals(-9, Wire.decodeMouseDx(mouse.payload))
    }

    @Test(expected = EOFException::class) fun truncatedUnknownFrameFailsClosed() {
        ReceiverFrames(DataInputStream(byteArrayOf(99, 0, 2, 1).inputStream())).read(false)
    }
}
