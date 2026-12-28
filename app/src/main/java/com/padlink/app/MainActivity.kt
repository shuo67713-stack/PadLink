package com.padlink.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.padlink.app.host.HostControlActivity
import com.padlink.app.net.DiscoveredDevice
import com.padlink.app.net.LanDiscovery
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.receiver.ReceiverService
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SHIZUKU_REQ_CODE = 100
        private const val PREF_NAME = "padlink_prefs"
        private const val KEY_LAST_IP = "last_ip"
    }

    private lateinit var infoText: TextView
    private lateinit var shizukuText: TextView
    private lateinit var receiverStatusText: TextView
    private lateinit var receiverToggleBtn: Button
    private lateinit var ipInput: EditText
    private lateinit var discoveredContainer: LinearLayout

    private var discoveryListener: LanDiscovery.Listener? = null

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
        setContentView(buildUi())

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permListener)

        ReceiverService.onStatusChanged = { running, msg ->
            updateReceiverUi(running, msg)
        }
        updateReceiverUi(ReceiverService.isRunning, ReceiverService.currentStatus)
        refreshShizukuState()
    }

    override fun onResume() {
        super.onResume()
        refreshLocalInfo()
        refreshShizukuState()
        updateReceiverUi(ReceiverService.isRunning, ReceiverService.currentStatus)
        startDiscovery()
    }

    override fun onPause() {
        super.onPause()
        stopDiscovery()
    }

    override fun onDestroy() {
        stopDiscovery()
        ReceiverService.onStatusChanged = null
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        super.onDestroy()
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111318"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 56, 44, 56)
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "PadLink 双平板键鼠直连"
            textSize = 24f
            setTextColor(Color.WHITE)
        })

        infoText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#9AA4B2"))
            setPadding(0, 12, 0, 28)
        }
        root.addView(infoText)

        // Card 1: Host Mode
        val hostCard = makeCard("主控端（连蓝牙键鼠的平板）")
        discoveredContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 16)
        }
        hostCard.addView(discoveredContainer)

        val prefs = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val manualRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        ipInput = EditText(this).apply {
            hint = "手动输入被控平板 IP（如 192.168.43.1）"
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
                    Toast.makeText(this@MainActivity, "请先选择设备或输入 IP", Toast.LENGTH_SHORT).show()
                } else {
                    launchHostControl(ip, PadLinkProtocol.CONTROL_PORT, ip)
                }
            }
        }
        manualRow.addView(ipInput)
        manualRow.addView(connectBtn)
        hostCard.addView(manualRow)
        root.addView(hostCard)

        // Card 2: Receiver Mode
        val receiverCard = makeCard("被控端（被控制的平板，需开启 Shizuku）")
        shizukuText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#8AB4F8"))
            setPadding(0, 8, 0, 8)
        }
        receiverStatusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#D0D7E2"))
            setPadding(0, 0, 0, 16)
        }
        receiverToggleBtn = Button(this).apply {
            text = "启动被控端"
            setOnClickListener { toggleReceiver() }
        }
        receiverCard.addView(shizukuText)
        receiverCard.addView(receiverStatusText)
        receiverCard.addView(receiverToggleBtn)
        root.addView(receiverCard)

        root.addView(TextView(this).apply {
            text = "提示：\n1. 最快最稳：一台开 5GHz 热点，另一台直接连热点。\n2. 退出控制快捷键：Ctrl + Alt + Q。\n3. ColorOS 被控端需开启开发者选项中的无线调试及禁止权限监控。"
            textSize = 13f
            setTextColor(Color.parseColor("#7D8590"))
            setPadding(8, 24, 8, 0)
        })

        return scroll
    }

    private fun makeCard(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1B1F29"))
            setPadding(32, 28, 32, 28)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 24 }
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
                text = "正在自动扫描同局域网/热点下的被控平板..."
                textSize = 13f
                setTextColor(Color.parseColor("#8B949E"))
            })
            return
        }
        for (dev in devices) {
            discoveredContainer.addView(Button(this).apply {
                text = "直控：${dev.name} (${dev.ip})"
                setOnClickListener { launchHostControl(dev.ip, dev.port, dev.name) }
            })
        }
    }

    private fun launchHostControl(ip: String, port: Int, name: String) {
        getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_IP, ip)
            .apply()

        startActivity(
            Intent(this, HostControlActivity::class.java).apply {
                putExtra(HostControlActivity.EXTRA_HOST_IP, ip)
                putExtra(HostControlActivity.EXTRA_HOST_PORT, port)
                putExtra(HostControlActivity.EXTRA_HOST_NAME, name)
            }
        )
    }
}
