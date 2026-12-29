package com.padlink.app.extend

import android.app.ActivityManager.RunningTaskInfo
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Point
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.annotation.Keep
import com.padlink.app.BuildConfig
import com.padlink.app.IDisplayHotkeyCallback
import com.padlink.app.IDisplayInput
import com.padlink.app.host.HostSessionService
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.protocol.PointerMotionProcessor
import rikka.shizuku.Shizuku
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Main-thread capture client. Only moveTask is called on a background thread. */
class DisplayInput(
    private val context: Context,
    private val display: Display,
    private val displayDpi: Int = context.resources.displayMetrics.densityDpi,
    private val onStatus: (String) -> Unit
) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("PadLink-input").apply { start() }
    private val worker = Handler(thread.looper)
    private val events = Any()
    private val controller = DeskPointerController()
    private var lastMove: Runnable? = null
    private var lastButtons = 0
    private var cachedTouchpadDeviceId = Int.MIN_VALUE
    private var cachedTouchpadSource = Int.MIN_VALUE
    private var cachedTouchpadScale = 1.0f
    private val args = Shizuku.UserServiceArgs(ComponentName(context, DisplayInputService::class.java))
        .daemon(false).processNameSuffix("display_input").version(BuildConfig.VERSION_CODE)
    private val id = display.displayId
    private val name = display.name
    private var bound = false
    @Volatile private var closed = false
    @Volatile private var remote: IDisplayInput? = null
    val ready: Boolean get() = !closed && remote != null && display.isValid
    var onReturn: (() -> Unit)? = null
    var onCursor: ((Float, Float) -> Unit)? = null
    var onHotkey: ((Int) -> Unit)? = null
    private val hotkeyStub = object : IDisplayHotkeyCallback.Stub() {
        override fun onHotkey(action: Int) {
            main.post { if (!closed) onHotkey?.invoke(action) }
        }
    }
    private val size = Point()

    private fun authorized() = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun fail(reason: String) {
        main.post {
            if (!closed) {
                val returnToHost = controller.isActive
                close()
                if (returnToHost) onReturn?.invoke()
                onStatus(reason)
            }
        }
    }

    private val timeout = Runnable { if (!ready) fail("扩展屏输入连接超时") }
    private val dead = Shizuku.OnBinderDeadListener { fail("Shizuku 已断开，扩展屏输入停止") }
    private val connection = object : ServiceConnection {
        override fun onServiceDisconnected(component: ComponentName?) = fail("扩展屏输入服务已断开")
        override fun onServiceConnected(component: ComponentName?, binder: IBinder?) {
            if (closed) return
            val service = IDisplayInput.Stub.asInterface(binder) ?: return fail("扩展屏输入服务无效")
            worker.post {
                val ok = runCatching { !closed && authorized() && display.isValid && service.attach(id, name) }
                    .getOrDefault(false)
                if (!ok) return@post fail("无法验证扩展屏或系统不支持指定屏幕输入")
                runCatching { service.setHotkeyCallback(hotkeyStub) }
                main.post {
                    if (!closed) {
                        main.removeCallbacks(timeout)
                        remote = service
                        onStatus("扩展屏键鼠已就绪")
                    }
                }
            }
        }
    }

    /** The UI owns permission requests. Never prompt or change device settings here. */
    fun connect() {
        if (closed || bound) return
        if (Build.VERSION.SDK_INT < 29 || id <= 0 || !display.isValid || !name.startsWith("PadLink-")) {
            return fail("需要 Android 10 以上及有效的 PadLink 扩展屏")
        }
        if (!authorized()) return fail("请先启动 Shizuku 并授权 PadLink")
        runCatching {
            bound = true
            Shizuku.addBinderDeadListener(dead)
            main.postDelayed(timeout, 12_000)
            Shizuku.bindUserService(args, connection)
        }.onFailure { fail("无法绑定 Shizuku 扩展屏输入服务") }
    }

    private fun send(moveButtons: Int? = null, call: (IDisplayInput) -> Boolean) {
        val service = remote ?: return
        val action = Runnable {
            if (!closed && !runCatching { authorized() && call(service) }.getOrDefault(false)) {
                worker.removeCallbacksAndMessages(events)
                fail("扩展屏输入被拒绝，已停止控制")
            }
        }
        // Movement has already been accumulated into absolute coordinates. Only replace
        // adjacent unsent moves; never reorder them across buttons, scroll or keys.
        if (moveButtons != null && moveButtons == lastButtons) lastMove?.let { worker.removeCallbacks(it) }
        lastMove = if (moveButtons == null) null else action
        if (moveButtons != null) lastButtons = moveButtons
        worker.postAtTime(action, events, SystemClock.uptimeMillis())
    }

    /**
     * @param center land in the middle of the extended display instead of at the
     * matching edge. Edge crossings keep the momentum-continuing edge entry.
     */
    @Suppress("DEPRECATION")
    fun enter(left: Boolean, yRatio: Float, center: Boolean = false) {
        if (!ready || !yRatio.isFinite()) {
            onReturn?.invoke()
            return
        }
        if (controller.isActive) release()
        display.getRealSize(size)
        if (size.x < 2 || size.y < 2) {
            onReturn?.invoke()
            return fail("扩展屏尺寸无效")
        }
        val pointerSpeed = runCatching {
            Settings.System.getInt(context.contentResolver, "pointer_speed", 0)
        }.getOrDefault(0)
        val pixelPerCount = PadLinkProtocol.computeCursorPixelPerCount(displayDpi / 160f, pointerSpeed)
        val (nx, ny) = controller.enter(
            left = left,
            yRatio = yRatio,
            width = size.x,
            height = size.y,
            pixelPerCount = pixelPerCount,
            sensitivity = HostSessionService.pointerSensitivity,
            naturalScroll = HostSessionService.naturalScroll,
            nowMs = SystemClock.uptimeMillis(),
            center = center
        )
        send { it.enter() && it.pointer(nx, ny, 0, 0f, 0f, 0) }
        onCursor?.invoke(nx, ny)
    }

    private fun capturing(): Boolean {
        if (!controller.isActive) return false
        if (ready) return true
        fail("扩展屏已失效，已停止控制")
        return false
    }

    private fun resolveTouchpadScale(event: MotionEvent): Float {
        val devId = event.deviceId
        val src = event.source
        if (devId == cachedTouchpadDeviceId && src == cachedTouchpadSource) {
            return cachedTouchpadScale
        }
        val computed = PointerMotionProcessor.computeTouchpadScale(
            event.device?.getMotionRange(MotionEvent.AXIS_X, src)?.range
        )
        cachedTouchpadDeviceId = devId
        cachedTouchpadSource = src
        cachedTouchpadScale = computed
        return computed
    }

    fun pointer(event: MotionEvent): Boolean {
        if (!capturing() || event.pointerCount <= 0) return false
        val tool = event.getToolType(0)
        if (!InputDeviceFilter.isAllowedMouseEvent(event.source, tool)) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            controller.onCancel()
            release()
            onReturn?.invoke()
            return true
        }
        val buttons = event.buttonState and MOUSE_BUTTONS
        val nowMs = SystemClock.uptimeMillis()
        val update = if (InputDeviceFilter.isAbsoluteTouchpadEvent(event.source)) {
            handleTouchpadEvent(event, buttons, nowMs)
        } else {
            handleRelativeMouseEvent(event, buttons, nowMs)
        } ?: return true
        if (update.returned) {
            release()
            onReturn?.invoke()
            return true
        }
        if (update.cursorMoved) {
            onCursor?.invoke(update.nx, update.ny)
        }
        val isPureMove = update.hScroll == 0f && update.vScroll == 0f &&
            (event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_HOVER_MOVE)
        val nx = update.nx
        val ny = update.ny
        val outButtons = update.buttons
        val h = update.hScroll
        val v = update.vScroll
        val meta = event.metaState
        send(if (isPureMove) outButtons else null) { it.pointer(nx, ny, outButtons, h, v, meta) }
        return true
    }

    private fun handleRelativeMouseEvent(event: MotionEvent, buttons: Int, nowMs: Long): DeskPointerUpdate? {
        fun sum(axis: Int): Float {
            var value = event.getAxisValue(axis)
            for (i in 0 until event.historySize) value += event.getHistoricalAxisValue(axis, i)
            return value
        }
        return when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP -> {
                val relative = event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
                    event.isFromSource(InputDevice.SOURCE_TRACKBALL)
                val dx = sum(if (relative) MotionEvent.AXIS_X else MotionEvent.AXIS_RELATIVE_X)
                val dy = sum(if (relative) MotionEvent.AXIS_Y else MotionEvent.AXIS_RELATIVE_Y)
                val isCompanionButton =
                    event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS ||
                        event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE
                controller.onRelativeMove(
                    rawDx = dx,
                    rawDy = dy,
                    buttons = buttons,
                    nowMs = nowMs,
                    eventTimeMs = event.eventTime,
                    isCompanionButtonEvent = isCompanionButton
                )
            }
            MotionEvent.ACTION_SCROLL -> controller.onScroll(sum(MotionEvent.AXIS_VSCROLL), sum(MotionEvent.AXIS_HSCROLL), buttons)
            else -> null
        }
    }

    private fun handleTouchpadEvent(event: MotionEvent, buttons: Int, nowMs: Long): DeskPointerUpdate? {
        fun sum(axis: Int): Float {
            var value = event.getAxisValue(axis)
            for (i in 0 until event.historySize) value += event.getHistoricalAxisValue(axis, i)
            return value
        }
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                controller.onTouchpadSingleDown(event.getPointerId(0), event.getX(0), event.getY(0), buttons)
            MotionEvent.ACTION_MOVE -> {
                val scale = resolveTouchpadScale(event)
                when (event.pointerCount) {
                    1 -> controller.onTouchpadSingleMove(event.getPointerId(0), event.getX(0), event.getY(0), scale, buttons, nowMs)
                    2 -> {
                        val avgX = (event.getX(0) + event.getX(1)) * 0.5f
                        val avgY = (event.getY(0) + event.getY(1)) * 0.5f
                        controller.onTouchpadTwoFingerMove(avgX, avgY, scale * PointerMotionProcessor.TOUCHPAD_SCROLL_FACTOR, buttons)
                    }
                    else -> controller.onTouchpadPointerReset(buttons)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2) {
                    val remainIndex = if (event.actionIndex == 0) 1 else 0
                    controller.onTouchpadSingleDown(event.getPointerId(remainIndex), event.getX(remainIndex), event.getY(remainIndex), buttons)
                } else {
                    controller.onTouchpadPointerReset(buttons)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP -> controller.onTouchpadPointerReset(buttons)
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> controller.onButtonsOnly(buttons)
            MotionEvent.ACTION_SCROLL -> controller.onScroll(sum(MotionEvent.AXIS_VSCROLL), sum(MotionEvent.AXIS_HSCROLL), buttons)
            else -> null
        }
    }

    fun key(event: KeyEvent): Boolean {
        if (!capturing() || !textKey(event.keyCode)) return false
        val action = event.action
        val code = event.keyCode
        val repeat = event.repeatCount
        val meta = event.metaState
        if (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP) {
            send { it.key(action, code, repeat, meta) }
        }
        return true
    }

    fun moveTask(packageName: String, restore: Boolean): Boolean = ready && authorized() &&
        runCatching { remote?.moveTask(packageName, restore) == true }.getOrDefault(false)

    fun moveTopTask(restore: Boolean): String? = if (ready && authorized()) {
        runCatching { remote?.moveTopTask(restore)?.takeIf { it.isNotBlank() } }.getOrNull()
    } else {
        null
    }

    fun release() {
        controller.reset()
        lastMove = null
        worker.removeCallbacksAndMessages(events)
        val service = remote ?: return
        worker.post { runCatching { service.release() }.onFailure { fail("扩展屏输入服务已断开") } }
    }

    override fun close() {
        if (closed) return
        closed = true
        onHotkey = null
        main.removeCallbacks(timeout)
        val service = remote
        release()
        remote = null
        if (bound) {
            runCatching { Shizuku.removeBinderDeadListener(dead) }
            worker.post {
                if (service != null) {
                    runCatching { service.setHotkeyCallback(null) }
                }
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
        }
        thread.quitSafely()
    }
}

private const val MOUSE_BUTTONS = 7 // primary, secondary, tertiary; never synthesize global navigation
private fun textKey(code: Int) = when (code) {
    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_POUND,
    in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER,
    in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_SPACE,
    in KeyEvent.KEYCODE_ENTER..KeyEvent.KEYCODE_AT,
    in KeyEvent.KEYCODE_PAGE_UP..KeyEvent.KEYCODE_PAGE_DOWN,
    in KeyEvent.KEYCODE_ESCAPE..KeyEvent.KEYCODE_CAPS_LOCK,
    in KeyEvent.KEYCODE_MOVE_HOME..KeyEvent.KEYCODE_INSERT,
    in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN,
    KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_COPY, KeyEvent.KEYCODE_CUT, KeyEvent.KEYCODE_PASTE,
    KeyEvent.KEYCODE_BACK -> true
    else -> false
}

/** Shell-only Binder APIs. No default-display fallback, including for cancellation. */
@Keep
class DisplayInputService : IDisplayInput.Stub() {
    private fun systemService(name: String, type: String): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name)
        return Class.forName("$type\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    }
    private val displays by lazy { systemService("display", "android.hardware.display.IDisplayManager") }
    private val input by lazy { systemService("input", "android.hardware.input.IInputManager") }
    private val infoMethod by lazy { Class.forName("android.hardware.display.IDisplayManager").getMethod("getDisplayInfo", Integer.TYPE) }
    private val injectMethod by lazy { Class.forName("android.hardware.input.IInputManager").getMethod("injectInputEvent", InputEvent::class.java, Integer.TYPE) }
    private val setDisplay by lazy { InputEvent::class.java.getMethod("setDisplayId", Integer.TYPE) }
    private val getDisplay by lazy { InputEvent::class.java.getMethod("getDisplayId") }
    private val actionButton by lazy { MotionEvent::class.java.getMethod("setActionButton", Integer.TYPE) }
    private var uid = -1
    private var id = -1
    private var name = ""
    private var unique = ""
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var lastVerifiedAtMs = -1000L
    @Volatile private var active = false
    private var buttons = 0
    private var downTime = 0L
    private var px = 0f
    private var py = 0f
    private val keys = mutableMapOf<Int, Long>()
    @Volatile private var hotkeyCallback: IDisplayHotkeyCallback? = null
    private var hotkeyMonitor: EvdevHotkeyMonitor? = null
    private val clientDeathRecipient = IBinder.DeathRecipient {
        stopHotkeyMonitorLocked()
        release()
    }

    private fun Any.field(key: String) = javaClass.getField(key).get(this)
    private fun checkedDisplay(): Any {
        check(id > Display.DEFAULT_DISPLAY && uid == Binder.getCallingUid())
        val info = checkNotNull(infoMethod.invoke(displays, id))
        check(info.field("type") == 5 && info.field("ownerUid") == uid &&
            info.field("ownerPackageName") == BuildConfig.APPLICATION_ID && info.field("name") == name)
        val current = info.field("uniqueId") as String
        check(current.isNotBlank() && (unique.isEmpty() || unique == current))
        cachedWidth = info.field("logicalWidth") as Int
        cachedHeight = info.field("logicalHeight") as Int
        lastVerifiedAtMs = SystemClock.uptimeMillis()
        return info
    }

    private fun ensureVerifiedRecently() {
        check(id > Display.DEFAULT_DISPLAY && uid == Binder.getCallingUid())
        val now = SystemClock.uptimeMillis()
        if (cachedWidth < 2 || cachedHeight < 2 || now - lastVerifiedAtMs >= 200L) {
            checkedDisplay()
        }
    }

    @Synchronized override fun attach(displayId: Int, displayName: String?): Boolean = runCatching {
        val caller = Binder.getCallingUid()
        check(Build.VERSION.SDK_INT >= 29 && (uid < 0 || uid == caller) && !active)
        check(displayId > 0 && displayName != null && displayName.startsWith("PadLink-") && displayName.length > 8)
        uid = caller
        id = displayId
        name = displayName
        unique = ""
        unique = checkedDisplay().field("uniqueId") as String
        input; injectMethod; setDisplay; getDisplay; actionButton
        true
    }.getOrElse { id = -1; false }

    @Synchronized override fun enter(): Boolean = runCatching {
        checkedDisplay()
        check(!active)
        active = true
        true
    }.getOrDefault(false)

    private fun inject(event: InputEvent) {
        check(active && id > 0)
        ensureVerifiedRecently()
        setDisplay.invoke(event, id)
        check(getDisplay.invoke(event) == id)
        check(injectMethod.invoke(input, event, 0) == true)
    }

    private fun mouse(action: Int, meta: Int = 0, button: Int = 0, h: Float = 0f, v: Float = 0f) {
        val now = SystemClock.uptimeMillis()
        val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coords = MotionEvent.PointerCoords().apply {
            x = px; y = py; pressure = if (buttons == 0) 0f else 1f
            setAxisValue(MotionEvent.AXIS_HSCROLL, h)
            setAxisValue(MotionEvent.AXIS_VSCROLL, v)
        }
        val event = MotionEvent.obtain(if (downTime == 0L) now else downTime, now, action, 1,
            arrayOf(props), arrayOf(coords), meta, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try {
            if (button != 0) actionButton.invoke(event, button)
            inject(event)
        } finally { event.recycle() }
    }

    @Synchronized override fun pointer(x: Float, y: Float, state: Int, h: Float, v: Float, meta: Int): Boolean = runCatching {
        check(active && state in 0..MOUSE_BUTTONS && x in 0f..1f && y in 0f..1f && h.isFinite() && v.isFinite())
        ensureVerifiedRecently()
        px = x * (cachedWidth - 1)
        py = y * (cachedHeight - 1)
        val old = buttons
        if (old == 0 && state != 0) {
            downTime = SystemClock.uptimeMillis()
            buttons = state
            mouse(MotionEvent.ACTION_DOWN, meta)
        }
        buttons = state
        for (bit in intArrayOf(1, 2, 4)) {
            if ((old xor state) and bit != 0) {
                mouse(if (state and bit != 0) MotionEvent.ACTION_BUTTON_PRESS else MotionEvent.ACTION_BUTTON_RELEASE, meta, bit)
            }
        }
        if (old != 0 && state == 0) {
            mouse(MotionEvent.ACTION_UP, meta)
            downTime = 0L
        }
        if (h != 0f || v != 0f) mouse(MotionEvent.ACTION_SCROLL, meta, h = h, v = v)
        else if (old == state) mouse(if (state == 0) MotionEvent.ACTION_HOVER_MOVE else MotionEvent.ACTION_MOVE, meta)
        true
    }.getOrDefault(false)

    private fun keyboard(code: Int, down: Long, action: Int, repeat: Int, meta: Int, flags: Int = 0) {
        inject(KeyEvent(down, SystemClock.uptimeMillis(), action, code, repeat, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD))
    }

    @Synchronized override fun key(action: Int, code: Int, repeat: Int, meta: Int): Boolean = runCatching {
        check(active && textKey(code) && uid == Binder.getCallingUid())
        when (action) {
            KeyEvent.ACTION_DOWN -> keyboard(code, keys.getOrPut(code) { SystemClock.uptimeMillis() }, action, repeat, meta)
            KeyEvent.ACTION_UP -> keys[code]?.let { keyboard(code, it, action, 0, meta); keys.remove(code) }
            else -> return false
        }
        true
    }.getOrDefault(false)

    @Synchronized override fun release() {
        if (uid != Binder.getCallingUid()) return
        if (active && downTime != 0L) runCatching { mouse(MotionEvent.ACTION_CANCEL) }
        keys.forEach { (code, down) -> runCatching { keyboard(code, down, KeyEvent.ACTION_UP, 0, 0, KeyEvent.FLAG_CANCELED) } }
        keys.clear()
        buttons = 0
        downTime = 0L
        active = false
    }

    private fun stopHotkeyMonitorLocked() {
        runCatching { hotkeyMonitor?.close() }
        hotkeyMonitor = null
        val prev = hotkeyCallback
        hotkeyCallback = null
        if (prev != null) {
            runCatching { prev.asBinder().unlinkToDeath(clientDeathRecipient, 0) }
        }
    }

    @Synchronized override fun setHotkeyCallback(callback: IDisplayHotkeyCallback?): Boolean = runCatching {
        check(uid == Binder.getCallingUid() && id > Display.DEFAULT_DISPLAY)
        stopHotkeyMonitorLocked()
        if (callback == null) return@runCatching true
        hotkeyCallback = callback
        runCatching { callback.asBinder().linkToDeath(clientDeathRecipient, 0) }
        val monitor = EvdevHotkeyMonitor(
            isCaptureActive = { active },
            onHotkey = { action -> runCatching { hotkeyCallback?.onHotkey(action) } }
        )
        hotkeyMonitor = monitor
        monitor.start()
        true
    }.getOrDefault(false)

    private fun extractPackageFromComponent(component: Any?): String? {
        if (component == null) return null
        return runCatching {
            component.javaClass.getMethod("getPackageName").invoke(component) as? String
        }.getOrNull()
    }

    private fun readFieldOrNull(target: Any, fieldName: String): Any? = runCatching {
        target.javaClass.getField(fieldName).get(target)
    }.getOrNull()

    private fun snapshotRootTasks(atm: Any, api: Class<*>): List<RootTaskSnapshot> {
        val modern = Build.VERSION.SDK_INT >= 31
        val listMethodName = if (modern) "getAllRootTaskInfos" else "getAllStackInfos"
        val rawRoots = runCatching { api.getMethod(listMethodName).invoke(atm) as? List<*> }
            .getOrNull()
            ?: runCatching {
                val fallback = if (modern) "getAllStackInfos" else "getAllRootTaskInfos"
                api.getMethod(fallback).invoke(atm) as? List<*>
            }.getOrNull()
            ?: return emptyList()

        val result = ArrayList<RootTaskSnapshot>(rawRoots.size)
        for ((index, raw) in rawRoots.withIndex()) {
            val root = raw ?: continue
            val rootId = (readFieldOrNull(root, "taskId") as? Int)
                ?: (readFieldOrNull(root, "stackId") as? Int)
                ?: continue
            val displayId = (readFieldOrNull(root, "displayId") as? Int) ?: Display.INVALID_DISPLAY
            val visible = (readFieldOrNull(root, "visible") as? Boolean) ?: true
            val isFocused = (readFieldOrNull(root, "isFocused") as? Boolean) ?: false
            val config = readFieldOrNull(root, "configuration")
            val winConfig = config?.let { readFieldOrNull(it, "windowConfiguration") }
            val windowingMode = winConfig?.let {
                runCatching { it.javaClass.getMethod("getWindowingMode").invoke(it) as? Int }.getOrNull()
            } ?: DeskTaskSelector.WINDOWING_MODE_FULLSCREEN
            val activityType = winConfig?.let {
                runCatching { it.javaClass.getMethod("getActivityType").invoke(it) as? Int }.getOrNull()
            } ?: (readFieldOrNull(root, "topActivityType") as? Int) ?: DeskTaskSelector.ACTIVITY_TYPE_STANDARD
            val topPkg = extractPackageFromComponent(readFieldOrNull(root, "topActivity"))
            val basePkg = extractPackageFromComponent(readFieldOrNull(root, "baseActivity"))
            val childIds = (readFieldOrNull(root, "childTaskIds") as? IntArray)
                ?: (readFieldOrNull(root, "taskIds") as? IntArray)
                ?: IntArray(0)
            val childNames = (readFieldOrNull(root, "childTaskNames") as? Array<*>)
                ?: (readFieldOrNull(root, "taskNames") as? Array<*>)
            val childPkgs = childNames?.mapNotNull { entry ->
                val name = entry as? String ?: return@mapNotNull null
                name.substringBefore('/').takeIf { it.isNotBlank() }
            }.orEmpty()
            result.add(
                RootTaskSnapshot(
                    rootTaskId = rootId,
                    displayId = displayId,
                    visible = visible,
                    isFocused = isFocused,
                    windowingMode = windowingMode,
                    activityType = activityType,
                    topPackage = topPkg,
                    basePackage = basePkg,
                    childTaskIds = childIds,
                    childPackages = childPkgs,
                    zOrder = index
                )
            )
        }
        return result
    }

    private fun rootIsOnDisplay(roots: List<RootTaskSnapshot>, chosen: RootTaskSnapshot, target: Int): Boolean {
        return roots.any { r ->
            r.displayId == target && (
                r.rootTaskId == chosen.rootTaskId ||
                    chosen.childTaskIds.any { cid -> cid == r.rootTaskId || cid in r.childTaskIds }
                )
        }
    }

    private fun executeRootMove(
        atm: Any,
        api: Class<*>,
        chosen: RootTaskSnapshot,
        target: Int,
        normalizeFreeform: Boolean
    ): Boolean {
        checkedDisplay()
        val modern = Build.VERSION.SDK_INT >= 31
        val moveName = if (modern) "moveRootTaskToDisplay" else "moveStackToDisplay"
        val invoked = runCatching {
            val moveMethod = runCatching {
                api.getMethod(moveName, Integer.TYPE, Integer.TYPE)
            }.getOrElse {
                val altName = if (modern) "moveStackToDisplay" else "moveRootTaskToDisplay"
                api.getMethod(altName, Integer.TYPE, Integer.TYPE)
            }
            moveMethod.invoke(atm, chosen.rootTaskId, target)
            true
        }.getOrDefault(false)

        if (!invoked) {
            runCatching {
                val proc = Runtime.getRuntime().exec(
                    arrayOf(
                        "/system/bin/cmd",
                        "activity",
                        "display",
                        "move-stack",
                        chosen.rootTaskId.toString(),
                        target.toString()
                    )
                )
                proc.waitFor(1500L, TimeUnit.MILLISECONDS)
                proc.destroy()
            }
        }

        var postRoots = snapshotRootTasks(atm, api)
        var verified = rootIsOnDisplay(postRoots, chosen, target)
        if (!verified) {
            runCatching { Thread.sleep(35L) }
            postRoots = snapshotRootTasks(atm, api)
            verified = rootIsOnDisplay(postRoots, chosen, target)
        }
        if (!verified) return false

        val movedRoot = postRoots.firstOrNull { r ->
            r.displayId == target && (
                r.rootTaskId == chosen.rootTaskId ||
                    chosen.childTaskIds.any { cid -> cid == r.rootTaskId || cid in r.childTaskIds }
                )
        }
        val movedId = movedRoot?.rootTaskId ?: chosen.rootTaskId

        // Best-effort ColorOS freeform normalization on secondary display.
        if (normalizeFreeform && chosen.windowingMode == DeskTaskSelector.WINDOWING_MODE_FREEFORM &&
            movedRoot?.windowingMode == DeskTaskSelector.WINDOWING_MODE_FREEFORM
        ) {
            val switchedMode = runCatching {
                val setMode = api.getMethod(
                    "setTaskWindowingMode",
                    Integer.TYPE,
                    Integer.TYPE,
                    java.lang.Boolean.TYPE
                )
                setMode.invoke(atm, movedId, DeskTaskSelector.WINDOWING_MODE_FULLSCREEN, true)
                true
            }.getOrDefault(false)
            if (!switchedMode && cachedWidth >= 2 && cachedHeight >= 2) {
                runCatching {
                    val proc = Runtime.getRuntime().exec(
                        arrayOf(
                            "/system/bin/cmd",
                            "activity",
                            "task",
                            "resize",
                            movedId.toString(),
                            "0",
                            "0",
                            cachedWidth.toString(),
                            cachedHeight.toString()
                        )
                    )
                    proc.waitFor(1000L, TimeUnit.MILLISECONDS)
                    proc.destroy()
                }
            }
        }

        // Best-effort focus transfer to the moved task.
        val focused = runCatching {
            api.getMethod("setFocusedRootTask", Integer.TYPE).invoke(atm, movedId)
            true
        }.getOrDefault(false)
        if (!focused) {
            val focusTaskId = movedRoot?.childTaskIds?.lastOrNull() ?: movedId
            runCatching {
                api.getMethod("setFocusedTask", Integer.TYPE).invoke(atm, focusTaskId)
            }
        }
        return true
    }

    @Synchronized override fun moveTopTask(restore: Boolean): String? = runCatching {
        checkedDisplay()
        val api = Class.forName("android.app.IActivityTaskManager")
        val atm = systemService("activity_task", api.name)
        val source = if (restore) id else Display.DEFAULT_DISPLAY
        val target = if (restore) Display.DEFAULT_DISPLAY else id
        val roots = snapshotRootTasks(atm, api)
        val (chosen, pkg) = DeskTaskSelector.selectTopMovable(roots, source, BuildConfig.APPLICATION_ID)
            ?: return@runCatching null
        if (executeRootMove(atm, api, chosen, target, normalizeFreeform = !restore)) pkg else null
    }.getOrNull()

    /** Move an unambiguous single-app root (supports freeform & multi-activity tasks). Never launch as fallback. */
    @Synchronized override fun moveTask(packageName: String?, restore: Boolean): Boolean = runCatching {
        checkedDisplay()
        check(!packageName.isNullOrBlank() && packageName != BuildConfig.APPLICATION_ID)
        val api = Class.forName("android.app.IActivityTaskManager")
        val atm = systemService("activity_task", api.name)
        val source = if (restore) id else Display.DEFAULT_DISPLAY
        val target = if (restore) Display.DEFAULT_DISPLAY else id
        val roots = snapshotRootTasks(atm, api)
        val chosen = DeskTaskSelector.selectByPackage(roots, source, packageName) ?: return false
        executeRootMove(atm, api, chosen, target, normalizeFreeform = !restore)
    }.getOrDefault(false)

    @Synchronized override fun destroy() {
        stopHotkeyMonitorLocked()
        release()
        exitProcess(0)
    }
}
