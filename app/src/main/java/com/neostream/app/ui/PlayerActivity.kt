package com.neostream.app.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import com.neostream.app.R
import com.neostream.app.data.NeoStreamSettingsStore
import com.neostream.app.engine.BackDecision
import com.neostream.app.engine.DirectAudioEngine
import com.neostream.app.engine.DoubleTapSeekAction
import com.neostream.app.engine.DoubleTapSeekDetector
import com.neostream.app.engine.ShmFramePipeline
import com.neostream.app.engine.SmartBackHandler
import com.neostream.app.engine.TouchInputRouter
import com.neostream.app.model.EngineState
import com.neostream.app.model.PlaybackTelemetry
import com.neostream.app.model.StreamingService
import com.neostream.app.model.UiScaleOption
import com.neostream.app.runtime.Sessions
import com.neostream.app.runtime.StallMonitor
import kotlinx.coroutines.ensureActive
import com.neostream.app.model.VideoZoomMode
import com.neostream.app.model.ViewportPreset
import com.neostream.app.runtime.MicroRuntimeManager
import com.neostream.app.runtime.RuntimePathResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Fullscreen NeoStream Player (Display 0 SurfaceView, Zero FLAG_SECURE, Zero TCP,
 * Zero URL Bar, Free-Draggable auto-fading Gear + Dark Automotive Quick Settings,
 * Context-Aware Double-Tap, Auto Native IME, Smart Orientation with live X11 viewport resize,
 * PAGE_READY splash crossfade and runtime watchdog auto-recovery).
 */
class PlayerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_SERVICE_ID = "extra_service_id"
        const val EXTRA_CONTENT_URL = "extra_content_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE = "extra_subtitle"
        const val EXTRA_INITIAL_POSITION_SEC = "extra_initial_position_sec"
        const val EXTRA_INITIAL_DURATION_SEC = "extra_initial_duration_sec"

        private const val GEAR_DIM_ALPHA = 0.32f
        private const val GEAR_DIM_DELAY_MS = 3_000L
        /** While a video plays the gear fades out completely after this delay (P3-3 auto-fade). */
        private const val GEAR_HIDE_DELAY_PLAYING_MS = 2_500L
        private const val CENTER_BTN_HIDE_DELAY_MS = 3_500L
        private const val SEEK_ACCUMULATE_WINDOW_MS = 700L
        private const val SEEK_FEEDBACK_HIDE_MS = 650L
        private const val PILL_DURATION_MS = 1_800L
        /** Hard cap after RUNNING if neither PAGE_READY nor its 8 s content.js fallback arrives. */
        private const val SPLASH_HARD_FALLBACK_MS = 15_000L
        private const val MAX_AUTO_RECOVERY_ATTEMPTS = 2
        /** A recovered runtime that stays up this long resets the auto-recovery budget. */
        private const val RECOVERY_STABLE_RESET_MS = 120_000L
        private const val LIFECYCLE_TAG = "NeoStreamLifecycle"
        private const val SPLASH_TAG = "NeoStreamSplash"
    }

    /** Xvfb canvas chosen once from the device profile (Phone = 1600, Automotive = 1600 ceiling). */
    private val meter = RuntimeMeter()
    private var meterText = "CPU … • PSS …"
    private var sampleJob: kotlinx.coroutines.Job? = null
    private var lastSample = 0L
    private var lastStatsLog = 0L
    private val pressure = PlaybackPressure()
    private fun captureTarget() = pressure.target(
        videoRate.limit(mode == "fast", framePipeline.hot), startup.active, framePipeline.hot)
    private val startup = StartupBuffer()
    private var waitingButton: TextView? = null
    private fun cancelStartup() {
        startup.cancel()
        waitingButton?.visibility = View.GONE
    }

    private fun skipStartup() {
        if (!startup.active || !startup.confirmed) return
        cancelStartup()
        resumeVideoIfPaused("startup-skip")
        syncCaptureLimit()
    }

    private fun handleStartup(t: PlaybackTelemetry, now: Long) {
        if (service != StreamingService.NETFLIX) return
        val allowed = options.getBoolean("netflix.prepare",true) && !offline && hasWindowFocus() &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
        when (startup.update(t, now, allowed)) {
            StartupBuffer.Action.PAUSE -> {
                if (!pauseVideoIfPlaying("startup")) cancelStartup()
            }
            StartupBuffer.Action.RESUME -> resumeVideoIfPaused("startup-ready")
            StartupBuffer.Action.NONE -> Unit
        }
        if (!startup.active || !startup.confirmed) {
            waitingButton?.visibility = View.GONE
            return
        }
        val button = waitingButton ?: TextView(this).apply {
            setBackgroundResource(R.drawable.bg_capsule)
            setTextColor(android.graphics.Color.WHITE)
            textSize = 18f
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad*2,pad,pad*2,pad)
            isFocusable = true
            setOnClickListener { skipStartup() }
            hudSafeContainer.addView(this, FrameLayout.LayoutParams(-2,-2,android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL).apply { topMargin = pad })
            waitingButton = this
        }
        val seconds = startup.remaining(now)
        button.text = if (seconds > 0) "เตรียมภาพ HD อีก $seconds วิ  •  ▶ เล่นเลย" else "กำลังรอข้อมูล  •  ▶ เล่นเลย"
        button.visibility = View.VISIBLE
    }

    private val videoRate = PlaybackRate()
    private var mode = "original"
    private var filterLevel = 1
    private var fullHdOutput = false

    private fun updateOutput(w: Int, h: Int) {
        val next = com.neostream.app.engine.Upscale.useFullHdBuffer(w,h,mode == "eco",filterLevel)
        if (next == fullHdOutput) return
        fullHdOutput = next
        if (next) surfaceView.holder.setFixedSize(1920,1080) else surfaceView.holder.setSizeFromLayout()
    }

    private fun chooseFilter() {
        val labels = arrayOf("ปิด • ขยายแบบเดิม", "อัตโนมัติ • ลดบล็อกและเพิ่มความคม", "คมขึ้น • เน้นขอบ")
        android.app.AlertDialog.Builder(this).setTitle("ความคมภาพ GPU • ${service.displayName}")
            .setSingleChoiceItems(labels, filterLevel) { dialog, i ->
                filterLevel = i
                options.edit().putInt("gpu.detail." + service.id, i).apply()
                updateOutput(surfaceView.width,surfaceView.height)
                framePipeline.setFilter(i)
                dialog.dismiss()
            }.setNegativeButton("ยกเลิก",null).show()
    }
    private var fullCanvas = 0
    private fun selectCanvas() {
        canvasSize = when (mode) {
            "original" -> fullCanvas
            "fhd" -> 1920
            else -> minOf(fullCanvas, 1280)
        }
    }

    private var canvasSize: Int = MicroRuntimeManager.DEFAULT_CANVAS_SIZE

    /** Automotive / EX5 profile (drives the A1 Min-720p viewport rule in [ViewportSizing]). */
    private var isAutomotiveProfile: Boolean = false

    /** Last ui_scale percent sent to the x11bridge (dedupe for the AUTO playback auto-zoom). */
    private val uiScaleSendGate = com.neostream.app.model.UiScaleSendGate()

    /** Video was paused by a transient focus loss (resume on AUDIOFOCUS_GAIN only in that case). */
    private var pausedByTransientFocusLoss: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var service: StreamingService
    private lateinit var launchUrl: String
    private lateinit var contentUrl: String
    private lateinit var contentTitle: String
    private lateinit var contentSubtitle: String
    private var initialPositionSec: Long = 0L
    private var initialDurationSec: Long = 0L

    private lateinit var settingsStore: NeoStreamSettingsStore
    private lateinit var resolver: RuntimePathResolver

    private lateinit var surfaceView: SurfaceView
    private lateinit var hudSafeContainer: FrameLayout
    private lateinit var hiddenKeyboardInput: ImeBridgeEditText
    private lateinit var btnCenterPlayPause: ImageView
    private lateinit var switchTouchLayout: MaterialSwitch
    private lateinit var splashOverlay: View
    private lateinit var ivSplashBrand: ImageView
    private lateinit var splashProgress: View
    private lateinit var splashActions: View
    private lateinit var tvSplashMessage: TextView
    private lateinit var tvStatsHudBadge: TextView
    private lateinit var tvPillToast: TextView
    private lateinit var seekLeftContainer: View
    private lateinit var seekLeftArc: View
    private lateinit var seekLeftRipple: View
    private lateinit var ivSeekLeftChevron: ImageView
    private lateinit var tvSeekLeftText: TextView
    private lateinit var seekRightContainer: View
    private lateinit var seekRightArc: View
    private lateinit var seekRightRipple: View
    private lateinit var ivSeekRightChevron: ImageView
    private lateinit var tvSeekRightText: TextView
    private lateinit var btnFloatingGear: View
    private lateinit var gearMenuPanel: View
    private lateinit var scaleSegments: Map<UiScaleOption, TextView>
    private lateinit var zoomSegments: Map<VideoZoomMode, TextView>

    private lateinit var framePipeline: ShmFramePipeline
    private lateinit var touchInputRouter: TouchInputRouter
    private lateinit var directAudioEngine: DirectAudioEngine
    private val doubleTapDetector = DoubleTapSeekDetector()
    private val smartBackHandler = SmartBackHandler()

    private var isProductionRuntime: Boolean = false
    private var splashDismissed: Boolean = false
    private var mediaSession: MediaSessionCompat? = null
    private var activeScale: UiScaleOption = UiScaleOption.AUTO
    private var activeViewport: ViewportPreset = ViewportPreset.AUTO
    private var activeZoomMode: VideoZoomMode = VideoZoomMode.FIT
    private var lastTelemetry: PlaybackTelemetry = PlaybackTelemetry()

    // ---- P1-4 splash gating ----
    @Volatile
    private var pageReadyReceived: Boolean = false
    @Volatile
    private var firstFrameReceived: Boolean = false
    private var instantAttach: Boolean = false
    private var splashShownAtMs: Long = 0L

    // ---- P1-10 watchdog / auto-recovery ----
    private var recoveryAttempts: Int = 0
    private var isRecovering: Boolean = false
    private var pendingRecovery: Boolean = false
    private var lastDeathReason: String = ""

    @Volatile
    private var isPlayerActive: Boolean = false

    @Volatile
    private var isPlayerInterceptActive: Boolean = false

    private var lastSeekAction: DoubleTapSeekAction? = null
    private var accumulatedSeekSeconds: Int = 0
    private var lastSeekTimestampMs: Long = 0L

    private var gearXRatio: Float = 0.94f
    private var gearYRatio: Float = 0.06f
    private var gearTouchSlopPx: Float = 24f
    private var gearDragStartRawX = 0f
    private var gearDragStartRawY = 0f
    private var gearStartTransX = 0f
    private var gearStartTransY = 0f
    private var isDraggingGear = false
    private var gearLongPressFired = false
    private var lastVideoPlaying = false
    private var lastResizedW = 0
    private var lastResizedH = 0
    private var mobileUiEnabled: Boolean = true
    private var centerPausedState: Boolean = false
    private var ignoreTelemetryPauseUntilMs: Long = 0L

    private val hideCenterPlayPauseRunnable = Runnable { hideCenterPlayPause(animated = true) }

    /** Browsing: dim to 32 %. Playing a video: fade out completely (gear comes back on any tap). */
    private val dimGearRunnable = Runnable {
        if (isFinishing || isDestroyed || gearMenuPanel.visibility == View.VISIBLE || isDraggingGear) return@Runnable
        btnFloatingGear.animate().cancel()
        if (isVideoPlaying()) {
            btnFloatingGear.animate().alpha(0f).setDuration(420L).withEndAction {
                if (isVideoPlaying() && gearMenuPanel.visibility != View.VISIBLE) {
                    btnFloatingGear.visibility = View.INVISIBLE
                }
            }.start()
        } else {
            btnFloatingGear.visibility = View.VISIBLE
            btnFloatingGear.animate().alpha(GEAR_DIM_ALPHA).setDuration(260L).start()
        }
    }

    private val gearLongPressRunnable = Runnable {
        if (!isDraggingGear) {
            gearLongPressFired = true
            btnFloatingGear.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            toggleStatsHud()
        }
    }

    private val splashHardFallbackRunnable = Runnable { dismissSplashSmoothly("hard-fallback") }
    private val resetRecoveryBudgetRunnable = Runnable {
        if (recoveryAttempts > 0) android.util.Log.i(LIFECYCLE_TAG, "runtime stable -> auto-recovery budget reset")
        recoveryAttempts = 0
    }
    private val hidePillRunnable = Runnable {
        tvPillToast.animate().alpha(0f).translationY(tvPillToast.height * 0.25f).setDuration(220L).withEndAction {
            tvPillToast.visibility = View.GONE
        }.start()
    }

    private val options by lazy { Sessions.options(this) }
    private val monitor = StallMonitor()
    private var sleepAt = 0L
    private var blockBackUntil = 0L
    private var scaleSequence = 0
    private var lastNetwork: android.net.Network? = null
    private var offline = false
    private var reconnectAt = 0L
    private var lostPosition = -1L
    private var wasPlaying = false
    private var lastRestart = -120000L
    private var startedAt = 0L
    private var lastSave = -5000L
    private var lastTelemetryAt = 0L

    private fun sendScale(percent: Int) {
        val seq = ++scaleSequence
        fun attempt(left: Int) {
            if (seq != scaleSequence || isFinishing || isDestroyed) return
            touchInputRouter.sendScale(percent) { ok ->
                if (!ok && seq == scaleSequence && !isDestroyed && !isFinishing) {
                    if (left > 0) mainHandler.postDelayed({ attempt(left - 1) }, 500L)
                    else uiScaleSendGate.reset()
                }
            }
        }
        attempt(3)
    }

    private fun protectTimeline() {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val w = surfaceView.width
        val h = surfaceView.height
        val edge = (32 * resources.displayMetrics.density).toInt().coerceAtMost(w)
        val top = (h * TouchInputRouter.TIMELINE_BOTTOM_ZONE_START).toInt()
        surfaceView.systemGestureExclusionRects = if (isPlayerActive && w > 0 && h > 0)
            listOf(android.graphics.Rect(0,top,edge,h),android.graphics.Rect(w-edge,top,w,h))
            else emptyList()
    }

    private fun healthTick() {
        val now = SystemClock.elapsedRealtime()
        if (sleepAt > 0 && now >= sleepAt) {
            sleepAt = 0
            exitToHub("sleep")
            return
        }
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            monitor.tick(now,false,0,0)
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val hot = (getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus ?: 0) >= 3
            if (hot != framePipeline.hot) {
                framePipeline.hot = hot
                syncCaptureLimit()
                showPill(if (hot) "เครื่องร้อน • ลดการแสดงผลเหลือ 20 fps" else "กลับสู่ ${framePipeline.targetFps} fps")
            }
        }
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val network = cm.activeNetwork
        val online = cm.getNetworkCapabilities(network)?.hasCapability(
            android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val t = lastTelemetry
        if (!online && !offline) {
            offline = true
            lostPosition = t.currentTimeSec
            wasPlaying = isVideoPlaying()
            showPill("รออินเทอร์เน็ต…")
        } else if (online && (offline || (lastNetwork != null && network != lastNetwork))) {
            if (!offline) {
                lostPosition = t.currentTimeSec
                wasPlaying = isVideoPlaying()
            }
            offline = false
            reconnectAt = now + 8000
            showPill("เชื่อมต่อแล้ว")
        }
        lastNetwork = network
        val ready = online && !isRecovering && splashOverlay.visibility != View.VISIBLE &&
            !touchInputRouter.timelineDragging && now - startedAt > 5000
        val stalled = monitor.tick(now, ready && isVideoPlaying(), t.currentTimeSec,
            now - maxOf(framePipeline.lastPresentedMs, startedAt))
        val reconnect = ready && reconnectAt > 0 && now >= reconnectAt
        if (reconnect) reconnectAt = 0L
        if (ready && now - lastRestart >= 120000 &&
            (stalled || (reconnect && lostPosition == t.currentTimeSec && (wasPlaying || !t.paused || t.durationSec == 0L)))) {
            lastRestart = now
            if (!isPlayerActive && now - lastTelemetryAt < 5000) {
                touchInputRouter.sendCommandJson("{\"cmd\":\"reload\"}")
            } else {
                startRecovery(if (stalled) "freeze" else "network")
            }
        }
    }

    private fun showTools() {
        val remaining = ((sleepAt - SystemClock.elapsedRealtime() + 59999) / 60000).coerceAtLeast(0)
        val prepare = if (options.getBoolean("netflix.prepare",true)) "เปิด" else "ปิด"
        val timer = if (remaining > 0) "หยุดใน $remaining นาที" else "ตั้งเวลาหยุดเล่น"
        android.app.AlertDialog.Builder(this).setTitle(service.displayName)
            .setItems(arrayOf(timer,"คำบรรยาย","ข้อมูลการเล่น","แสดงหรือซ่อนสถิติบนจอ","โหมดภาพ","ความคมภาพ GPU","เตรียมภาพ Netflix อัตโนมัติ • $prepare")) { _,i ->
                when (i) {
                    0 -> android.app.AlertDialog.Builder(this).setTitle("หยุดเล่นและกลับหน้าหลัก")
                        .setItems(arrayOf("ยกเลิกเวลา","15 นาที","30 นาที","60 นาที")) { _,j ->
                            val minutes = listOf(0,15,30,60)[j]
                            sleepAt = if (j == 0) 0 else SystemClock.elapsedRealtime() + minutes * 60000L
                            showPill(if (j == 0) "ปิดตัวจับเวลาแล้ว" else "หยุดใน $minutes นาที")
                        }.show()
                    1 -> subtitles()
                    2 -> diagnostics()
                    3 -> toggleStatsHud()
                    4 -> chooseRenderMode()
                    5 -> chooseFilter()
                    else -> {
                        val enabled = !options.getBoolean("netflix.prepare",true)
                        options.edit().putBoolean("netflix.prepare",enabled).apply()
                        showPill(if (enabled) "เปิดเตรียมภาพสำหรับเรื่องถัดไป" else "ปิดเตรียมภาพอัตโนมัติแล้ว")
                    }
                }
            }.show()
    }

    private fun chooseRenderMode() {
        val modes = listOf("eco", "original", "fast", "fhd")
        val labels = arrayOf("ประหยัด • Firefox 720p / GPU สูงสุด 1080p",
            "ขนาดเดิม • 30 fps", "ปรับตามวิดีโอ • ไม่เกิน 1280 px / สูงสุด 60 fps",
            "ทดลอง • Firefox 1080p อาจกระตุกบนรถ")
        var choice = mode
        android.app.AlertDialog.Builder(this).setTitle("โหมดภาพ • ${service.displayName}")
            .setSingleChoiceItems(labels, modes.indexOf(mode)) { _, i -> choice = modes[i] }
            .setNegativeButton("ยกเลิก", null)
            .setPositiveButton("ใช้และเปิดบริการใหม่") { _, _ ->
                if (choice != mode && !isRecovering) {
                    mode = choice
                    updateOutput(surfaceView.width,surfaceView.height)
                    options.edit().putString("render.mode." + service.id, mode).apply()
                    selectCanvas()
                    recoveryAttempts = 0
                    startRecovery("render mode")
                }
            }.show()
    }

    private fun subtitles() {
        val keys = listOf("size","color","background","offset")
        val labels = listOf("ขนาด","สี","พื้นหลัง","เลื่อนขึ้น")
        val values = listOf(listOf("ตามเว็บ","100%","130%","160%"),
            listOf("ตามเว็บ","ขาว","เหลือง","ฟ้า"), listOf("ตามเว็บ","ใส","ดำโปร่ง","ดำ"),
            listOf("ตามเว็บ","4%","8%"))
        val rows = keys.indices.map { labels[it] + "     " + values[it][options.getInt(keys[it],0)] }
        android.app.AlertDialog.Builder(this).setTitle("คำบรรยาย • เฉพาะเว็บที่รองรับ")
            .setItems(rows.toTypedArray()) { _,i ->
                android.app.AlertDialog.Builder(this).setTitle(labels[i])
                    .setItems(values[i].toTypedArray()) { _,j ->
                        options.edit().putInt(keys[i],j).apply()
                        subtitles()
                    }.show()
            }.setPositiveButton("เปิดบริการใหม่เพื่อใช้ค่า") { _,_ ->
                recoveryAttempts = 0
                startRecovery("subtitle")
            }.setNegativeButton("ใช้ครั้งถัดไป",null).show()
    }

    private val history = java.util.ArrayDeque<String>()

    private fun samplePerformance() {
        val now = SystemClock.elapsedRealtime()
        val visible = tvStatsHudBadge.visibility == View.VISIBLE
        if ((!visible && !isPlayerActive) || now - lastSample < (if (visible) 3000L else 10000L) ||
            sampleJob?.isActive == true || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        lastSample = now
        sampleJob = lifecycleScope.launch {
            meterText = kotlinx.coroutines.withContext(Dispatchers.IO) { meter.read() }
            val t = lastTelemetry
            val buffer = if (t.bufferedSec >= 0) "${t.bufferedSec}s" else "—"
            val line = "${now/1000}s • $meterText • ${framePipeline.lastMeasuredFps.toInt()} fps • buf $buffer • ${t.resolutionLabel}"
            if (history.size >= 60) history.removeFirst()
            history.addLast(line)
        }
    }

    private fun diagnostics() {
        val t = lastTelemetry
        val ram = android.app.ActivityManager.MemoryInfo()
        getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(ram)
        val info = listOf(
            "${service.displayName} • $mode • GPU $filterLevel",
            meterText,
            "GL บางส่วน ${framePipeline.partialUploads} • เต็ม ${framePipeline.fullUploads} • ข้าม ${framePipeline.skippedPublications}",
            "Engine   " + if (MicroRuntimeManager.isEngineRunning()) "Running" else "Stopped",
            "Video   " + t.resolutionLabel + "   " + framePipeline.lastMeasuredFps.toInt() + " fps",
            "Video estimate   ${videoRate.estimate} fps • Limit ${framePipeline.targetFps} fps",
            "Renderer   " + if (framePipeline.gpuActive) "OpenGL ES 3" else "Canvas",
            "GPU output   ${surfaceView.holder.surfaceFrame.width()}×${surfaceView.holder.surfaceFrame.height()}",
            "Surface input   ${framePipeline.lastShmWidth}×${framePipeline.lastShmHeight}",
            "Browser buffer   " + if (t.bufferedSec < 0) "—" else "${t.bufferedSec} s",
            "ลดงานแสดงผล   " + if (pressure.easing) "ชั่วคราว • คงจังหวะภาพ" else "ปกติ",
            "Dropped   " + t.droppedFrames + " / " + t.totalFrames,
            "Audio backlog   " + directAudioEngine.lastBacklogMs.toInt() + " ms",
            "RAM ว่าง   " + ram.availMem / 1048576 + " MB",
            "Network   " + if (offline) "Offline" else "Online",
            "Thermal limit   " + if (framePipeline.hot) "20 fps" else "ปกติ"
        )
        android.app.AlertDialog.Builder(this).setTitle("ข้อมูลการเล่น")
            .setMessage(info.joinToString("\n")).setNeutralButton("ประวัติ") { _,_ ->
                val rows = history.toList().asReversed().ifEmpty { listOf("รอข้อมูลระหว่างเล่น") }
                android.app.AlertDialog.Builder(this).setTitle("ย้อนหลัง • วินาทีตั้งแต่เปิดเครื่อง")
                    .setItems(rows.toTypedArray(),null).setPositiveButton("ปิด",null).show()
            }.setPositiveButton("ปิด",null).show()
    }

    private val statsRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                healthTick()
                samplePerformance()
                refreshStatsHud()
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Default browsing policy: respect Android system Auto-Rotate switch
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER

        // Screen-Keep-On ONLY; strictly NO FLAG_SECURE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)

        settingsStore = NeoStreamSettingsStore.create(this)
        resolver = MicroRuntimeManager.prepareRuntimeWorkspace(this)
        isProductionRuntime = MicroRuntimeManager.isProductionArchiveBundled(this) ||
            (resolver.firefoxBinaryFile.isFile && resolver.xvfbBinaryFile.isFile)
        // Returning within the idle window -> keep the runtime alive for instant attach.
        MicroRuntimeManager.cancelIdleShutdown()
        canvasSize = DisplaySafeAreaHelper.resolveCanvasSize(
            this, settingsStore.forceEx5SafeArea, resolver.detectedUserId
        )
        isAutomotiveProfile = DisplaySafeAreaHelper.isAutomotiveProfile(
            this, settingsStore.forceEx5SafeArea, resolver.detectedUserId
        )

        fullCanvas = canvasSize
        service = StreamingService.fromId(intent.getStringExtra(EXTRA_SERVICE_ID))
        mode = options.getString("render.mode." + service.id, options.getString("render.mode", null))
            ?: if (isAutomotiveProfile) "eco" else "original"
        selectCanvas()
        launchUrl = intent.getStringExtra(EXTRA_CONTENT_URL)?.takeIf { it.isNotBlank() } ?: service.homeUrl
        contentUrl = launchUrl
        contentTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: service.displayName
        contentSubtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        initialPositionSec = intent.getLongExtra(EXTRA_INITIAL_POSITION_SEC, 0L)
        initialDurationSec = intent.getLongExtra(EXTRA_INITIAL_DURATION_SEC, 0L)

        Sessions.resume = Sessions.saved(this, service)?.takeIf { initialPositionSec > 0 && it.optString("url") == launchUrl }
        activeScale = UiScaleOption.fromId(options.getString("scale." + service.id,settingsStore.defaultUiScale.id))
        activeViewport = settingsStore.defaultViewport
        gearXRatio = settingsStore.gearXRatio
        gearYRatio = settingsStore.gearYRatio
        mobileUiEnabled = options.getBoolean("mobile." + service.id,settingsStore.mobileUiEnabled)
        gearTouchSlopPx = ViewConfiguration.get(this).scaledTouchSlop.toFloat().coerceAtLeast(16f)

        bindViews()
        configureImmersiveAndSafeArea()
        configureBrandSplash()
        setupNativeImeBridge()
        setupMediaSessionAndAudio()
        setupPipelineAndTouch()
        filterLevel = options.getInt("gpu.detail." + service.id, options.getInt("gpu.detail",1)).coerceIn(0,2)
        framePipeline.setFilter(filterLevel)
        surfaceView.addOnLayoutChangeListener { v,_,_,_,_,_,_,_,_ -> updateOutput(v.width,v.height) }
        setupZeroTcpUiStateCallbacks()
        setupFloatingGearControls()
        setupSplashActions()
        setupSmartBack()

        launchMicroRuntimeAsync(contentUrl)
        mainHandler.postDelayed(statsRefreshRunnable, 1000L)
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.playerSurfaceView)
        hudSafeContainer = findViewById(R.id.playerHudSafeContainer)
        hiddenKeyboardInput = findViewById(R.id.hiddenKeyboardInput)
        btnCenterPlayPause = findViewById(R.id.btnCenterPlayPause)
        switchTouchLayout = findViewById(R.id.switchTouchLayout)
        splashOverlay = findViewById(R.id.playerSplashOverlay)
        ivSplashBrand = findViewById(R.id.ivSplashBrand)
        splashProgress = findViewById(R.id.splashProgress)
        splashActions = findViewById(R.id.splashActions)
        tvSplashMessage = findViewById(R.id.tvSplashMessage)
        tvStatsHudBadge = findViewById(R.id.tvStatsHudBadge)
        tvPillToast = findViewById(R.id.tvPillToast)
        seekLeftContainer = findViewById(R.id.seekLeftContainer)
        seekLeftArc = findViewById(R.id.seekLeftArc)
        seekLeftRipple = findViewById(R.id.seekLeftRipple)
        ivSeekLeftChevron = findViewById(R.id.ivSeekLeftChevron)
        tvSeekLeftText = findViewById(R.id.tvSeekLeftText)
        seekRightContainer = findViewById(R.id.seekRightContainer)
        seekRightArc = findViewById(R.id.seekRightArc)
        seekRightRipple = findViewById(R.id.seekRightRipple)
        ivSeekRightChevron = findViewById(R.id.ivSeekRightChevron)
        tvSeekRightText = findViewById(R.id.tvSeekRightText)
        btnFloatingGear = findViewById(R.id.btnFloatingGear)
        gearMenuPanel = findViewById(R.id.gearMenuPanel)
        scaleSegments = mapOf(
            UiScaleOption.AUTO to findViewById(R.id.btnScaleAuto),
            UiScaleOption.SCALE_100 to findViewById(R.id.btnScale100),
            UiScaleOption.SCALE_125 to findViewById(R.id.btnScale125),
            UiScaleOption.SCALE_150 to findViewById(R.id.btnScale150)
        )
        zoomSegments = mapOf(
            VideoZoomMode.FIT to findViewById(R.id.btnZoomFit),
            VideoZoomMode.FILL to findViewById(R.id.btnZoomFill),
            VideoZoomMode.CINEMA to findViewById(R.id.btnZoomCinema)
        )
    }

    private fun applyDisplayCutoutMode(safeMode: SafeAreaMode) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val desired = if (safeMode == SafeAreaMode.PHONE_LANDSCAPE) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        }
        val lp = window.attributes
        if (lp.layoutInDisplayCutoutMode != desired) {
            lp.layoutInDisplayCutoutMode = desired
            window.attributes = lp
        }
    }

    private fun configureImmersiveAndSafeArea() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        val safeMode = DisplaySafeAreaHelper.detectMode(
            this, settingsStore.forceEx5SafeArea, resolver.detectedUserId
        )
        applyDisplayCutoutMode(safeMode)
        if (safeMode == SafeAreaMode.AUTO_LANDSCAPE) {
            // Automotive: never force-hide the car's status / climate bars.
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        // PHONE_LANDSCAPE: SurfaceView goes full-bleed (0,0,0,0) while hudSafeContainer keeps
        // safe-area padding so the gear / Quick Settings / Stats HUD stay clear of cutouts.
        // AUTO_LANDSCAPE (Geely EX5) & PHONE_PORTRAIT: safe-area padding stays on playerSafeContainer
        // wrapping both SurfaceView and HUD (100% unchanged).
        DisplaySafeAreaHelper.applyToActivity(
            activity = this,
            rootView = findViewById(R.id.playerSafeContainer),
            forceEx5Profile = settingsStore.forceEx5SafeArea,
            detectedUserId = resolver.detectedUserId,
            overrideOrientation = false,
            hudView = hudSafeContainer,
            onApplied = { mode, _ ->
                applyDisplayCutoutMode(mode)
                if (mode == SafeAreaMode.PHONE_PORTRAIT && activeZoomMode != VideoZoomMode.FIT) {
                    applyZoomMode(VideoZoomMode.FIT, showToast = false)
                }
                hudSafeContainer.post {
                    if (!isFinishing && !isDestroyed) {
                        applyGearPositionFromRatio()
                        if (surfaceView.width > 0 && surfaceView.height > 0) {
                            framePipeline.updateViewSize(surfaceView.width, surfaceView.height)
                            applyLiveViewportResize(surfaceView.width, surfaceView.height)
                        }
                    }
                }
            }
        )
    }

    // ---------------------------------------------------------------------------------------
    // P1-4 Splash: stays up until the first real frame AND PAGE_READY (or its timeouts), then
    // crossfades. Also hosts the P1-10 recovery / failure state.
    // ---------------------------------------------------------------------------------------

    private fun configureBrandSplash() {
        splashOverlay.setBackgroundColor(Color.parseColor(service.darkSurfaceColorHex))
        ivSplashBrand.setImageResource(service.cardDrawableRes)
        showSplashState(getString(R.string.player_opening_service, service.displayName), failed = false)
    }

    private fun showSplashState(message: String, failed: Boolean) {
        mainHandler.removeCallbacks(splashHardFallbackRunnable)
        splashOverlay.animate().cancel()
        ivSplashBrand.animate().cancel()
        splashOverlay.visibility = View.VISIBLE
        splashOverlay.alpha = 1f
        ivSplashBrand.scaleX = 1f
        ivSplashBrand.scaleY = 1f
        tvSplashMessage.text = message
        splashProgress.visibility = if (failed) View.GONE else View.VISIBLE
        splashActions.visibility = if (failed) View.VISIBLE else View.GONE
        splashDismissed = false
        splashShownAtMs = SystemClock.uptimeMillis()
        if (failed) splashActions.findViewById<View>(R.id.btnSplashRetry).requestFocus()
    }

    private fun maybeDismissSplash(trigger: String) {
        if (splashDismissed || isFinishing || isDestroyed) return
        if (splashActions.visibility == View.VISIBLE) return
        val ready = firstFrameReceived && (pageReadyReceived || instantAttach)
        android.util.Log.i(
            SPLASH_TAG,
            "trigger=$trigger firstFrame=$firstFrameReceived pageReady=$pageReadyReceived instantAttach=$instantAttach -> ${if (ready) "crossfade" else "wait"}"
        )
        if (ready) {
            mainHandler.postDelayed({ dismissSplashSmoothly(trigger) }, 120L)
        }
    }

    private fun dismissSplashSmoothly(reason: String) {
        if (splashDismissed || isFinishing || isDestroyed) return
        if (splashActions.visibility == View.VISIBLE) return
        splashDismissed = true
        mainHandler.removeCallbacks(splashHardFallbackRunnable)
        android.util.Log.i(SPLASH_TAG, "dismiss reason=$reason after ${SystemClock.uptimeMillis() - splashShownAtMs}ms")
        ivSplashBrand.animate().scaleX(1.06f).scaleY(1.06f).setDuration(460L)
            .setInterpolator(DecelerateInterpolator()).start()
        splashOverlay.animate().alpha(0f).setDuration(460L).setInterpolator(DecelerateInterpolator())
            .withEndAction { splashOverlay.visibility = View.GONE }.start()
        if (isRecovering) {
            isRecovering = false
            showPill(getString(R.string.player_recovered))
            mainHandler.removeCallbacks(resetRecoveryBudgetRunnable)
            mainHandler.postDelayed(resetRecoveryBudgetRunnable, RECOVERY_STABLE_RESET_MS)
        }
        scheduleGearDim()
    }

    private fun setupSplashActions() {
        findViewById<View>(R.id.btnSplashRetry).setOnClickListener {
            recoveryAttempts = 0
            startRecovery("manual-retry")
        }
        findViewById<View>(R.id.btnSplashHome).setOnClickListener { exitToHub("splash-home") }
    }

    // ---------------------------------------------------------------------------------------
    // P1-10 Watchdog auto-recovery (max 2 automatic restarts, then Retry / Home buttons)
    // ---------------------------------------------------------------------------------------

    private fun onRuntimeProcessDied(name: String, exitCode: Int?) {
        if (isFinishing || isDestroyed) return
        lastDeathReason = "$name exit=$exitCode"
        mainHandler.removeCallbacks(resetRecoveryBudgetRunnable)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // In the background (360° camera / map): recover when the user comes back.
            pendingRecovery = true
            android.util.Log.w(LIFECYCLE_TAG, "watchdog: $lastDeathReason while stopped -> recovery deferred to onStart")
            return
        }
        startRecovery("watchdog:$lastDeathReason")
    }

    private fun startRecovery(reason: String) {
        if (isFinishing || isDestroyed) return
        pendingRecovery = false
        if (recoveryAttempts >= MAX_AUTO_RECOVERY_ATTEMPTS) {
            showRecoveryFailed(reason)
            return
        }
        recoveryAttempts++
        isRecovering = true
        android.util.Log.w(LIFECYCLE_TAG, "auto-recovery attempt $recoveryAttempts/$MAX_AUTO_RECOVERY_ATTEMPTS ($reason)")
        collapseGearMenu()
        hideCenterPlayPause(animated = false)
        hideSeekFeedback(animated = false)
        showSplashState(getString(R.string.player_recovering), failed = false)
        pageReadyReceived = false
        firstFrameReceived = false
        // A recovery is always a cold start: a stale frame from the dying engine must not be able
        // to dismiss the overlay through the instant-attach shortcut; wait for the new PAGE_READY.
        instantAttach = false
        videoRate.reset()
        framePipeline.resetForRuntimeRestart()
        touchInputRouter.resetConnection()
        applyPlayerActiveState(false)
        Sessions.record(this,service,lastTelemetry)
        Sessions.resume = Sessions.saved(this,service)?.takeIf { it.optString("url") == contentUrl && lastTelemetry.playerActive == true }
        launchUrl = Sessions.resume?.optString("url")
            ?: contentUrl.takeIf { Sessions.allowed(service,it) && lastTelemetry.playerActive == true }
            ?: launchUrl
        launchMicroRuntimeAsync(launchUrl, restart = true)
    }

    private fun showRecoveryFailed(reason: String) {
        isRecovering = false
        android.util.Log.w(LIFECYCLE_TAG, "auto-recovery exhausted ($reason) -> showing Retry / Home")
        showSplashState(getString(R.string.player_recover_failed), failed = true)
        // Leave no half-dead runtime behind (e.g. Xvfb alive after Firefox crashed).
        Thread({ MicroRuntimeManager.stopEngine() }, "NeoStream-RecoveryCleanup").start()
    }

    // ---------------------------------------------------------------------------------------

    private fun setupNativeImeBridge() {
        // Composing-Text Diffing lives in ImeBridgeEditText's InputConnection (no TextWatcher:
        // the proxy never stores text, so nothing can be re-sent to X11 twice).
        hiddenKeyboardInput.sink = object : ImeBridgeEditText.Sink {
            override fun onEdit(backspaces: Int, text: String) {
                touchInputRouter.sendEdit(backspaces, text)
            }

            override fun onSpecialKey(name: String) {
                if (name == "EditorAction") {
                    touchInputRouter.sendKey("Enter")
                    hideNativeKeyboard()
                } else {
                    touchInputRouter.sendKey(name)
                }
            }
        }

        hiddenKeyboardInput.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        touchInputRouter.sendKey("Backspace")
                        return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_ENTER -> {
                        touchInputRouter.sendKey("Enter")
                        return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_ESCAPE -> {
                        touchInputRouter.sendKey("Escape")
                        return@setOnKeyListener true
                    }
                }
            }
            false
        }

        hiddenKeyboardInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEND
            ) {
                touchInputRouter.sendKey("Enter")
                hideNativeKeyboard()
                true
            } else {
                false
            }
        }
    }

    private fun setupMediaSessionAndAudio() {
        directAudioEngine = DirectAudioEngine(
            context = this,
            pcmPath = resolver.shmAudioFile,
            onAudioFocusLost = { transient ->
                mainHandler.post {
                    cancelStartup()
                    val paused = pauseVideoIfPlaying(if (transient) "focus-loss-transient" else "focus-loss")
                    pausedByTransientFocusLoss = transient && paused
                }
            },
            onAudioFocusGained = {
                mainHandler.post {
                    // Auto-resume only after a transient loss we paused for, and only while visible.
                    if (pausedByTransientFocusLoss && !isFinishing && !isDestroyed &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        resumeVideoIfPaused("focus-gain")
                    }
                    pausedByTransientFocusLoss = false
                }
            }
        )
        directAudioEngine.requestAudioFocus("onCreate")
        directAudioEngine.startPcmPump()

        mediaSession = MediaSessionCompat(this, "NeoStreamPlayerSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    cancelStartup()
                    directAudioEngine.requestAudioFocus("mediaSession.onPlay")
                    resumeVideoIfPaused("mediaSession.onPlay")
                    updateMediaSessionState()
                }

                override fun onPause() {
                    cancelStartup()
                    pauseVideoIfPlaying("mediaSession.onPause")
                    updateMediaSessionState()
                }

                override fun onFastForward() = performSeek(DoubleTapSeekAction.FORWARD_10S)
                override fun onSkipToNext() = performSeek(DoubleTapSeekAction.FORWARD_10S)
                override fun onRewind() = performSeek(DoubleTapSeekAction.REWIND_10S)
                override fun onSkipToPrevious() = performSeek(DoubleTapSeekAction.REWIND_10S)
            })
            isActive = true
        }
    }

    private fun setupPipelineAndTouch() {
        framePipeline = ShmFramePipeline(
            bridgeSocketFile = resolver.inputSocketFile, // RAM memfd framebuffer arrives over this socket
            service = service,
            title = contentTitle,
            subtitle = contentSubtitle,
            contentUrl = contentUrl,
            initialPositionSec = initialPositionSec,
            initialDurationSec = if (initialDurationSec > 0L) initialDurationSec else 3600L,
            productionMode = isProductionRuntime,
            onTelemetryUpdate = { telemetry ->
                lastTelemetry = telemetry
                mainHandler.post { onTelemetryReceived(telemetry) }
            },
            onTextInputRequested = {
                mainHandler.post { openNativeKeyboard() }
            },
            onFirstRealFrame = {
                mainHandler.post {
                    firstFrameReceived = true
                    maybeDismissSplash("first-frame")
                }
            }
        )

        touchInputRouter = TouchInputRouter(
            context = this,
            socketFile = resolver.inputSocketFile,
            onPreviewPointer = { action, x, y ->
                framePipeline.handlePreviewPointerEvent(action, x, y)
            },
            onCleanTapUp = { _, _, _ ->
                // Taps outside the main video area (top back zone / non-player pages) are real X11
                // clicks and never form a -10s/+10s double-tap.
                doubleTapDetector.reset()
            },
            onDragDetected = {
                doubleTapDetector.onDragDetected()
            },
            onPlayerVideoTap = { x, y, width -> handlePlayerVideoTap(x, y, width) },
            normalizedViewportProvider = { framePipeline.activeNormalizedViewport }
        )

        btnCenterPlayPause.setOnClickListener { onCenterPlayPauseClicked() }

        surfaceView.holder.addCallback(this)

        surfaceView.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> protectTimeline() }
        surfaceView.setOnTouchListener { view, event ->
            if (touchInputRouter.timelineDragging && event.actionMasked == MotionEvent.ACTION_CANCEL)
                blockBackUntil = SystemClock.uptimeMillis() + 450L
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                framePipeline.onTouchDown()
                if (gearMenuPanel.visibility == View.VISIBLE) collapseGearMenu()
                wakeGear()
            }
            touchInputRouter.dispatchMotionEvent(event, view.width, view.height)
            true
        }
    }

    private fun setupZeroTcpUiStateCallbacks() {
        MicroRuntimeManager.onImeStateChanged = { visible ->
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    if (visible) openNativeKeyboard() else hideNativeKeyboard()
                }
            }
        }

        MicroRuntimeManager.onPlayerActiveChanged = { active ->
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    applyPlayerActiveState(active)
                }
            }
        }

        MicroRuntimeManager.onPlayerInterceptChanged = { intercept ->
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    applyPlayerInterceptState(intercept)
                }
            }
        }

        MicroRuntimeManager.onMobileUiChanged = { on ->
            mainHandler.post {
                if (!isFinishing && !isDestroyed && mobileUiEnabled != on) {
                    mobileUiEnabled = on
                    options.edit().putBoolean("mobile." + service.id,on).apply()
                    refreshMobileUiButton()
                }
            }
        }

        MicroRuntimeManager.onPageReady = { detail ->
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    pageReadyReceived = true
                    maybeDismissSplash("page-ready($detail)")
                }
            }
        }

        MicroRuntimeManager.onRuntimeProcessDied = { name, exitCode ->
            mainHandler.post { onRuntimeProcessDied(name, exitCode) }
        }

        MicroRuntimeManager.onTelemetryReceived = { telemetry ->
            val merged = telemetry.copy(
                fps = if (framePipeline.lastMeasuredFps > 0f) framePipeline.lastMeasuredFps else telemetry.fps,
                shmLatencyMs = framePipeline.lastMeasuredShmLatencyMs
            )
            lastTelemetry = merged
            framePipeline.syncFromRealTelemetry(merged)
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    lastTelemetryAt = SystemClock.elapsedRealtime()
                    handleStartup(merged,lastTelemetryAt)
                    pressure.sample(lastTelemetryAt, merged,
                        mode == "eco" && !startup.active, if (service == StreamingService.PRIME_VIDEO) 360 else 720)
                    framePipeline.reduceEffects = startup.active || pressure.easing
                    videoRate.sample(lastTelemetryAt, merged.totalFrames, !merged.paused && merged.videoWidth > 0)
                    if (com.neostream.app.BuildConfig.DEBUG && lastTelemetryAt - lastStatsLog >= 1000L) {
                        lastStatsLog = lastTelemetryAt
                        android.util.Log.i("LumaStats", "pos=${merged.currentTimeSec} duration=${merged.durationSec} hold=${startup.active} ease=${pressure.easing} rx=${android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())} video=${merged.resolutionLabel} estimate=${videoRate.estimate} limit=${framePipeline.targetFps} gpu=${framePipeline.gpuActive} buffer=${merged.bufferedSec} ready=${merged.readyState} paused=${merged.paused} dropped=${merged.droppedFrames}/${merged.totalFrames}")
                    }
                    val target = captureTarget()
                    if (target != framePipeline.targetFps) syncCaptureLimit()
                    merged.playerActive?.let { applyPlayerActiveState(it) }
                    syncAutoScaleForPlayerState()
                    if (lastTelemetryAt - lastSave >= 5000L || merged.currentTimeSec >= merged.durationSec * 0.9 && merged.durationSec > 0) {
                        Sessions.record(this,service,merged)
                        lastSave = lastTelemetryAt
                    }
                    onTelemetryReceived(merged)
                }
            }
        }
    }

    private fun applyPlayerActiveState(active: Boolean) {
        if (isPlayerActive == active) return
        isPlayerActive = active
        touchInputRouter.isPlayerActive = active
        if (!active) {
            isPlayerInterceptActive = false
            touchInputRouter.isPlayerInterceptActive = false
            doubleTapDetector.reset()
            hideSeekFeedback(animated = false)
            hideCenterPlayPause(animated = false)
            if (activeZoomMode != VideoZoomMode.FIT) {
                applyZoomMode(VideoZoomMode.FIT, showToast = false)
            }
        } else {
            isPlayerInterceptActive = true
            touchInputRouter.isPlayerInterceptActive = true
        }
        protectTimeline()
        if (active) applyZoomMode(VideoZoomMode.fromId(options.getString("zoom." + service.id,null)), false)
        syncAutoScaleForPlayerState()
        onVideoPlayingStateMaybeChanged()

        // Smart Orientation Policy:
        // - Active video player -> force SENSOR_LANDSCAPE (allows 180-deg flip)
        // - Hub / catalog browsing -> FULL_USER (follows system Auto-Rotate switch)
        val desiredOrientation = if (active) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        }
        if (requestedOrientation != desiredOrientation) {
            requestedOrientation = desiredOrientation
        }
    }

    private fun applyPlayerInterceptState(intercept: Boolean) {
        if (isPlayerInterceptActive == intercept) return
        isPlayerInterceptActive = intercept
        touchInputRouter.isPlayerInterceptActive = intercept
        if (!intercept) {
            doubleTapDetector.reset()
            hideSeekFeedback(animated = false)
            hideCenterPlayPause(animated = false)
        }
    }

    // ---- Player tap: no X11 click; toggle center Play/Pause ----

    private fun handlePlayerVideoTap(x: Float, y: Float, width: Int) {
        val seekAction = doubleTapDetector.onTapUp(x, y, width)
        if (seekAction != null) {
            // Double-tap: only seek_by(-10/+10) (Left/Right key); mouse click never reaches Firefox
            hideCenterPlayPause(animated = false)
            performSeek(seekAction)
            return
        }
        if (btnCenterPlayPause.visibility == View.VISIBLE && btnCenterPlayPause.alpha > 0.5f) {
            hideCenterPlayPause(animated = false)
        } else {
            showCenterPlayPause()
        }
    }

    /** P1-6: paused -> Play icon, playing -> Pause icon; morphs with an AnimatedVectorDrawable. */
    private var centerIconShowsPlay: Boolean? = null

    private fun updateCenterPlayPauseIcon(animate: Boolean = true) {
        val showPlay = centerPausedState
        val previous = centerIconShowsPlay
        if (previous == showPlay) return
        centerIconShowsPlay = showPlay
        if (animate && previous != null && btnCenterPlayPause.visibility == View.VISIBLE) {
            val avd = ContextCompat.getDrawable(
                this, if (showPlay) R.drawable.avd_pause_to_play else R.drawable.avd_play_to_pause
            )
            btnCenterPlayPause.setImageDrawable(avd)
            (avd as? Animatable)?.start()
        } else {
            btnCenterPlayPause.setImageResource(if (showPlay) R.drawable.ic_np_play else R.drawable.ic_np_pause)
        }
    }

    private fun showCenterPlayPause() {
        centerPausedState = lastTelemetry.paused && lastTelemetry.durationSec > 0L
        updateCenterPlayPauseIcon(animate = false)
        btnCenterPlayPause.animate().cancel()
        btnCenterPlayPause.alpha = 0f
        btnCenterPlayPause.scaleX = 0.9f
        btnCenterPlayPause.scaleY = 0.9f
        btnCenterPlayPause.visibility = View.VISIBLE
        btnCenterPlayPause.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
        scheduleCenterPlayPauseHide()
    }

    private fun scheduleCenterPlayPauseHide() {
        mainHandler.removeCallbacks(hideCenterPlayPauseRunnable)
        mainHandler.postDelayed(hideCenterPlayPauseRunnable, CENTER_BTN_HIDE_DELAY_MS)
    }

    private fun hideCenterPlayPause(animated: Boolean) {
        mainHandler.removeCallbacks(hideCenterPlayPauseRunnable)
        btnCenterPlayPause.animate().cancel()
        if (animated && btnCenterPlayPause.visibility == View.VISIBLE) {
            btnCenterPlayPause.animate().alpha(0f).setDuration(240L).withEndAction {
                btnCenterPlayPause.visibility = View.GONE
            }.start()
        } else {
            btnCenterPlayPause.visibility = View.GONE
        }
    }

    private fun onCenterPlayPauseClicked() {
        cancelStartup()
        if (centerPausedState) {
            // About to play: re-acquire focus (DELAYED keeps the track muted until AUDIOFOCUS_GAIN)
            directAudioEngine.requestAudioFocus("centerPlay")
            pausedByTransientFocusLoss = false
        }
        // `set_paused` => X11Bridge Space (toggle pause) -> web player
        touchInputRouter.sendCommandJson("{\"cmd\":\"set_paused\",\"paused\":${!centerPausedState}}")
        centerPausedState = !centerPausedState
        framePipeline.setPaused(centerPausedState)
        ignoreTelemetryPauseUntilMs = SystemClock.uptimeMillis() + 900L
        updateCenterPlayPauseIcon()
        scheduleCenterPlayPauseHide()
        updateMediaSessionState()
    }

    /**
     * The bridge's `set_paused` is a Space *toggle*, so it is only sent when the video is known to
     * be in the opposite state (latest telemetry, or our own command inside the 1.5 s settle window).
     */
    private fun isVideoKnownPlaying(): Boolean {
        if (lastTelemetry.durationSec <= 0L) return false
        return if (SystemClock.uptimeMillis() < ignoreTelemetryPauseUntilMs) !centerPausedState else !lastTelemetry.paused
    }

    private fun isVideoKnownPaused(): Boolean {
        if (lastTelemetry.durationSec <= 0L) return false
        return if (SystemClock.uptimeMillis() < ignoreTelemetryPauseUntilMs) centerPausedState else lastTelemetry.paused
    }

    /** Video playing in the active player (drives the gear auto-fade). */
    private fun isVideoPlaying(): Boolean = isPlayerActive && isVideoKnownPlaying()

    /** Explicit pause (never toggles a paused video back on). Returns true if a pause was sent. */
    private fun pauseVideoIfPlaying(reason: String): Boolean {
        val playing = isVideoKnownPlaying()
        framePipeline.setPaused(true)
        if (playing) {
            touchInputRouter.sendCommandJson("{\"cmd\":\"set_paused\",\"paused\":true}")
            centerPausedState = true
            ignoreTelemetryPauseUntilMs = SystemClock.uptimeMillis() + 1_500L
            updateCenterPlayPauseIcon()
        }
        android.util.Log.i(
            LIFECYCLE_TAG,
            "$reason -> set_paused:true ${if (playing) "SENT" else "skipped (not playing)"}"
        )
        updateMediaSessionState()
        return playing
    }

    /** Explicit play (never toggles a playing video off). Returns true if a play was sent. */
    private fun resumeVideoIfPaused(reason: String): Boolean {
        val paused = isVideoKnownPaused()
        if (paused) {
            touchInputRouter.sendCommandJson("{\"cmd\":\"set_paused\",\"paused\":false}")
            centerPausedState = false
            ignoreTelemetryPauseUntilMs = SystemClock.uptimeMillis() + 1_500L
            updateCenterPlayPauseIcon()
            framePipeline.setPaused(false)
        }
        android.util.Log.i(
            LIFECYCLE_TAG,
            "$reason -> set_paused:false ${if (paused) "SENT" else "skipped (not paused)"}"
        )
        updateMediaSessionState()
        return paused
    }

    /** Hub / Back exit: pause first, reset zoom, then arm the ~10 min idle shutdown and close the player. */
    private fun exitToHub(reason: String) {
        if (activeZoomMode != VideoZoomMode.FIT) {
            applyZoomMode(VideoZoomMode.FIT, showToast = false)
        }
        pauseVideoIfPlaying(reason)
        MicroRuntimeManager.scheduleIdleShutdown()
        finish()
    }

    private fun syncCenterButtonWithTelemetry(telemetry: PlaybackTelemetry) {
        if (btnCenterPlayPause.visibility != View.VISIBLE) return
        if (SystemClock.uptimeMillis() < ignoreTelemetryPauseUntilMs) return
        if (centerPausedState != telemetry.paused) {
            centerPausedState = telemetry.paused
            updateCenterPlayPauseIcon()
        }
    }

    private fun toggleMobileUi() {
        mobileUiEnabled = !mobileUiEnabled
        options.edit().putBoolean("mobile." + service.id,mobileUiEnabled).apply()
        refreshMobileUiButton()
        // Zero-TCP: X11Bridge `mobile_ui` -> Ctrl+Alt+M -> content.js toggles Responsive Mobile-Touch CSS
        touchInputRouter.sendCommandJson("{\"cmd\":\"mobile_ui\"}")
    }

    private fun refreshMobileUiButton() {
        switchTouchLayout.isChecked = mobileUiEnabled
    }

    private fun refreshScaleSegments() {
        scaleSegments.forEach { (option, view) -> view.isSelected = option == activeScale }
    }

    private fun refreshZoomSegments() {
        zoomSegments.forEach { (mode, view) -> view.isSelected = mode == activeZoomMode }
    }

    private fun zoomModeLabel(mode: VideoZoomMode): String = when (mode) {
        VideoZoomMode.FIT -> getString(R.string.qs_zoom_fit)
        VideoZoomMode.FILL -> getString(R.string.qs_zoom_fill)
        VideoZoomMode.CINEMA -> getString(R.string.qs_zoom_cinema)
    }

    private fun applyZoomMode(mode: VideoZoomMode, showToast: Boolean) {
        activeZoomMode = mode
        if (showToast) options.edit().putString("zoom." + service.id,mode.id).apply()
        refreshZoomSegments()
        if (::framePipeline.isInitialized) {
            framePipeline.setZoomMode(mode)
            android.util.Log.i(
                "NeoStreamZoom",
                "mode=${mode.shortTag} surface=${surfaceView.width}x${surfaceView.height} " +
                    "shm=${framePipeline.lastShmWidth}x${framePipeline.lastShmHeight} " +
                    "norm=${framePipeline.activeNormalizedViewport}"
            )
        }
        refreshStatsHud()
        if (showToast) {
            showPill(getString(R.string.toast_zoom, zoomModeLabel(mode)))
        }
    }

    private fun toggleStatsHud() {
        val show = tvStatsHudBadge.visibility != View.VISIBLE
        tvStatsHudBadge.visibility = if (show) View.VISIBLE else View.GONE
        if (show) refreshStatsHud()
        showPill(getString(if (show) R.string.toast_stats_on else R.string.toast_stats_off))
    }

    /** In-app Dark Automotive pill (replaces system Toast). */
    private fun showPill(text: String, durationMs: Long = PILL_DURATION_MS) {
        if (isFinishing || isDestroyed) return
        mainHandler.removeCallbacks(hidePillRunnable)
        tvPillToast.animate().cancel()
        tvPillToast.text = text
        if (tvPillToast.visibility != View.VISIBLE) {
            tvPillToast.alpha = 0f
            tvPillToast.translationY = 24f * resources.displayMetrics.density
            tvPillToast.visibility = View.VISIBLE
        }
        tvPillToast.animate().alpha(1f).translationY(0f).setDuration(200L)
            .setInterpolator(DecelerateInterpolator()).start()
        mainHandler.postDelayed(hidePillRunnable, durationMs)
    }

    private fun setupFloatingGearControls() {
        refreshMobileUiButton()
        refreshScaleSegments()
        refreshZoomSegments()
        findViewById<View>(R.id.rowTouchLayout).setOnClickListener { toggleMobileUi() }

        hudSafeContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyGearPositionFromRatio()
            if (gearMenuPanel.visibility == View.VISIBLE) {
                positionGearMenuSmartly()
            }
        }

        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        btnFloatingGear.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    brightenGearAndCancelDim()
                    gearDragStartRawX = event.rawX
                    gearDragStartRawY = event.rawY
                    gearStartTransX = v.translationX
                    gearStartTransY = v.translationY
                    isDraggingGear = false
                    gearLongPressFired = false
                    mainHandler.postDelayed(gearLongPressRunnable, longPressMs)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - gearDragStartRawX
                    val dy = event.rawY - gearDragStartRawY
                    if (!isDraggingGear && !gearLongPressFired && hypot(dx.toDouble(), dy.toDouble()) > gearTouchSlopPx) {
                        isDraggingGear = true
                        mainHandler.removeCallbacks(gearLongPressRunnable)
                        if (gearMenuPanel.visibility == View.VISIBLE) {
                            gearMenuPanel.visibility = View.GONE
                        }
                    }
                    if (isDraggingGear) {
                        val r = gearTranslationRange()
                        v.translationX = (gearStartTransX + dx).coerceIn(r.minX, r.maxX)
                        v.translationY = (gearStartTransY + dy).coerceIn(r.minY, r.maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(gearLongPressRunnable)
                    if (isDraggingGear) {
                        // Drop in place (no edge snapping) and persist ratio
                        isDraggingGear = false
                        val r = gearTranslationRange()
                        gearXRatio = if (r.maxX > r.minX) ((v.translationX - r.minX) / (r.maxX - r.minX)).coerceIn(0f, 1f) else 0.94f
                        gearYRatio = if (r.maxY > r.minY) ((v.translationY - r.minY) / (r.maxY - r.minY)).coerceIn(0f, 1f) else 0.06f
                        settingsStore.gearXRatio = gearXRatio
                        settingsStore.gearYRatio = gearYRatio
                        scheduleGearDim()
                    } else if (gearLongPressFired) {
                        scheduleGearDim()
                    } else {
                        toggleGearMenu()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(gearLongPressRunnable)
                    isDraggingGear = false
                    scheduleGearDim()
                    true
                }
                else -> false
            }
        }

        // Developer mode: long-press the Quick Settings title also toggles the Stats HUD.
        findViewById<View>(R.id.tvQsTitle).setOnLongClickListener {
            toggleStatsHud()
            true
        }

        findViewById<View>(R.id.btnTools).setOnClickListener {
            collapseGearMenu()
            showTools()
        }
        findViewById<View>(R.id.btnMenuHub).setOnClickListener {
            collapseGearMenu()
            exitToHub("hub")
        }

        findViewById<View>(R.id.btnMenuBack).setOnClickListener {
            collapseGearMenu()
            touchInputRouter.sendCommandJson("{\"cmd\":\"history_back\"}")
        }

        findViewById<View>(R.id.btnMenuReload).setOnClickListener {
            collapseGearMenu()
            touchInputRouter.sendCommandJson("{\"cmd\":\"reload\"}")
            showPill(getString(R.string.toast_reload, service.displayName))
        }

        scaleSegments.forEach { (option, view) -> view.setOnClickListener { applyLiveScale(option) } }
        zoomSegments.forEach { (mode, view) -> view.setOnClickListener { applyZoomMode(mode, showToast = true) } }

        findViewById<View>(R.id.btnMenuKeyboard).setOnClickListener {
            collapseGearMenu()
            openNativeKeyboard()
        }

        // Netflix only: toggles Netflix's own stats overlay (Ctrl+Alt+Shift+D) and folds the panel
        // so the real resolution / bitrate is visible right away.
        findViewById<View>(R.id.btnNetflixStats).apply {
            visibility = if (service == StreamingService.NETFLIX) View.VISIBLE else View.GONE
            setOnClickListener {
                touchInputRouter.sendKey("d", "ctrl+alt+shift")
                collapseGearMenu()
            }
        }

        hudSafeContainer.post {
            applyGearPositionFromRatio()
            scheduleGearDim()
            logGearBounds("initial")
        }
    }

    /**
     * Gear is always exactly @dimen/ns_gear_size (44dp phone, 92dp EX5), never a squeezed
     * mid-rotation measured size. getDimension().toInt() keeps the old (44 * density).toInt() px.
     */
    private fun gearSizePx(): Int = resources.getDimension(R.dimen.ns_gear_size).toInt()

    private fun ensureGearFullSize() {
        val size = gearSizePx()
        val lp = btnFloatingGear.layoutParams
        if (lp != null && (lp.width != size || lp.height != size)) {
            lp.width = size
            lp.height = size
            btnFloatingGear.layoutParams = lp
        }
    }

    /**
     * translation range so the gear stays inside [safeLeft, rootW - safeRight - w] x
     * [safeTop, rootH - safeBottom - h] regardless of the view's current layout left/top.
     */
    private fun gearTranslationRange(): GearClamp.Range {
        val size = gearSizePx()
        return GearClamp.translationRange(
            rootWidth = hudSafeContainer.width,
            rootHeight = hudSafeContainer.height,
            safeLeft = hudSafeContainer.paddingLeft,
            safeTop = hudSafeContainer.paddingTop,
            safeRight = hudSafeContainer.paddingRight,
            safeBottom = hudSafeContainer.paddingBottom,
            btnWidth = size,
            btnHeight = size,
            layoutLeft = btnFloatingGear.left,
            layoutTop = btnFloatingGear.top
        )
    }

    private fun applyGearPositionFromRatio() {
        if (hudSafeContainer.width <= 0 || hudSafeContainer.height <= 0) return
        ensureGearFullSize()
        val r = gearTranslationRange()
        btnFloatingGear.translationX = (r.minX + gearXRatio * (r.maxX - r.minX)).coerceIn(r.minX, r.maxX)
        btnFloatingGear.translationY = (r.minY + gearYRatio * (r.maxY - r.minY)).coerceIn(r.minY, r.maxY)
    }

    /** Gear position (absolute px inside the root) for logging / verification. */
    private fun logGearBounds(tag: String) {
        val loc = IntArray(2)
        btnFloatingGear.getLocationOnScreen(loc)
        android.util.Log.i(
            "NeoStreamGear",
            "$tag gear=[${loc[0]},${loc[1]} ${btnFloatingGear.width}x${btnFloatingGear.height}] " +
                "root=${hudSafeContainer.width}x${hudSafeContainer.height} " +
                "pad=L${hudSafeContainer.paddingLeft} T${hudSafeContainer.paddingTop} " +
                "R${hudSafeContainer.paddingRight} B${hudSafeContainer.paddingBottom} density=${resources.displayMetrics.density}"
        )
    }

    private fun toggleGearMenu() {
        if (gearMenuPanel.visibility == View.VISIBLE) {
            collapseGearMenu()
        } else {
            brightenGearAndCancelDim()
            refreshScaleSegments()
            refreshZoomSegments()
            refreshMobileUiButton()
            gearMenuPanel.alpha = 0f
            gearMenuPanel.visibility = View.VISIBLE
            gearMenuPanel.post {
                positionGearMenuSmartly()
                gearMenuPanel.animate().alpha(1f).setDuration(160L).start()
            }
        }
    }

    private fun collapseGearMenu() {
        gearMenuPanel.animate().cancel()
        gearMenuPanel.visibility = View.GONE
        scheduleGearDim()
    }

    private fun positionGearMenuSmartly() {
        val innerW = (hudSafeContainer.width - hudSafeContainer.paddingLeft - hudSafeContainer.paddingRight).coerceAtLeast(0)
        val innerH = (hudSafeContainer.height - hudSafeContainer.paddingTop - hudSafeContainer.paddingBottom).coerceAtLeast(0)
        if (innerW <= 0 || innerH <= 0) return

        val density = resources.displayMetrics.density
        val gapPx = 8f * density
        val marginPx = 6f * density

        val gearX = btnFloatingGear.left + btnFloatingGear.translationX - hudSafeContainer.paddingLeft
        val gearY = btnFloatingGear.top + btnFloatingGear.translationY - hudSafeContainer.paddingTop
        val gearMin = resources.getDimension(R.dimen.ns_gear_size)
        val gearW = btnFloatingGear.width.toFloat().coerceAtLeast(gearMin)
        val gearH = btnFloatingGear.height.toFloat().coerceAtLeast(gearMin)

        val panelW = gearMenuPanel.width.takeIf { it > 0 }?.toFloat()
            ?: resources.getDimension(R.dimen.ns_gear_panel_width)
        val panelH = gearMenuPanel.height.takeIf { it > 0 }?.toFloat()
            ?: resources.getDimension(R.dimen.ns_gear_panel_fallback_height)

        // Horizontal: align right edge if gear is on right half, otherwise align left edge
        val desiredX = if (gearX + gearW / 2f > innerW / 2f) {
            gearX + gearW - panelW
        } else {
            gearX
        }
        val clampedX = desiredX.coerceIn(marginPx, (innerW - panelW - marginPx).coerceAtLeast(marginPx))

        // Vertical: open below if space allows, otherwise open above gear
        val belowY = gearY + gearH + gapPx
        val aboveY = gearY - panelH - gapPx
        val desiredY = if (belowY + panelH + marginPx <= innerH) belowY else aboveY
        val clampedY = desiredY.coerceIn(marginPx, (innerH - panelH - marginPx).coerceAtLeast(marginPx))

        gearMenuPanel.translationX = clampedX
        gearMenuPanel.translationY = clampedY
    }

    private fun brightenGearAndCancelDim() {
        mainHandler.removeCallbacks(dimGearRunnable)
        btnFloatingGear.animate().cancel()
        btnFloatingGear.visibility = View.VISIBLE
        btnFloatingGear.alpha = 1.0f
    }

    /** Any tap on the video brings the (auto-faded) gear back, then it fades again. */
    private fun wakeGear() {
        mainHandler.removeCallbacks(dimGearRunnable)
        if (btnFloatingGear.visibility != View.VISIBLE || btnFloatingGear.alpha < 0.99f) {
            btnFloatingGear.animate().cancel()
            btnFloatingGear.visibility = View.VISIBLE
            btnFloatingGear.animate().alpha(1f).setDuration(180L).start()
        }
        scheduleGearDim()
    }

    private fun scheduleGearDim() {
        mainHandler.removeCallbacks(dimGearRunnable)
        if (gearMenuPanel.visibility != View.VISIBLE) {
            mainHandler.postDelayed(
                dimGearRunnable,
                if (isVideoPlaying()) GEAR_HIDE_DELAY_PLAYING_MS else GEAR_DIM_DELAY_MS
            )
        }
    }

    private fun onVideoPlayingStateMaybeChanged() {
        val playing = isVideoPlaying()
        if (playing == lastVideoPlaying) return
        lastVideoPlaying = playing
        if (!playing && btnFloatingGear.visibility != View.VISIBLE) {
            // Paused / left the player: the gear comes back (dimmed) so the menu is reachable.
            btnFloatingGear.visibility = View.VISIBLE
            btnFloatingGear.alpha = 0f
            btnFloatingGear.animate().alpha(GEAR_DIM_ALPHA).setDuration(260L).start()
        }
        scheduleGearDim()
    }

    private fun resolveTargetViewport(surfaceW: Int = 0, surfaceH: Int = 0): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val w = when {
            surfaceW > 0 -> surfaceW
            surfaceView.width > 0 -> surfaceView.width
            else -> dm.widthPixels
        }.coerceAtLeast(1)
        val h = when {
            surfaceH > 0 -> surfaceH
            surfaceView.height > 0 -> surfaceView.height
            else -> dm.heightPixels
        }.coerceAtLeast(1)

        // Phone: unchanged long-edge = canvas rule. Automotive (EX5 AUTO_LANDSCAPE): A1 Min-720p.
        if (mode == "fhd") return if (w >= h) 1920 to 1080 else 1080 to 1920
        return ViewportSizing.resolve(w, h, canvasSize, isAutomotiveProfile)
    }

    /** Re-sends the viewport derived from the real SurfaceView size, bypassing the dedupe cache. */
    private fun syncCaptureLimit() {
        val fps = captureTarget()
        framePipeline.updateTargetFps(fps)
        touchInputRouter.sendCommandJson("{\"cmd\":\"frame_limit\",\"fps\":$fps}")
    }

    private fun forceViewportResync() {
        if (isFinishing || isDestroyed) return
        if (surfaceView.width <= 0 || surfaceView.height <= 0) return
        syncCaptureLimit()
        lastResizedW = -1
        lastResizedH = -1
        applyLiveViewportResize(surfaceView.width, surfaceView.height)
        android.util.Log.i(
            DisplaySafeAreaHelper.TAG,
            "viewport resync canvas=${canvasSize} surface=${surfaceView.width}x${surfaceView.height} vp=${lastResizedW}x${lastResizedH}"
        )
    }

    private fun applyLiveViewportResize(surfaceW: Int, surfaceH: Int) {
        val (vpW, vpH) = resolveTargetViewport(surfaceW, surfaceH)
        if (vpW == lastResizedW && vpH == lastResizedH) return
        lastResizedW = vpW
        lastResizedH = vpH
        MicroRuntimeManager.updateActiveViewport(vpW, vpH)
        touchInputRouter.sendResize(vpW, vpH)
    }

    private fun launchMicroRuntimeAsync(urlToLoad: String, restart: Boolean = false) {
        val effectiveScale = activeScale.resolveEffectivePercent(
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        )
        val (vpW, vpH) = resolveTargetViewport()
        lastResizedW = vpW
        lastResizedH = vpH
        framePipeline.updateViewport(activeViewport)
        framePipeline.updateUiScale(effectiveScale)
        // Firefox starts at this zoom (config.json -> tabs.setZoom); the auto-zoom gate starts here too.
        uiScaleSendGate.reset(effectiveScale)

        lifecycleScope.launch(Dispatchers.IO) {
            if (restart) {
                MicroRuntimeManager.stopEngine()
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
            }
            val state = MicroRuntimeManager.startOrAttachEngine(
                context = applicationContext,
                targetUrl = urlToLoad,
                viewportWidth = vpW,
                viewportHeight = vpH,
                uiScalePercent = effectiveScale,
                mobileUiEnabled = mobileUiEnabled,
                canvasSize = canvasSize,
                highRefresh = mode == "fast",
                onStatus = null, // keep the calm "กำลังเปิด <service>…" message; no engine jargon
                onExtractProgress = { pct, _, _ ->
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            tvSplashMessage.text = "กำลังติดตั้งครั้งแรก ($pct%)…"
                        }
                    }
                }
            )

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                when (state) {
                    EngineState.RUNNING -> {
                        instantAttach = MicroRuntimeManager.lastStartWasInstantAttach
                        if (!isRecovering) {
                            tvSplashMessage.text = getString(R.string.player_opening_service, service.displayName)
                        }
                        // Ensure X11Bridge matches the real (safe-area) SurfaceView size. A resize sent
                        // while the engine was still booting was dropped (input socket absent), so
                        // force a fresh resize instead of trusting lastResizedW/H. The bridge socket can
                        // appear a few ms after RUNNING, so resync again shortly after (idempotent).
                        forceViewportResync()
                        mainHandler.postDelayed({ forceViewportResync() }, 800L)
                        mainHandler.postDelayed({ forceViewportResync() }, 2_000L)
                        if (instantAttach) {
                            // A re-attached Firefox may still be at the playback zoom (100 %) from the
                            // previous visit: re-assert the AUTO level for the current player state.
                            mainHandler.postDelayed({
                                if (!isFinishing && !isDestroyed) syncAutoScaleForPlayerState(force = true)
                            }, 800L)
                        }
                        mainHandler.removeCallbacks(splashHardFallbackRunnable)
                        mainHandler.postDelayed(splashHardFallbackRunnable, SPLASH_HARD_FALLBACK_MS)
                        maybeDismissSplash(if (instantAttach) "instant-attach" else "running")
                    }
                    EngineState.PREVIEW_DEMO -> {
                        mainHandler.postDelayed({ dismissSplashSmoothly("preview") }, 450L)
                    }
                    else -> {
                        val err = MicroRuntimeManager.inspectDiagnostics(this@PlayerActivity).lastError
                        android.util.Log.e(LIFECYCLE_TAG, "runtime start failed: ${err ?: "unknown"}")
                        if (isRecovering && recoveryAttempts < MAX_AUTO_RECOVERY_ATTEMPTS) {
                            mainHandler.postDelayed({ startRecovery("start-failed") }, 1_500L)
                        } else if (isRecovering) {
                            showRecoveryFailed("start-failed: $err")
                        } else {
                            showSplashState(getString(R.string.player_start_failed, service.displayName), failed = true)
                        }
                    }
                }
            }
        }
    }

    private fun setupSmartBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (touchInputRouter.timelineDragging || SystemClock.uptimeMillis() < blockBackUntil) return
                if (gearMenuPanel.visibility == View.VISIBLE) {
                    collapseGearMenu()
                    return
                }
                if (splashOverlay.visibility == View.VISIBLE && splashActions.visibility == View.VISIBLE) {
                    exitToHub("back-from-error")
                    return
                }
                when (smartBackHandler.onBackPressed(isAtServiceHome = lastTelemetry.isHome)) {
                    BackDecision.NAVIGATE_WEB_BACK -> {
                        touchInputRouter.sendCommandJson("{\"cmd\":\"history_back\"}")
                    }
                    BackDecision.PROMPT_CONFIRM_EXIT -> {
                        showPill(getString(R.string.player_back_confirm), 1_500L)
                    }
                    BackDecision.EXIT_TO_HUB -> {
                        exitToHub("back")
                    }
                }
            }
        })
    }

    private fun applyLiveScale(option: UiScaleOption) {
        activeScale = option
        options.edit().putString("scale." + service.id,option.id).apply()
        refreshScaleSegments()
        val percent = option.resolvePercentForPlayerState(
            isLandscapeCarDisplay = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
            playerActive = isPlayerActive
        )
        framePipeline.updateUiScale(percent)
        // An explicit tap always re-sends (the user may expect the zoom to be re-applied).
        uiScaleSendGate.shouldSend(percent, force = true)
        sendScale(percent)
        showPill(getString(R.string.toast_scale, option.label.let { if (it == "AUTO") "Auto" else it }, percent))
    }

    /**
     * A1 Auto-Zoom: with UI Scale = AUTO, zoom Firefox to 100 % while the video player is active
     * and back to the browse value (125 % landscape) when it is not. Uses the existing x11bridge
     * `ui_scale` command (Ctrl+0 / Ctrl+=), so it works on an upgraded install with the old
     * Firefox profile / .xpi (background.js adopts the new level via tabs.onZoomChange).
     * Manual 100 / 125 / 150 % never changes here. Deduped so a repeated state does not re-zoom.
     */
    private fun syncAutoScaleForPlayerState(force: Boolean = false) {
        if (activeScale != UiScaleOption.AUTO) return
        val percent = activeScale.resolvePercentForPlayerState(
            isLandscapeCarDisplay = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
            playerActive = isPlayerActive
        )
        if (!uiScaleSendGate.shouldSend(percent, force)) return
        framePipeline.updateUiScale(percent)
        sendScale(percent)
        android.util.Log.i(LIFECYCLE_TAG, "auto-zoom playerActive=$isPlayerActive -> ui_scale $percent%")
    }

    // ---- P1-6 double-tap seek: half-screen curved ripple + accumulated -10s / -20s / -30s ----

    private fun performSeek(action: DoubleTapSeekAction) {
        cancelStartup()
        if (!isPlayerActive) return
        framePipeline.seekBySeconds(action.deltaSeconds)
        touchInputRouter.sendCommandJson("{\"cmd\":\"seek_by\",\"delta\":${action.deltaSeconds}}")

        val now = SystemClock.uptimeMillis()
        if (lastSeekAction == action && (now - lastSeekTimestampMs) <= SEEK_ACCUMULATE_WINDOW_MS) {
            accumulatedSeekSeconds += action.deltaSeconds
        } else {
            accumulatedSeekSeconds = action.deltaSeconds
        }
        lastSeekAction = action
        lastSeekTimestampMs = now

        mainHandler.removeCallbacks(hideSeekFeedbackRunnable)

        val isRewind = action == DoubleTapSeekAction.REWIND_10S
        val activeContainer = if (isRewind) seekLeftContainer else seekRightContainer
        val inactiveContainer = if (isRewind) seekRightContainer else seekLeftContainer
        val activeArc = if (isRewind) seekLeftArc else seekRightArc
        val activeRipple = if (isRewind) seekLeftRipple else seekRightRipple
        val activeChevron = if (isRewind) ivSeekLeftChevron else ivSeekRightChevron
        val activeText = if (isRewind) tvSeekLeftText else tvSeekRightText

        inactiveContainer.animate().cancel()
        inactiveContainer.visibility = View.GONE

        activeText.text = if (accumulatedSeekSeconds < 0) "${accumulatedSeekSeconds}s" else "+${accumulatedSeekSeconds}s"
        val firstTap = activeContainer.visibility != View.VISIBLE
        activeContainer.animate().cancel()
        activeContainer.alpha = 1f
        activeContainer.visibility = View.VISIBLE

        // Oversized oval pushed towards the screen edge: only its curved inner edge is visible.
        activeContainer.post {
            val w = activeContainer.width.toFloat()
            activeArc.pivotX = w / 2f
            activeArc.pivotY = activeContainer.height / 2f
            activeArc.scaleY = 1.45f
            activeArc.translationX = if (isRewind) -w * 0.42f else w * 0.42f
        }
        if (firstTap) {
            activeArc.alpha = 0f
            activeArc.animate().alpha(1f).setDuration(140L).start()
        }

        activeRipple.animate().cancel()
        activeRipple.scaleX = 0.35f
        activeRipple.scaleY = 0.35f
        activeRipple.alpha = 0.9f
        activeRipple.animate().scaleX(1.15f).scaleY(1.15f).alpha(0f).setDuration(480L)
            .setInterpolator(DecelerateInterpolator()).start()

        val shiftPx = 10f * resources.displayMetrics.density
        activeChevron.animate().cancel()
        activeChevron.translationX = 0f
        activeChevron.animate().translationX(if (isRewind) -shiftPx else shiftPx).setDuration(220L)
            .withEndAction { activeChevron.animate().translationX(0f).setDuration(180L).start() }.start()

        activeText.animate().cancel()
        activeText.scaleX = 1.12f
        activeText.scaleY = 1.12f
        activeText.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()

        mainHandler.postDelayed(hideSeekFeedbackRunnable, SEEK_FEEDBACK_HIDE_MS)
        updateMediaSessionState()
    }

    private fun hideSeekFeedback(animated: Boolean) {
        mainHandler.removeCallbacks(hideSeekFeedbackRunnable)
        accumulatedSeekSeconds = 0
        lastSeekAction = null
        lastSeekTimestampMs = 0L

        listOf(seekLeftContainer, seekRightContainer).forEach { container ->
            container.animate().cancel()
            if (animated && container.visibility == View.VISIBLE) {
                container.animate().alpha(0f).setDuration(220L).withEndAction {
                    container.visibility = View.GONE
                }.start()
            } else {
                container.visibility = View.GONE
            }
        }
        ivSeekLeftChevron.animate().cancel()
        ivSeekLeftChevron.translationX = 0f
        ivSeekRightChevron.animate().cancel()
        ivSeekRightChevron.translationX = 0f
    }

    private val hideSeekFeedbackRunnable = Runnable {
        hideSeekFeedback(animated = true)
    }

    private fun openNativeKeyboard() {
        hiddenKeyboardInput.isFocusable = true
        hiddenKeyboardInput.isFocusableInTouchMode = true
        hiddenKeyboardInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val shown = imm.showSoftInput(hiddenKeyboardInput, InputMethodManager.SHOW_IMPLICIT)
        if (!shown) {
            hiddenKeyboardInput.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    hiddenKeyboardInput.requestFocus()
                    imm.showSoftInput(hiddenKeyboardInput, InputMethodManager.SHOW_IMPLICIT)
                }
            }, 60L)
        }
    }

    private fun hideNativeKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(hiddenKeyboardInput.windowToken, 0)
        hiddenKeyboardInput.clearFocus()
    }

    private fun refreshStatsHud() {
        if (tvStatsHudBadge.visibility != View.VISIBLE) return
        val t = lastTelemetry
        val videoLabel = if (t.videoWidth > 0 && t.videoHeight > 0) {
            "${t.resolutionLabel} (${t.qualityTierLabel})"
        } else if (framePipeline.lastShmWidth > 0) {
            "SHM ${framePipeline.lastShmWidth}×${framePipeline.lastShmHeight}"
        } else {
            "Connecting SHM…"
        }
        val fps = if (framePipeline.lastMeasuredFps > 0f) framePipeline.lastMeasuredFps.toInt() else t.fps.toInt()
        val us = java.util.Locale.US
        val lat = String.format(us, "%.1f", framePipeline.lastMeasuredShmLatencyMs)
        val pacing = String.format(us, "p50 %.1f / p95 %.1fms", framePipeline.pacingP50Ms, framePipeline.pacingP95Ms)
        val audioTag = if (directAudioEngine.isConnected) {
            String.format(us, "A/V %.0fms", directAudioEngine.lastBacklogMs)
        } else "Audio Idle"
        val modeTag = when {
            !isPlayerActive -> "BROWSE"
            isVideoKnownPaused() -> "PAUSED"
            else -> "PLAY"
        }
        val buffer = if (t.bufferedSec < 0) "—" else "${t.bufferedSec}s"
        val backend = if (framePipeline.gpuActive) "GL" else "Canvas"
        tvStatsHudBadge.text = "$videoLabel • ${fps}fps • $backend • drop ${t.droppedFrames}/${t.totalFrames} • $modeTag\n" +
            "$meterText • buf $buffer • torn ${framePipeline.tornFramesDropped}\n$lat ms • $pacing • $audioTag • ${activeZoomMode.shortTag}"
    }

    private fun onTelemetryReceived(telemetry: PlaybackTelemetry) {
        syncCenterButtonWithTelemetry(telemetry)
        onVideoPlayingStateMaybeChanged()

        if (telemetry.durationSec > 0L) {
            if (telemetry.title.isNotBlank()) contentTitle = telemetry.title
            if (telemetry.url.isNotBlank()) contentUrl = telemetry.url
        }
        updateMediaSessionState()
    }

    private var metadataTitle: String? = null
    private var metadataDuration = -1L

    private fun updateMediaSessionState() {
        val session = mediaSession ?: return
        val duration = framePipeline.currentDurationSec() * 1000L
        if (metadataTitle != contentTitle || metadataDuration != duration) {
            metadataTitle = contentTitle
            metadataDuration = duration
            session.setMetadata(MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, contentTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, service.displayName)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, duration)
                .build())
        }

        val stateCode = if (framePipeline.isCurrentlyPaused()) {
            PlaybackStateCompat.STATE_PAUSED
        } else {
            PlaybackStateCompat.STATE_PLAYING
        }
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_FAST_FORWARD or
                    PlaybackStateCompat.ACTION_REWIND or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
            )
            .setState(stateCode, framePipeline.currentPositionSec() * 1000L, 1.0f)
            .build()
        session.setPlaybackState(state)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        configureImmersiveAndSafeArea()
        hudSafeContainer.post {
            applyGearPositionFromRatio()
            if (gearMenuPanel.visibility == View.VISIBLE) {
                positionGearMenuSmartly()
            }
            if (surfaceView.width > 0 && surfaceView.height > 0) {
                applyLiveViewportResize(surfaceView.width, surfaceView.height)
            }
            // Second pass after insets / layout settle (cutout + nav insets arrive after rotation)
            hudSafeContainer.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    applyGearPositionFromRatio()
                    logGearBounds("after-config")
                }
            }, 350L)
        }
    }

    override fun onStart() {
        super.onStart()
        startedAt = SystemClock.elapsedRealtime()
        monitor.tick(startedAt,false,0,0)
        MicroRuntimeManager.cancelIdleShutdown()
        // Resume frame capture; the video itself stays paused until the user presses Play.
        framePipeline.setRenderingActive(true)
        touchInputRouter.sendCommandJson("{\"cmd\":\"capture\",\"enabled\":1}")
        android.util.Log.i(LIFECYCLE_TAG, "onStart -> capture:on (socket=${resolver.inputSocketFile.exists()})")
        if (surfaceView.width > 0 && surfaceView.height > 0) {
            mainHandler.postDelayed({ forceViewportResync() }, 300L)
        }
        if (pendingRecovery) {
            mainHandler.post { startRecovery("deferred:$lastDeathReason") }
        }
    }

    override fun onResume() {
        super.onResume()
        // A permanent AUDIOFOCUS_LOSS (radio / Bluetooth music) left us muted: take focus back.
        directAudioEngine.requestAudioFocus("onResume")
    }

    override fun onPause() {
        cancelStartup()
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            // Background (360° camera, map, car Home) or Hub/Back exit: stop decoding + capturing.
            pauseVideoIfPlaying("onStop")
            pausedByTransientFocusLoss = false
            touchInputRouter.sendCommandJson("{\"cmd\":\"capture\",\"enabled\":0}")
            framePipeline.setRenderingActive(false) // Choreographer callbacks removed: 0 CPU in background
            android.util.Log.i(LIFECYCLE_TAG, "onStop -> capture:off finishing=$isFinishing")
        }
        Sessions.record(this,service,lastTelemetry)
        super.onStop()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        updateOutput(surfaceView.width,surfaceView.height)
        framePipeline.attachSurface(holder)
        if (!isProductionRuntime) {
            mainHandler.postDelayed({ dismissSplashSmoothly("preview-surface") }, 480L)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // width/height here are the *buffer* size once ShmFramePipeline sizes the buffer to the frame
        // (hardware scaler); the viewport / touch mapping must keep following the real view size.
        val viewW = if (surfaceView.width > 0) surfaceView.width else width
        val viewH = if (surfaceView.height > 0) surfaceView.height else height
        if (viewW > 0 && viewH > 0) {
            framePipeline.updateViewSize(viewW, viewH)
            applyLiveViewportResize(viewW, viewH)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        framePipeline.detachSurface()
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            // Covers every exit path, incl. the launcher re-opening singleTask MainActivity (which
            // clears PlayerActivity without Hub/Back): release the runtime after ~10 min idle.
            MicroRuntimeManager.scheduleIdleShutdown()
        }
        MicroRuntimeManager.onImeStateChanged = null
        MicroRuntimeManager.onPlayerActiveChanged = null
        MicroRuntimeManager.onPlayerInterceptChanged = null
        MicroRuntimeManager.onTelemetryReceived = null
        MicroRuntimeManager.onMobileUiChanged = null
        MicroRuntimeManager.onPageReady = null
        MicroRuntimeManager.onRuntimeProcessDied = null
        mainHandler.removeCallbacksAndMessages(null)
        framePipeline.detachSurface()
        touchInputRouter.release()
        directAudioEngine.release()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }
}
