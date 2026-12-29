package com.padlink.app.extend

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.padlink.app.protocol.InputDeviceFilter

/**
 * Pure transparent, zero-animation fallback capture Activity for extended desktop mode.
 * Contains no visible bars, lines, or popups.
 */
class DeskCaptureActivity : AppCompatActivity() {

    private companion object {
        const val CAPTURE_RETRY_MS = 25L
        const val CAPTURE_TIMEOUT_MS = 1800L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var capturePad: CaptureRootView? = null
    private var owner: DeskCapture? = null
    private var exiting = false
    private var everFocused = false
    private var everCaptured = false

    private val retryCapture = object : Runnable {
        override fun run() {
            val pad = capturePad ?: return
            if (!exiting && !everCaptured && hasWindowFocus()) {
                pad.requestFocus()
                pad.requestPointerCapture()
                handler.postDelayed(this, CAPTURE_RETRY_MS)
            }
        }
    }

    private val captureTimeout = Runnable {
        if (!exiting && !everCaptured) {
            finishCapture()
        }
    }

    private inner class CaptureRootView(context: Context) : FrameLayout(context) {
        override fun onCheckIsTextEditor(): Boolean = false

        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            if (owner?.handleKeyEvent(event) == true) return true
            return super.dispatchKeyEventPreIme(event)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        val current = DeskCapture.activeForActivity
        if (current == null || DeskService.current == null) {
            finishSilently()
            return
        }
        owner = current
        current.onActivityExitRequested = { finishSilently() }

        val pad = CaptureRootView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                    if (InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                        finishCapture()
                        return@setOnTouchListener true
                    }
                    view.requestFocus()
                    view.requestPointerCapture()
                }
                true
            }
            setOnCapturedPointerListener { _, event ->
                owner?.handlePointerEvent(event) == true
            }
        }
        capturePad = pad
        setContentView(pad)
        handler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        disableTransitions()

        val current = DeskCapture.activeForActivity
        if (current == null || DeskService.current == null) {
            finishSilently()
            return
        }

        handler.removeCallbacksAndMessages(null)
        exiting = false
        everFocused = false
        everCaptured = false
        owner = current
        current.onActivityExitRequested = { finishSilently() }

        handler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        val pad = capturePad
        if (hasWindowFocus() && pad != null) {
            everFocused = true
            if (pad.hasPointerCapture()) {
                everCaptured = true
                handler.removeCallbacks(captureTimeout)
                current.onActivityCaptured(true)
            } else {
                pad.requestFocus()
                pad.requestPointerCapture()
                handler.postDelayed(retryCapture, CAPTURE_RETRY_MS)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (exiting) return
        val pad = capturePad ?: return
        if (hasFocus) {
            everFocused = true
            pad.requestFocus()
            pad.requestPointerCapture()
            if (!everCaptured) {
                handler.removeCallbacks(retryCapture)
                handler.postDelayed(retryCapture, CAPTURE_RETRY_MS)
            }
        } else if (everCaptured || everFocused) {
            finishCapture()
        }
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        if (exiting) return
        if (hasCapture) {
            everCaptured = true
            handler.removeCallbacks(retryCapture)
            handler.removeCallbacks(captureTimeout)
        }
        owner?.onActivityCaptured(hasCapture)
        if (!hasCapture && everCaptured) {
            finishCapture()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (owner?.handleKeyEvent(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        if (!exiting) finishCapture()
    }

    private fun finishCapture() {
        if (exiting) return
        exiting = true
        handler.removeCallbacksAndMessages(null)
        runCatching {
            val pad = capturePad
            if (pad != null && pad.hasPointerCapture()) pad.releasePointerCapture()
        }
        val target = owner
        owner = null
        target?.onActivityPausedOrDestroyed()
        finishSilently()
    }

    private fun finishSilently() {
        exiting = true
        handler.removeCallbacksAndMessages(null)
        finishAndRemoveTask()
        disableTransitions()
    }

    @Suppress("DEPRECATION")
    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (!exiting) {
            exiting = true
            val target = owner
            owner = null
            target?.onActivityPausedOrDestroyed()
        }
        super.onDestroy()
    }
}
