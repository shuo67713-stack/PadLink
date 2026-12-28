package com.padlink.app.receiver

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import com.padlink.app.IUhidService
import com.padlink.app.protocol.PadLinkProtocol
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs inside the Shizuku privileged shell process (UID 2000).
 * Opens /dev/uhid directly to register kernel-level virtual mouse & keyboard,
 * drains kernel UHID events (GET_REPORT/SET_REPORT/OUTPUT) to avoid driver stalls,
 * and destroys devices cleanly on shutdown.
 */
@Keep
class UhidUserService : IUhidService.Stub {

    companion object {
        private const val TAG = "PadLinkUhid"
        // sizeof(struct uhid_event) in Linux UAPI (4 + 4376)
        private const val UHID_EVENT_BUFFER_SIZE = 4380
        private const val EVENTHUB_SETTLE_MS = 25L
    }

    private val lock = Any()
    private var mouseFd: FileDescriptor? = null
    private var keyboardFd: FileDescriptor? = null
    private var lastError: String = ""

    @Keep
    constructor()

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context)

    override fun destroy() {
        closeDevices()
        System.exit(0)
    }

    override fun openDevices(): Boolean = synchronized(lock) {
        if (mouseFd != null && keyboardFd != null) {
            return true
        }
        closeLocked()
        return try {
            val mFd = Os.open("/dev/uhid", OsConstants.O_RDWR, 0)
            val mCreate = PadLinkProtocol.buildUhidCreate2Req(
                name = "PadLink Mouse",
                vendorId = PadLinkProtocol.VENDOR_ID,
                productId = PadLinkProtocol.PRODUCT_ID_MOUSE,
                reportDesc = PadLinkProtocol.MOUSE_REPORT_DESC
            )
            Os.write(mFd, mCreate, 0, mCreate.size)
            mouseFd = mFd
            spawnUhidDrainThread("PadLink-UhidMouseRd", mFd)

            val kFd = Os.open("/dev/uhid", OsConstants.O_RDWR, 0)
            val kCreate = PadLinkProtocol.buildUhidCreate2Req(
                name = "PadLink Keyboard",
                vendorId = PadLinkProtocol.VENDOR_ID,
                productId = PadLinkProtocol.PRODUCT_ID_KEYBOARD,
                reportDesc = PadLinkProtocol.KEYBOARD_REPORT_DESC
            )
            Os.write(kFd, kCreate, 0, kCreate.size)
            keyboardFd = kFd
            spawnUhidDrainThread("PadLink-UhidKbdRd", kFd)

            // Let Android EventHub finish registering both HID nodes before first input arrives
            runCatching { Thread.sleep(EVENTHUB_SETTLE_MS) }

            lastError = ""
            Log.i(TAG, "UHID mouse & keyboard opened (uid=${Os.getuid()}, pid=${Os.getpid()})")
            true
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "Failed to open /dev/uhid", t)
            closeLocked()
            false
        }
    }

    override fun writeMouse(report: ByteArray?) {
        if (report == null || report.size != PadLinkProtocol.MOUSE_REPORT_SIZE) return
        synchronized(lock) {
            val fd = mouseFd ?: return
            writeInputLocked(fd, report)
        }
    }

    override fun writeKeyboard(report: ByteArray?) {
        if (report == null || report.size != PadLinkProtocol.KEYBOARD_REPORT_SIZE) return
        synchronized(lock) {
            val fd = keyboardFd ?: return
            writeInputLocked(fd, report)
        }
    }

    override fun releaseAll() {
        synchronized(lock) {
            mouseFd?.let { writeInputLocked(it, PadLinkProtocol.EMPTY_MOUSE_REPORT) }
            keyboardFd?.let { writeInputLocked(it, PadLinkProtocol.EMPTY_KEYBOARD_REPORT) }
        }
    }

    override fun closeDevices() {
        synchronized(lock) {
            closeLocked()
        }
    }

    override fun getStatus(): String = synchronized(lock) {
        val opened = mouseFd != null && keyboardFd != null
        if (opened) {
            "UHID 就绪 (uid=${Os.getuid()})"
        } else if (lastError.isNotEmpty()) {
            "UHID 失败: $lastError"
        } else {
            "UHID 未启动 (uid=${Os.getuid()})"
        }
    }

    /**
     * Drains kernel uhid_event frames and replies to synchronous GET_REPORT / SET_REPORT
     * requests so the Linux HID core never stalls waiting on our virtual devices.
     */
    private fun spawnUhidDrainThread(threadName: String, fd: FileDescriptor) {
        Thread({
            val buf = ByteArray(UHID_EVENT_BUFFER_SIZE)
            val byteOrder = ByteOrder.nativeOrder()
            while (true) {
                val n = try {
                    Os.read(fd, buf, 0, buf.size)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    break
                } catch (_: Throwable) {
                    break
                }
                if (n <= 0) break
                if (n < 4) continue

                val evType = ByteBuffer.wrap(buf, 0, 4).order(byteOrder).int
                when (evType) {
                    PadLinkProtocol.UHID_GET_REPORT -> {
                        if (n >= 8) {
                            val reqId = ByteBuffer.wrap(buf, 4, 4).order(byteOrder).int
                            val reply = PadLinkProtocol.buildUhidGetReportReply(reqId, byteOrder = byteOrder)
                            writeRawIfActive(fd, reply)
                        }
                    }
                    PadLinkProtocol.UHID_SET_REPORT -> {
                        if (n >= 8) {
                            val reqId = ByteBuffer.wrap(buf, 4, 4).order(byteOrder).int
                            val reply = PadLinkProtocol.buildUhidSetReportReply(reqId, err = 0.toShort(), byteOrder = byteOrder)
                            writeRawIfActive(fd, reply)
                        }
                    }
                }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    private fun writeRawIfActive(fd: FileDescriptor, bytes: ByteArray) {
        synchronized(lock) {
            if (fd !== mouseFd && fd !== keyboardFd) return
            runCatching { Os.write(fd, bytes, 0, bytes.size) }
        }
    }

    private fun writeInputLocked(fd: FileDescriptor, report: ByteArray) {
        try {
            val req = PadLinkProtocol.buildUhidInput2Req(report)
            Os.write(fd, req, 0, req.size)
        } catch (e: ErrnoException) {
            lastError = "Write failed: ${e.message}"
            Log.w(TAG, "UHID write error", e)
        }
    }

    private fun closeLocked() {
        val destroyReq = PadLinkProtocol.buildUhidDestroyReq()

        mouseFd?.let {
            runCatching { writeInputLocked(it, PadLinkProtocol.EMPTY_MOUSE_REPORT) }
            runCatching { Os.write(it, destroyReq, 0, destroyReq.size) }
            runCatching { Os.close(it) }
        }
        mouseFd = null

        keyboardFd?.let {
            runCatching { writeInputLocked(it, PadLinkProtocol.EMPTY_KEYBOARD_REPORT) }
            runCatching { Os.write(it, destroyReq, 0, destroyReq.size) }
            runCatching { Os.close(it) }
        }
        keyboardFd = null
    }
}
