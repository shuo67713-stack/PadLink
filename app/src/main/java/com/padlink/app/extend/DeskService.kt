package com.padlink.app.extend

import android.app.*
import android.content.Intent
import android.os.*
import android.view.Display
import com.padlink.app.host.HostSessionService
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.receiver.ReceiverService
import java.io.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class DeskService : Service() {
    companion object {
        @Volatile internal var current: DeskService? = null
            private set
        internal var changed: (() -> Unit)? = null
        internal var message = "等待扫码"
        private const val CHANNEL = "padlink_desktop"
    }
    private val main = Handler(Looper.getMainLooper())
    private val encoder by lazy { DisplayEncoder(this) }
    private val cursorIo = Executors.newSingleThreadScheduledExecutor()
    private val screenOff = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) { stopSelf() }
    }
    private val cursorPending = AtomicReference<Pair<Float,Float>?>()
    private val scheduled = AtomicBoolean()
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var done = false
    private var capture: DeskCapture? = null
    internal var display: Display? = null
        private set
    internal var input: DisplayInput? = null
        private set
    internal var format = ""
        private set
    private fun status(text: String) {
        if (current !== this || done) return
        message = text
        changed?.invoke()
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (current != null) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"无线扩展屏",NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, DeskActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, DeskService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1003, Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("PadLink · 正在扩展桌面").setContentText("仅传输第二屏内容 · 点击管理").setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "停止扩展", stop).build()).setOngoing(true).build())
        val invite = DeskInvite.parse(intent?.getStringExtra("invite").orEmpty())
        if (invite == null || HostSessionService.isRunning || ReceiverService.isRunning) { stopSelf(); return START_NOT_STICKY }
        val cap = DeskWire.rate(intent?.getIntExtra("fps",120) ?: 120)
        val hevcEnabled = intent?.getBooleanExtra("hevc",true) ?: true
        current = this
        registerReceiver(screenOff, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF))
        status("正在连接并探测编码器…")
        thread(name = "DeskEncoder") {
            try {
                val link = DeskTls.connect(invite) { socket = it; check(!done) }
                val source = DataInputStream(link.inputStream)
                require(source.readInt() == DeskWire.MAGIC)
                val avc = minOf(cap, DeskWire.readRate(source))
                val hevc = minOf(cap, DeskWire.readRate(source))
                val screen = encoder.start(hevc, hevcEnabled, avc)
                val out = DataOutputStream(BufferedOutputStream(link.outputStream, 32768))
                out.writeInt(DeskWire.MAGIC); out.writeBoolean(encoder.mime == "video/hevc"); out.writeByte(encoder.fps); out.flush()
                link.soTimeout = 12000
                cursorIo.scheduleWithFixedDelay({
                    try { synchronized(out) { out.writeInt(DeskWire.PING); out.flush() } }
                    catch (_: IOException) { terminate("扩展屏已断开") }
                }, 2, 2, java.util.concurrent.TimeUnit.SECONDS)
                thread(name = "DeskDisconnect") {
                    try { while (!done && source.read() == 1) { /* viewer acknowledged progress */ } }
                    catch (_: IOException) {} finally { terminate("扩展屏已断开") }
                }
                main.post {
                    if (done || current !== this) return@post
                    display = screen
                    format = "1920×1200 · ${encoder.mime.substringAfter('/').uppercase()} · 目标 ${encoder.fps} Hz · 系统报告 ${screen.refreshRate.toInt()} Hz"
                    val controls = DisplayInput(this, screen, ::status)
                    input = controls
                    controls.onCursor = { x,y -> sendCursor(out,x,y) }
                    capture = DeskCapture(this, controls, HostSessionService.crossingEdge == PadLinkProtocol.EDGE_LEFT,
                        { sendCursor(out,-1f,-1f) }, ::status)
                    status("已连接 · 选择应用在第二屏打开")
                    controls.connect()
                    capture?.show()
                }
                encoder.drain { data, pts, flags -> synchronized(out) { DeskWire.video(out, data, pts, flags) } }
            } catch (e: Exception) { terminate(e.message ?: "扩展屏不可用") }
            finally { runCatching { socket?.close() }; encoder.close(); terminate("扩展已结束") }
        }
        return START_NOT_STICKY
    }
    private fun sendCursor(out: DataOutputStream, x: Float, y: Float) {
        if (done) return
        cursorPending.set(x to y)
        if (!scheduled.compareAndSet(false, true)) return
        cursorIo.execute {
            try {
                do {
                    val p = cursorPending.getAndSet(null)
                    if (p != null) synchronized(out) { DeskWire.cursor(out, p.first, p.second) }
                    scheduled.set(false)
                } while (!done && cursorPending.get() != null && scheduled.compareAndSet(false,true))
            } catch (_: IOException) { terminate("扩展屏已断开") }
        }
    }
    internal fun enter() { capture?.capture() }
    private fun terminate(reason: String) {
        main.post { if (!done && current === this) { message = reason; done = true; stopSelf() } }
    }
    override fun onDestroy() {
        if (current === this) {
            unregisterReceiver(screenOff)
            if (!done) message = "扩展已停止"
            current = null
        }
        done = true
        capture?.close(); input?.close(); input = null; display = null
        cursorIo.shutdownNow()
        thread(name = "DeskStop") { runCatching { socket?.close() }; encoder.close() }
        changed?.invoke()
        super.onDestroy()
    }
}
