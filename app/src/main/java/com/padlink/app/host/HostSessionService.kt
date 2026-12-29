package com.padlink.app.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.padlink.app.MainActivity
import com.padlink.app.protocol.HostEdgeGate
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.ui.EdgeTriggerOverlay
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent background host session service (zero screen sharing / pure HID).
 * Keeps TCP_NODELAY link alive while the user freely uses any app on the host tablet,
 * monitors the corner-protected invisible screen-edge strip, and launches transparent
 * pointer capture seamlessly with automatic reconnect on transient Wi-Fi glitches.
 */
class HostSessionService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.padlink.action.HOST_CONNECT"
        const val ACTION_DISCONNECT = "com.padlink.action.HOST_DISCONNECT"
        const val ACTION_ENTER_REMOTE = "com.padlink.action.HOST_ENTER_REMOTE"
        const val ACTION_SEND_CLIPBOARD = "com.padlink.action.HOST_SEND_CLIPBOARD"
        const val ACTION_SET_EDGE = "com.padlink.action.HOST_SET_EDGE"

        const val EXTRA_IPS = "extra_ips"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_EDGE = "extra_edge"

        const val PREF_NAME = "padlink_prefs"
        const val KEY_SENSITIVITY = "pointer_sensitivity"
        const val KEY_NATURAL_SCROLL = "natural_scroll"
        val SENSITIVITY_STEPS = floatArrayOf(0.7f, 1.0f, 1.3f, 1.6f, 2.0f)

        private const val CHANNEL_ID = "padlink_host"
        private const val NOTIF_ID = 1002
        private const val EDGE_DWELL_MS = 20L
        private const val RETURN_COOLDOWN_MS = 200L
        private const val PENDING_CLIP_TTL_MS = 3500L
        private const val SOCKET_SO_TIMEOUT_MS = 6500
        private const val MAX_WRITE_BATCH_FRAMES = 32
        private const val SOCKET_LOW_LATENCY_TOS = 0xB8 // DSCP EF (WMM AC_VO / low-delay interactive)
        private val RECONNECT_BACKOFFS_MS = longArrayOf(600L, 1000L, 1500L, 2000L, 2500L, 3000L)

        internal const val CAPTURE_LAUNCH_FLAGS =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                Intent.FLAG_ACTIVITY_NO_ANIMATION

        private val POISON_FRAME = PadLinkProtocol.Frame(0.toByte(), ByteArray(0))

        /**
         * Coalesces consecutive MSG_MOUSE frames in [frames] that share the same button mask
         * (without overflowing HID axis ranges), collapsing Wi-Fi jitter bursts into a single
         * zero-lag packet while preserving exact click/release boundaries and ordering.
         */
        internal fun coalesceFrameBatch(
            frames: List<PadLinkProtocol.Frame>,
            outBatch: MutableList<PadLinkProtocol.Frame>
        ) {
            outBatch.clear()
            for (frame in frames) {
                if (frame.type == PadLinkProtocol.MSG_MOUSE && outBatch.isNotEmpty()) {
                    val prev = outBatch[outBatch.size - 1]
                    if (prev.type == PadLinkProtocol.MSG_MOUSE) {
                        val merged = PadLinkProtocol.tryCoalesceMouseReports(prev.payload, frame.payload)
                        if (merged != null) {
                            outBatch[outBatch.size - 1] = PadLinkProtocol.Frame(PadLinkProtocol.MSG_MOUSE, merged)
                            continue
                        }
                    }
                }
                outBatch.add(frame)
            }
        }

        @Volatile
        var instance: HostSessionService? = null
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var isCapturing: Boolean = false
            private set

        @Volatile
        var targetDisplayName: String = ""
            private set

        @Volatile
        var currentStatus: String = "未连接"
            private set

        @Volatile
        var lastRttMs: Double = -1.0
            private set

        @Volatile
        var captureModeLabel: String = "待连线"
            private set

        @Volatile
        var crossingEdge: Byte = PadLinkProtocol.EDGE_RIGHT

        @Volatile
        var pointerSensitivity: Float = 1.0f

        @Volatile
        var naturalScroll: Boolean = false

        @Volatile
        var hasShownCaptureHint: Boolean = false

        @Volatile
        var onStateChanged: (() -> Unit)? = null

        @Volatile
        var onRemoteReturnRequested: (() -> Unit)? = null

        @Volatile
        private var pendingRemoteClipText: String? = null

        @Volatile
        private var pendingRemoteClipAtMs: Long = 0L

        fun sendFrame(type: Byte, payload: ByteArray) {
            instance?.enqueueFrame(type, payload)
        }

        fun sendLocalClipboard(context: Context, force: Boolean = true): Boolean {
            val svc = instance ?: return false
            if (!isConnected) return false
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = runCatching {
                cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
            }.getOrNull().orEmpty()
            val bytes = svc.clipboardSync.prepareOutgoing(text, force = force) ?: return false
            pendingRemoteClipText = null
            svc.enqueueFrame(PadLinkProtocol.MSG_CLIPBOARD, bytes)
            return true
        }

        fun flushPendingRemoteClipboard(context: Context) {
            val text = pendingRemoteClipText ?: return
            pendingRemoteClipText = null
            if (SystemClock.uptimeMillis() - pendingRemoteClipAtMs > PENDING_CLIP_TTL_MS) return
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PadLink", text))
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val sessionAlive = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<PadLinkProtocol.Frame>()

    private var socket: Socket? = null
    private var netThread: Thread? = null
    private var edgeOverlay: EdgeTriggerOverlay? = null
    private var captureOverlay: HostCaptureOverlay? = null
    private var overlayCaptureSupported: Boolean = true

    private val edgeGate = HostEdgeGate(RETURN_COOLDOWN_MS)
    private val clipboardSync = PadLinkProtocol.ClipboardSyncTracker()
    private var lastEnteredByEdge: Boolean = false
    private var lastEdgeYRatio: Float = 0.5f

    private val edgeTriggerRunnable = Runnable {
        if (isConnected && !isCapturing) {
            enterRemoteControl(yRatio = lastEdgeYRatio)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val prefs = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        pointerSensitivity = prefs.getFloat(KEY_SENSITIVITY, 1.0f).coerceIn(0.25f, 4.0f)
        naturalScroll = prefs.getBoolean(KEY_NATURAL_SCROLL, false)
        edgeOverlay = EdgeTriggerOverlay(
            context = this,
            stripWidthDp = EdgeTriggerOverlay.DEFAULT_HOST_STRIP_WIDTH_DP
        ) { inEdge, yRatio ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                handleHostEdgeHover(inEdge, yRatio)
            } else {
                mainHandler.post { handleHostEdgeHover(inEdge, yRatio) }
            }
        }
        captureOverlay = HostCaptureOverlay(
            context = this,
            onCaptureExited = { onCaptureExited() },
            onFallbackToActivity = { fallbackToActivityCapture() }
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        edgeOverlay?.refreshGeometry()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ENTER_REMOTE -> {
                if (isConnected) enterRemoteControl(yRatio = null)
                return START_STICKY
            }
            ACTION_SEND_CLIPBOARD -> {
                val msg = if (!isConnected) {
                    "未连接被控平板"
                } else if (sendLocalClipboard(this, force = true)) {
                    "已发送本机剪贴板"
                } else {
                    "剪贴板为空或系统限制后台读取，请划屏自动同步或回主界面点击"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return START_STICKY
            }
            ACTION_SET_EDGE -> {
                crossingEdge = intent.getByteExtra(EXTRA_EDGE, PadLinkProtocol.EDGE_RIGHT)
                if (isConnected && !isCapturing) {
                    attachEdgeStripIfAllowed()
                }
                notifyUi()
                return START_STICKY
            }
        }

        val ips = intent?.getStringArrayListExtra(EXTRA_IPS)?.filter { it.isNotBlank() }.orEmpty()
        val port = intent?.getIntExtra(EXTRA_PORT, PadLinkProtocol.CONTROL_PORT) ?: PadLinkProtocol.CONTROL_PORT
        val name = intent?.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { ips.firstOrNull().orEmpty() }
        if (intent?.hasExtra(EXTRA_EDGE) == true) {
            crossingEdge = intent.getByteExtra(EXTRA_EDGE, PadLinkProtocol.EDGE_RIGHT)
        }

        if (ips.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        stopNetworkOnly()
        isRunning = true
        isConnected = false
        isCapturing = false
        lastRttMs = -1.0
        targetDisplayName = name
        currentStatus = "正在连接 $name..."
        startForegroundInternal(currentStatus)
        notifyUi()

        startNetworkLoop(ips, port, name)
        return START_STICKY
    }

    private fun handleHostEdgeHover(inEdge: Boolean, yRatio: Float) {
        mainHandler.removeCallbacks(edgeTriggerRunnable)
        if (inEdge) {
            lastEdgeYRatio = yRatio
        }
        if (!isConnected || isCapturing) return
        if (edgeGate.onEdgeHover(inEdge, SystemClock.uptimeMillis())) {
            mainHandler.postDelayed(edgeTriggerRunnable, EDGE_DWELL_MS)
        }
    }

    fun enterRemoteControl(yRatio: Float? = null) {
        if (!isConnected || isCapturing) return
        isCapturing = true
        lastEnteredByEdge = (yRatio != null)
        mainHandler.removeCallbacks(edgeTriggerRunnable)
        // Suspend in place (<1ms) instead of removeViewImmediate to eliminate window churn
        edgeOverlay?.suspend(notifyExit = true)

        val receiverReturnEdge = PadLinkProtocol.oppositeEdge(crossingEdge)
        enqueueFrame(
            PadLinkProtocol.MSG_EDGE_ENTER,
            PadLinkProtocol.encodeEdgeEnter(receiverReturnEdge, yRatio)
        )

        val displayName = targetDisplayName.ifBlank { "另一台平板" }
        val useOverlayCapture = overlayCaptureSupported && Settings.canDrawOverlays(this)
        if (useOverlayCapture) {
            onRemoteReturnRequested = {
                captureOverlay?.deactivate(fromRemoteReturn = true)
            }
            if (captureOverlay?.activate(displayName, crossingEdge) == true) {
                captureModeLabel = captureOverlay?.currentTierLabel() ?: "无打断悬浮捕获"
                notifyUi()
                return
            }
            onRemoteReturnRequested = null
        }

        captureModeLabel = "Activity 兼容捕获"
        launchActivityCapture()
        notifyUi()
    }

    private fun fallbackToActivityCapture() {
        overlayCaptureSupported = false
        captureModeLabel = "Activity 兼容捕获"
        captureOverlay?.detach()
        if (isConnected && isCapturing) {
            launchActivityCapture()
        }
        notifyUi()
    }

    private fun launchActivityCapture() {
        val launch = Intent(this, HostControlActivity::class.java).apply {
            addFlags(CAPTURE_LAUNCH_FLAGS)
            putExtra(HostControlActivity.EXTRA_HOST_NAME, targetDisplayName)
            putExtra(HostControlActivity.EXTRA_CROSSING_EDGE, crossingEdge)
        }
        runCatching { startActivity(launch) }.onFailure {
            isCapturing = false
            attachEdgeStripIfAllowed()
        }
    }

    fun onCaptureExited() {
        isCapturing = false
        onRemoteReturnRequested = null
        edgeGate.onCaptureExited(SystemClock.uptimeMillis(), enteredByEdge = lastEnteredByEdge)
        if (isConnected) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                attachEdgeStripIfAllowed()
            } else {
                mainHandler.post { attachEdgeStripIfAllowed() }
            }
        }
        notifyUi()
    }

    fun enqueueFrame(type: Byte, payload: ByteArray) {
        if (!isConnected && type != PadLinkProtocol.MSG_RELEASE_ALL) return
        sendQueue.offer(PadLinkProtocol.Frame(type, payload))
    }

    private fun attachEdgeStripIfAllowed() {
        if (Settings.canDrawOverlays(this)) {
            edgeOverlay?.show(crossingEdge)
            if (overlayCaptureSupported) {
                captureOverlay?.attach()
                captureModeLabel = captureOverlay?.currentTierLabel() ?: "极速无遮挡悬浮捕获"
            } else {
                captureModeLabel = "Activity 兼容捕获"
            }
        } else {
            captureModeLabel = "Activity 兼容捕获（未开悬浮窗）"
        }
    }

    private fun startNetworkLoop(ips: List<String>, port: Int, name: String) {
        running.set(true)
        netThread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            var everConnected = false
            var reconnectAttempt = 0
            val maxReconnects = RECONNECT_BACKOFFS_MS.size

            while (running.get()) {
                sendQueue.clear()
                var connectedSocket: Socket? = null
                var connectedIp = ""
                var lastError: Throwable? = null

                for (ip in ips) {
                    if (!running.get()) break
                    try {
                        val s = Socket()
                        s.tcpNoDelay = true
                        runCatching { s.trafficClass = SOCKET_LOW_LATENCY_TOS }
                        s.connect(InetSocketAddress(ip, port), 2500)
                        s.soTimeout = SOCKET_SO_TIMEOUT_MS
                        connectedSocket = s
                        connectedIp = ip
                        break
                    } catch (t: Throwable) {
                        lastError = t
                    }
                }

                if (connectedSocket == null || !running.get()) {
                    if (everConnected && running.get() && reconnectAttempt < maxReconnects) {
                        val backoffMs = RECONNECT_BACKOFFS_MS[reconnectAttempt]
                        reconnectAttempt++
                        currentStatus = "网络抖动，正在自动重连 $name ($reconnectAttempt/$maxReconnects)..."
                        mainHandler.post {
                            updateNotification(currentStatus)
                            notifyUi()
                        }
                        try {
                            Thread.sleep(backoffMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }

                    isConnected = false
                    currentStatus = if (everConnected) {
                        "连接已断开（重连失败）"
                    } else {
                        "连接失败：${lastError?.message ?: "无法到达被控平板"}"
                    }
                    mainHandler.post {
                        Toast.makeText(this, currentStatus, Toast.LENGTH_LONG).show()
                        notifyUi()
                        stopSelf()
                    }
                    return@Thread
                }

                everConnected = true
                reconnectAttempt = 0
                socket = connectedSocket
                sessionAlive.set(true)
                isConnected = true

                val edgeHint = if (Settings.canDrawOverlays(this)) {
                    val dir = if (crossingEdge == PadLinkProtocol.EDGE_RIGHT) "右侧" else "左侧"
                    "鼠标划向${dir}边缘即可跨屏"
                } else {
                    "可点击「切到另一台」或开启悬浮窗启用边缘划屏"
                }
                currentStatus = "已直连 $name ($connectedIp) · $edgeHint"
                mainHandler.post {
                    updateNotification(currentStatus)
                    attachEdgeStripIfAllowed()
                    notifyUi()
                    if (!Settings.canDrawOverlays(this)) {
                        enterRemoteControl(yRatio = null)
                    }
                }

                runConnectedSession(connectedSocket)

                isConnected = false
                sessionAlive.set(false)
                socket = null
                mainHandler.post {
                    edgeOverlay?.hide()
                    onRemoteReturnRequested?.invoke()
                }

                if (!running.get()) break

                if (reconnectAttempt >= maxReconnects) {
                    currentStatus = "连接已断开"
                    mainHandler.post {
                        Toast.makeText(this, "与被控平板连接已断开", Toast.LENGTH_SHORT).show()
                        notifyUi()
                        stopSelf()
                    }
                    return@Thread
                }

                val backoffMs = RECONNECT_BACKOFFS_MS[reconnectAttempt]
                reconnectAttempt++
                currentStatus = "连接中断，正在自动重连 $name ($reconnectAttempt/$maxReconnects)..."
                mainHandler.post {
                    updateNotification(currentStatus)
                    notifyUi()
                }
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "PadLink-HostNet").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun runConnectedSession(connectedSocket: Socket) {
        clipboardSync.reset()
        hasShownCaptureHint = false
        try {
            val out = DataOutputStream(BufferedOutputStream(connectedSocket.getOutputStream(), 1024))
            val input = DataInputStream(BufferedInputStream(connectedSocket.getInputStream(), 1024))

            val reader = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                try {
                    while (running.get() && sessionAlive.get() && !connectedSocket.isClosed) {
                        val frame = PadLinkProtocol.readFrame(input)
                        when (frame.type) {
                            PadLinkProtocol.MSG_PONG -> {
                                if (frame.payload.size == 8) {
                                    val sentNs = PadLinkProtocol.decodeLong(frame.payload)
                                    lastRttMs = (System.nanoTime() - sentNs) / 1_000_000.0
                                    notifyUi()
                                }
                            }
                            PadLinkProtocol.MSG_CLIPBOARD -> {
                                val remoteText = String(frame.payload, StandardCharsets.UTF_8)
                                if (remoteText.isNotEmpty()) {
                                    clipboardSync.recordRemoteReceived(remoteText)
                                    val focusedNow = isCapturing
                                    if (!focusedNow) {
                                        pendingRemoteClipText = remoteText
                                        pendingRemoteClipAtMs = SystemClock.uptimeMillis()
                                    } else {
                                        pendingRemoteClipText = null
                                    }
                                    mainHandler.post {
                                        runCatching {
                                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cm.setPrimaryClip(ClipData.newPlainText("PadLink", remoteText))
                                        }
                                    }
                                }
                            }
                            PadLinkProtocol.MSG_RETURN_HOST -> {
                                mainHandler.post {
                                    onRemoteReturnRequested?.invoke()
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // disconnected or heartbeat timeout
                } finally {
                    sessionAlive.set(false)
                    sendQueue.offer(POISON_FRAME)
                }
            }, "PadLink-HostReader").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
                start()
            }

            val pinger = Thread({
                try {
                    while (running.get() && sessionAlive.get()) {
                        sendQueue.offer(
                            PadLinkProtocol.Frame(
                                PadLinkProtocol.MSG_PING,
                                PadLinkProtocol.encodeLong(System.nanoTime())
                            )
                        )
                        Thread.sleep(2000)
                    }
                } catch (_: InterruptedException) {
                    // stop
                }
            }, "PadLink-HostPinger").apply {
                isDaemon = true
                start()
            }

            val rawBatch = ArrayList<PadLinkProtocol.Frame>(MAX_WRITE_BATCH_FRAMES)
            val coalescedBatch = ArrayList<PadLinkProtocol.Frame>(MAX_WRITE_BATCH_FRAMES)
            while (running.get() && sessionAlive.get()) {
                val first = sendQueue.take()
                if (first === POISON_FRAME) break
                rawBatch.clear()
                rawBatch.add(first)
                var sawPoison = false
                while (rawBatch.size < MAX_WRITE_BATCH_FRAMES) {
                    val next = sendQueue.poll() ?: break
                    if (next === POISON_FRAME) {
                        sawPoison = true
                        break
                    }
                    rawBatch.add(next)
                }
                coalesceFrameBatch(rawBatch, coalescedBatch)
                for (f in coalescedBatch) {
                    PadLinkProtocol.writeFrameNoFlush(out, f.type, f.payload)
                }
                out.flush()
                if (sawPoison) break
            }

            sessionAlive.set(false)
            pinger.interrupt()
            reader.interrupt()
        } catch (_: Throwable) {
            // writer closed
        } finally {
            sessionAlive.set(false)
            runCatching { connectedSocket.close() }
        }
    }

    private fun stopNetworkOnly() {
        running.set(false)
        sessionAlive.set(false)
        isConnected = false
        isCapturing = false
        hasShownCaptureHint = false
        edgeGate.reset()
        clipboardSync.reset()
        pendingRemoteClipText = null
        mainHandler.removeCallbacks(edgeTriggerRunnable)
        captureOverlay?.detach()
        edgeOverlay?.hide()
        sendQueue.offer(POISON_FRAME)
        runCatching { socket?.close() }
        socket = null
        netThread?.interrupt()
        netThread = null
    }

    private fun startForegroundInternal(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "PadLink 主控无缝跨屏服务",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val notif = buildNotification(contentText)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val enterIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, HostSessionService::class.java).apply { action = ACTION_ENTER_REMOTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val clipIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, HostSessionService::class.java).apply { action = ACTION_SEND_CLIPBOARD },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HostSessionService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val rttSuffix = if (lastRttMs >= 0) String.format(Locale.US, " (%.1fms)", lastRttMs) else ""
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PadLink 主控端已连线$rttSuffix")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null as Icon?, "切到另一台", enterIntent).build())
            .addAction(Notification.Action.Builder(null as Icon?, "发剪贴板", clipIntent).build())
            .addAction(Notification.Action.Builder(null as Icon?, "断开", stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun notifyUi() {
        mainHandler.post { onStateChanged?.invoke() }
    }

    override fun onDestroy() {
        stopNetworkOnly()
        isRunning = false
        currentStatus = "未连接"
        lastRttMs = -1.0
        captureModeLabel = "待连线"
        targetDisplayName = ""
        instance = null
        mainHandler.post {
            onRemoteReturnRequested?.invoke()
            onStateChanged?.invoke()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
