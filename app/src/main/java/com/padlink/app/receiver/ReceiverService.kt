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
import android.content.pm.ServiceInfo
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
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class ReceiverService : Service() {

    companion object {
        private const val CHANNEL_ID = "padlink_receiver"
        private const val NOTIF_ID = 1001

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

    private var uhidService: IUhidService? = null
    private var serverSocket: ServerSocket? = null
    private var activeClient: Socket? = null
    private var acceptThread: Thread? = null
    private var returnEdgeOverlay: EdgeTriggerOverlay? = null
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

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                updateStatus("Shizuku 绑定失败")
                stopSelf()
                return
            }
            val svc = IUhidService.Stub.asInterface(binder)
            uhidService = svc
            Thread({
                val ok = runCatching { svc.openDevices() }.getOrDefault(false)
                val uhidStatus = runCatching { svc.getStatus() }.getOrDefault("UHID 状态未知")
                if (!ok) {
                    updateStatus("启动失败：$uhidStatus")
                    stopSelf()
                } else {
                    startTcpServer()
                    broadcaster.start()
                    val ips = LanDiscovery.localIpv4Addresses().joinToString(", ").ifBlank { "无局域网IP" }
                    updateStatus("等待主控连接 | $ips:${PadLinkProtocol.CONTROL_PORT} | $uhidStatus")
                }
            }, "PadLink-UhidInit").start()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            uhidService = null
            if (running.get()) {
                updateStatus("Shizuku 服务已断开")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        returnEdgeOverlay = EdgeTriggerOverlay(this) { inEdge ->
            synchronized(detectorLock) {
                returnDetector.onEdgeHover(inEdge)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running.compareAndSet(false, true)) {
            return START_STICKY
        }
        isRunning = true
        startForegroundInternal("正在初始化 Shizuku 虚拟键鼠...")
        updateStatus("正在绑定 Shizuku...")

        try {
            Shizuku.bindUserService(userServiceArgs, userServiceConnection)
        } catch (t: Throwable) {
            updateStatus("Shizuku 绑定异常: ${t.message}")
            stopSelf()
        }
        return START_STICKY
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startTcpServer() {
        acceptThread = Thread({
            try {
                val ss = ServerSocket(PadLinkProtocol.CONTROL_PORT).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                while (running.get() && !ss.isClosed) {
                    val client = ss.accept()
                    client.tcpNoDelay = true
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
        try {
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), 1024))
            val output = DataOutputStream(BufferedOutputStream(client.getOutputStream(), 1024))

            while (running.get() && !client.isClosed) {
                val frame = PadLinkProtocol.readFrame(input)
                when (frame.type) {
                    PadLinkProtocol.MSG_MOUSE -> {
                        runCatching { uhidService?.writeMouse(frame.payload) }
                        if (frame.payload.size == PadLinkProtocol.MOUSE_REPORT_SIZE) {
                            val dx = frame.payload[1].toInt()
                            val shouldReturn = synchronized(detectorLock) {
                                returnDetector.onMouseDeltaX(dx, SystemClock.uptimeMillis())
                            }
                            if (shouldReturn) {
                                runCatching { uhidService?.releaseAll() }
                                mainHandler.post { returnEdgeOverlay?.hide() }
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
                        runCatching { uhidService?.releaseAll() }
                        mainHandler.post { returnEdgeOverlay?.hide() }
                    }
                    PadLinkProtocol.MSG_EDGE_ENTER -> {
                        val returnEdge = if (frame.payload.isNotEmpty()) {
                            frame.payload[0]
                        } else {
                            PadLinkProtocol.EDGE_LEFT
                        }
                        synchronized(detectorLock) {
                            returnDetector.onEnterRemote(returnEdge, SystemClock.uptimeMillis())
                        }
                        mainHandler.post {
                            if (Settings.canDrawOverlays(this)) {
                                returnEdgeOverlay?.show(returnEdge)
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
                        mainHandler.post {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("PadLink", text))
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // client disconnected
        } finally {
            mainHandler.post { returnEdgeOverlay?.hide() }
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

    private fun updateStatus(msg: String) {
        currentStatus = msg
        mainHandler.post {
            onStatusChanged?.invoke(isRunning, msg)
        }
    }

    override fun onDestroy() {
        running.set(false)
        isRunning = false
        broadcaster.stop()
        mainHandler.post { returnEdgeOverlay?.hide() }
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
