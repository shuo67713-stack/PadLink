package com.padlink.app.receiver

import android.content.ClipData
import android.content.Context
import android.os.IBinder
import android.os.IInterface
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import com.padlink.app.IUhidService
import com.padlink.app.protocol.PadLinkProtocol
import java.io.FileDescriptor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Runs inside the Shizuku privileged shell process (UID 2000).
 * Opens /dev/uhid directly to register kernel-level virtual mouse & keyboard,
 * drains kernel UHID events (GET_REPORT/SET_REPORT/OUTPUT) to avoid driver stalls,
 * and destroys devices cleanly on shutdown.
 */
@Keep
class UhidUserService : IUhidService.Stub {

    /**
     * Opens the mouse and keyboard UHID devices and writes both CREATE2 requests.
     * Every descriptor opened before a failure is closed, including the descriptor
     * whose CREATE2 write failed, so repeated open attempts can never leak /dev/uhid fds.
     */
    internal object UhidDeviceOpener {
        fun openBoth(
            open: () -> FileDescriptor,
            writeCreate: (FileDescriptor, ByteArray) -> Unit,
            mouseCreate: ByteArray,
            keyboardCreate: ByteArray,
            close: (FileDescriptor) -> Unit
        ): Pair<FileDescriptor, FileDescriptor> {
            val opened = ArrayList<FileDescriptor>(2)
            try {
                val mFd = open()
                opened.add(mFd)
                writeCreate(mFd, mouseCreate)
                val kFd = open()
                opened.add(kFd)
                writeCreate(kFd, keyboardCreate)
                return mFd to kFd
            } catch (t: Throwable) {
                for (fd in opened) runCatching { close(fd) }
                throw t
            }
        }
    }

    internal class ClipboardMethodCache {
        var serviceClass: Class<*>? = null
        var method: Method? = null
        var pkg: String? = null

        fun get(svcClass: Class<*>): Pair<Method, String>? {
            if (serviceClass != svcClass) return null
            val m = method ?: return null
            val p = pkg ?: return null
            return m to p
        }

        fun put(svcClass: Class<*>, m: Method, p: String) {
            serviceClass = svcClass
            method = m
            pkg = p
        }

        fun clear() {
            serviceClass = null
            method = null
            pkg = null
        }
    }

    companion object {
        private const val TAG = "PadLinkUhid"
        // sizeof(struct uhid_event) in Linux UAPI (4 + 4376)
        private const val UHID_EVENT_BUFFER_SIZE = 4380
        private const val EVENTHUB_SETTLE_MS = 25L
        private const val UHID_INPUT2_HEADER_SIZE = 6

        internal fun buildGetPrimaryClipArgs(
            paramTypes: Array<Class<*>>,
            pkg: String,
            userId: Int,
            deviceId: Int
        ): Array<Any?>? {
            return when (paramTypes.size) {
                1 -> if (paramTypes[0] == String::class.java) arrayOf(pkg) else null
                2 -> if (paramTypes[0] == String::class.java &&
                    paramTypes[1] == Int::class.javaPrimitiveType
                ) {
                    arrayOf(pkg, userId)
                } else null
                3 -> if (paramTypes[0] == String::class.java &&
                    paramTypes[1] == String::class.java &&
                    paramTypes[2] == Int::class.javaPrimitiveType
                ) {
                    arrayOf(pkg, null, userId)
                } else null
                4 -> if (paramTypes[0] == String::class.java &&
                    paramTypes[1] == String::class.java &&
                    paramTypes[2] == Int::class.javaPrimitiveType &&
                    paramTypes[3] == Int::class.javaPrimitiveType
                ) {
                    arrayOf(pkg, null, userId, deviceId)
                } else null
                else -> null
            }
        }

        internal fun buildSetPrimaryClipArgs(
            paramTypes: Array<Class<*>>,
            clip: ClipData?,
            pkg: String,
            userId: Int,
            deviceId: Int
        ): Array<Any?>? {
            return when (paramTypes.size) {
                2 -> if (paramTypes[0] == ClipData::class.java &&
                    paramTypes[1] == String::class.java
                ) {
                    arrayOf(clip, pkg)
                } else null
                3 -> if (paramTypes[0] == ClipData::class.java &&
                    paramTypes[1] == String::class.java &&
                    paramTypes[2] == Int::class.javaPrimitiveType
                ) {
                    arrayOf(clip, pkg, userId)
                } else null
                4 -> if (paramTypes[0] == ClipData::class.java &&
                    paramTypes[1] == String::class.java &&
                    paramTypes[2] == String::class.java &&
                    paramTypes[3] == Int::class.javaPrimitiveType
                ) {
                    arrayOf(clip, pkg, null, userId)
                } else null
                5 -> if (paramTypes[0] == ClipData::class.java &&
                    paramTypes[1] == String::class.java &&
                    paramTypes[2] == String::class.java &&
                    paramTypes[3] == Int::class.javaPrimitiveType &&
                    paramTypes[4] == Int::class.javaPrimitiveType
                ) {
                    arrayOf(clip, pkg, null, userId, deviceId)
                } else null
                else -> null
            }
        }

        internal fun sortClipboardMethodsByArityDesc(
            methods: Array<Method>,
            methodName: String
        ): List<Method> {
            return methods
                .asSequence()
                .filter { it.name == methodName }
                .sortedByDescending { it.parameterTypes.size }
                .toList()
        }

        internal fun extractClipboardText(
            plainText: CharSequence?,
            coercedText: CharSequence? = null,
            htmlText: String? = null,
            uriText: String? = null,
            maxBytes: Int = PadLinkProtocol.MAX_PAYLOAD_SIZE
        ): String? {
            val candidate = listOf(
                plainText?.toString(),
                coercedText?.toString(),
                htmlText,
                uriText
            ).firstOrNull { !it.isNullOrEmpty() } ?: return null
            val utf8 = candidate.toByteArray(StandardCharsets.UTF_8)
            return if (utf8.size <= maxBytes) candidate else null
        }

        internal fun tryReadClipboardFromService(
            svc: Any,
            pkgCandidates: Array<String>,
            userId: Int = 0,
            deviceId: Int = 0,
            cache: ClipboardMethodCache? = null,
            extractText: (Any) -> String?
        ): String? {
            val svcClass = svc.javaClass
            val cached = cache?.get(svcClass)
            if (cached != null) {
                val (cachedMethod, cachedPkg) = cached
                if (!Modifier.isPublic(cachedMethod.declaringClass.modifiers)) {
                    runCatching { cachedMethod.isAccessible = true }
                }
                val cachedArgs = buildGetPrimaryClipArgs(cachedMethod.parameterTypes, cachedPkg, userId, deviceId)
                if (cachedArgs != null) {
                    try {
                        val rawClip = cachedMethod.invoke(svc, *cachedArgs)
                        if (rawClip != null) {
                            // Valid ClipData retrieved via verified (method, pkg): if it holds
                            // non-text content (e.g., image), return null immediately instead of
                            // rescanning every reflection overload.
                            return extractText(rawClip)?.takeIf { it.isNotEmpty() }
                        }
                    } catch (_: Throwable) {
                        cache.clear()
                    }
                } else {
                    cache.clear()
                }
            }

            val methods = sortClipboardMethodsByArityDesc(svcClass.methods, "getPrimaryClip")
            for (method in methods) {
                if (!Modifier.isPublic(method.declaringClass.modifiers)) {
                    runCatching { method.isAccessible = true }
                }
                for (pkg in pkgCandidates) {
                    if (cached != null && cached.first == method && cached.second == pkg) continue
                    val args = buildGetPrimaryClipArgs(method.parameterTypes, pkg, userId, deviceId)
                        ?: break
                    try {
                        // AOSP ClipboardService silently returns null on package mismatch instead of throwing
                        val rawClip = method.invoke(svc, *args) ?: continue
                        val text = extractText(rawClip) ?: continue
                        if (text.isNotEmpty()) {
                            cache?.put(svcClass, method, pkg)
                            return text
                        }
                    } catch (_: Throwable) {
                        // Try next package identity or Android API overload
                    }
                }
            }
            return null
        }

        internal fun tryWriteClipboardToService(
            svc: Any,
            clip: ClipData?,
            pkgCandidates: Array<String>,
            userId: Int = 0,
            deviceId: Int = 0,
            cache: ClipboardMethodCache? = null
        ): Boolean {
            val svcClass = svc.javaClass
            val cached = cache?.get(svcClass)
            if (cached != null) {
                val (cachedMethod, cachedPkg) = cached
                if (!Modifier.isPublic(cachedMethod.declaringClass.modifiers)) {
                    runCatching { cachedMethod.isAccessible = true }
                }
                val cachedArgs = buildSetPrimaryClipArgs(cachedMethod.parameterTypes, clip, cachedPkg, userId, deviceId)
                if (cachedArgs != null) {
                    try {
                        cachedMethod.invoke(svc, *cachedArgs)
                        return true
                    } catch (_: Throwable) {
                        cache.clear()
                    }
                } else {
                    cache.clear()
                }
            }

            val methods = sortClipboardMethodsByArityDesc(svcClass.methods, "setPrimaryClip")
            for (method in methods) {
                if (!Modifier.isPublic(method.declaringClass.modifiers)) {
                    runCatching { method.isAccessible = true }
                }
                for (pkg in pkgCandidates) {
                    if (cached != null && cached.first == method && cached.second == pkg) continue
                    val args = buildSetPrimaryClipArgs(method.parameterTypes, clip, pkg, userId, deviceId)
                        ?: break
                    try {
                        method.invoke(svc, *args)
                        cache?.put(svcClass, method, pkg)
                        return true
                    } catch (_: Throwable) {
                        // Try next package identity or Android API overload
                    }
                }
            }
            return false
        }
    }

    private val lifecycleLock = Any()
    private val mouseLock = Any()
    private val keyboardLock = Any()
    private val clipboardLock = Any()
    private val serviceContext: Context?
    @Volatile
    private var mouseFd: FileDescriptor? = null
    @Volatile
    private var keyboardFd: FileDescriptor? = null
    private var clipboardService: Any? = null
    private val readClipCache = ClipboardMethodCache()
    private val writeClipCache = ClipboardMethodCache()
    @Volatile
    private var lastError: String = ""

    // Pre-allocated UHID_INPUT2 packets (guarded by mouseLock / keyboardLock) to eliminate hot-path heap churn
    private val mouseInputBuf = PadLinkProtocol.buildUhidInput2Req(PadLinkProtocol.EMPTY_MOUSE_REPORT)
    private val keyboardInputBuf = PadLinkProtocol.buildUhidInput2Req(PadLinkProtocol.EMPTY_KEYBOARD_REPORT)

    @Keep
    constructor() {
        serviceContext = null
    }

    @Keep
    constructor(context: Context) {
        serviceContext = context
    }

    override fun destroy() {
        closeDevices()
        System.exit(0)
    }

    override fun openDevices(): Boolean = synchronized(lifecycleLock) {
        if (mouseFd != null && keyboardFd != null) {
            return true
        }
        closeLocked()
        return try {
            val (mFd, kFd) = UhidDeviceOpener.openBoth(
                open = { Os.open("/dev/uhid", OsConstants.O_RDWR, 0) },
                writeCreate = { fd, req -> Os.write(fd, req, 0, req.size) },
                mouseCreate = PadLinkProtocol.buildUhidCreate2Req(
                    name = "PadLink Mouse",
                    vendorId = PadLinkProtocol.VENDOR_ID,
                    productId = PadLinkProtocol.PRODUCT_ID_MOUSE,
                    reportDesc = PadLinkProtocol.MOUSE_REPORT_DESC
                ),
                keyboardCreate = PadLinkProtocol.buildUhidCreate2Req(
                    name = "PadLink Keyboard",
                    vendorId = PadLinkProtocol.VENDOR_ID,
                    productId = PadLinkProtocol.PRODUCT_ID_KEYBOARD,
                    reportDesc = PadLinkProtocol.KEYBOARD_REPORT_DESC
                ),
                close = { fd -> runCatching { Os.close(fd) } }
            )
            synchronized(mouseLock) { mouseFd = mFd }
            synchronized(keyboardLock) { keyboardFd = kFd }
            spawnUhidDrainThread("PadLink-UhidMouseRd", mFd, isMouse = true)
            spawnUhidDrainThread("PadLink-UhidKbdRd", kFd, isMouse = false)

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
        synchronized(mouseLock) {
            val fd = mouseFd ?: return
            writeMouseLocked(fd, report)
        }
    }

    override fun writeKeyboard(report: ByteArray?) {
        if (report == null || report.size != PadLinkProtocol.KEYBOARD_REPORT_SIZE) return
        synchronized(keyboardLock) {
            val fd = keyboardFd ?: return
            writeKeyboardLocked(fd, report)
        }
    }

    override fun releaseAll() {
        synchronized(mouseLock) {
            mouseFd?.let { writeMouseLocked(it, PadLinkProtocol.EMPTY_MOUSE_REPORT) }
        }
        synchronized(keyboardLock) {
            keyboardFd?.let { writeKeyboardLocked(it, PadLinkProtocol.EMPTY_KEYBOARD_REPORT) }
        }
    }

    override fun closeDevices() {
        synchronized(lifecycleLock) {
            closeLocked()
        }
    }

    override fun getStatus(): String = synchronized(lifecycleLock) {
        val opened = mouseFd != null && keyboardFd != null
        if (opened) {
            "UHID 就绪 (uid=${Os.getuid()})"
        } else if (lastError.isNotEmpty()) {
            "UHID 失败: $lastError"
        } else {
            "UHID 未启动 (uid=${Os.getuid()})"
        }
    }

    override fun readClipboard(): String? {
        synchronized(clipboardLock) {
            val svc = getClipboardInterfaceLocked() ?: return null
            val pkgCandidates = clipboardPackageCandidates()
            return tryReadClipboardFromService(
                svc = svc,
                pkgCandidates = pkgCandidates,
                userId = 0,
                deviceId = 0,
                cache = readClipCache
            ) { rawClip ->
                val clip = rawClip as? ClipData ?: return@tryReadClipboardFromService null
                extractTextFromClipData(clip)
            }
        }
    }

    override fun writeClipboard(text: String?): Boolean {
        synchronized(clipboardLock) {
            if (text.isNullOrEmpty()) return false
            val svc = getClipboardInterfaceLocked() ?: return false
            val clip = ClipData.newPlainText("PadLink", text)
            return tryWriteClipboardToService(
                svc = svc,
                clip = clip,
                pkgCandidates = clipboardPackageCandidates(),
                userId = 0,
                deviceId = 0,
                cache = writeClipCache
            )
        }
    }

    private fun extractTextFromClipData(clip: ClipData): String? {
        val count = clip.itemCount
        if (count <= 0) return null
        for (i in 0 until count) {
            val item = clip.getItemAt(i) ?: continue
            val plain = item.text
            val coerced = if (plain.isNullOrEmpty()) {
                serviceContext?.let { ctx ->
                    runCatching { item.coerceToText(ctx) }.getOrNull()
                }
            } else {
                null
            }
            val needFallback = plain.isNullOrEmpty() && coerced.isNullOrEmpty()
            val html = if (needFallback) item.htmlText else null
            val uri = if (needFallback) item.uri?.toString() else null
            val text = extractClipboardText(
                plainText = plain,
                coercedText = coerced,
                htmlText = html,
                uriText = uri
            )
            if (text != null) return text
        }
        return null
    }

    private fun clipboardPackageCandidates(): Array<String> {
        return if (Os.getuid() == 0) {
            arrayOf("android", "com.android.shell")
        } else {
            arrayOf("com.android.shell", "android")
        }
    }

    private fun getClipboardInterfaceLocked(): Any? {
        val cached = clipboardService
        if (cached != null) {
            val alive = (cached as? IInterface)?.asBinder()?.isBinderAlive ?: true
            if (alive) return cached
            clipboardService = null
            readClipCache.clear()
            writeClipCache.clear()
        }
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val getService = sm.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "clipboard") as? IBinder ?: return@runCatching null
            val stub = Class.forName("android.content.IClipboard\$Stub")
            val asInterface = stub.getMethod("asInterface", IBinder::class.java)
            asInterface.invoke(null, binder)?.also { clipboardService = it }
        }.getOrNull()
    }

    /**
     * Drains kernel uhid_event frames and replies to synchronous GET_REPORT / SET_REPORT
     * requests so the Linux HID core never stalls waiting on our virtual devices.
     */
    private fun spawnUhidDrainThread(threadName: String, fd: FileDescriptor, isMouse: Boolean) {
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
                            writeRawIfActive(fd, reply, isMouse)
                        }
                    }
                    PadLinkProtocol.UHID_SET_REPORT -> {
                        if (n >= 8) {
                            val reqId = ByteBuffer.wrap(buf, 4, 4).order(byteOrder).int
                            val reply = PadLinkProtocol.buildUhidSetReportReply(reqId, err = 0.toShort(), byteOrder = byteOrder)
                            writeRawIfActive(fd, reply, isMouse)
                        }
                    }
                }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    private fun writeRawIfActive(fd: FileDescriptor, bytes: ByteArray, isMouse: Boolean) {
        if (isMouse) {
            synchronized(mouseLock) {
                if (fd !== mouseFd) return
                runCatching { Os.write(fd, bytes, 0, bytes.size) }
            }
        } else {
            synchronized(keyboardLock) {
                if (fd !== keyboardFd) return
                runCatching { Os.write(fd, bytes, 0, bytes.size) }
            }
        }
    }

    private fun writeMouseLocked(fd: FileDescriptor, report: ByteArray) {
        try {
            System.arraycopy(report, 0, mouseInputBuf, UHID_INPUT2_HEADER_SIZE, PadLinkProtocol.MOUSE_REPORT_SIZE)
            Os.write(fd, mouseInputBuf, 0, mouseInputBuf.size)
        } catch (e: ErrnoException) {
            lastError = "Write failed: ${e.message}"
            Log.w(TAG, "UHID mouse write error", e)
        }
    }

    private fun writeKeyboardLocked(fd: FileDescriptor, report: ByteArray) {
        try {
            System.arraycopy(report, 0, keyboardInputBuf, UHID_INPUT2_HEADER_SIZE, PadLinkProtocol.KEYBOARD_REPORT_SIZE)
            Os.write(fd, keyboardInputBuf, 0, keyboardInputBuf.size)
        } catch (e: ErrnoException) {
            lastError = "Write failed: ${e.message}"
            Log.w(TAG, "UHID keyboard write error", e)
        }
    }

    private fun closeLocked() {
        val destroyReq = PadLinkProtocol.buildUhidDestroyReq()

        synchronized(mouseLock) {
            mouseFd?.let {
                runCatching { writeMouseLocked(it, PadLinkProtocol.EMPTY_MOUSE_REPORT) }
                runCatching { Os.write(it, destroyReq, 0, destroyReq.size) }
                runCatching { Os.close(it) }
            }
            mouseFd = null
        }

        synchronized(keyboardLock) {
            keyboardFd?.let {
                runCatching { writeKeyboardLocked(it, PadLinkProtocol.EMPTY_KEYBOARD_REPORT) }
                runCatching { Os.write(it, destroyReq, 0, destroyReq.size) }
                runCatching { Os.close(it) }
            }
            keyboardFd = null
        }
    }
}
