package com.padlink.app.extend

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import com.padlink.app.protocol.HostEdgeGate
import com.padlink.app.protocol.PadLinkProtocol
import com.padlink.app.ui.EdgeTriggerOverlay
import java.io.Closeable

internal class DeskCapture(private val ctx: Context, private val input: DisplayInput, private val left: Boolean,
                          private val hideCursor: () -> Unit, private val status: (String) -> Unit) : Closeable {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val gate = HostEdgeGate()
    private var pad: View? = null
    private var closed = false
    private var y = .5f
    private val side = if (left) PadLinkProtocol.EDGE_LEFT else PadLinkProtocol.EDGE_RIGHT
    private val enter = Runnable { capture(y) }
    private val strip = EdgeTriggerOverlay(ctx) { inside, ratio ->
        if (!closed && pad == null) {
            if (!inside) handler.removeCallbacks(enter) else y = ratio
            if (gate.onEdgeHover(inside, SystemClock.uptimeMillis())) handler.postDelayed(enter, 8)
        }
    }
    fun show() {
        if (closed || pad != null) return
        input.onReturn = { exit() }
        if (!strip.show(side)) status("请开启悬浮窗以使用边缘跨屏")
    }
    fun capture(ratio: Float = .5f) {
        if (closed || pad != null) return
        handler.removeCallbacks(enter)
        gate.cancelDwell()
        if (!input.ready) { status("扩展输入未就绪，请检查主控 Shizuku 授权"); return }
        val view = object : View(ctx) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (pad !== this) return
                if (hasWindowFocus) requestPointerCapture() else exit()
            }
            override fun onPointerCaptureChange(hasCapture: Boolean) {
                super.onPointerCaptureChange(hasCapture)
                if (pad !== this) return
                if (hasCapture) input.enter(this@DeskCapture.left, ratio) else exit()
            }
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.isCtrlPressed && event.isAltPressed && event.keyCode == KeyEvent.KEYCODE_Q) {
                    exit(); return true
                }
                return pad === this && hasPointerCapture() && input.key(event)
            }
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE || event.actionMasked == MotionEvent.ACTION_DOWN) exit()
                return true
            }
        }
        view.isFocusableInTouchMode = true
        view.setOnCapturedPointerListener { _, e -> if (pad === view) input.pointer(e) else false }
        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val params = WindowManager.LayoutParams(6, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT)
        params.gravity = if (left) Gravity.LEFT else Gravity.RIGHT
        strip.suspend(false)
        pad = view
        runCatching {
            wm.addView(view, params)
            view.requestFocus()
            handler.postDelayed({ if (pad === view && !view.hasPointerCapture()) { exit(); status("系统未允许悬浮窗捕获鼠标") } }, 800)
        }.onFailure { exit(); status("无法捕获，请检查悬浮窗权限") }
    }
    private fun exit() {
        val v = pad ?: return
        pad = null
        input.release()
        hideCursor()
        runCatching { v.releasePointerCapture() }
        runCatching { wm.removeViewImmediate(v) }
        gate.onCaptureExited(SystemClock.uptimeMillis(), true)
        if (!closed) show()
    }
    override fun close() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        exit()
        strip.hide(false)
        input.onReturn = null
    }
}
