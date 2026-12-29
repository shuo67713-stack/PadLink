package com.padlink.app.extend

import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64

internal data class DeskInvite(val ips: List<String>, val port: Int, val pin: ByteArray, val token: ByteArray) {
    fun encode(): String {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        return "padlink://desk1/${ips.joinToString(",")}/$port/${b64.encodeToString(pin)}/${b64.encodeToString(token)}"
    }

    companion object {
        fun parse(raw: String): DeskInvite? = runCatching {
            val prefix = "padlink://desk1/"
            require(raw.startsWith(prefix) && raw.length <= 512)
            val fields = raw.removePrefix(prefix).split('/')
            require(fields.size == 4)
            val ips = fields[0].split(',').distinct()
            require(ips.size in 1..8)
            for (ip in ips) {
                val parts = ip.split('.')
                require(parts.size == 4 && parts.all { it.toInt() in 0..255 && it.toInt().toString() == it })
                require(parts.first().toInt() in 1..223 && parts.first() != "127")
            }
            val port = fields[1].toInt()
            require(port in 1024..65535)
            fun bytes(i: Int) = Base64.getUrlDecoder().decode(fields[i]).also { require(it.size == 32) }
            DeskInvite(ips, port, bytes(2), bytes(3))
        }.getOrNull()
    }
}

internal object DeskWire {
    const val MAGIC = 0x504c4431
    const val MAX_FRAME = 4 * 1024 * 1024
    const val CURSOR = 0
    const val PING = -1
    fun rate(n: Int): Int = when { n >= 120 -> 120; n >= 90 -> 90; n >= 60 -> 60; else -> 0 }
    fun readRate(input: DataInputStream): Int = input.readUnsignedByte().also { require(it == rate(it)) }
    fun video(out: DataOutputStream, data: ByteArray, pts: Long, flags: Int) {
        require(data.size in 1..MAX_FRAME)
        out.writeInt(data.size)
        out.writeLong(pts)
        out.writeInt(flags)
        out.write(data)
        out.flush()
    }
    fun cursor(out: DataOutputStream, x: Float, y: Float) {
        out.writeInt(CURSOR)
        out.writeFloat(x)
        out.writeFloat(y)
        out.flush()
    }
    fun receive(input: DataInputStream, video: (ByteArray, Long, Int) -> Unit, cursor: (Float, Float) -> Unit) {
        val size = input.readInt()
        if (size == PING) return
        if (size == CURSOR) {
            val x = input.readFloat()
            val y = input.readFloat()
            require((x == -1f && y == -1f) || (x in 0f..1f && y in 0f..1f))
            cursor(x, y)
        } else {
            require(size in 1..MAX_FRAME)
            val pts = input.readLong()
            val flags = input.readInt()
            val data = ByteArray(size)
            input.readFully(data)
            video(data, pts, flags)
        }
    }
}
