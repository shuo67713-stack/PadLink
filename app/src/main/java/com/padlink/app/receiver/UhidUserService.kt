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

/**
 * Runs inside the Shizuku privileged shell process (UID 2000).
 * Opens /dev/uhid directly to register kernel-level virtual mouse & keyboard.
 */
@Keep
class UhidUserService : IUhidService.Stub {

    companion object {
        private const val TAG = "PadLinkUhid"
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

            val kFd = Os.open("/dev/uhid", OsConstants.O_RDWR, 0)
            val kCreate = PadLinkProtocol.buildUhidCreate2Req(
                name = "PadLink Keyboard",
                vendorId = PadLinkProtocol.VENDOR_ID,
                productId = PadLinkProtocol.PRODUCT_ID_KEYBOARD,
                reportDesc = PadLinkProtocol.KEYBOARD_REPORT_DESC
            )
            Os.write(kFd, kCreate, 0, kCreate.size)
            keyboardFd = kFd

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
        mouseFd?.let {
            runCatching { writeInputLocked(it, PadLinkProtocol.EMPTY_MOUSE_REPORT) }
            runCatching { Os.close(it) }
        }
        mouseFd = null

        keyboardFd?.let {
            runCatching { writeInputLocked(it, PadLinkProtocol.EMPTY_KEYBOARD_REPORT) }
            runCatching { Os.close(it) }
        }
        keyboardFd = null
    }
}
