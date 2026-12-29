package com.padlink.app.extend

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.MediaCodec
import android.media.MediaFormat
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
        private const val KEY_CROSSING_EDGE = "crossing_edge"
        private const val TOS_VIDEO = 0x88  // DSCP AF41 (WMM AC_VI)
        private const val TOS_CURSOR = 0xB8 // DSCP EF (WMM AC_VO)
        private const val ACTION_FLING_TO_SECONDARY = "fling_to_secondary"
    }
    private val main = Handler(Looper.getMainLooper())
    private val encoder by lazy { DisplayEncoder(this) }
    private val cursorIo = Executors.newSingleThreadScheduledExecutor()
    private val screenOff = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { stopSelf() }
    }
    private val cursorPending = AtomicReference<Pair<Float, Float>?>()
    private val scheduled = AtomicBoolean()
    private val flingInProgress = AtomicBoolean(false)
    private var lastFlingAtMs = 0L
    @Volatile private var videoSocket: SSLSocket? = null
    @Volatile private var cursorSocket: SSLSocket? = null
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
    private fun loadCrossingEdge(): Byte {
        val saved = getSharedPreferences(HostSessionService.PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_CROSSING_EDGE, HostSessionService.crossingEdge.toInt())
        return if (saved == PadLinkProtocol.EDGE_LEFT.toInt()) PadLinkProtocol.EDGE_LEFT else PadLinkProtocol.EDGE_RIGHT
    }
    internal fun setCrossingEdge(edge: Byte) {
        val left = edge == PadLinkProtocol.EDGE_LEFT
        HostSessionService.crossingEdge = if (left) PadLinkProtocol.EDGE_LEFT else PadLinkProtocol.EDGE_RIGHT
        main.post { if (!done && current === this) capture?.setLeftEdge(left) }
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        capture?.refreshGeometry()
    }
    private fun buildFormat(screen: Display): String {
        val color = if (encoder.fullRange) " · 全色域" else ""
        val mbps = (encoder.bitrate + 500_000) / 1_000_000
        return "${encoder.width}×${encoder.height} · ${encoder.dpi}dpi · ${encoder.mime.substringAfter('/').uppercase()}$color · ${mbps}Mbps · 目标 ${encoder.fps} Hz · 系统报告 ${screen.refreshRate.toInt()} Hz"
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_FLING_TO_SECONDARY) {
            current?.flingTopTask(toSecondary = true, autoEnterDelayMs = 140L)
            return START_NOT_STICKY
        }
        if (current != null) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "无线扩展屏", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, DeskActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val fling = PendingIntent.getService(this, 2, Intent(this, DeskService::class.java).setAction(ACTION_FLING_TO_SECONDARY), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, DeskService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1003, Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("PadLink · 正在扩展桌面").setContentText("仅传输第二屏内容 · 点击管理").setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "甩当前应用到副屏", fling).build())
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "停止扩展", stop).build()).setOngoing(true).build())
        val invite = DeskInvite.parse(intent?.getStringExtra("invite").orEmpty())
        if (invite == null || HostSessionService.isRunning || ReceiverService.isRunning) { stopSelf(); return START_NOT_STICKY }
        val cap = DeskWire.rate(intent?.getIntExtra("fps", 120) ?: 120)
        val hevcEnabled = intent?.getBooleanExtra("hevc", true) ?: true
        val quality = DeskQuality.fromId(intent?.getIntExtra("quality", DeskQuality.BALANCED.id) ?: DeskQuality.BALANCED.id)
        val initialEdge = loadCrossingEdge()
        HostSessionService.crossingEdge = initialEdge
        current = this
        registerReceiver(screenOff, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF))
        status("正在连接并探测编码器…")
        thread(name = "DeskEncoder") {
            try {
                val videoLink = DeskTls.connect(invite, DeskWire.CHANNEL_VIDEO, TOS_VIDEO) {
                    videoSocket = it
                    check(!done)
                }
                val peerIp = videoLink.inetAddress?.hostAddress
                val cursorLink = DeskTls.connect(invite, DeskWire.CHANNEL_CURSOR, TOS_CURSOR, preferredIp = peerIp) {
                    cursorSocket = it
                    check(!done)
                }
                val source = DataInputStream(videoLink.inputStream)
                val offers = DeskWire.readOffer(source)
                val screen = encoder.start(offers, cap, hevcEnabled, quality)
                val videoOut = DataOutputStream(BufferedOutputStream(videoLink.outputStream, 131072))
                val cursorOut = DataOutputStream(BufferedOutputStream(cursorLink.outputStream, 256))
                DeskWire.writeChoice(
                    videoOut,
                    DeskChoice(
                        encoder.width,
                        encoder.height,
                        encoder.fps,
                        encoder.mime == MediaFormat.MIMETYPE_VIDEO_HEVC,
                        encoder.fullRange
                    )
                )
                videoLink.soTimeout = 12000
                cursorLink.soTimeout = 12000
                cursorIo.scheduleWithFixedDelay({
                    try {
                        synchronized(videoOut) { videoOut.writeInt(DeskWire.PING); videoOut.flush() }
                        synchronized(cursorOut) { cursorOut.writeInt(DeskWire.PING); cursorOut.flush() }
                    } catch (_: IOException) { terminate("扩展屏已断开") }
                }, 2, 2, java.util.concurrent.TimeUnit.SECONDS)
                thread(name = "DeskDisconnect") {
                    try { while (!done && source.read() == 1) { /* viewer acknowledged progress */ } }
                    catch (_: IOException) {} finally { terminate("扩展屏已断开") }
                }
                main.post {
                    if (done || current !== this) return@post
                    display = screen
                    format = buildFormat(screen)
                    val controls = DisplayInput(this, screen, encoder.dpi, ::status)
                    input = controls
                    controls.onCursor = { x, y -> sendCursor(cursorOut, x, y) }
                    controls.onHotkey = { handleHotkey(it) }
                    capture = DeskCapture(
                        ctx = this,
                        input = controls,
                        initialLeft = initialEdge == PadLinkProtocol.EDGE_LEFT,
                        hideCursor = { sendCursor(cursorOut, -1f, -1f) },
                        status = ::status,
                        onHotkey = { handleHotkey(it) }
                    )
                    status("已连接 · 鼠标划向屏幕边缘无缝进入第二屏")
                    controls.connect()
                    capture?.show()
                }
                val bitrateCtl = BitrateController(encoder.bitrate)
                encoder.drain { data, pts, frameFlags ->
                    val t0 = SystemClock.elapsedRealtime()
                    synchronized(videoOut) { DeskWire.video(videoOut, data, pts, frameFlags) }
                    if ((frameFlags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val now = SystemClock.elapsedRealtime()
                        val nextBps = bitrateCtl.onFrameSent(now - t0, now)
                        if (nextBps != null) {
                            encoder.setBitrate(nextBps)
                            main.post {
                                if (!done && current === this) {
                                    format = buildFormat(screen)
                                    changed?.invoke()
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) { terminate(e.message ?: "扩展屏不可用") }
            finally { closeSockets(); encoder.close(); terminate("扩展已结束") }
        }
        return START_NOT_STICKY
    }
    private fun closeSockets() {
        runCatching { videoSocket?.close() }
        runCatching { cursorSocket?.close() }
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
                } while (!done && cursorPending.get() != null && scheduled.compareAndSet(false, true))
            } catch (_: IOException) { terminate("扩展屏已断开") }
        }
    }
    private fun handleHotkey(action: Int) {
        if (done || current !== this) return
        val now = SystemClock.uptimeMillis()
        if (now - lastFlingAtMs < EvdevHotkeyEngine.DEFAULT_COOLDOWN_MS) return
        lastFlingAtMs = now
        val toSecondary = EvdevHotkeyEngine.resolveFlingDirection(
            action = action,
            crossingEdgeIsLeft = HostSessionService.crossingEdge == PadLinkProtocol.EDGE_LEFT,
            currentlyOnSecondary = capture?.isCapturing == true
        )
        flingTopTask(toSecondary)
    }

    internal fun flingTopTask(
        toSecondary: Boolean,
        autoEnterDelayMs: Long = 80L,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        if (done || current !== this) return
        val ctl = input ?: run {
            val msg = "扩展输入未就绪，请检查 Shizuku"
            status(msg)
            onResult?.invoke(false, msg)
            return
        }
        if (!flingInProgress.compareAndSet(false, true)) return
        thread(name = "DeskFling") {
            val pkg = try {
                ctl.moveTopTask(restore = !toSecondary)
            } finally {
                flingInProgress.set(false)
            }
            main.post {
                if (done || current !== this) return@post
                if (pkg != null) {
                    val label = runCatching {
                        val ai = packageManager.getApplicationInfo(pkg, 0)
                        packageManager.getApplicationLabel(ai).toString()
                    }.getOrDefault(pkg)
                    if (toSecondary) {
                        status("已甩入第二屏：$label")
                        if (capture?.isCapturing != true) {
                            main.postDelayed({
                                if (!done && current === this && capture?.isCapturing != true) {
                                    capture?.capture(0.5f, fromEdge = false)
                                }
                            }, autoEnterDelayMs)
                        }
                    } else {
                        status("已甩回主屏：$label")
                        if (capture?.isCapturing == true) {
                            capture?.exit()
                        }
                    }
                    onResult?.invoke(true, label)
                } else {
                    val msg = if (toSecondary) "主屏当前无可甩出的应用或小窗" else "第二屏当前无可甩回的应用"
                    status(msg)
                    onResult?.invoke(false, msg)
                }
            }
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
        thread(name = "DeskStop") { closeSockets(); encoder.close() }
        changed?.invoke()
        super.onDestroy()
    }
}
