package com.padlink.app.extend

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.UUID

/** One display per session. Call drain on a worker; close may run on another thread. */
class DisplayEncoder(context: Context) : Closeable {
    private val manager = checkNotNull(context.getSystemService(DisplayManager::class.java))
    private val lock = Any()
    @Volatile private var closed = false
    private var draining = false
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var virtual: VirtualDisplay? = null

    var fps = 0
        private set
    var mime = ""
        private set

    /** Independent receiver ceilings; a ceiling below 60 disables that codec. */
    @JvmOverloads
    fun start(maxFps: Int, allowHevc: Boolean, avcMaxFps: Int = maxFps): Display = synchronized(lock) {
        check(!closed && codec == null)
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && hardware(it)
        }
        var failure: Exception? = null
        rates@ for (rate in listOf(120, 90, 60)) {
            for (type in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
                val hevc = type == MediaFormat.MIMETYPE_VIDEO_HEVC
                if (hevc && (!allowHevc || rate > maxFps) || !hevc && rate > avcMaxFps) continue
                for (info in encoders) {
                    if (type !in info.supportedTypes) continue
                    val caps = try {
                        info.getCapabilitiesForType(type)
                    } catch (e: RuntimeException) {
                        failure = e
                        continue
                    }
                    val video = caps.videoCapabilities ?: continue
                    if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats ||
                        !video.areSizeAndRateSupported(WIDTH, HEIGHT, rate.toDouble())) continue
                    val bitrate = video.bitrateRange.clamp(rate * if (hevc) 200_000 else 300_000)
                    // Some vendors reject the optional zero-delay hint even for real-time encoders.
                    for (tuned in listOf(true, false)) {
                        check(!closed)
                        var keep = false
                        try {
                            val format = MediaFormat.createVideoFormat(type, WIDTH, HEIGHT).apply {
                                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                                setInteger(MediaFormat.KEY_FRAME_RATE, rate)
                                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                                if (Build.VERSION.SDK_INT >= 29) {
                                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, rate.toFloat())
                                }
                                if (tuned) {
                                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                                    setInteger(MediaFormat.KEY_LATENCY, 0)
                                }
                            }
                            val encoder = MediaCodec.createByCodecName(info.name)
                            codec = encoder
                            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            val input = encoder.createInputSurface()
                            surface = input
                            encoder.start()
                            val vd = createDisplay(input, rate)
                            virtual = vd
                            val display = vd.display
                            check(display.isValid)
                            // Older platforms choose a system rate; do not advertise 120 on a 60 Hz VD.
                            if (rate > 60 && display.refreshRate < rate - 1f) continue@rates
                            check(!closed)
                            mime = type
                            fps = rate
                            keep = true
                            return@synchronized display
                        } catch (e: Exception) {
                            failure = e
                        } finally {
                            if (!keep) releaseLocked()
                        }
                    }
                }
            }
        }
        throw IllegalStateException("No compatible 1920x1200 hardware encoder / virtual display", failure)
    }

    private fun hardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated && !info.isAlias
        // API 28 has no hardware flag. Prefer known vendor components over unknown SW codecs.
        val name = info.name.lowercase()
        return !name.contains(".sw.") && !name.contains(".sw-") &&
            listOf("omx.qcom.", "omx.exynos.", "omx.mtk.", "omx.hisi.", "omx.nvidia.",
                "omx.rk.", "omx.amlogic.", "omx.sprd.", "c2.qti.").any { name.startsWith(it) }
    }

    private fun createDisplay(input: Surface, rate: Int): VirtualDisplay {
        val name = "PadLink-${UUID.randomUUID()}"
        // OWN_CONTENT_ONLY explicitly overrides PUBLIC's default auto-mirror behavior.
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        return checkNotNull(if (Build.VERSION.SDK_INT >= 35) {
            val config = VirtualDisplayConfig.Builder(name, WIDTH, HEIGHT, DPI)
                .setFlags(flags).setSurface(input).setRequestedRefreshRate(rate.toFloat()).build()
            manager.createVirtualDisplay(config)
        } else {
            manager.createVirtualDisplay(name, WIDTH, HEIGHT, DPI, input, flags)
        })
    }

    private data class Packet(val bytes: ByteArray, val pts: Long, val flags: Int)

    private fun next(encoder: MediaCodec, info: MediaCodec.BufferInfo): Packet? {
        val index = encoder.dequeueOutputBuffer(info, 10_000L)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val format = encoder.outputFormat
            val csd = ByteArrayOutputStream()
            for (key in listOf("csd-0", "csd-1", "csd-2")) {
                val data = format.getByteBuffer(key)?.duplicate() ?: continue
                csd.write(ByteArray(data.remaining()).also { data.get(it) })
            }
            if (csd.size() == 0) return null
            return Packet(csd.toByteArray(), 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        }
        if (index < 0) return null
        try {
            val bytes = ByteArray(info.size)
            if (bytes.isNotEmpty()) {
                val buffer = checkNotNull(encoder.getOutputBuffer(index))
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                buffer.get(bytes)
            }
            return Packet(bytes, info.presentationTimeUs, info.flags)
        } finally {
            encoder.releaseOutputBuffer(index, false)
        }
    }

    fun drain(emit: (ByteArray, Long, Int) -> Unit) {
        synchronized(lock) {
            if (closed) return
            check(codec != null && !draining)
            draining = true
        }
        try {
            val info = MediaCodec.BufferInfo()
            var config: ByteArray? = null
            var partial: ByteArrayOutputStream? = null
            var firstPts = 0L
            var savedFlags = 0
            while (!closed) {
                // Copy and release before invoking arbitrary (potentially blocking) transport code.
                val packet = synchronized(lock) {
                    if (closed) return
                    next(checkNotNull(codec), info)
                } ?: continue
                val more = packet.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0
                if (partial == null) firstPts = packet.pts
                savedFlags = savedFlags or (packet.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME.inv())
                if (more || partial != null) {
                    val out = partial ?: ByteArrayOutputStream().also { partial = it }
                    out.write(packet.bytes)
                    if (more) continue
                }
                val bytes = partial?.toByteArray() ?: packet.bytes
                partial = null
                val flags = savedFlags
                savedFlags = 0
                if (closed) return
                if (bytes.isNotEmpty()) {
                    if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        // Most codecs publish the same parameter sets via format and config buffer.
                        if (!bytes.contentEquals(config)) {
                            config = bytes.copyOf()
                            emit(bytes, firstPts, flags)
                        }
                    } else {
                        check(config != null) { "Encoder returned video without codec config" }
                        emit(bytes, firstPts, flags)
                    }
                }
                if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        } finally {
            close()
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) { releaseLocked() }
    }

    private fun releaseLocked() {
        runCatching { virtual?.release() }
        virtual = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { surface?.release() }
        surface = null
    }

    private companion object {
        const val WIDTH = 1920
        const val HEIGHT = 1200
        const val DPI = 240
    }
}
