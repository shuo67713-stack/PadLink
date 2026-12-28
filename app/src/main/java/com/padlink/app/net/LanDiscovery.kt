package com.padlink.app.net

import android.os.Build
import com.padlink.app.protocol.PadLinkProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredDevice(
    val name: String,
    val ip: String,
    val port: Int,
    val lastSeenMs: Long
)

object LanDiscovery {

    fun localIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { result.add(it) }
                    }
                }
            }
        }
        return result
    }

    private fun broadcastTargets(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifAddr in iface.interfaceAddresses) {
                    val bc = ifAddr.broadcast
                    if (bc is Inet4Address) {
                        targets.add(bc)
                    }
                }
            }
        }
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        return targets.toList()
    }

    fun parseBeacon(payload: String, senderIp: String, nowMs: Long = System.currentTimeMillis()): DiscoveredDevice? {
        val parts = payload.trim().split("|")
        if (parts.size < 4) return null
        if (parts[0] != PadLinkProtocol.DISCOVERY_MAGIC) return null
        val port = parts[3].toIntOrNull() ?: return null
        val name = parts[2].ifBlank { "Android Pad" }
        return DiscoveredDevice(name = name, ip = senderIp, port = port, lastSeenMs = nowMs)
    }

    class Broadcaster(
        private val port: Int = PadLinkProtocol.CONTROL_PORT,
        private val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    ) {
        private val running = AtomicBoolean(false)
        private var thread: Thread? = null

        fun start() {
            if (!running.compareAndSet(false, true)) return
            thread = Thread({
                val safeName = deviceName.replace("|", " ")
                val bytes = "${PadLinkProtocol.DISCOVERY_MAGIC}|${PadLinkProtocol.PROTOCOL_VERSION}|$safeName|$port"
                    .toByteArray(StandardCharsets.UTF_8)
                var socket: DatagramSocket? = null
                try {
                    socket = DatagramSocket().apply { broadcast = true }
                    while (running.get()) {
                        for (target in broadcastTargets()) {
                            runCatching {
                                socket.send(DatagramPacket(bytes, bytes.size, target, PadLinkProtocol.DISCOVERY_PORT))
                            }
                        }
                        Thread.sleep(1000)
                    }
                } catch (_: InterruptedException) {
                    // normal stop
                } catch (_: Throwable) {
                    // ignore transient network errors
                } finally {
                    runCatching { socket?.close() }
                }
            }, "PadLink-Beacon").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            running.set(false)
            thread?.interrupt()
            thread = null
        }
    }

    class Listener(
        private val onUpdate: (List<DiscoveredDevice>) -> Unit
    ) {
        private val running = AtomicBoolean(false)
        private var socket: DatagramSocket? = null
        private var thread: Thread? = null

        fun start() {
            if (!running.compareAndSet(false, true)) return
            thread = Thread({
                val devices = LinkedHashMap<String, DiscoveredDevice>()
                val buf = ByteArray(512)
                try {
                    val s = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 1000
                        bind(InetSocketAddress(PadLinkProtocol.DISCOVERY_PORT))
                    }
                    socket = s
                    while (running.get()) {
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            s.receive(packet)
                            val ip = packet.address.hostAddress ?: continue
                            if (ip in localIpv4Addresses()) continue
                            val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                            val dev = parseBeacon(msg, ip) ?: continue
                            devices[ip] = dev
                        } catch (_: java.net.SocketTimeoutException) {
                            // prune stale entries
                        }
                        val now = System.currentTimeMillis()
                        val staleKeys = devices.values.filter { now - it.lastSeenMs > 4500 }.map { it.ip }
                        staleKeys.forEach { devices.remove(it) }
                        onUpdate(devices.values.toList())
                    }
                } catch (_: Throwable) {
                    // closed
                } finally {
                    runCatching { socket?.close() }
                }
            }, "PadLink-Discovery").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            running.set(false)
            runCatching { socket?.close() }
            thread?.interrupt()
            thread = null
        }
    }
}
