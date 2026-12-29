package com.padlink.app.extend

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.View
import android.widget.*
import com.journeyapps.barcodescanner.ScanOptions
import com.padlink.app.host.HostSessionService
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.receiver.ReceiverService
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

class DeskActivity : Activity() {
    private companion object {
        const val KEY_CROSSING_EDGE = "crossing_edge"
        const val KEY_DESK_FPS_IDX = "desk_fps_idx"
        const val KEY_DESK_QUALITY_IDX = "desk_quality_idx"
        const val KEY_DESK_AVC_ONLY = "desk_avc_only"
    }

    private val fpsOptions = intArrayOf(120, 90, 60)
    private val qualityOrder = arrayOf(DeskQuality.BALANCED, DeskQuality.SHARP, DeskQuality.SMOOTH)

    private lateinit var info: TextView
    private lateinit var overlayBtn: Button
    private lateinit var edgeBtn: Button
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
        val prefs = getSharedPreferences(HostSessionService.PREF_NAME, Context.MODE_PRIVATE)
        val savedEdge = prefs.getInt(KEY_CROSSING_EDGE, PadLinkProtocol.EDGE_RIGHT.toInt())
        HostSessionService.crossingEdge = if (savedEdge == PadLinkProtocol.EDGE_LEFT.toInt()) {
            PadLinkProtocol.EDGE_LEFT
        } else {
            PadLinkProtocol.EDGE_RIGHT
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.rgb(17, 19, 24))
        }
        fun label(title: String, size: Float = 16f) = TextView(this).apply {
            text = title
            textSize = size
            setTextColor(Color.WHITE)
            setPadding(8, 14, 8, 18)
            root.addView(this)
        }
        fun button(parent: LinearLayout, title: String, click: () -> Unit) = Button(this).apply {
            text = title
            setOnClickListener { click() }
            parent.addView(this)
        }
        label("无线扩展桌面", 26f)
        label("两端先停止独立键鼠模式。第二台平板打开接收页，主控扫码配对。仅传输独立第二屏，不复制主屏。鼠标划过边缘直接进入，零边框无遮挡。")
        info = label("")
        overlayBtn = button(root, "开启悬浮窗权限（启用无缝边缘划屏）") {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            runCatching { startActivity(intent) }.onFailure { info.text = "请在系统设置中为 PadLink 开启悬浮窗权限" }
        }
        edgeBtn = button(root, "") { toggleCrossingEdge() }
        refreshEdgeButton()
        viewer = button(root, "作为第二屏 · 显示配对码") { startActivity(Intent(this, ViewerActivity::class.java)) }
        rates = Spinner(this).apply {
            adapter = ArrayAdapter(this@DeskActivity, android.R.layout.simple_spinner_dropdown_item, listOf("自动 · 最高 120 Hz", "最高 90 Hz", "最高 60 Hz"))
            setBackgroundColor(Color.LTGRAY)
            setSelection(prefs.getInt(KEY_DESK_FPS_IDX, 0).coerceIn(0, fpsOptions.lastIndex))
            root.addView(this)
        }
        qualities = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@DeskActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("画质：高刷均衡（默认 · 优先 120Hz 最高清）", "画质：原画（原生点对点 · 高码率）", "画质：流畅省带宽（最高 1080P）")
            )
            setBackgroundColor(Color.LTGRAY)
            setSelection(prefs.getInt(KEY_DESK_QUALITY_IDX, 0).coerceIn(0, qualityOrder.lastIndex))
            root.addView(this)
        }
        avcOnly = CheckBox(this).apply {
            text = "仅用 H.264（默认同档优先 H.265）"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean(KEY_DESK_AVC_ONLY, false)
            root.addView(this)
        }
        val persistPrefs = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                saveDeskPrefs()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        rates.onItemSelectedListener = persistPrefs
        qualities.onItemSelectedListener = persistPrefs
        avcOnly.setOnCheckedChangeListener { _, _ -> saveDeskPrefs() }

        host = button(root, "作为主控 · 扫码扩展") {
            runCatching {
                check(Shizuku.pingBinder())
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) scan() else Shizuku.requestPermission(303)
            }.onFailure { info.text = "请在主控启动 Shizuku，再扫码扩展" }
        }
        actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; root.addView(this) }
        button(actions, "一键甩入主屏应用/小窗") { DeskService.current?.flingTopTask(true) }
        button(actions, "一键甩回副屏应用") { DeskService.current?.flingTopTask(false) }
        button(actions, "在第二屏打开应用") { apps(false) }
        button(actions, "移动已有任务到第二屏") { apps(true) }
        button(actions, "从第二屏移回主屏") { apps(true, true) }
        button(actions, "键鼠进入第二屏") { DeskService.current?.enter() }
        button(actions, "停止扩展") { stopService(Intent(this, DeskService::class.java)) }
        label("从设置的屏幕边缘直接划入，反向推边 / 点主控屏 / 按 Ctrl+Alt+Q（或 Space）切回；按 Ctrl+Alt+→/←（按扩展方向）或 Ctrl+Alt+M 一键把主屏应用/小窗甩到第二屏或甩回主屏（免无障碍）。部分应用不支持副屏、会重启或黑屏。停止前请保存工作。")
        setContentView(ScrollView(this).apply { addView(root) })
        Shizuku.addRequestPermissionResultListener(permission)
    }

    private fun saveDeskPrefs() {
        getSharedPreferences(HostSessionService.PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_DESK_FPS_IDX, rates.selectedItemPosition.coerceIn(0, fpsOptions.lastIndex))
            .putInt(KEY_DESK_QUALITY_IDX, qualities.selectedItemPosition.coerceIn(0, qualityOrder.lastIndex))
            .putBoolean(KEY_DESK_AVC_ONLY, avcOnly.isChecked)
            .apply()
    }

    private fun toggleCrossingEdge() {
        val next = if (HostSessionService.crossingEdge == PadLinkProtocol.EDGE_RIGHT) {
            PadLinkProtocol.EDGE_LEFT
        } else {
            PadLinkProtocol.EDGE_RIGHT
        }
        HostSessionService.crossingEdge = next
        getSharedPreferences(HostSessionService.PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_CROSSING_EDGE, next.toInt())
            .apply()
        refreshEdgeButton()
        DeskService.current?.setCrossingEdge(next)
    }

    private fun refreshEdgeButton() {
        edgeBtn.text = if (HostSessionService.crossingEdge == PadLinkProtocol.EDGE_RIGHT) {
            "方向：往右边缘划出 →"
        } else {
            "方向：← 往左边缘划出"
        }
    }

    private fun scan() {
        startActivityForResult(ScanOptions().setPrompt("扫描第二屏专用配对码").setBeepEnabled(false).createScanIntent(this), 302)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 302 || resultCode != RESULT_OK) return
        val raw = data?.getStringExtra("SCAN_RESULT").orEmpty()
        if (DeskInvite.parse(raw) == null) { DeskService.message = "请扫描无线扩展桌面专用二维码"; return }
        saveDeskPrefs()
        val chosenFps = fpsOptions[rates.selectedItemPosition.coerceIn(0, fpsOptions.lastIndex)]
        val chosenQuality = qualityOrder[qualities.selectedItemPosition.coerceIn(0, qualityOrder.lastIndex)]
        startForegroundService(
            Intent(this, DeskService::class.java)
                .putExtra("invite", raw)
                .putExtra("fps", chosenFps)
                .putExtra("quality", chosenQuality.id)
                .putExtra("hevc", !avcOnly.isChecked)
        )
    }

    override fun onResume() {
        super.onResume()
        DeskService.changed = refresh
        refreshEdgeButton()
        update()
    }

    override fun onPause() {
        if (DeskService.changed === refresh) DeskService.changed = null
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permission)
        super.onDestroy()
    }

    private fun update() {
        val desk = DeskService.current
        val available = desk == null && !HostSessionService.isRunning && !ReceiverService.isRunning
        overlayBtn.visibility = if (Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
        host.isEnabled = available
        viewer.isEnabled = available
        rates.isEnabled = available
        qualities.isEnabled = available
        avcOnly.isEnabled = available
        actions.visibility = if (desk == null) View.GONE else View.VISIBLE
        info.text = listOfNotNull(desk?.format?.takeIf { it.isNotBlank() }, DeskService.message).joinToString("\n")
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
            val packages = packageManager.queryIntentActivities(query, 0)
                .filter { it.activityInfo.exported && it.activityInfo.packageName != packageName }
                .map { it.loadLabel(packageManager).toString() to it.activityInfo }
                .sortedBy { it.first }
            runOnUiThread {
                if (isFinishing || isDestroyed || desk !== DeskService.current) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle(if (restore) "移回主屏" else if (move) "移动所选应用的已有任务" else "在扩展屏打开")
                    .setItems(packages.map { it.first + " · " + it.second.packageName }.toTypedArray()) { _, index ->
                        val app = packages[index].second
                        if (!move) {
                            launch(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(app.packageName, app.name), display.displayId)
                        } else {
                            thread(name = "DeskMove") {
                                val ok = desk.input?.moveTask(app.packageName, restore) == true
                                runOnUiThread { info.text = if (ok) "任务已移动" else "无法迁移，请确认来源屏只有一个兼容任务" }
                            }
                        }
                    }.show()
            }
        }
    }
}

class DeskHome : Activity() {
    private lateinit var gridContainer: LinearLayout
    private lateinit var statusLine: TextView

    private fun currentDisplayId(): Int = if (Build.VERSION.SDK_INT >= 30) {
        display?.displayId ?: Display.INVALID_DISPLAY
    } else {
        legacyDisplayId()
    }

    @Suppress("DEPRECATION")
    private fun legacyDisplayId(): Int = windowManager.defaultDisplay.displayId

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val id = currentDisplayId()
        if (id != DeskService.current?.display?.displayId || id <= 0) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 20, 28))
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(6), dp(12))
        }
        val title = TextView(this).apply {
            text = "PadLink 扩展桌面"
            textSize = 18f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val flingBtn = Button(this).apply {
            text = "一键甩入主屏顶层"
            setOnClickListener {
                DeskService.current?.flingTopTask(true) { ok, msg ->
                    statusLine.text = if (ok) "已甩入 $msg" else msg
                }
            }
        }
        val moveBtn = Button(this).apply {
            text = "选应用移入"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            }
            setOnClickListener { pickTaskToMoveIn() }
        }
        val refreshBtn = Button(this).apply {
            text = "刷新"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            }
            setOnClickListener { loadLauncherApps() }
        }
        header.addView(title)
        header.addView(flingBtn)
        header.addView(moveBtn)
        header.addView(refreshBtn)
        root.addView(header)

        statusLine = TextView(this).apply {
            text = "正在加载应用…"
            textSize = 12f
            setTextColor(Color.rgb(154, 168, 188))
            setPadding(dp(6), 0, dp(6), dp(10))
        }
        root.addView(statusLine)

        gridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(gridContainer)
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        loadLauncherApps()
    }

    private fun loadLauncherApps() {
        val displayId = currentDisplayId()
        if (displayId <= 0) return
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        thread(name = "DeskHomeApps") {
            val entries = packageManager.queryIntentActivities(query, 0)
                .filter { it.activityInfo.exported && it.activityInfo.packageName != packageName }
                .map { ri ->
                    Triple(
                        ri.loadLabel(packageManager).toString(),
                        ri.loadIcon(packageManager),
                        ri.activityInfo
                    )
                }
                .sortedBy { it.first.lowercase() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                gridContainer.removeAllViews()
                statusLine.text = if (entries.isEmpty()) "未发现可启动应用" else "点击图标直接在此屏打开（${entries.size}）"
                val columns = 5
                var row: LinearLayout? = null
                entries.forEachIndexed { idx, (label, icon, actInfo) ->
                    if (idx % columns == 0) {
                        row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            weightSum = columns.toFloat()
                        }
                        gridContainer.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(10)
                        })
                    }
                    val tileBg = GradientDrawable().apply {
                        setColor(Color.rgb(26, 33, 46))
                        cornerRadius = dp(12).toFloat()
                    }
                    val tile = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        background = tileBg
                        setPadding(dp(8), dp(14), dp(8), dp(12))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            launchAppOnThisDisplay(actInfo.packageName, actInfo.name, label)
                        }
                    }
                    val iv = ImageView(this).apply {
                        setImageDrawable(icon)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    val tv = TextView(this).apply {
                        text = label
                        textSize = 12f
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(8), 0, 0)
                    }
                    tile.addView(iv, LinearLayout.LayoutParams(dp(44), dp(44)))
                    tile.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                    row?.addView(tile, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(6)
                        marginEnd = dp(6)
                    })
                }
                val rem = entries.size % columns
                if (rem != 0 && row != null) {
                    repeat(columns - rem) {
                        row?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                            marginStart = dp(6)
                            marginEnd = dp(6)
                        })
                    }
                }
            }
        }
    }

    private fun launchAppOnThisDisplay(pkg: String, cls: String, label: String) {
        val id = currentDisplayId()
        if (id <= 0 || DeskService.current?.display?.displayId != id) {
            statusLine.text = "扩展屏已断开"
            return
        }
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(pkg, cls)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        runCatching {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(id)
            startActivity(intent, options.toBundle())
            statusLine.text = "已打开 $label"
        }.onFailure {
            statusLine.text = "系统或应用拒绝副屏启动：$label"
        }
    }

    private fun pickTaskToMoveIn() {
        val desk = DeskService.current ?: return
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        thread(name = "DeskHomeMoveList") {
            val packages = packageManager.queryIntentActivities(query, 0)
                .filter { it.activityInfo.exported && it.activityInfo.packageName != packageName }
                .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }
            runOnUiThread {
                if (isFinishing || isDestroyed || desk !== DeskService.current) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("移入主屏已有任务")
                    .setItems(packages.map { "${it.first} · ${it.second}" }.toTypedArray()) { _, index ->
                        val (label, pkg) = packages[index]
                        thread(name = "DeskHomeMove") {
                            val ok = desk.input?.moveTask(pkg, false) == true
                            runOnUiThread {
                                statusLine.text = if (ok) "已移入 $label" else "无法迁移 $label，请确认主屏只有一个兼容任务"
                            }
                        }
                    }.show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (currentDisplayId() <= 0 || DeskService.current == null) finish()
    }
}
