package com.padlink.app.host

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.padlink.app.protocol.HidKeyboardState
import com.padlink.app.protocol.PadLinkProtocol
import java.util.Locale
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.truncate

/**
 * Full-screen minimalist host control surface.
 * Captures Bluetooth mouse + physical keyboard natively via requestPointerCapture()
 * and streams raw HID reports over TCP_NODELAY with ~1-3ms LAN latency.
 */
class HostControlActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_HOST_IP = "host_ip"
        const val EXTRA_HOST_PORT = "host_port"
        const val EXTRA_HOST_NAME = "host_name"
    }

    private lateinit var capturePad: View
    private lateinit var statusText: TextView
    private lateinit var rttText: TextView
    private lateinit var captureStateText: TextView

    private val running = AtomicBoolean(true)
    private val connected = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<PadLinkProtocol.Frame>()
    private val keyboardState = HidKeyboardState()

    private var socket: Socket? = null
    private var residualDx = 0f
    private var residualDy = 0f
    private var residualVScroll = 0f
    private var residualHScroll = 0f
    private var lastButtons = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val targetIp = intent.getStringExtra(EXTRA_HOST_IP).orEmpty()
        val targetPort = intent.getIntExtra(EXTRA_HOST_PORT, PadLinkProtocol.CONTROL_PORT)
        val targetName = intent.getStringExtra(EXTRA_HOST_NAME).orEmpty().ifBlank { targetIp }

        if (targetIp.isBlank()) {
            finish()
            return
        }

        setContentView(buildUi(targetName, targetIp))
        setupPointerCapture()
        startNetworkLoop(targetIp, targetPort)
    }

    private fun buildUi(targetName: String, targetIp: String): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1115"))
            setPadding(36, 48, 36, 36)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        statusText = TextView(this).apply {
            text = "正在连接 $targetName ($targetIp)..."
            setTextColor(Color.WHITE)
            textSize = 18f
        }
        rttText = TextView(this).apply {
            text = "延迟: -- ms"
            setTextColor(Color.parseColor("#8AB4F8"))
            textSize = 14f
        }
        infoCol.addView(statusText)
        infoCol.addView(rttText)
        topBar.addView(infoCol)

        val clipBtn = Button(this).apply {
            text = "发剪贴板"
            isFocusable = false
            setOnClickListener { sendLocalClipboard() }
        }
        val releaseBtn = Button(this).apply {
            text = "释放光标"
            isFocusable = false
            setOnClickListener { releaseCaptureSafely() }
        }
        val exitBtn = Button(this).apply {
            text = "断开退出"
            isFocusable = false
            setOnClickListener { finish() }
        }
        topBar.addView(clipBtn)
        topBar.addView(releaseBtn)
        topBar.addView(exitBtn)
        root.addView(topBar)

        val padContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#181C24"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { topMargin = 28 }
            isFocusable = true
            isFocusableInTouchMode = true
        }

        captureStateText = TextView(this).apply {
            text = "点击此区域接管蓝牙键鼠\n直接盯着另一台平板大屏操作\n\n退出快捷键：Ctrl + Alt + Q"
            setTextColor(Color.parseColor("#D0D7E2"))
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(40, 40, 40, 40)
        }
        padContainer.addView(captureStateText)
        capturePad = padContainer
        root.addView(padContainer)

        return root
    }

    private fun setupPointerCapture() {
        capturePad.setOnClickListener {
            capturePad.requestFocus()
            capturePad.requestPointerCapture()
        }

        capturePad.setOnCapturedPointerListener { _, event ->
            handleCapturedPointer(event)
            true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && connected.get()) {
            capturePad.requestFocus()
            capturePad.requestPointerCapture()
        }
        updateCaptureHint(capturePad.hasPointerCapture())
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        updateCaptureHint(hasCapture)
        if (!hasCapture) {
            sendReleaseAll()
        }
    }

    private fun updateCaptureHint(captured: Boolean) {
        captureStateText.text = if (captured) {
            "已接管蓝牙键鼠（直控另一台平板中）\n\n直接看另一台平板大屏操作即可\n按 Ctrl + Alt + Q 切回本机"
        } else {
            "光标已释放（当前控制本机）\n\n点击这里再次接管并控制另一台平板\n退出快捷键：Ctrl + Alt + Q"
        }
    }

    private fun handleCapturedPointer(event: MotionEvent) {
        if (!connected.get()) return
        val buttons = mapButtons(event.buttonState)

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE -> {
                residualDx += event.getAxisValue(MotionEvent.AXIS_X)
                residualDy += event.getAxisValue(MotionEvent.AXIS_Y)
                flushPointerDelta(buttons)
            }

            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP -> {
                lastButtons = buttons
                enqueueMouse(buttons, 0, 0, 0, 0)
            }

            MotionEvent.ACTION_SCROLL -> {
                residualVScroll += event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                residualHScroll += event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                val v = consumeResidual(residualVScroll).also { residualVScroll -= it }
                val h = consumeResidual(residualHScroll).also { residualHScroll -= it }
                if (v != 0 || h != 0) {
                    enqueueMouse(lastButtons, 0, 0, v, h)
                }
            }
        }
    }

    private fun flushPointerDelta(buttons: Int) {
        lastButtons = buttons
        var dxTotal = truncate(residualDx).toInt()
        var dyTotal = truncate(residualDy).toInt()
        residualDx -= dxTotal
        residualDy -= dyTotal

        if (dxTotal == 0 && dyTotal == 0) return

        while (dxTotal != 0 || dyTotal != 0) {
            val stepX = dxTotal.coerceIn(-127, 127)
            val stepY = dyTotal.coerceIn(-127, 127)
            enqueueMouse(buttons, stepX, stepY, 0, 0)
            dxTotal -= stepX
            dyTotal -= stepY
        }
    }

    private fun consumeResidual(value: Float): Int {
        return truncate(value).toInt().coerceIn(-127, 127)
    }

    private fun mapButtons(buttonState: Int): Int {
        var mask = 0
        if (buttonState and MotionEvent.BUTTON_PRIMARY != 0) mask = mask or (1 shl 0)
        if (buttonState and MotionEvent.BUTTON_SECONDARY != 0) mask = mask or (1 shl 1)
        if (buttonState and MotionEvent.BUTTON_TERTIARY != 0) mask = mask or (1 shl 2)
        if (buttonState and MotionEvent.BUTTON_BACK != 0) mask = mask or (1 shl 3)
        if (buttonState and MotionEvent.BUTTON_FORWARD != 0) mask = mask or (1 shl 4)
        return mask
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!connected.get()) return super.dispatchKeyEvent(event)

        // Keep hardware volume keys local
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            return super.dispatchKeyEvent(event)
        }

        // Escape shortcut: Ctrl + Alt + Q releases pointer capture and exits control mode
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_Q &&
            event.isCtrlPressed &&
            event.isAltPressed
        ) {
            releaseCaptureSafely()
            finish()
            return true
        }

        // Only forward keys while actively capturing or when focus is on control pad
        if (!capturePad.hasPointerCapture() && !capturePad.hasFocus()) {
            return super.dispatchKeyEvent(event)
        }

        val isDown = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return true
        }
        if (isDown && event.repeatCount > 0) {
            return true
        }

        val report = keyboardState.onKey(event.keyCode, isDown)
        if (report != null) {
            sendQueue.offer(PadLinkProtocol.Frame(PadLinkProtocol.MSG_KEYBOARD, report))
        }
        return true
    }

    private fun enqueueMouse(buttons: Int, dx: Int, dy: Int, vscroll: Int, hscroll: Int) {
        val report = PadLinkProtocol.encodeMouseReport(buttons, dx, dy, vscroll, hscroll)
        sendQueue.offer(PadLinkProtocol.Frame(PadLinkProtocol.MSG_MOUSE, report))
    }

    private fun sendReleaseAll() {
        lastButtons = 0
        residualDx = 0f
        residualDy = 0f
        residualVScroll = 0f
        residualHScroll = 0f
        val emptyKb = keyboardState.reset()
        sendQueue.offer(PadLinkProtocol.Frame(PadLinkProtocol.MSG_KEYBOARD, emptyKb))
        sendQueue.offer(PadLinkProtocol.Frame(PadLinkProtocol.MSG_MOUSE, PadLinkProtocol.EMPTY_MOUSE_REPORT))
        sendQueue.offer(PadLinkProtocol.Frame(PadLinkProtocol.MSG_RELEASE_ALL, ByteArray(0)))
    }

    private fun releaseCaptureSafely() {
        sendReleaseAll()
        if (capturePad.hasPointerCapture()) {
            capturePad.releasePointerCapture()
        }
        updateCaptureHint(false)
    }

    private fun sendLocalClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "本机剪贴板为空", Toast.LENGTH_SHORT).show()
            return
        }
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > PadLinkProtocol.MAX_PAYLOAD_SIZE) {
            Toast.makeText(this, "剪贴板文本超过 64KB", Toast.LENGTH_SHORT).show()
            return
        }
        sendQueue.offer(PadLinkProtocol.Frame(PadLinkProtocol.MSG_CLIPBOARD, bytes))
        Toast.makeText(this, "已发送剪贴板到另一台平板", Toast.LENGTH_SHORT).show()
    }

    private fun startNetworkLoop(ip: String, port: Int) {
        Thread({
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(ip, port), 4000)
                socket = s
                connected.set(true)

                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1024))
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 1024))

                runOnUiThread {
                    statusText.text = "已直连 $ip:$port"
                    capturePad.requestFocus()
                    capturePad.requestPointerCapture()
                }

                // Reader thread for PONG & remote clipboard
                val reader = Thread({
                    try {
                        while (running.get() && !s.isClosed) {
                            val frame = PadLinkProtocol.readFrame(input)
                            when (frame.type) {
                                PadLinkProtocol.MSG_PONG -> {
                                    if (frame.payload.size == 8) {
                                        val sentNs = PadLinkProtocol.decodeLong(frame.payload)
                                        val rttMs = (System.nanoTime() - sentNs) / 1_000_000.0
                                        runOnUiThread {
                                            rttText.text = String.format(Locale.US, "往返延迟: %.1f ms", rttMs)
                                        }
                                    }
                                }
                                PadLinkProtocol.MSG_CLIPBOARD -> {
                                    val remoteText = String(frame.payload, StandardCharsets.UTF_8)
                                    runOnUiThread {
                                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("PadLink", remoteText))
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // connection closed
                    } finally {
                        connected.set(false)
                        if (running.get()) {
                            runOnUiThread {
                                statusText.text = "连接已断开"
                                Toast.makeText(this, "与被控平板连接已断开", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }, "PadLink-HostReader").apply {
                    isDaemon = true
                    start()
                }

                // Ping ticker every 2 seconds
                val pinger = Thread({
                    try {
                        while (running.get() && connected.get()) {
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
                }, "PadLink-Pinger").apply {
                    isDaemon = true
                    start()
                }

                // Writer loop
                while (running.get() && connected.get()) {
                    val frame = sendQueue.take()
                    PadLinkProtocol.writeFrame(out, frame.type, frame.payload)
                }

                pinger.interrupt()
                reader.interrupt()
            } catch (e: Throwable) {
                connected.set(false)
                if (running.get()) {
                    runOnUiThread {
                        statusText.text = "连接失败：${e.message}"
                        Toast.makeText(this, "连接失败，请确认另一台已开启被控端", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                runCatching { socket?.close() }
            }
        }, "PadLink-HostNet").apply {
            isDaemon = true
            start()
        }
    }

    override fun onDestroy() {
        running.set(false)
        connected.set(false)
        runCatching {
            if (::capturePad.isInitialized && capturePad.hasPointerCapture()) {
                capturePad.releasePointerCapture()
            }
        }
        runCatching { socket?.close() }
        super.onDestroy()
    }
}
