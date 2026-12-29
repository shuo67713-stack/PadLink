package com.padlink.app.extend

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.TypedValue
import android.view.*
import android.widget.*
import com.padlink.app.net.LanDiscovery
import com.padlink.app.net.QrPairing
import java.io.*
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.math.ceil

class ViewerActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var root: FrameLayout
    private lateinit var canvas: FrameLayout
    private lateinit var hud: FrameLayout
    private lateinit var status: TextView
    private lateinit var qr: ImageView
    private lateinit var cursor: CursorView
    @Volatile private var stopped = false
    @Volatile private var connected = false
    @Volatile private var server: SSLServerSocket? = null
    @Volatile private var videoClient: SSLSocket? = null
    @Volatile private var cursorClient: SSLSocket? = null
    private val pendingCursor = AtomicReference<Pair<Float, Float>?>()
    private val cursorFrameQueued = AtomicBoolean()
    private val applyCursor = Runnable {
        cursorFrameQueued.set(false)
        if (stopped) return@Runnable
        val pos = pendingCursor.getAndSet(null) ?: return@Runnable
        if (pos.first < 0f) {
            cursor.visibility = View.GONE
        } else {
            cursor.visibility = View.VISIBLE
            cursor.translationX = pos.first * (canvas.width - 1).coerceAtLeast(0)
            cursor.translationY = pos.second * (canvas.height - 1).coerceAtLeast(0)
        }
    }
    private var started = false
    private var streamW = 1920
    private var streamH = 1200
    private val expire = Runnable {
        if (qr.visibility == View.VISIBLE) { status.text = "配对已超时，请返回重新打开"; stopLink() }
    }
    private val hideHud = Runnable {
        if (connected && !stopped) hud.visibility = View.GONE
    }

    private class CursorView(context: Context) : View(context) {
        private val dp = context.resources.displayMetrics.density
        private val scale = dp / 1f
        private val arrowW = 15f * scale
        private val arrowH = 22f * scale
        private val strokePx = 1.5f * dp
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, arrowH)
            lineTo(arrowW * 0.34f, arrowH * 0.72f)
            lineTo(arrowW * 0.58f, arrowH * 0.99f)
            lineTo(arrowW * 0.78f, arrowH * 0.90f)
            lineTo(arrowW * 0.55f, arrowH * 0.64f)
            lineTo(arrowW * 0.94f, arrowH * 0.64f)
            close()
        }

        init {
            val pad = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, context.resources.displayMetrics)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            // Keep tip aligned at exact (0, 0) while reserving measurement room for outline.
            minimumWidth = ceil(arrowW + pad * 2).toInt()
            minimumHeight = ceil(arrowH + pad * 2).toInt()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(minimumWidth, minimumHeight)
        }

        override fun onDraw(c: Canvas) {
            c.drawPath(path, fillPaint)
            c.drawPath(path, strokePaint)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        val mode = activeDisplay().mode
        streamW = maxOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(1)
        streamH = minOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(1)

        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnClickListener {
                if (!connected || stopped) return@setOnClickListener
                hud.removeCallbacks(hideHud)
                if (hud.visibility == View.VISIBLE) {
                    hud.visibility = View.GONE
                } else {
                    hud.visibility = View.VISIBLE
                    hud.postDelayed(hideHud, HUD_AUTO_HIDE_MS)
                }
            }
        }
        canvas = FrameLayout(this).apply { clipChildren = false }
        root.addView(canvas, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            updateCanvasLayout(r - l, b - t)
        }
        canvas.addView(SurfaceView(this).apply { holder.addCallback(this@ViewerActivity) })
        cursor = CursorView(this).apply { visibility = View.GONE }
        canvas.addView(cursor, FrameLayout.LayoutParams(-2, -2))
        qr = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(0, 100, 0, 50) }
        root.addView(qr)

        hud = FrameLayout(this)
        status = TextView(this).apply {
            text = "正在探测硬件解码能力…"
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(16, 10, 16, 10)
        }
        hud.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        hud.addView(
            Button(this).apply { text = "退出扩展"; setOnClickListener { finish() } },
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END)
        )
        root.addView(hud, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        setContentView(root)
        enterImmersive()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    private fun enterImmersive() {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= 30) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                )
        }
    }

    private fun activeDisplay(): Display = if (Build.VERSION.SDK_INT >= 30) {
        display ?: fallbackDefaultDisplay()
    } else {
        fallbackDefaultDisplay()
    }

    @Suppress("DEPRECATION")
    private fun fallbackDefaultDisplay(): Display = windowManager.defaultDisplay

    private fun updateCanvasLayout(availW: Int, availH: Int) {
        if (availW <= 0 || availH <= 0 || streamW <= 0 || streamH <= 0) return
        val (w, h) = if (availW.toLong() * streamH <= availH.toLong() * streamW) {
            availW to ((availW.toLong() * streamH + streamW / 2) / streamW).toInt()
        } else {
            ((availH.toLong() * streamW + streamH / 2) / streamH).toInt() to availH
        }
        val lp = canvas.layoutParams
        if (lp.width != w || lp.height != h) {
            canvas.layoutParams = FrameLayout.LayoutParams(w.coerceAtLeast(1), h.coerceAtLeast(1), Gravity.CENTER)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (started || stopped) return
        started = true
        val d = activeDisplay()
        val mode = d.mode
        val physW = mode.physicalWidth
        val physH = mode.physicalHeight
        val maxHz = d.supportedModes.maxOfOrNull { it.refreshRate } ?: mode.refreshRate
        val dpi = resources.displayMetrics.densityDpi
        val limit = DeskWire.rate((maxHz + 1).toInt())
        thread(name = "DeskViewer") {
            try {
                val offers = DeskTuning.candidateGeometries(physW, physH, dpi).mapNotNull { (w, h, dDpi) ->
                    val avc = minOf(limit, DeskWire.rate(DisplayDecoder.maxFps("video/avc", w, h)))
                    val hevc = minOf(limit, DeskWire.rate(DisplayDecoder.maxFps("video/hevc", w, h)))
                    if (maxOf(avc, hevc) >= 60) DeskProfile(w, h, dDpi, avc, hevc) else null
                }
                require(offers.isNotEmpty()) { "本机不支持硬件解码" }
                val best = offers.first()
                val (listener, invite) = DeskTls.listen(LanDiscovery.localIpv4Addresses())
                server = listener
                if (stopped) return@thread
                val bitmap = QrPairing.generateQrBitmap(invite.encode(), 720) ?: error("配对码生成失败")
                runOnUiThread {
                    if (!stopped) {
                        qr.setImageBitmap(bitmap)
                        status.text = "在主控选择「扫码扩展」 · 最高 ${best.width}×${best.height}@${maxOf(best.avcMaxFps, best.hevcMaxFps)}Hz · 2 分钟有效"
                        qr.postDelayed(expire, 120000)
                    }
                }
                var videoSock: SSLSocket? = null
                var cursorSock: SSLSocket? = null
                var videoInput: DataInputStream? = null
                var cursorInput: DataInputStream? = null
                repeat(2) { idx ->
                    if (idx == 1) listener.soTimeout = 6000
                    val socket = listener.accept() as SSLSocket
                    if (stopped) { runCatching { socket.close() }; return@thread }
                    socket.soTimeout = 6000
                    socket.tcpNoDelay = true
                    socket.startHandshake()
                    val bufSize = if (idx == 0) 131072 else 1024
                    val stream = DataInputStream(BufferedInputStream(socket.inputStream, bufSize))
                    val token = ByteArray(32).also { stream.readFully(it) }
                    require(MessageDigest.isEqual(token, invite.token)) { "配对失败" }
                    val channel = stream.readByte()
                    when (channel) {
                        DeskWire.CHANNEL_VIDEO -> {
                            require(videoSock == null) { "视频通道重复" }
                            videoSock = socket
                            videoInput = stream
                            videoClient = socket
                        }
                        DeskWire.CHANNEL_CURSOR -> {
                            require(cursorSock == null) { "光标通道重复" }
                            cursorSock = socket
                            cursorInput = stream
                            cursorClient = socket
                        }
                        else -> throw IllegalArgumentException("两端版本不一致，请更新两台平板到同一版本")
                    }
                }
                listener.close()
                val socket = checkNotNull(videoSock)
                val input = checkNotNull(videoInput)
                val cSocket = checkNotNull(cursorSock)
                val cInput = checkNotNull(cursorInput)
                runOnUiThread { qr.removeCallbacks(expire); qr.visibility = View.GONE; status.text = "协商扩展屏参数…" }
                DeskWire.writeOffer(DataOutputStream(socket.outputStream), offers)
                socket.soTimeout = 20000
                val choice = DeskWire.readChoice(input)
                val offer = offers.firstOrNull { it.width == choice.width && it.height == choice.height }
                require(offer != null && choice.fps in 60..(if (choice.hevc) offer.hevcMaxFps else offer.avcMaxFps)) {
                    "主控选择的分辨率或帧率超出接收端能力"
                }
                // Static desktops can legitimately produce no video for minutes.
                socket.soTimeout = 12000
                cSocket.soTimeout = 12000
                val postCursor: (Float, Float) -> Unit = { x, y ->
                    pendingCursor.set(x to y)
                    if (cursorFrameQueued.compareAndSet(false, true)) {
                        canvas.postOnAnimation(applyCursor)
                    }
                }
                thread(name = "DeskCursorRx", priority = Thread.MAX_PRIORITY) {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                    try {
                        while (!stopped) {
                            DeskWire.readCursorOrPing(cInput, postCursor)
                        }
                    } catch (_: Exception) {
                        if (!stopped) stopLink()
                    }
                }
                val mime = if (choice.hevc) "video/hevc" else "video/avc"
                val colorTag = if (choice.fullRange) " · 全色域" else ""
                runOnUiThread {
                    if (!stopped) {
                        streamW = choice.width
                        streamH = choice.height
                        updateCanvasLayout(root.width, root.height)
                        DisplayDecoder.preferRefresh(window, choice.fps)
                        connected = true
                        status.text = "${choice.width}×${choice.height} · ${mime.substringAfter('/').uppercase()}$colorTag · 目标 ${choice.fps} Hz · 等待画面"
                        hud.removeCallbacks(hideHud)
                        hud.visibility = View.VISIBLE
                        hud.postDelayed(hideHud, HUD_AUTO_HIDE_MS)
                    }
                }
                DisplayDecoder(holder.surface).use { decoder ->
                    decoder.start(mime, choice.width, choice.height, choice.fps, choice.fullRange)
                    var lastTime = SystemClock.elapsedRealtime()
                    var lastFrames = 0L
                    var rxBytes = 0L
                    val feed: (ByteArray, Long, Int) -> Unit = { data, pts, flags ->
                        rxBytes += data.size
                        decoder.feed(data, pts, flags)
                    }
                    while (!stopped) {
                        DeskWire.receive(input, feed, postCursor)
                        val now = SystemClock.elapsedRealtime()
                        val elapsed = now - lastTime
                        if (elapsed >= 1000) {
                            socket.outputStream.write(1)
                            socket.outputStream.flush()
                            val count = decoder.renderedFrames
                            val actual = (count - lastFrames) * 1000 / elapsed
                            val mbps = rxBytes * 8.0 / (elapsed * 1000.0)
                            rxBytes = 0L
                            lastFrames = count
                            lastTime = now
                            val mbpsText = String.format(Locale.US, "%.1f", mbps)
                            runOnUiThread {
                                if (!stopped) {
                                    status.text = "${choice.width}×${choice.height} · ${mime.substringAfter('/').uppercase()}$colorTag · 目标 ${choice.fps} Hz · 渲染 $actual fps · $mbpsText Mbps"
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                connected = false
                if (!stopped) runOnUiThread {
                    hud.removeCallbacks(hideHud)
                    hud.visibility = View.VISIBLE
                    status.text = "扩展结束：${e.message ?: e.javaClass.simpleName} · 返回后可重新连接"
                    qr.visibility = View.GONE
                    cursor.visibility = View.GONE
                }
            } finally {
                stopLink()
                runOnUiThread {
                    qr.removeCallbacks(expire)
                    hud.removeCallbacks(hideHud)
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    DisplayDecoder.preferRefresh(window, 0)
                }
            }
        }
    }

    private fun stopLink() {
        stopped = true
        val v = videoClient
        val c = cursorClient
        val listener = server
        thread(name = "DeskViewerClose") {
            runCatching { v?.close() }
            runCatching { c?.close() }
            runCatching { listener?.close() }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) { stopLink() }
    override fun onStop() {
        hud.removeCallbacks(hideHud)
        qr.removeCallbacks(expire)
        canvas.removeCallbacks(applyCursor)
        stopLink()
        super.onStop()
        finish()
    }

    private companion object {
        const val HUD_AUTO_HIDE_MS = 2500L
    }
}
