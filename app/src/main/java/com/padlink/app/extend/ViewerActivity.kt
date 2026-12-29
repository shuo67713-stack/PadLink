package com.padlink.app.extend

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.*
import android.widget.*
import com.padlink.app.net.LanDiscovery
import com.padlink.app.net.QrPairing
import java.io.*
import java.security.MessageDigest
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class ViewerActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var canvas: FrameLayout
    private lateinit var status: TextView
    private lateinit var qr: ImageView
    private lateinit var cursor: TextView
    @Volatile private var stopped = false
    @Volatile private var server: SSLServerSocket? = null
    @Volatile private var client: SSLSocket? = null
    private var started = false
    private val expire = Runnable {
        if (qr.visibility == View.VISIBLE) { status.text = "配对已超时，请返回重新打开"; stopLink() }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        canvas = FrameLayout(this)
        root.addView(canvas, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val width = minOf(r-l, (b-t)*16/10)
            if (width > 0 && width != canvas.layoutParams.width) canvas.layoutParams = FrameLayout.LayoutParams(width, width*10/16, Gravity.CENTER)
        }
        canvas.addView(SurfaceView(this).apply { holder.addCallback(this@ViewerActivity) })
        cursor = TextView(this).apply { text = "➤"; textSize = 22f; setTextColor(Color.WHITE); setShadowLayer(4f, 1f, 1f, Color.BLACK); visibility = View.GONE }
        canvas.addView(cursor, FrameLayout.LayoutParams(-2, -2))
        qr = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(0, 100, 0, 50) }
        root.addView(qr)
        status = TextView(this).apply { text = "正在探测硬件解码能力…"; setTextColor(Color.WHITE); setBackgroundColor(0x99000000.toInt()); setPadding(16, 10, 16, 10) }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        root.addView(Button(this).apply { text = "退出扩展"; setOnClickListener { finish() } }, FrameLayout.LayoutParams(-2,-2, Gravity.TOP or Gravity.END))
        setContentView(root)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (started || stopped) return
        started = true
        val hz = windowManager.defaultDisplay.supportedModes.maxOfOrNull { it.refreshRate } ?: 60f
        val limit = DeskWire.rate((hz + 1).toInt())
        thread(name = "DeskViewer") {
            try {
                val avc = minOf(limit, DeskWire.rate(DisplayDecoder.maxFps("video/avc")))
                val hevc = minOf(limit, DeskWire.rate(DisplayDecoder.maxFps("video/hevc")))
                require(maxOf(avc, hevc) >= 60) { "本机不支持 1920×1200 硬件解码" }
                val (listener, invite) = DeskTls.listen(LanDiscovery.localIpv4Addresses())
                server = listener
                if (stopped) return@thread
                val bitmap = QrPairing.generateQrBitmap(invite.encode(), 720) ?: error("配对码生成失败")
                runOnUiThread {
                    if (!stopped) {
                        qr.setImageBitmap(bitmap)
                        status.text = "在主控选择「扫码扩展」 · 仅向可信主控展示 · 2 分钟有效"
                        qr.postDelayed(expire, 120000)
                    }
                }
                val socket = listener.accept() as SSLSocket
                client = socket
                listener.close()
                if (stopped) return@thread
                socket.soTimeout = 6000
                socket.tcpNoDelay = true
                socket.startHandshake()
                val input = DataInputStream(BufferedInputStream(socket.inputStream, 32768))
                val token = ByteArray(32).also { input.readFully(it) }
                require(MessageDigest.isEqual(token, invite.token)) { "配对失败" }
                runOnUiThread { qr.removeCallbacks(expire); qr.visibility = View.GONE; status.text = "协商扩展屏参数…" }
                DataOutputStream(socket.outputStream).apply { writeInt(DeskWire.MAGIC); writeByte(avc); writeByte(hevc); flush() }
                socket.soTimeout = 20000
                require(input.readInt() == DeskWire.MAGIC)
                val useHevc = input.readBoolean()
                val fps = DeskWire.readRate(input)
                require(fps in 60..(if (useHevc) hevc else avc))
                // Static desktops can legitimately produce no video for minutes.
                socket.soTimeout = 12000
                val mime = if (useHevc) "video/hevc" else "video/avc"
                runOnUiThread { if (!stopped) {
                    DisplayDecoder.preferRefresh(window, fps)
                    status.text = "1920×1200 · 目标 $fps Hz · 等待画面"
                } }
                DisplayDecoder(holder.surface).use { decoder ->
                    decoder.start(mime, fps)
                    var lastTime = SystemClock.elapsedRealtime()
                    var lastFrames = 0L
                    val move: (Float, Float) -> Unit = { x, y ->
                        runOnUiThread {
                            cursor.visibility = if (x < 0f) View.GONE else View.VISIBLE
                            cursor.x = x * (canvas.width - cursor.width)
                            cursor.y = y * (canvas.height - cursor.height)
                        }
                    }
                    val feed = decoder::feed
                    while (!stopped) {
                        DeskWire.receive(input, feed, move)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTime >= 1000) {
                            socket.outputStream.write(1)
                            socket.outputStream.flush()
                            val count = decoder.renderedFrames
                            val actual = (count - lastFrames) * 1000 / (now - lastTime)
                            lastFrames = count; lastTime = now
                            runOnUiThread { if (!stopped) status.text = "1920×1200 · ${mime.substringAfter('/').uppercase()} · 目标 $fps Hz · 渲染 $actual fps" }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!stopped) runOnUiThread { status.text = "扩展结束：${e.message ?: e.javaClass.simpleName} · 返回后可重新连接"; qr.visibility = View.GONE; cursor.visibility = View.GONE }
            } finally {
                stopLink()
                runOnUiThread { qr.removeCallbacks(expire); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); DisplayDecoder.preferRefresh(window, 0) }
            }
        }
    }
    private fun stopLink() {
        stopped = true
        val s = client; val listener = server
        thread(name = "DeskViewerClose") { runCatching { s?.close() }; runCatching { listener?.close() } }
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) { stopLink() }
    override fun onStop() { stopLink(); super.onStop(); finish() }
}
