package com.padlink.app.extend

import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.widget.*
import com.journeyapps.barcodescanner.ScanOptions
import com.padlink.app.host.HostSessionService
import com.padlink.app.receiver.ReceiverService
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

class DeskActivity : Activity() {
    private lateinit var info: TextView
    private lateinit var host: Button
    private lateinit var viewer: Button
    private lateinit var actions: LinearLayout
    private lateinit var rates: Spinner
    private lateinit var qualities: Spinner
    private lateinit var avcOnly: CheckBox
    private val refresh: () -> Unit = { update() }
    private var homeShown = -1
    private val permission = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == 303) runOnUiThread {
            if (result == PackageManager.PERMISSION_GRANTED && !isFinishing) scan() else info.text = "扩展键鼠需要主控授权 Shizuku"
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48,48,48,48); setBackgroundColor(Color.rgb(17,19,24)) }
        fun label(title: String, size: Float = 16f) = TextView(this).apply {
            text = title; textSize = size; setTextColor(Color.WHITE); setPadding(8,16,8,20); root.addView(this)
        }
        fun button(parent: LinearLayout, title: String, click: () -> Unit) = Button(this).apply {
            text = title; setOnClickListener { click() }; parent.addView(this)
        }
        label("无线扩展桌面", 26f)
        label("两端先停止独立键鼠模式。第二台平板打开接收页，主控扫码配对。仅传输独立第二屏，不复制主屏。请勿向他人展示配对码。")
        info = label("")
        viewer = button(root,"作为第二屏 · 显示配对码") { startActivity(Intent(this, ViewerActivity::class.java)) }
        rates = Spinner(this).apply {
            adapter = ArrayAdapter(this@DeskActivity, android.R.layout.simple_spinner_dropdown_item, listOf("自动 · 最高 120 Hz", "最高 90 Hz", "最高 60 Hz"))
            setBackgroundColor(Color.LTGRAY); root.addView(this)
        }
        qualities = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@DeskActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("画质：原画（原生点对点 · 高码率）", "画质：高刷均衡（同帧率最高清）", "画质：流畅省带宽（最高 1080P）")
            )
            setBackgroundColor(Color.LTGRAY); root.addView(this)
        }
        avcOnly = CheckBox(this).apply { text = "仅用 H.264（默认同档优先 H.265）"; setTextColor(Color.WHITE); root.addView(this) }
        host = button(root,"作为主控 · 扫码扩展") {
            runCatching {
                check(Shizuku.pingBinder())
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) scan() else Shizuku.requestPermission(303)
            }.onFailure { info.text = "请在主控启动 Shizuku，再扫码扩展" }
        }
        actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; root.addView(this) }
        button(actions,"在第二屏打开应用") { apps(false) }
        button(actions,"移动已有任务到第二屏") { apps(true) }
        button(actions,"从第二屏移回主屏") { apps(true, true) }
        button(actions,"键鼠进入第二屏") { DeskService.current?.enter() }
        button(actions,"停止扩展") { stopService(Intent(this, DeskService::class.java)) }
        label("从设置的屏幕边缘划入，反向划回或按 Ctrl+Alt+Q。部分应用不支持副屏、会重新启动或显示黑屏。停止前请保存工作，任务可能被系统移回主屏或关闭。")
        setContentView(ScrollView(this).apply { addView(root) })
        Shizuku.addRequestPermissionResultListener(permission)
    }
    private fun scan() {
        startActivityForResult(ScanOptions().setPrompt("扫描第二屏专用配对码").setBeepEnabled(false).createScanIntent(this), 302)
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 302 || resultCode != RESULT_OK) return
        val raw = data?.getStringExtra("SCAN_RESULT").orEmpty()
        if (DeskInvite.parse(raw) == null) { DeskService.message = "请扫描无线扩展桌面专用二维码"; return }
        startForegroundService(
            Intent(this, DeskService::class.java)
                .putExtra("invite", raw)
                .putExtra("fps", intArrayOf(120, 90, 60)[rates.selectedItemPosition])
                .putExtra("quality", qualities.selectedItemPosition)
                .putExtra("hevc", !avcOnly.isChecked)
        )
    }
    override fun onResume() { super.onResume(); DeskService.changed = refresh; update() }
    override fun onPause() { if (DeskService.changed === refresh) DeskService.changed = null; super.onPause() }
    override fun onDestroy() { Shizuku.removeRequestPermissionResultListener(permission); super.onDestroy() }
    private fun update() {
        val desk = DeskService.current
        val available = desk == null && !HostSessionService.isRunning && !ReceiverService.isRunning
        host.isEnabled = available; viewer.isEnabled = available; rates.isEnabled = available; qualities.isEnabled = available; avcOnly.isEnabled = available
        actions.visibility = if (desk == null) android.view.View.GONE else android.view.View.VISIBLE
        info.text = listOfNotNull(desk?.format,DeskService.message).joinToString("\n")
        val screen = desk?.display ?: return
        if (screen.isValid && homeShown != screen.displayId) {
            homeShown = screen.displayId
            launch(Intent(this, DeskHome::class.java), screen.displayId)
        }
    }
    private fun launch(target: Intent, id: Int) {
        if (id <= 0 || DeskService.current?.display?.displayId != id) return
        runCatching {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(id)
            startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK), options.toBundle())
        }.onFailure { info.text = "系统或应用拒绝副屏启动，请尝试其他应用" }
    }
    private fun apps(move: Boolean, restore: Boolean = false) {
        val desk = DeskService.current ?: return
        val display = desk.display ?: return
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        thread(name = "DeskApps") {
            val packages = packageManager.queryIntentActivities(query, 0).filter { it.activityInfo.exported && it.activityInfo.packageName != packageName }
                .map { it.loadLabel(packageManager).toString() to it.activityInfo }.sortedBy { it.first }
            runOnUiThread {
                if (isFinishing || isDestroyed || desk !== DeskService.current) return@runOnUiThread
                AlertDialog.Builder(this).setTitle(if (restore) "移回主屏" else if (move) "移动所选应用的已有任务" else "在扩展屏打开")
                    .setItems(packages.map { it.first + " · " + it.second.packageName }.toTypedArray()) { _, index ->
                        val app = packages[index].second
                        if (!move) launch(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(app.packageName,app.name),display.displayId)
                        else thread(name = "DeskMove") {
                            val ok = desk.input?.moveTask(app.packageName, restore) == true
                            runOnUiThread { info.text = if (ok) "任务已移动" else "无法迁移，请确认来源屏只有一个兼容任务" }
                        }
                    }.show()
            }
        }
    }
}

class DeskHome : Activity() {
    private fun currentDisplayId(): Int = if (Build.VERSION.SDK_INT >= 30) {
        display?.displayId ?: Display.INVALID_DISPLAY
    } else {
        legacyDisplayId()
    }

    @Suppress("DEPRECATION")
    private fun legacyDisplayId(): Int = windowManager.defaultDisplay.displayId

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val id = currentDisplayId()
        if (id != DeskService.current?.display?.displayId || id <= 0) { finish(); return }
        setContentView(TextView(this).apply {
            text = "PadLink    /    第二屏已连接\n\n在主控选择应用，或将已有任务移到此处"
            gravity = Gravity.CENTER; textSize = 24f; setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(19,32,48))
        })
    }
    override fun onResume() {
        super.onResume()
        if (currentDisplayId() <= 0 || DeskService.current == null) finish()
    }
}
