package com.padlink.app.extend

import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor

/**
 * Pure-Kotlin privileged `/dev/input/event*` hotkey monitor running inside Shizuku UID 2000.
 * Zero subprocesses (`getevent`), zero JNI, zero AccessibilityService permissions.
 * Uses `Os.open` / `Os.pipe` / `Os.poll` / `Os.read` following XtMapper/SmoothNya patterns.
 */
internal class EvdevHotkeyMonitor(
    private val isCaptureActive: () -> Boolean,
    private val onHotkey: (Int) -> Unit
) : Closeable {

    private class OpenDevice(val fd: FileDescriptor, is64Bit: Boolean) {
        val decoder = EvdevEventDecoder(is64Bit)
    }

    private val is64Bit = runCatching { Process.is64Bit() }.getOrDefault(true)
    private val wordBits = if (is64Bit) 64 else 32
    private val state = EvdevHotkeyState()

    @Volatile private var running = false
    private var closed = false
    private var worker: Thread? = null
    @Volatile private var wakeRead: FileDescriptor? = null
    @Volatile private var wakeWrite: FileDescriptor? = null
    private val pipeLock = Any()

    @Synchronized
    fun start() {
        if (running || closed) return
        running = true
        val pipes = runCatching { Os.pipe() }.getOrNull()
        if (pipes != null && pipes.size == 2) {
            wakeRead = pipes[0]
            wakeWrite = pipes[1]
        }
        val t = Thread({ runLoop() }, "PadLink-evdev").apply { isDaemon = true }
        worker = t
        t.start()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        running = false
        synchronized(pipeLock) {
            val w = wakeWrite
            if (w != null) {
                runCatching { Os.write(w, byteArrayOf(1), 0, 1) }
            }
        }
        worker?.interrupt()
    }

    private fun runLoop() {
        val devices = LinkedHashMap<String, OpenDevice>()
        val failedAttempts = HashMap<String, Int>()
        val lastAttemptAt = HashMap<String, Long>()
        val buf = ByteArray(24 * 64)
        var nextScanMs = Long.MIN_VALUE

        try {
            while (running) {
                val now = SystemClock.uptimeMillis()
                if (now >= nextScanMs) {
                    val paths = scanCandidatePaths()
                    for (existing in devices.keys.toList()) {
                        if (existing !in paths) {
                            devices.remove(existing)?.let { closeFd(it.fd) }
                            state.onDeviceRemoved(existing)
                        }
                    }
                    failedAttempts.keys.retainAll(paths)
                    lastAttemptAt.keys.retainAll(paths)
                    for (path in paths) {
                        if (path in devices) continue
                        var attempts = failedAttempts[path] ?: 0
                        if (attempts >= MAX_OPEN_ATTEMPTS) {
                            val last = lastAttemptAt[path] ?: 0L
                            if (now - last < OPEN_RETRY_BACKOFF_MS) continue
                            attempts = 0
                        }
                        lastAttemptAt[path] = now
                        try {
                            val flags = OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC
                            val fd = Os.open(path, flags, 0)
                            devices[path] = OpenDevice(fd, is64Bit)
                            failedAttempts.remove(path)
                            lastAttemptAt.remove(path)
                        } catch (_: ErrnoException) {
                            failedAttempts[path] = attempts + 1
                        } catch (_: Throwable) {
                            failedAttempts[path] = attempts + 1
                        }
                    }
                    nextScanMs = now + RESCAN_INTERVAL_MS
                }

                val wr = wakeRead
                if (devices.isEmpty()) {
                    if (wr != null) {
                        val p = arrayOf(StructPollfd().apply {
                            fd = wr
                            events = OsConstants.POLLIN.toShort()
                        })
                        try {
                            Os.poll(p, RESCAN_INTERVAL_MS.toInt())
                            if ((p[0].revents.toInt() and OsConstants.POLLIN) != 0) break
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EINTR) continue
                            break
                        }
                    } else {
                        try {
                            Thread.sleep(250L)
                        } catch (_: InterruptedException) {
                            if (!running) break
                        }
                    }
                    continue
                }

                val entries = devices.entries.toList()
                val offset = if (wr != null) 1 else 0
                val polls = Array(entries.size + offset) { idx ->
                    if (wr != null && idx == 0) {
                        StructPollfd().apply {
                            fd = wr
                            events = OsConstants.POLLIN.toShort()
                        }
                    } else {
                        StructPollfd().apply {
                            fd = entries[idx - offset].value.fd
                            events = OsConstants.POLLIN.toShort()
                        }
                    }
                }

                try {
                    Os.poll(polls, POLL_TIMEOUT_MS)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    break
                }

                if (!running) break
                if (wr != null && (polls[0].revents.toInt() and (OsConstants.POLLIN or OsConstants.POLLHUP or OsConstants.POLLERR)) != 0) {
                    break
                }

                for (i in entries.indices) {
                    if (!running) break
                    val (path, dev) = entries[i]
                    val revents = polls[i + offset].revents.toInt()
                    var dead = (revents and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL)) != 0
                    if (!dead && (revents and OsConstants.POLLIN) != 0) {
                        try {
                            val count = Os.read(dev.fd, buf, 0, buf.size)
                            if (count <= 0) {
                                dead = true
                            } else {
                                val eventTime = SystemClock.uptimeMillis()
                                dev.decoder.accept(buf, count) { type, code, value ->
                                    val action = state.onKeyEvent(path, type, code, value, eventTime)
                                    if (action != 0 && running && !isCaptureActive()) {
                                        onHotkey(action)
                                    }
                                }
                            }
                        } catch (e: ErrnoException) {
                            if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) {
                                dead = true
                            }
                        } catch (_: Throwable) {
                            dead = true
                        }
                    }
                    if (dead) {
                        devices.remove(path)
                        closeFd(dev.fd)
                        state.onDeviceRemoved(path)
                    }
                }
            }
        } catch (_: Throwable) {
            // Never crash the Shizuku UserService if /dev/input is restricted on a ROM.
        } finally {
            devices.values.forEach { closeFd(it.fd) }
            devices.clear()
            state.reset()
            synchronized(pipeLock) {
                wakeRead?.let(::closeFd)
                wakeWrite?.let(::closeFd)
                wakeRead = null
                wakeWrite = null
            }
            running = false
        }
    }

    private fun scanCandidatePaths(): Set<String> {
        val dir = File("/dev/input")
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return emptySet()
        val result = LinkedHashSet<String>()
        for (file in files) {
            val name = file.name
            if (!EVENT_NODE_REGEX.matches(name)) continue
            val capFile = File("/sys/class/input/$name/device/capabilities/key")
            val capText = runCatching { capFile.readText() }.getOrNull()
            // If sysfs is readable, filter strictly to keyboards exposing Ctrl+Alt+(M|Left|Right).
            // If SELinux denies sysfs read, fail open and attempt direct evdev open.
            if (!capText.isNullOrBlank()) {
                if (!EvdevHotkeyEngine.isKeyboardKeyCapabilities(capText, wordBits)) continue
            }
            result.add(file.absolutePath)
        }
        return result
    }

    private fun closeFd(fd: FileDescriptor) {
        runCatching { Os.close(fd) }
    }

    private companion object {
        val EVENT_NODE_REGEX = Regex("^event[0-9]+$")
        const val RESCAN_INTERVAL_MS = 1500L
        const val POLL_TIMEOUT_MS = 1500
        const val MAX_OPEN_ATTEMPTS = 3
        const val OPEN_RETRY_BACKOFF_MS = 15_000L
    }
}
