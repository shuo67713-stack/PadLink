package com.padlink.app.host

import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.protocol.PadLinkProtocol.Frame
import java.io.DataOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One writer per connection. Batch the flush, never the HID samples. */
internal class SessionWriter(private val closeTransport: () -> Unit) {
    private companion object {
        const val BATCH_SIZE = 32
    }

    private val queue = ArrayBlockingQueue<Frame>(256)
    private val closed = AtomicBoolean()
    private val stop = Frame(0, ByteArray(0))

    fun offer(type: Byte, payload: ByteArray): Boolean {
        if (closed.get()) return false
        if (queue.offer(Frame(type, payload))) return !closed.get()
        // Never block the UI or silently drop a key-up. Disconnect releases remote HID.
        close()
        return false
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        queue.clear()
        queue.offer(stop)
        closeTransport()
    }

    fun run(out: DataOutputStream) {
        var nextPing = System.nanoTime()
        while (!closed.get()) {
            val now = System.nanoTime()
            if (now - nextPing >= 0) {
                PadLinkProtocol.writeFrame(out, PadLinkProtocol.MSG_PING, PadLinkProtocol.encodeLong(now))
                nextPing = now + TimeUnit.SECONDS.toNanos(2)
            }
            val first = queue.poll(nextPing - System.nanoTime(), TimeUnit.NANOSECONDS) ?: continue
            if (first === stop || closed.get()) return
            writeBatch(out, first)
        }
    }

    internal fun writeBatch(out: DataOutputStream, first: Frame) {
        var frame = first
        for (index in 0 until BATCH_SIZE) {
            if (closed.get() || frame === stop) return
            PadLinkProtocol.writeFrameNoFlush(out, frame.type, frame.payload)
            if (index == BATCH_SIZE - 1) break
            frame = queue.poll() ?: break
        }
        out.flush()
    }
}
