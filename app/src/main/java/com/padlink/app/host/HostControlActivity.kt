package com.padlink.app.host

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.padlink.app.protocol.InputDeviceFilter
import com.padlink.app.protocol.PadLinkProtocol

/**
 * Fallback 100% transparent, zero-animation pointer-capture Activity (zero screen sharing).
 * Used automatically when overlay permission is not granted or if a ROM declines pointer
 * capture on [HostCaptureOverlay]. Shares [HostInputForwarder] for identical HID behavior.
 */
class HostControlActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_HOST_NAME = "host_name"
        const val EXTRA_CROSSING_EDGE = "crossing_edge"
        private const val CAPTURE_RETRY_MS = 100L
        private const val CAPTURE_ACQUIRE_TIMEOUT_MS = 1800L
    }

    private lateinit var capturePad: CaptureRootView
    private lateinit var edgeGlow: View
    private lateinit var pillHint: TextView

    private var inputManager: InputManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var exiting = false
    private var everFocused = false
    private var everCaptured = false
    private var hostClipSynced = false
    private var currentTargetName = "另一台平板"
    private var currentCrossingEdge: Byte = PadLinkProtocol.EDGE_RIGHT

    private val inputForwarder by lazy {
        HostInputForwarder(
            context = this,
            isActive = { !exiting },
            onExitRequested = { exitToHost() },
            onFeedbackMessage = { msg -> flashPillMessage(msg) }
        )
    }

    private val captureRetryRunnable = Runnable {
        if (!exiting && !everCaptured && hasWindowFocus() && ::capturePad.isInitialized) {
            capturePad.requestFocus()
            capturePad.requestPointerCapture()
        }
    }

    private val captureTimeoutRunnable = Runnable {
        if (!exiting && !everCaptured) {
            exitToHost()
        }
    }

    private val pillHideRunnable = Runnable {
        if (!exiting && ::pillHint.isInitialized) {
            pillHint.animate()
                .alpha(0f)
                .setDuration(320L)
                .withEndAction {
                    if (!exiting && ::pillHint.isInitialized) {
                        pillHint.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private val edgeGlowDimRunnable = Runnable {
        if (!exiting && ::edgeGlow.isInitialized) {
            edgeGlow.animate().alpha(0.22f).setDuration(550L).start()
        }
    }

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            inputForwarder.invalidateDeviceCache()
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            inputForwarder.invalidateDeviceCache()
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            inputForwarder.invalidateDeviceCache()
            if (!exiting && HostSessionService.isConnected) {
                inputForwarder.sendReleaseAll()
            }
        }
    }

    private inner class CaptureRootView(context: Context) : FrameLayout(context) {
        override fun onCheckIsTextEditor(): Boolean = false

        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            if (inputForwarder.handleHardwareKeyEvent(event)) return true
            return super.dispatchKeyEventPreIme(event)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        if (!HostSessionService.isConnected) {
            finishSilently()
            return
        }

        refreshSessionConfig(intent)

        setContentView(buildTransparentOverlayUi(currentTargetName, currentCrossingEdge))
        setupPointerCapture()
        mainHandler.postDelayed(captureTimeoutRunnable, CAPTURE_ACQUIRE_TIMEOUT_MS)

        inputManager = getSystemService(Context.INPUT_SERVICE) as? InputManager
        inputManager?.registerInputDeviceListener(inputDeviceListener, mainHandler)

        HostSessionService.onRemoteReturnRequested = {
            exitToHost(fromRemoteReturn = true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        disableTransitions()

        if (!HostSessionService.isConnected) {
            finishSilently()
            return
        }

        mainHandler.removeCallbacksAndMessages(null)
        exiting = false
        everFocused = false
        everCaptured = false
        hostClipSynced = false
        inputForwarder.resetLocalState()

        refreshSessionConfig(intent)
        updateEdgeGlowForCurrentEdge()

        if (!HostSessionService.hasShownCaptureHint) {
            HostSessionService.hasShownCaptureHint = true
            flashPillMessage(
                "直控 $currentTargetName · 往回划 / 点屏 / Ctrl+Alt+Q 切回（双向剪贴板已开启）",
                durationMs = 2000L
            )
        }

        HostSessionService.onRemoteReturnRequested = {
            exitToHost(fromRemoteReturn = true)
        }

        mainHandler.postDelayed(captureTimeoutRunnable, CAPTURE_ACQUIRE_TIMEOUT_MS)
        if (hasWindowFocus() && ::capturePad.isInitialized) {
            everFocused = true
            if (capturePad.hasPointerCapture()) {
                everCaptured = true
                mainHandler.removeCallbacks(captureTimeoutRunnable)
            } else {
                capturePad.requestFocus()
                capturePad.requestPointerCapture()
                mainHandler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
            }
            if (!hostClipSynced) {
                hostClipSynced = true
                mainHandler.post {
                    if (!exiting) {
                        HostSessionService.sendLocalClipboard(this, force = false)
                        HostSessionService.flushPendingRemoteClipboard(this)
                    }
                }
            }
        }
    }

    private fun refreshSessionConfig(sourceIntent: Intent?) {
        currentTargetName = sourceIntent?.getStringExtra(EXTRA_HOST_NAME).orEmpty()
            .ifBlank { HostSessionService.targetDisplayName.ifBlank { "另一台平板" } }
        currentCrossingEdge = sourceIntent?.getByteExtra(EXTRA_CROSSING_EDGE, HostSessionService.crossingEdge)
            ?: HostSessionService.crossingEdge
        inputForwarder.syncPreferences()
    }

    private fun updateEdgeGlowForCurrentEdge() {
        if (!::edgeGlow.isInitialized) return
        val params = edgeGlow.layoutParams as? FrameLayout.LayoutParams
        val desiredGravity = if (currentCrossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
        if (params != null && params.gravity != desiredGravity) {
            params.gravity = desiredGravity
            edgeGlow.layoutParams = params
        }
        edgeGlow.animate().cancel()
        edgeGlow.alpha = 0.85f
        mainHandler.removeCallbacks(edgeGlowDimRunnable)
        mainHandler.postDelayed(edgeGlowDimRunnable, 650L)
    }

    private fun buildTransparentOverlayUi(targetName: String, crossingEdge: Byte): View {
        val density = resources.displayMetrics.density
        val root = CaptureRootView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        edgeGlow = View(this).apply {
            setBackgroundColor(Color.parseColor("#AA4D9EFF"))
            alpha = 0.85f
            layoutParams = FrameLayout.LayoutParams(
                maxOf(4, (2f * density).toInt()),
                FrameLayout.LayoutParams.MATCH_PARENT,
                if (crossingEdge == PadLinkProtocol.EDGE_LEFT) Gravity.LEFT else Gravity.RIGHT
            )
        }
        root.addView(edgeGlow)
        mainHandler.postDelayed(edgeGlowDimRunnable, 650L)

        val pillBg = GradientDrawable().apply {
            setColor(Color.parseColor("#B8141820"))
            cornerRadius = 18f * density
        }
        pillHint = TextView(this).apply {
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            background = pillBg
            val padH = (14f * density).toInt()
            val padV = (6f * density).toInt()
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = (14f * density).toInt()
            }
            visibility = View.GONE
        }
        root.addView(pillHint)

        if (!HostSessionService.hasShownCaptureHint) {
            HostSessionService.hasShownCaptureHint = true
            flashPillMessage("直控 $targetName · 往回划 / 点屏 / Ctrl+Alt+Q 切回（双向剪贴板已开启）", durationMs = 2000L)
        }

        capturePad = root
        return root
    }

    private fun flashPillMessage(msg: String, durationMs: Long = 1200L) {
        if (!::pillHint.isInitialized || exiting) return
        mainHandler.removeCallbacks(pillHideRunnable)
        pillHint.animate().cancel()
        pillHint.text = msg
        pillHint.alpha = 0.94f
        pillHint.visibility = View.VISIBLE
        mainHandler.postDelayed(pillHideRunnable, durationMs)
    }

    private fun setupPointerCapture() {
        capturePad.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
                if (InputDeviceFilter.isTouchscreenOrStylusExit(event.source, tool)) {
                    exitToHost()
                    return@setOnTouchListener true
                }
                capturePad.requestFocus()
                capturePad.requestPointerCapture()
            }
            true
        }

        capturePad.setOnCapturedPointerListener { _, event ->
            inputForwarder.handleCapturedPointer(event)
            true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (exiting) return
        if (hasFocus) {
            everFocused = true
            // Request pointer capture FIRST so clipboard IPC never stalls switching
            capturePad.requestFocus()
            capturePad.requestPointerCapture()
            if (!hostClipSynced) {
                hostClipSynced = true
                mainHandler.post {
                    if (!exiting) {
                        HostSessionService.sendLocalClipboard(this, force = false)
                        HostSessionService.flushPendingRemoteClipboard(this)
                    }
                }
            }
            if (!everCaptured) {
                mainHandler.removeCallbacks(captureRetryRunnable)
                mainHandler.postDelayed(captureRetryRunnable, CAPTURE_RETRY_MS)
            }
        } else if (everCaptured || everFocused) {
            exitToHost()
        }
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        if (hasCapture) {
            everCaptured = true
            mainHandler.removeCallbacks(captureRetryRunnable)
            mainHandler.removeCallbacks(captureTimeoutRunnable)
        } else if (!exiting && everCaptured) {
            exitToHost()
        }
    }

    override fun onPause() {
        super.onPause()
        if (!exiting) {
            exitToHost()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (inputForwarder.handleHardwareKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun exitToHost(fromRemoteReturn: Boolean = false) {
        if (exiting) return
        exiting = true
        mainHandler.removeCallbacksAndMessages(null)
        HostSessionService.onRemoteReturnRequested = null
        if (fromRemoteReturn) {
            inputForwarder.resetLocalState()
        } else {
            inputForwarder.sendReleaseAll()
        }
        runCatching {
            if (::capturePad.isInitialized && capturePad.hasPointerCapture()) {
                capturePad.releasePointerCapture()
            }
        }
        HostSessionService.instance?.onCaptureExited()
        finishSilently()
    }

    private fun finishSilently() {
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
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { inputManager?.unregisterInputDeviceListener(inputDeviceListener) }
        if (!exiting) {
            exiting = true
            HostSessionService.onRemoteReturnRequested = null
            inputForwarder.sendReleaseAll()
            HostSessionService.instance?.onCaptureExited()
        }
        super.onDestroy()
    }
}
