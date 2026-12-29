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
import android.os.Bundle
import android.util.Range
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
    private var activeBitrateRange: Range<Int>? = null

    var width = 0
        private set
    var height = 0
        private set
    var dpi = 0
        private set
    var fps = 0
        private set
    var mime = ""
        private set
    var fullRange = false
        private set
    @Volatile var bitrate = 0
        private set

    internal fun start(
        profiles: List<DeskProfile>,
        maxFps: Int,
        allowHevc: Boolean,
        quality: DeskQuality = DeskQuality.SHARP
    ): Display = synchronized(lock) {
        check(!closed && codec == null)
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && hardware(it)
        }
        val attempts = DeskTuning.planAttempts(profiles, maxFps, quality)
        var systemRateCap = Int.MAX_VALUE
        var failure: Exception? = null
        attempts@ for ((profile, rate) in attempts) {
            if (rate > 60 && rate > systemRateCap) continue
            for (type in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
                val hevc = type == MediaFormat.MIMETYPE_VIDEO_HEVC
                if (hevc && (!allowHevc || rate > profile.hevcMaxFps) || !hevc && rate > profile.avcMaxFps) continue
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
                        profile.width % video.widthAlignment != 0 ||
                        profile.height % video.heightAlignment != 0 ||
                        !video.areSizeAndRateSupported(profile.width, profile.height, rate.toDouble())
                    ) continue
                    val targetBps = video.bitrateRange.clamp(
                        DeskTuning.targetBitrate(profile.width, profile.height, rate, hevc, quality)
                    )
                    val profileLevel = selectProfileLevel(caps, hevc)
                    val vbrSupported = caps.encoderCapabilities?.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    ) == true
                    val qpBoundsSupported = Build.VERSION.SDK_INT >= 31 &&
                        caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_QpBounds)
                    // Try full quality tuning first, then drop optional color-range/QP/latency keys, then base format.
                    for (tier in listOf(2, 1, 0)) {
                        check(!closed)
                        var keep = false
                        var usedFullRange = false
                        try {
                            val format = MediaFormat.createVideoFormat(type, profile.width, profile.height).apply {
                                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                                setInteger(MediaFormat.KEY_BIT_RATE, targetBps)
                                setInteger(MediaFormat.KEY_FRAME_RATE, rate)
                                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
                                if (Build.VERSION.SDK_INT >= 29) {
                                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, rate.toFloat())
                                }
                                if (tier >= 1) {
                                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                                    setInteger(MediaFormat.KEY_OPERATING_RATE, rate)
                                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 150_000L)
                                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                                    if (vbrSupported) {
                                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                                    }
                                    if (profileLevel != null) {
                                        setInteger(MediaFormat.KEY_PROFILE, profileLevel.first)
                                        setInteger(MediaFormat.KEY_LEVEL, profileLevel.second)
                                    }
                                }
                                if (tier >= 2) {
                                    setInteger(MediaFormat.KEY_LATENCY, 0)
                                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                                    usedFullRange = true
                                    if (qpBoundsSupported) {
                                        setInteger(MediaFormat.KEY_VIDEO_QP_MIN, 8)
                                        setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 8)
                                        setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 8)
                                        setInteger(MediaFormat.KEY_VIDEO_QP_MAX, quality.qpMaxP)
                                        setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, quality.qpMaxI)
                                        setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, quality.qpMaxP)
                                    }
                                }
                            }
                            val encoder = MediaCodec.createByCodecName(info.name)
                            codec = encoder
                            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            val input = encoder.createInputSurface()
                            surface = input
                            encoder.start()
                            val vd = createDisplay(input, profile.width, profile.height, profile.dpi, rate)
                            virtual = vd
                            val display = vd.display
                            check(display.isValid)
                            // Older platforms choose a system rate; do not advertise 120 on a 60 Hz VD.
                            if (rate > 60 && display.refreshRate < rate - 1f) {
                                systemRateCap = minOf(systemRateCap, display.refreshRate.toInt() + 1)
                                continue@attempts
                            }
                            check(!closed)
                            width = profile.width
                            height = profile.height
                            dpi = profile.dpi
                            mime = type
                            fps = rate
                            fullRange = usedFullRange
                            bitrate = targetBps
                            activeBitrateRange = video.bitrateRange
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
        throw IllegalStateException("No compatible hardware encoder / virtual display", failure)
    }

    fun setBitrate(bps: Int): Int = synchronized(lock) {
        val encoder = codec ?: return@synchronized bitrate
        if (closed) return@synchronized bitrate
        val clamped = activeBitrateRange?.clamp(bps) ?: bps
        if (clamped == bitrate) return@synchronized bitrate
        runCatching {
            val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped) }
            encoder.setParameters(params)
            bitrate = clamped
        }
        bitrate
    }

    private fun selectProfileLevel(caps: MediaCodecInfo.CodecCapabilities, hevc: Boolean): Pair<Int, Int>? {
        val levels = caps.profileLevels ?: return null
        val targetProfile = if (hevc) {
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        } else {
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        }
        return levels.filter { it.profile == targetProfile }.maxByOrNull { it.level }?.let { it.profile to it.level }
    }

    private fun hardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated && !info.isAlias
        // API 28 has no hardware flag. Prefer known vendor components over unknown SW codecs.
        val name = info.name.lowercase()
        return !name.contains(".sw.") && !name.contains(".sw-") &&
            listOf("omx.qcom.", "omx.exynos.", "omx.mtk.", "omx.hisi.", "omx.nvidia.",
                "omx.rk.", "omx.amlogic.", "omx.sprd.", "c2.qti.").any { name.startsWith(it) }
    }

    private fun createDisplay(input: Surface, w: Int, h: Int, densityDpi: Int, rate: Int): VirtualDisplay {
        val name = "PadLink-${UUID.randomUUID()}"
        // OWN_CONTENT_ONLY explicitly overrides PUBLIC's default auto-mirror behavior.
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        return checkNotNull(if (Build.VERSION.SDK_INT >= 35) {
            val config = VirtualDisplayConfig.Builder(name, w, h, densityDpi)
                .setFlags(flags).setSurface(input).setRequestedRefreshRate(rate.toFloat()).build()
            manager.createVirtualDisplay(config)
        } else {
            manager.createVirtualDisplay(name, w, h, densityDpi, input, flags)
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
        activeBitrateRange = null
    }
}
