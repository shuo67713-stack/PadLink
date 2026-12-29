package com.padlink.app.extend

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.Window
import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/** One stream per instance. The caller owns the Surface and supplies complete access units. */
class DisplayDecoder(private val surface: Surface) : Closeable {
    companion object {
        private const val WIDTH = 1920
        private const val HEIGHT = 1200
        private val rates = listOf(120, 90, 60)

        private data class Candidate(val name: String, val rates: List<Int>, val lowLatency: Boolean)

        private fun hardware(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated && !info.isAlias
            // API 28 has no hardware flag. Reject known software components and unknown families.
            val name = info.name.lowercase()
            return (name.startsWith("omx.") || name.startsWith("c2.")) &&
                listOf("omx.google.", "omx.ffmpeg.", "c2.android.", "c2.google.", "omx.pv.").none { name.startsWith(it) } &&
                !name.contains(".sw.") && !name.contains(".sw.dec") && !name.contains(".hevcswvdec")
        }

        private fun candidates(mime: String): List<Candidate> {
            if (mime != MediaFormat.MIMETYPE_VIDEO_AVC && mime != MediaFormat.MIMETYPE_VIDEO_HEVC) return emptyList()
            val infos = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            } catch (_: Exception) {
                return emptyList()
            }
            return infos.mapNotNull { info ->
                try {
                    if (info.isEncoder || !hardware(info) || mime !in info.supportedTypes) return@mapNotNull null
                    val caps = info.getCapabilitiesForType(mime)
                    val video = caps.videoCapabilities ?: return@mapNotNull null
                    val supported = rates.filter { video.areSizeAndRateSupported(WIDTH, HEIGHT, it.toDouble()) }
                    val lowLatency = Build.VERSION.SDK_INT >= 30 &&
                        caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                    Candidate(info.name, supported, lowLatency)
                } catch (_: Exception) {
                    null // A broken vendor component must not hide the other decoders.
                }
            }.sortedByDescending { it.lowLatency }
        }

        /** Advertised decoder limits, not a benchmark or the display's refresh rate. */
        fun maxFps(mime: String): Int = candidates(mime).maxOfOrNull { it.rates.firstOrNull() ?: 0 } ?: 0

        /** Call on the UI thread. A non-positive fps clears the window's mode preference. */
        fun preferRefresh(window: Window, fps: Int) {
            val attrs = window.attributes
            if (fps <= 0) {
                attrs.preferredDisplayModeId = 0
                attrs.preferredRefreshRate = 0f
            } else {
                @Suppress("DEPRECATION")
                val display = window.decorView.display ?: window.windowManager.defaultDisplay
                val current = display.mode
                val modes = display.supportedModes.filter {
                    it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
                }.sortedBy { it.refreshRate }
                // Prefer 60/120 Hz for 60 fps over uneven cadence at 90 Hz. Allow 59.94 Hz.
                val mode = modes.firstOrNull {
                    val multiple = (it.refreshRate / fps).roundToInt().coerceAtLeast(1)
                    abs(it.refreshRate - fps * multiple) < 0.5f
                } ?: modes.firstOrNull { it.refreshRate >= fps } ?: modes.lastOrNull() ?: return
                attrs.preferredDisplayModeId = mode.modeId
                attrs.preferredRefreshRate = mode.refreshRate
            }
            window.attributes = attrs
        }
    }

    private val count = AtomicLong()
    val renderedFrames: Long get() = count.get()
    private var worker: HandlerThread? = null
    private var active: Session? = null
    private var closed = false

    // Keep the codec callback independent of network reads, including when the sender goes idle.
    private class Session(val codec: MediaCodec) : MediaCodec.Callback() {
        val inputs = LinkedBlockingQueue<Int>()
        @Volatile var failure: Exception? = null

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            inputs.offer(index)
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                codec.releaseOutputBuffer(index, render)
            } catch (e: Exception) {
                failure = e
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) { failure = e }
    }

    @Synchronized
    fun start(mime: String, fps: Int) {
        check(!closed && worker == null) { "Decoder already started or closed" }
        check(surface.isValid) { "Invalid decoder surface" }
        val choices = candidates(mime).filter { fps in it.rates }
        require(choices.isNotEmpty()) { "No hardware decoder for $mime ${WIDTH}x$HEIGHT@$fps" }
        val thread = HandlerThread("PadLink-Decode").apply { start() }
        worker = thread
        try {
            val handler = Handler(thread.looper)
            var lastError: Exception? = null
            for (choice in choices) {
                // Some vendors advertise low latency but reject the optional format key.
                for (lowLatency in listOf(choice.lowLatency, false).distinct()) {
                    var codec: MediaCodec? = null
                    try {
                        val decoder = MediaCodec.createByCodecName(choice.name)
                        codec = decoder
                        val session = Session(decoder)
                        val format = MediaFormat.createVideoFormat(mime, WIDTH, HEIGHT).apply {
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                            if (Build.VERSION.SDK_INT >= 30 && lowLatency) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        decoder.setCallback(session, handler)
                        decoder.configure(format, surface, null, 0)
                        decoder.setOnFrameRenderedListener({ _, _, _ -> count.incrementAndGet() }, handler)
                        decoder.start()
                        active = session
                        hintRate(fps)
                        return
                    } catch (e: Exception) {
                        lastError = e
                        runCatching { codec?.release() }
                    }
                }
            }
            throw IllegalStateException("Could not start $mime decoder", lastError)
        } finally {
            if (active == null) close()
        }
    }

    /** Feed Annex-B codec config before the first keyframe. Never silently drop a reference frame. */
    @Synchronized
    fun feed(data: ByteArray, ptsUs: Long, flags: Int) {
        val session = checkNotNull(active) { "Decoder not running" }
        session.failure?.let { throw it }
        check(surface.isValid) { "Decoder surface lost" }
        val index = session.inputs.poll(250, TimeUnit.MILLISECONDS)
            ?: throw IllegalStateException("Decoder input stalled", session.failure)
        val codec = session.codec
        val buffer = checkNotNull(codec.getInputBuffer(index))
        buffer.clear()
        require(data.size <= buffer.remaining()) { "Access unit exceeds decoder input capacity" }
        buffer.put(data)
        codec.queueInputBuffer(index, 0, data.size, ptsUs, flags)
    }

    private fun hintRate(fps: Int) {
        if (Build.VERSION.SDK_INT >= 30 && surface.isValid) {
            runCatching { surface.setFrameRate(fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val session = active
        active = null
        try {
            if (session != null) {
                runCatching { session.codec.release() }
                hintRate(0)
            }
        } finally {
            worker?.quitSafely()
            worker = null
        }
    }
}
