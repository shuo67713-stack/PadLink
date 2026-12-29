package com.padlink.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.padlink.app.host.HostSessionService
import com.padlink.app.net.DiscoveredDevice
import com.padlink.app.net.LanDiscovery
import com.padlink.app.net.QrPairing
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.receiver.ReceiverService
import rikka.shizuku.Shizuku
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SHIZUKU_REQ_CODE = 100
        private const val PREF_NAME = HostSessionService.PREF_NAME
        private const val KEY_LAST_IP = "last_ip"
        private const val KEY_CROSSING_EDGE = "crossing_edge"
    }

    private lateinit var infoText: TextView
    private lateinit var overlayStatusText: TextView
    private lateinit var overlayPermBtn: Button
    private lateinit var edgeDirectionBtn: Button
    private lateinit var sensitivityBtn: Button
    private lateinit var scrollDirBtn: Button
    private lateinit var hostSessionPanel: LinearLayout
    private lateinit var hostSessionStatusText: TextView
    private lateinit var ipInput: EditText
    private lateinit var discoveredContainer: LinearLayout

    private lateinit var shizukuText: TextView
    private lateinit var receiverStatusText: TextView
    private lateinit var receiverToggleBtn: Button
    private lateinit var qrContainer: LinearLayout
    private lateinit var qrImageView: ImageView
    private lateinit var qrHintText: TextView

    private var discoveryListener: LanDiscovery.Listener? = null
    private var lastQrUri: String? = null
    private var cachedQrBitmap: Bitmap? = null

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val parsed = QrPairing.decodeUri(raw)
        if (parsed == null) {
            Toast.makeText(this, "未识别到有效的 PadLink 二维码", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        ipInput.setText(parsed.primaryIp)
        Toast.makeText(this, "扫码成功，正在连接 ${parsed.name}...", Toast.LENGTH_SHORT).show()
        startHostSession(parsed.ips, parsed.port, parsed.name)
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshShizukuState() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshShizukuState() }
    }
    private val permListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQ_CODE) {
            runOnUiThread {
                refreshShizukuState()
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    startReceiverService()
                } else {
                    Toast.makeText(this, "需要授权 Shizuku 才能创建虚拟键鼠", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        HostSessionService.crossingEdge = loadCrossingEdge()
        HostSessionService.pointerSensitivity = prefs.getFloat(HostSessionService.KEY_SENSITIVITY, 1.0f).coerceIn(0.25f, 4.0f)
        HostSessionService.naturalScroll = prefs.getBoolean(HostSessionService.KEY_NATURAL_SCROLL, false)
        setContentView(buildUi())

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permListener)

        ReceiverService.onStatusChanged = { running, msg ->
            updateReceiverUi(running, msg)
        }
        HostSessionService.onStateChanged = {
            updateHostSessionUi()
        }

        updateReceiverUi(ReceiverService.isRunning, ReceiverService.currentStatus)
        updateHostSessionUi()
        refreshOverlayState()
        refreshShizukuState()
    }

    override fun onResume() {
        super.onResume()
        refreshLocalInfo()
        refreshOverlayState()
        refreshShizukuState()
        updateReceiverUi(ReceiverService.isRunning, ReceiverService.currentStatus)
        updateHostSessionUi()
        HostSessionService.flushPendingRemoteClipboard(this)
        startDiscovery()
    }

    override fun onPause() {
        super.onPause()
        stopDiscovery()
    }

    override fun onDestroy() {
        stopDiscovery()
        ReceiverService.onStatusChanged = null
        HostSessionService.onStateChanged = null
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        lastQrUri = null
        cachedQrBitmap = null
        super.onDestroy()
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111318"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 52, 44, 56)
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "PadLink v${BuildConfig.VERSION_NAME} 双平板协同"
            textSize = 24f
            setTextColor(Color.WHITE)
        })

        infoText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#9AA4B2"))
            setPadding(0, 10, 0, 22)
        }
        root.addView(infoText)
        root.addView(Button(this).apply {
            text = "无线扩展桌面 · 最高 120 Hz"
            setOnClickListener { startActivity(Intent(this@MainActivity, com.padlink.app.extend.DeskActivity::class.java)) }
        })

        // Overlay permission banner (enables Apple Universal Control edge-crossing without blocking screen)
        val overlayCard = makeCard("苹果式边缘划屏（悬浮窗权限）")
        overlayStatusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#D0D7E2"))
            setPadding(0, 0, 0, 10)
        }
        overlayPermBtn = Button(this).apply {
            text = "一键开启悬浮窗权限"
            setOnClickListener { openOverlaySettings() }
        }
        overlayCard.addView(overlayStatusText)
        overlayCard.addView(overlayPermBtn)
        root.addView(overlayCard)

        // Card 1: Host Mode
        val hostCard = makeCard("主控端（连蓝牙键鼠的平板）")

        val hostActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 14)
        }
        val scanBtn = Button(this).apply {
            text = "扫码直连"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { launchQrScanner() }
        }
        edgeDirectionBtn = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginStart = 16
            }
            setOnClickListener { toggleCrossingEdge() }
        }
        refreshEdgeButtonText()
        hostActionRow.addView(scanBtn)
        hostActionRow.addView(edgeDirectionBtn)
        hostCard.addView(hostActionRow)

        val hostTuningRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 14)
        }
        sensitivityBtn = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { cycleSensitivity() }
        }
        scrollDirBtn = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 16
            }
            setOnClickListener { toggleNaturalScroll() }
        }
        refreshTuningButtons()
        hostTuningRow.addView(sensitivityBtn)
        hostTuningRow.addView(scrollDirBtn)
        hostCard.addView(hostTuningRow)

        // Active host session controls (hidden when disconnected)
        hostSessionPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#142235"))
            setPadding(24, 20, 24, 20)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
            visibility = View.GONE
        }
        hostSessionStatusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#A8D1FF"))
            setPadding(0, 0, 0, 12)
        }
        val sessionBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val enterNowBtn = Button(this).apply {
            text = "切到另一台"
            setOnClickListener {
                startService(Intent(this@MainActivity, HostSessionService::class.java).apply {
                    action = HostSessionService.ACTION_ENTER_REMOTE
                })
            }
        }
        val clipBtn = Button(this).apply {
            text = "发剪贴板"
            setOnClickListener {
                val ok = HostSessionService.sendLocalClipboard(this@MainActivity)
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "已发送本机剪贴板" else "剪贴板为空或未连接",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        val disconnectBtn = Button(this).apply {
            text = "断开"
            setOnClickListener {
                startService(Intent(this@MainActivity, HostSessionService::class.java).apply {
                    action = HostSessionService.ACTION_DISCONNECT
                })
            }
        }
        sessionBtnRow.addView(enterNowBtn)
        sessionBtnRow.addView(clipBtn)
        sessionBtnRow.addView(disconnectBtn)
        hostSessionPanel.addView(hostSessionStatusText)
        hostSessionPanel.addView(sessionBtnRow)
        hostCard.addView(hostSessionPanel)

        discoveredContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 4, 0, 14)
        }
        hostCard.addView(discoveredContainer)

        val prefs = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val manualRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        ipInput = EditText(this).apply {
            hint = "或手动输入被控平板 IP（如 192.168.43.1）"
            setText(prefs.getString(KEY_LAST_IP, ""))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6E7785"))
            inputType = InputType.TYPE_CLASS_TEXT
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val connectBtn = Button(this).apply {
            text = "直连"
            setOnClickListener {
                val ip = ipInput.text.toString().trim()
                if (ip.isEmpty()) {
                    Toast.makeText(this@MainActivity, "请先扫码、选择设备或输入 IP", Toast.LENGTH_SHORT).show()
                } else {
                    startHostSession(listOf(ip), PadLinkProtocol.CONTROL_PORT, ip)
                }
            }
        }
        manualRow.addView(ipInput)
        manualRow.addView(connectBtn)
        hostCard.addView(manualRow)
        root.addView(hostCard)

        // Card 2: Receiver Mode (with QR code display)
        val receiverCard = makeCard("被控端（被控制的平板，需开启 Shizuku）")
        shizukuText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#8AB4F8"))
            setPadding(0, 4, 0, 8)
        }
        receiverStatusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#D0D7E2"))
            setPadding(0, 0, 0, 14)
        }
        receiverToggleBtn = Button(this).apply {
            text = "启动被控端"
            setOnClickListener { toggleReceiver() }
        }
        receiverCard.addView(shizukuText)
        receiverCard.addView(receiverStatusText)
        receiverCard.addView(receiverToggleBtn)

        qrContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 24, 0, 8)
            visibility = View.GONE
        }
        qrImageView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(420, 420)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrHintText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#9AA4B2"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
        }
        qrContainer.addView(qrImageView)
        qrContainer.addView(qrHintText)
        receiverCard.addView(qrContainer)
        root.addView(receiverCard)

        root.addView(TextView(this).apply {
            text = "无缝跨屏用法（零投屏、纯键鼠直控）：\n" +
                "1. 两台都开启「悬浮窗权限」（主控边缘划屏 + 被控防 ColorOS 后台冻结与远控防息屏），同连 5GHz Wi-Fi 或热点。\n" +
                "2. 被控端启动后展示二维码 → 主控端点「扫码直连」秒连。\n" +
                "3. 主控平板直接回桌面正常用你的 App，鼠标划向边缘自动对齐高度穿到另一台（四角防误触、拖拽不误跳、完全不黑屏）。\n" +
                "4. 往回划边 / 手指点主控屏 / Ctrl+Alt+Q（或 Space）秒切回；跨屏往返自动双向同步剪贴板，也可按 Ctrl+Alt+V 手动补发。\n" +
                "5. 无线扩展桌面（v3.0+）：主控「扫码扩展」后可用全局快捷键 Ctrl+Alt+→/← 把主屏应用或小窗甩到第二屏（Ctrl+Alt+M 一键来回），无需无障碍；部分 ROM 封锁 /dev/input 时用扩展页的「一键甩入/甩回」按钮。"
            textSize = 13f
            setTextColor(Color.parseColor("#7D8590"))
            setPadding(8, 20, 8, 0)
        })

        return scroll
    }

    private fun makeCard(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1B1F29"))
            setPadding(32, 26, 32, 26)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 22 }
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        })
        return card
    }

    private fun refreshLocalInfo() {
        val ips = LanDiscovery.localIpv4Addresses().joinToString(" / ").ifBlank { "未连接局域网" }
        infoText.text = "本机: ${Build.MANUFACTURER} ${Build.MODEL}  |  IP: $ips"
    }

    private fun refreshOverlayState() {
        val granted = Settings.canDrawOverlays(this)
        if (granted) {
            overlayStatusText.text = "✓ 已开启：主控端可边缘无缝划过去（不挡当前屏幕）；被控端可边缘往回划。"
            overlayStatusText.setTextColor(Color.parseColor("#7EE787"))
            overlayPermBtn.visibility = View.GONE
        } else {
            overlayStatusText.text = "未开启：开启后支持鼠标直接划过屏幕边缘无缝跨屏，且主控屏幕保持正常显示。"
            overlayStatusText.setTextColor(Color.parseColor("#F2CC60"))
            overlayPermBtn.visibility = View.VISIBLE
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "请在系统设置中为 PadLink 开启悬浮窗权限", Toast.LENGTH_LONG).show()
        }
    }

    private fun loadCrossingEdge(): Byte {
        val saved = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_CROSSING_EDGE, PadLinkProtocol.EDGE_RIGHT.toInt())
        return if (saved == PadLinkProtocol.EDGE_LEFT.toInt()) PadLinkProtocol.EDGE_LEFT else PadLinkProtocol.EDGE_RIGHT
    }

    private fun toggleCrossingEdge() {
        val next = if (HostSessionService.crossingEdge == PadLinkProtocol.EDGE_RIGHT) {
            PadLinkProtocol.EDGE_LEFT
        } else {
            PadLinkProtocol.EDGE_RIGHT
        }
        HostSessionService.crossingEdge = next
        getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_CROSSING_EDGE, next.toInt())
            .apply()
        refreshEdgeButtonText()

        if (HostSessionService.isRunning) {
            startService(Intent(this, HostSessionService::class.java).apply {
                action = HostSessionService.ACTION_SET_EDGE
                putExtra(HostSessionService.EXTRA_EDGE, next)
            })
        }
        com.padlink.app.extend.DeskService.current?.setCrossingEdge(next)
    }

    private fun refreshEdgeButtonText() {
        edgeDirectionBtn.text = if (HostSessionService.crossingEdge == PadLinkProtocol.EDGE_RIGHT) {
            "方向：往右边缘划出 →"
        } else {
            "方向：← 往左边缘划出"
        }
    }

    private fun cycleSensitivity() {
        val steps = HostSessionService.SENSITIVITY_STEPS
        val current = HostSessionService.pointerSensitivity
        val idx = steps.indexOfFirst { kotlin.math.abs(it - current) < 0.05f }
        val next = steps[(idx + 1) % steps.size]
        HostSessionService.pointerSensitivity = next
        getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(HostSessionService.KEY_SENSITIVITY, next)
            .apply()
        refreshTuningButtons()
    }

    private fun toggleNaturalScroll() {
        val next = !HostSessionService.naturalScroll
        HostSessionService.naturalScroll = next
        getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(HostSessionService.KEY_NATURAL_SCROLL, next)
            .apply()
        refreshTuningButtons()
    }

    private fun refreshTuningButtons() {
        sensitivityBtn.text = String.format(Locale.US, "指针速度：%.1fx", HostSessionService.pointerSensitivity)
        scrollDirBtn.text = if (HostSessionService.naturalScroll) "滚轮：自然(反向)" else "滚轮：标准"
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("对准被控平板上的 PadLink 二维码")
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        qrScanLauncher.launch(options)
    }

    private fun updateHostSessionUi() {
        if (!HostSessionService.isRunning) {
            hostSessionPanel.visibility = View.GONE
            return
        }
        hostSessionPanel.visibility = View.VISIBLE
        val rtt = if (HostSessionService.lastRttMs >= 0) {
            String.format(Locale.US, " | 延迟 %.1f ms", HostSessionService.lastRttMs)
        } else {
            ""
        }
        val mode = if (HostSessionService.isConnected) {
            "\n模式：${HostSessionService.captureModeLabel}"
        } else {
            ""
        }
        hostSessionStatusText.text = "${HostSessionService.currentStatus}$rtt$mode"
    }

    private fun refreshShizukuState() {
        val state = when {
            !Shizuku.pingBinder() -> "Shizuku 状态：未运行（请先在 Shizuku App 中通过无线调试启动）"
            Shizuku.isPreV11() -> "Shizuku 状态：版本过旧（需 v11+）"
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED ->
                "Shizuku 状态：已就绪并授权"
            else -> "Shizuku 状态：运行中（点下方按钮授权）"
        }
        shizukuText.text = state
    }

    private fun toggleReceiver() {
        if (ReceiverService.isRunning) {
            stopService(Intent(this, ReceiverService::class.java))
            return
        }
        if (!Shizuku.pingBinder()) {
            Toast.makeText(this, "请先打开并启动 Shizuku", Toast.LENGTH_LONG).show()
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
            return
        }
        startReceiverService()
    }

    private fun startReceiverService() {
        if (com.padlink.app.extend.DeskService.current != null) {
            Toast.makeText(this, "请先停止无线扩展桌面", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, ReceiverService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun updateReceiverUi(running: Boolean, msg: String) {
        receiverStatusText.text = "状态：$msg"
        receiverToggleBtn.text = if (running) "停止被控端" else "启动被控端"
        refreshReceiverQr(running)
    }

    private fun refreshReceiverQr(running: Boolean) {
        if (!running) {
            qrContainer.visibility = View.GONE
            return
        }
        val ips = LanDiscovery.localIpv4Addresses()
        if (ips.isEmpty()) {
            qrContainer.visibility = View.GONE
            return
        }
        val devName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val uri = QrPairing.encodeUri(ips, PadLinkProtocol.CONTROL_PORT, devName)
        val bmp = if (uri == lastQrUri && cachedQrBitmap != null) {
            cachedQrBitmap
        } else {
            val generated = QrPairing.generateQrBitmap(uri, 420)
            if (generated != null) {
                lastQrUri = uri
                cachedQrBitmap = generated
                qrImageView.setImageBitmap(generated)
            } else {
                lastQrUri = null
                cachedQrBitmap = null
                qrImageView.setImageDrawable(null)
            }
            generated
        }
        if (bmp != null) {
            if (qrImageView.drawable == null) {
                qrImageView.setImageBitmap(bmp)
            }
            qrHintText.text = "用主控平板点「扫码直连」扫此码\n${ips.joinToString(" / ")}:${PadLinkProtocol.CONTROL_PORT}"
            qrContainer.visibility = View.VISIBLE
        } else {
            qrContainer.visibility = View.GONE
        }
    }

    private fun startDiscovery() {
        stopDiscovery()
        renderDiscoveredDevices(emptyList())
        discoveryListener = LanDiscovery.Listener { list ->
            runOnUiThread { renderDiscoveredDevices(list) }
        }.also { it.start() }
    }

    private fun stopDiscovery() {
        discoveryListener?.stop()
        discoveryListener = null
    }

    private fun renderDiscoveredDevices(devices: List<DiscoveredDevice>) {
        discoveredContainer.removeAllViews()
        if (devices.isEmpty()) {
            discoveredContainer.addView(TextView(this).apply {
                text = "正在自动扫描同局域网/热点下的被控平板（扫不到可直接扫码直连）"
                textSize = 13f
                setTextColor(Color.parseColor("#8B949E"))
            })
            return
        }
        for (dev in devices) {
            discoveredContainer.addView(Button(this).apply {
                text = "直连：${dev.name} (${dev.ip})"
                setOnClickListener { startHostSession(listOf(dev.ip), dev.port, dev.name) }
            })
        }
    }

    private fun startHostSession(ips: List<String>, port: Int, name: String) {
        if (com.padlink.app.extend.DeskService.current != null) {
            Toast.makeText(this, "请先停止无线扩展桌面", Toast.LENGTH_SHORT).show()
            return
        }
        val clean = ArrayList(ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
        if (clean.isEmpty()) return

        getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_IP, clean.first())
            .apply()

        val intent = Intent(this, HostSessionService::class.java).apply {
            action = HostSessionService.ACTION_CONNECT
            putStringArrayListExtra(HostSessionService.EXTRA_IPS, clean)
            putExtra(HostSessionService.EXTRA_PORT, port)
            putExtra(HostSessionService.EXTRA_NAME, name)
            putExtra(HostSessionService.EXTRA_EDGE, HostSessionService.crossingEdge)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
