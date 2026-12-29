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

internal enum class DeskQuality(
    val id: Int,
    val hevcBaseMbps: Int,
    val avcBaseMbps: Int,
    val hevcCapMbps: Int,
    val avcCapMbps: Int,
    val qpMaxI: Int,
    val qpMaxP: Int
) {
    SHARP(0, 32, 42, 80, 100, 26, 28),
    BALANCED(1, 22, 30, 50, 65, 28, 32),
    SMOOTH(2, 16, 22, 36, 48, 30, 34);

    companion object {
        fun fromId(id: Int): DeskQuality = entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

internal data class DeskProfile(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val avcMaxFps: Int,
    val hevcMaxFps: Int
)

internal data class DeskChoice(
    val width: Int,
    val height: Int,
    val fps: Int,
    val hevc: Boolean,
    val fullRange: Boolean
)

internal object DeskWire {
    const val MAGIC = 0x504c4433
    const val CHANNEL_VIDEO: Byte = 1
    const val CHANNEL_CURSOR: Byte = 2
    const val MAX_FRAME = 8 * 1024 * 1024
    const val MAX_PROFILES = 8
    const val FLAG_HEVC = 1
    const val FLAG_FULL_RANGE = 2
    const val CURSOR = 0
    const val PING = -1
    private const val VERSION_MISMATCH = "两端版本不一致，请更新两台平板到同一版本"

    fun rate(n: Int): Int = when { n >= 120 -> 120; n >= 90 -> 90; n >= 60 -> 60; else -> 0 }
    fun readRate(input: DataInputStream): Int = input.readUnsignedByte().also { require(it == rate(it)) }

    fun validateGeometry(width: Int, height: Int, dpi: Int) {
        require(width in 640..3840 && width % 2 == 0)
        require(height in 480..2400 && height % 2 == 0)
        require(dpi in 120..640)
    }

    private fun validateProfile(profile: DeskProfile) {
        validateGeometry(profile.width, profile.height, profile.dpi)
        require(profile.avcMaxFps == rate(profile.avcMaxFps))
        require(profile.hevcMaxFps == rate(profile.hevcMaxFps))
        require(maxOf(profile.avcMaxFps, profile.hevcMaxFps) >= 60)
    }

    fun writeOffer(out: DataOutputStream, profiles: List<DeskProfile>) {
        require(profiles.size in 1..MAX_PROFILES)
        profiles.forEach(::validateProfile)
        out.writeInt(MAGIC)
        out.writeByte(profiles.size)
        for (p in profiles) {
            out.writeShort(p.width)
            out.writeShort(p.height)
            out.writeShort(p.dpi)
            out.writeByte(p.avcMaxFps)
            out.writeByte(p.hevcMaxFps)
        }
        out.flush()
    }

    fun readOffer(input: DataInputStream): List<DeskProfile> {
        require(input.readInt() == MAGIC) { VERSION_MISMATCH }
        val count = input.readUnsignedByte()
        require(count in 1..MAX_PROFILES)
        return List(count) {
            DeskProfile(
                width = input.readUnsignedShort(),
                height = input.readUnsignedShort(),
                dpi = input.readUnsignedShort(),
                avcMaxFps = readRate(input),
                hevcMaxFps = readRate(input)
            ).also(::validateProfile)
        }
    }

    fun writeChoice(out: DataOutputStream, choice: DeskChoice) {
        require(choice.width in 640..3840 && choice.width % 2 == 0)
        require(choice.height in 480..2400 && choice.height % 2 == 0)
        require(choice.fps == rate(choice.fps) && choice.fps >= 60)
        val flags = (if (choice.hevc) FLAG_HEVC else 0) or (if (choice.fullRange) FLAG_FULL_RANGE else 0)
        out.writeInt(MAGIC)
        out.writeShort(choice.width)
        out.writeShort(choice.height)
        out.writeByte(choice.fps)
        out.writeByte(flags)
        out.flush()
    }

    fun readChoice(input: DataInputStream): DeskChoice {
        require(input.readInt() == MAGIC) { VERSION_MISMATCH }
        val width = input.readUnsignedShort()
        val height = input.readUnsignedShort()
        val fps = readRate(input)
        val flags = input.readUnsignedByte()
        require(fps >= 60)
        require((flags and (FLAG_HEVC or FLAG_FULL_RANGE).inv()) == 0)
        require(width in 640..3840 && width % 2 == 0)
        require(height in 480..2400 && height % 2 == 0)
        return DeskChoice(
            width = width,
            height = height,
            fps = fps,
            hevc = (flags and FLAG_HEVC) != 0,
            fullRange = (flags and FLAG_FULL_RANGE) != 0
        )
    }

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

    fun readCursorOrPing(input: DataInputStream, cursor: (Float, Float) -> Unit) {
        val size = input.readInt()
        if (size == PING) return
        require(size == CURSOR) { "Unexpected cursor channel packet: $size" }
        val x = input.readFloat()
        val y = input.readFloat()
        require((x == -1f && y == -1f) || (x in 0f..1f && y in 0f..1f))
        cursor(x, y)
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

internal object DeskTuning {
    fun candidateGeometries(screenW: Int, screenH: Int, screenDpi: Int): List<Triple<Int, Int, Int>> {
        val rawW = maxOf(screenW, screenH)
        val rawH = minOf(screenW, screenH)
        if (rawW < 640 || rawH < 480) return listOf(Triple(1920, 1200, 240))
        val scale = minOf(1.0, 3840.0 / rawW, 2400.0 / rawH)
        val baseW = (rawW * scale).toInt()
        val baseH = (rawH * scale).toInt()

        fun align(v: Int, step: Int) = (v / step) * step
        fun scaled(targetW: Int): Pair<Int, Int> {
            val w = align(targetW, 16)
            val rawScaledH = ((baseH.toLong() * w + baseW / 2) / baseW).toInt()
            val h = (((rawScaledH + 8) / 16) * 16).coerceIn(480, 2400)
            return w to h
        }

        val candidates = LinkedHashSet<Pair<Int, Int>>()
        candidates.add(align(baseW, 2) to align(baseH, 2))
        val alignedNative = align(baseW, 16) to align(baseH, 16)
        if (alignedNative.first >= 640 && alignedNative.second >= 480) {
            candidates.add(alignedNative)
        }
        if (baseW > 2688) candidates.add(scaled(2560))
        if (baseW > 2368) candidates.add(scaled(2240))
        if (baseW > 1984) candidates.add(scaled(1920))
        candidates.add(1920 to 1200)

        val clampedDpi = screenDpi.coerceIn(160, 480)
        return candidates.take(6).map { (w, h) ->
            val dpi = ((clampedDpi.toLong() * w) / rawW).toInt().coerceIn(160, 480)
            Triple(w, h, dpi)
        }
    }

    fun planAttempts(profiles: List<DeskProfile>, maxFps: Int, quality: DeskQuality): List<Pair<DeskProfile, Int>> {
        val rates = listOf(120, 90, 60).filter { it <= maxFps }
        val sorted = profiles.sortedByDescending { it.width.toLong() * it.height }
        if (sorted.isEmpty() || rates.isEmpty()) return emptyList()
        val pool = if (quality == DeskQuality.SMOOTH) {
            sorted.filter { maxOf(it.width, it.height) <= 1920 }.ifEmpty { listOf(sorted.last()) }
        } else {
            sorted
        }
        val out = ArrayList<Pair<DeskProfile, Int>>()
        if (quality == DeskQuality.SHARP) {
            for (profile in pool) {
                val ceil = maxOf(profile.avcMaxFps, profile.hevcMaxFps)
                for (rate in rates) {
                    if (ceil >= rate) out.add(profile to rate)
                }
            }
        } else {
            for (rate in rates) {
                for (profile in pool) {
                    if (maxOf(profile.avcMaxFps, profile.hevcMaxFps) >= rate) out.add(profile to rate)
                }
            }
        }
        return out
    }

    fun targetBitrate(width: Int, height: Int, fps: Int, hevc: Boolean, quality: DeskQuality): Int {
        val pixelScale = (width.toDouble() * height.toDouble()) / (1920.0 * 1200.0)
        val resFactor = Math.pow(pixelScale.coerceAtLeast(0.25), 0.75)
        val fpsFactor = Math.pow((fps.toDouble() / 60.0).coerceAtLeast(1.0), 0.6)
        val baseMbps = if (hevc) quality.hevcBaseMbps else quality.avcBaseMbps
        val capMbps = if (hevc) quality.hevcCapMbps else quality.avcCapMbps
        val bps = (baseMbps * 1_000_000.0 * resFactor * fpsFactor).toLong()
        return bps.coerceIn(8_000_000L, capMbps * 1_000_000L).toInt()
    }
}

internal class BitrateController(
    initialBps: Int,
    private val minBps: Int = maxOf(8_000_000, (initialBps * 35L / 100L).toInt()),
    private val maxBps: Int = initialBps
) {
    var currentBps: Int = initialBps
        private set
    private var slowStreak = 0
    private var fastSinceMs = -1L
    private var lastAdjustMs = Long.MIN_VALUE / 4

    fun onFrameSent(writeMs: Long, nowMs: Long): Int? {
        if (writeMs >= 28L) {
            slowStreak++
            fastSinceMs = -1L
            if (slowStreak >= 3 && nowMs - lastAdjustMs >= 1500L && currentBps > minBps) {
                val next = maxOf(minBps, (currentBps * 80L / 100L).toInt())
                if (next < currentBps) {
                    currentBps = next
                    slowStreak = 0
                    lastAdjustMs = nowMs
                    return next
                }
            }
        } else {
            slowStreak = 0
            if (writeMs <= 6L && currentBps < maxBps) {
                if (fastSinceMs < 0L) {
                    fastSinceMs = nowMs
                } else if (nowMs - fastSinceMs >= 6000L && nowMs - lastAdjustMs >= 4000L) {
                    val next = minOf(maxBps, (currentBps * 112L / 100L).toInt())
                    if (next > currentBps) {
                        currentBps = next
                        fastSinceMs = nowMs
                        lastAdjustMs = nowMs
                        return next
                    }
                }
            } else if (writeMs > 6L) {
                fastSinceMs = -1L
            }
        }
        return null
    }
}
