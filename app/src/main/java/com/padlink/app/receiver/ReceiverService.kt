package com.padlink.app.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.padlink.app.BuildConfig
import com.padlink.app.IUhidService
import com.padlink.app.net.LanDiscovery
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.protocol.ReturnEdgeDetector
import com.padlink.app.ui.EdgeTriggerOverlay
import com.padlink.app.ui.KeepAliveOverlay
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ReceiverService : Service() {

    companion object {
        private const val CHANNEL_ID = "padlink_receiver"
        private const val NOTIF_ID = 1001
        private const val BIND_RETRY_INTERVAL_MS = 5000L
        private const val MAX_BIND_ATTEMPTS = 4
        private const val CLIENT_SO_TIMEOUT_MS = 6500
        private const val SNAP_VELOCITY_RESET_MS = 45L

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var currentStatus: String = "未启动"
            private set

        @Volatile
        var onStatusChanged: ((Boolean, String) -> Unit)? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val detectorLock = Any()
    private val outputLock = Any()
    private val returnDetector = ReturnEdgeDetector()
    private val clipboardSync = PadLinkProtocol.ClipboardSyncTracker()
    private val alignGeneration = AtomicInteger(0)
    private val pendingSnapRunnable = AtomicReference<Runnable?>(null)

    @Volatile
    private var uhidService: IUhidService? = null
    @Volatile
    private var serviceBound: Boolean = false
    private var bindAttempts: Int = 0

    private var serverSocket: ServerSocket? = null
    private var activeClient: Socket? = null
    private var acceptThread: Thread? = null
    private var returnEdgeOverlay: EdgeTriggerOverlay? = null
    private var keepAliveOverlay: KeepAliveOverlay? = null
    private val broadcaster = LanDiscovery.Broadcaster(PadLinkProtocol.CONTROL_PORT)

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, UhidUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("uhid")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val bindRetryRunnable = Runnable {
        if (!running.get() || serviceBound) return@Runnable
        if (bindAttempts >= MAX_BIND_ATTEMPTS) {
            updateStatus("Shizuku 用户服务无响应，请重启 Shizuku 或在开发者选项开启「禁止权限监控」后重试")
            stopSelf()
            return@Runnable
        }
        attemptShizukuBind()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        mainHandler.post {
            if (!running.get()) return@post
            serviceBound = false
            uhidService = null
            updateStatus("Shizuku 服务已断开，等待恢复...")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        mainHandler.post {
            if (!running.get() || serviceBound) return@post
            bindAttempts = 0
            attemptShizukuBind()
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            mainHandler.removeCallbacks(bindRetryRunnable)
            if (binder == null || !binder.pingBinder()) {
                serviceBound = false
                scheduleBindRetry("Shizuku 绑定句柄无效，正在重试...")
                return
            }
            serviceBound = true
            bindAttempts = 0
            val svc = IUhidService.Stub.asInterface(binder)
            uhidService = svc
            Thread({
                val ok = runCatching { svc.openDevices() }.getOrDefault(false)
                val uhidStatus = runCatching { svc.getStatus() }.getOrDefault("UHID 状态未知")
                if (!ok) {
                    updateStatus("启动失败：$uhidStatus")
                    stopSelf()
                } else {
                    ensureTcpServerRunning()
                    broadcaster.start()
                    val ips = LanDiscovery.localIpv4Addresses().joinToString(", ").ifBlank { "无局域网IP" }
                    updateStatus("等待主控连接 | $ips:${PadLinkProtocol.CONTROL_PORT} | $uhidStatus")
                }
            }, "PadLink-UhidInit").start()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            uhidService = null
            if (running.get()) {
                bindAttempts = 0
                scheduleBindRetry("Shizuku 用户服务已断开，正在自动重连...")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        keepAliveOverlay = KeepAliveOverlay(this)
        returnEdgeOverlay = EdgeTriggerOverlay(this) { inEdge, _ ->
            synchronized(detectorLock) {
                returnDetector.onEdgeHover(inEdge)
            }
        }
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addBinderReceivedListener(binderReceivedListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running.compareAndSet(false, true)) {
            return START_STICKY
        }
        isRunning = true
        startForegroundInternal("正在初始化 Shizuku 虚拟键鼠...")
        keepAliveOverlay?.attach()

        bindAttempts = 0
        serviceBound = false
        attemptShizukuBind()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        returnEdgeOverlay?.refreshGeometry()
    }

    private fun attemptShizukuBind() {
        if (!running.get() || serviceBound) return
        mainHandler.removeCallbacks(bindRetryRunnable)

        if (!Shizuku.pingBinder()) {
            scheduleBindRetry("未检测到 Shizuku，等待启动中...")
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            updateStatus("Shizuku 权限未授予，请返回主界面重新授权")
            stopSelf()
            return
        }

        bindAttempts++
        val suffix = if (bindAttempts > 1) " (第 $bindAttempts 次重试)" else ""
        updateStatus("正在绑定 Shizuku...$suffix")

        try {
            Shizuku.bindUserService(userServiceArgs, userServiceConnection)
            // Self-healing timer: Shizuku drops timed-out user-service spawns without calling onServiceDisconnected
            mainHandler.postDelayed(bindRetryRunnable, BIND_RETRY_INTERVAL_MS)
        } catch (t: Throwable) {
            scheduleBindRetry("Shizuku 绑定异常 (${t.message})，正在重试...")
        }
    }

    private fun scheduleBindRetry(statusMsg: String) {
        updateStatus(statusMsg)
        mainHandler.removeCallbacks(bindRetryRunnable)
        mainHandler.postDelayed(bindRetryRunnable, BIND_RETRY_INTERVAL_MS)
    }

    private fun startForegroundInternal(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "PadLink 被控服务",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PadLink 被控端运行中")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setOngoing(true)
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    private fun ensureTcpServerRunning() {
        if (serverSocket != null && serverSocket?.isClosed == false) return
        acceptThread = Thread({
            try {
                val ss = ServerSocket(PadLinkProtocol.CONTROL_PORT).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                while (running.get() && !ss.isClosed) {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    client.soTimeout = CLIENT_SO_TIMEOUT_MS
                    runCatching { activeClient?.close() }
                    activeClient = client
                    handleClient(client)
                }
            } catch (_: Throwable) {
                // server socket closed on stop
            }
        }, "PadLink-TcpServer").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(client: Socket) {
        val remoteIp = client.inetAddress?.hostAddress ?: "unknown"
        updateStatus("已被主控端连线：$remoteIp")
        clipboardSync.reset()
        try {
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), 1024))
            val output = DataOutputStream(BufferedOutputStream(client.getOutputStream(), 1024))

            while (running.get() && !client.isClosed) {
                val frame = PadLinkProtocol.readFrame(input)
                when (frame.type) {
                    PadLinkProtocol.MSG_MOUSE -> {
                        runCatching { uhidService?.writeMouse(frame.payload) }
                        if (frame.payload.size == PadLinkProtocol.MOUSE_REPORT_SIZE) {
                            val buttons = PadLinkProtocol.decodeMouseButtons(frame.payload)
                            val dx = PadLinkProtocol.decodeMouseDx(frame.payload)
                            val shouldReturn = synchronized(detectorLock) {
                                returnDetector.onMouseDeltaX(dx, buttons, SystemClock.uptimeMillis())
                            }
                            if (shouldReturn) {
                                cancelPendingSnap()
                                runCatching { uhidService?.releaseAll() }
                                mainHandler.post {
                                    returnEdgeOverlay?.hide()
                                    keepAliveOverlay?.setKeepScreenOn(false)
                                }
                                // Push changed receiver clipboard before MSG_RETURN_HOST so Host writes
                                // it while HostControlActivity still owns window focus.
                                syncReceiverClipboardToHost(output)
                                synchronized(outputLock) {
                                    PadLinkProtocol.writeFrame(output, PadLinkProtocol.MSG_RETURN_HOST, ByteArray(0))
                                }
                            }
                        }
                    }
                    PadLinkProtocol.MSG_KEYBOARD -> {
                        runCatching { uhidService?.writeKeyboard(frame.payload) }
                    }
                    PadLinkProtocol.MSG_RELEASE_ALL -> {
                        cancelPendingSnap()
                        runCatching { uhidService?.releaseAll() }
                        mainHandler.post {
                            returnEdgeOverlay?.hide()
                            keepAliveOverlay?.setKeepScreenOn(false)
                        }
                        syncReceiverClipboardToHost(output)
                    }
                    PadLinkProtocol.MSG_EDGE_ENTER -> {
                        val enter = PadLinkProtocol.decodeEdgeEnter(frame.payload)
                        synchronized(detectorLock) {
                            returnDetector.onEnterRemote(enter.returnEdge, SystemClock.uptimeMillis())
                        }
                        if (enter.yRatio != null) {
                            alignCursorToEntryEdgeAsync(enter.returnEdge, enter.yRatio)
                        }
                        mainHandler.post {
                            keepAliveOverlay?.setKeepScreenOn(true)
                            if (Settings.canDrawOverlays(this)) {
                                returnEdgeOverlay?.show(enter.returnEdge)
                            }
                        }
                    }
                    PadLinkProtocol.MSG_PING -> {
                        synchronized(outputLock) {
                            PadLinkProtocol.writeFrame(output, PadLinkProtocol.MSG_PONG, frame.payload)
                        }
                    }
                    PadLinkProtocol.MSG_CLIPBOARD -> {
                        val text = String(frame.payload, StandardCharsets.UTF_8)
                        if (text.isNotEmpty()) {
                            clipboardSync.recordRemoteReceived(text)
                            val wroteViaShell = runCatching { uhidService?.writeClipboard(text) == true }.getOrDefault(false)
                            if (!wroteViaShell) {
                                mainHandler.post {
                                    runCatching {
                                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("PadLink", text))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // client disconnected or heartbeat watchdog timed out
        } finally {
            cancelPendingSnap()
            clipboardSync.reset()
            mainHandler.post {
                returnEdgeOverlay?.hide()
                keepAliveOverlay?.setKeepScreenOn(false)
            }
            runCatching { uhidService?.releaseAll() }
            runCatching { client.close() }
            if (activeClient === client) {
                activeClient = null
            }
            if (running.get()) {
                val ips = LanDiscovery.localIpv4Addresses().joinToString(", ").ifBlank { "无局域网IP" }
                updateStatus("等待主控连接 | $ips:${PadLinkProtocol.CONTROL_PORT}")
            }
        }
    }

    private fun syncReceiverClipboardToHost(output: DataOutputStream) {
        val remoteText = runCatching { uhidService?.readClipboard() }.getOrNull()
        val bytes = clipboardSync.prepareOutgoing(remoteText, force = false) ?: return
        runCatching {
            synchronized(outputLock) {
                PadLinkProtocol.writeFrame(output, PadLinkProtocol.MSG_CLIPBOARD, bytes)
            }
        }
    }

    private fun cancelPendingSnap() {
        alignGeneration.incrementAndGet()
        pendingSnapRunnable.getAndSet(null)?.let { mainHandler.removeCallbacks(it) }
    }

    /**
     * Non-blocking cursor entry alignment: immediately clamps to the nearest corner, then
     * schedules a density- & pointer-speed-scaled jump after AOSP's VelocityControl reset window
     * so the TCP input loop never stalls and high-DPI tablets do not overshoot.
     */
    private fun alignCursorToEntryEdgeAsync(returnEdge: Byte, yRatio: Float) {
        cancelPendingSnap()
        val gen = alignGeneration.get()

        val (w, h) = EdgeTriggerOverlay.getScreenSize(this)
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val pointerSpeed = runCatching {
            Settings.System.getInt(contentResolver, "pointer_speed", 0)
        }.getOrDefault(0)
        val pixelPerCount = PadLinkProtocol.computeCursorPixelPerCount(density, pointerSpeed)

        val inset = maxOf(28, (16f * density).toInt())
        val entryX = if (returnEdge == PadLinkProtocol.EDGE_LEFT) {
            minOf(inset, w - 1)
        } else {
            (w - 1 - inset).coerceAtLeast(0)
        }
        val entryY = (yRatio * (h - 1)).toInt().coerceIn(0, h - 1)

        val (cornerReport, jumpReport) = PadLinkProtocol.computeSnapReports(
            entryX = entryX,
            entryY = entryY,
            screenWidth = w,
            screenHeight = h,
            pixelPerCount = pixelPerCount
        )
        runCatching { uhidService?.writeMouse(cornerReport) }
        if (jumpReport != null && running.get()) {
            val task = Runnable {
                if (running.get() && alignGeneration.get() == gen) {
                    runCatching { uhidService?.writeMouse(jumpReport) }
                }
            }
            pendingSnapRunnable.getAndSet(task)?.let { mainHandler.removeCallbacks(it) }
            mainHandler.postDelayed(task, SNAP_VELOCITY_RESET_MS)
        }
    }

    private fun updateStatus(msg: String) {
        currentStatus = msg
        mainHandler.post {
            onStatusChanged?.invoke(isRunning, msg)
        }
    }

    override fun onDestroy() {
        running.set(false)
        isRunning = false
        serviceBound = false
        cancelPendingSnap()
        mainHandler.removeCallbacks(bindRetryRunnable)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)

        broadcaster.stop()
        returnEdgeOverlay?.hide()
        keepAliveOverlay?.detach()
        runCatching { activeClient?.close() }
        runCatching { serverSocket?.close() }
        acceptThread?.interrupt()

        runCatching { uhidService?.releaseAll() }
        runCatching { uhidService?.closeDevices() }
        runCatching { Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true) }
        uhidService = null

        updateStatus("已停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
