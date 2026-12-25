package com.neostream.app.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import com.neostream.app.model.MediaStatsParser
import com.neostream.app.model.PlaybackTelemetry
import com.neostream.app.model.StreamingService
import com.neostream.app.model.VideoZoomMode
import com.neostream.app.model.ViewportPreset
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Zero-TCP Shared Memory Framebuffer Pipeline (replaces Xvnc completely).
 *
 * Production Mode (`productionMode = true`):
 *   The x11bridge keeps the frame in a RAM-only memfd ("neostream_fb0", never a file on /data).
 *   The pipeline asks for it over the bridge input socket (`{"cmd":"fb_fd"}` -> SCM_RIGHTS), maps it
 *   READ_ONLY and blits ARGB_8888 frames onto a standard Display-0 SurfaceView (NO FLAG_SECURE).
 *   Presentation is driven by Choreographer (VSync-aligned, up to 60 fps from frameTimeNanos on any
 *   60/90/120 Hz panel) and the SurfaceView buffer is sized to the frame (hardware scaler) when the
 *   aspect ratios match.
 *
 * Preview/Demo UI Mode (`productionMode = false`):
 *   Renders an interactive fallback viewport only when no real Micro-Runtime archive is bundled.
 */
class ShmFramePipeline(
    private val bridgeSocketFile: File,
    private val service: StreamingService,
    private var title: String,
    private var subtitle: String,
    private var contentUrl: String,
    initialPositionSec: Long,
    initialDurationSec: Long,
    private val productionMode: Boolean = true,
    private val onTelemetryUpdate: (PlaybackTelemetry) -> Unit,
    private val onTextInputRequested: () -> Unit,
    private val onFirstRealFrame: (() -> Unit)? = null
) {
    companion object {
        const val SHM_MAGIC = 0x4E53484D // "NSHM"
        const val SHM_HEADER_BYTES = 32

        private const val PACING_TAG = "NeoStreamPacing"
        private const val PACING_LOG_INTERVAL_MS = 10_000L
        private const val PACING_RING_SIZE = 512
        /** No new frame for this long -> poll the seq at ~12 Hz instead of every VSync. */
        private const val IDLE_AFTER_MS = 500L
        private const val IDLE_POLL_DELAY_MS = 65L
        /** Retry interval for the memfd request while the bridge is not up yet. */
        private const val FD_RETRY_MS = 250L
        /** Frames stale this long -> check (cheaply) whether the bridge restarted with a new memfd. */
        private const val STALE_REMAP_CHECK_MS = 2_000L
        /** Max relative aspect difference for using the hardware scaler (SurfaceHolder.setFixedSize). */
        private const val HW_SCALER_ASPECT_TOLERANCE = 0.02f
    }

    private val running = AtomicBoolean(false)
    private val firstFrameNotified = AtomicBoolean(false)

    // ---- P1-1 seqlock tear guard + frame pacing metrics (render thread writes, UI reads) ----
    /** Frames whose `seq` changed while copyPixelsFromBuffer() ran: discarded, never drawn. */
    @Volatile
    var tornFramesDropped: Long = 0L
        private set

    /** Polls that found the writer mid-blit (odd seq): retried on the next VSync, not drawn. */
    @Volatile
    var writerBusySkips: Long = 0L
        private set

    /** Median / 95th percentile interval between consecutive drawn frames (last pacing window). */
    @Volatile
    var pacingP50Ms: Float = 0f
        private set

    @Volatile
    var pacingP95Ms: Float = 0f
        private set

    /** Estimated display VSync period (ms) seen by Choreographer (8.3 = 120 Hz, 16.7 = 60 Hz). */
    @Volatile
    var vsyncPeriodMs: Float = 0f
        private set

    /** True while the SurfaceView buffer is sized to the frame (HWC does the up-scaling). */
    @Volatile
    var hardwareScalerActive: Boolean = false
        private set

    /** Written then read to keep the seq loads ordered around the bulk pixel copy (ART volatile = acquire/release). */
    @Volatile
    private var seqFence: Int = 0
    private val pacingRing = FloatArray(PACING_RING_SIZE)
    private var pacingCount = 0
    private var lastBlitNs = 0L
    private var lastPacingLogMs = 0L
    private var tornAtLastLog = 0L

    private var renderThread: HandlerThread? = null
    @Volatile
    private var renderHandler: Handler? = null
    private var choreographer: Choreographer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var surfaceHolder: SurfaceHolder? = null

    /** False between PlayerActivity.onStop and onStart: Choreographer callbacks fully removed. */
    @Volatile
    private var renderingActive: Boolean = true

    @Volatile
    private var viewWidth: Int = 0
    @Volatile
    private var viewHeight: Int = 0
    @Volatile
    private var fixedBufferW = -1
    @Volatile
    private var fixedBufferH = -1

    @Volatile
    private var viewportPreset: ViewportPreset = ViewportPreset.AUTO
    @Volatile
    var zoomMode: VideoZoomMode = VideoZoomMode.FIT
        private set
    @Volatile
    var activeNormalizedViewport: VideoZoomTransform.NormalizedViewport =
        VideoZoomTransform.NormalizedViewport.FULL
        private set
    @Volatile
    private var forceRedrawZoom: Boolean = false
    @Volatile
    private var uiScalePercent: Int = 100
    @Volatile
    private var isPaused: Boolean = false
    @Volatile
    private var positionSec: Float = initialPositionSec.toFloat().coerceAtLeast(0f)
    @Volatile
    private var durationSec: Float = if (initialDurationSec > 0L) initialDurationSec.toFloat() else 3600f
    @Volatile
    private var isScrubbingWebTimeline: Boolean = false
    @Volatile
    private var webHudVisibleUntilMs: Long = System.currentTimeMillis() + 6_000L

    @Volatile
    var lastMeasuredShmLatencyMs: Float = 0f
        private set

    @Volatile
    var lastMeasuredFps: Float = 0f
        private set

    @Volatile
    var lastShmWidth: Int = 0
        private set

    @Volatile
    var lastShmHeight: Int = 0
        private set

    private val timelineHitRect = RectF()
    private val playPauseHitRect = RectF()
    private val searchBarHitRect = RectF()

    private val shmPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shmSrcRect = Rect()
    private val shmDstRect = Rect()
    private var lastTelemetryEmitMs = 0L
    private var lastFrameSeq = -1
    private var textureSeq = -1
    @Volatile var partialUploads = 0L
        private set
    @Volatile var fullUploads = 0L
        private set
    @Volatile var skippedPublications = 0L
        private set
    private var mappedFileLength = 0L
    private var mappedInode = -1L
    @Volatile
    private var mappedBuffer: MappedByteBuffer? = null
    private var lastFdRequestMs = 0L
    private var lastNewFrameMs = 0L
    private var lastStaleCheckMs = 0L
    private var lastHeartbeat = 0L
    private var lastHeartbeatChangeMs = 0L
    private var cachedCrop: VideoZoomTransform.CropRect? = null
    private var cropMode = VideoZoomMode.FIT
    private var cropW = 0
    private var cropH = 0
    private var cropViewW = 0
    private var cropViewH = 0
    private var shmBitmap: Bitmap? = null
    private var framesInWindow = 0
    private var fpsWindowStartMs = System.currentTimeMillis()

    // ---- Choreographer pacing state (render thread only) ----
    private var nextDueVsyncNs = 0L
    private var lastVsyncNs = 0L
    private var vsyncPeriodNs = 16_666_667L
    private var minDeltaWindowNs = Long.MAX_VALUE
    private var vsyncSamples = 0
    private var previewLastTickNs = 0L
    private var previewAnimPhase = 0f

    private val renderPaints by lazy { PreviewPaints(service) }

    fun attachSurface(holder: SurfaceHolder) {
        surfaceHolder = holder
        // Do not connect a Canvas producer before EGL owns this Surface.
        gpuFailed = false
        applySurfaceFrameRate(holder)
        if (running.compareAndSet(false, true)) {
            val thread = HandlerThread("NeoStream-SHM-Renderer").apply { start() }
            renderThread = thread
            val handler = Handler(thread.looper)
            renderHandler = handler
            handler.post {
                choreographer = Choreographer.getInstance()
                scheduleNextFrame(immediate = true)
            }
        } else {
            renderHandler?.post { scheduleNextFrame(immediate = true) }
        }
    }

    /** Hint the current capture target to Android. */
    private fun applySurfaceFrameRate(holder: SurfaceHolder) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val surface = holder.surface
            if (surface.isValid) {
                surface.setFrameRate(targetFps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            }
        }
    }

    @Volatile private var sourceHeight = 0
    private var effectGain = 0f
    @Volatile var reduceEffects = false
    @Volatile private var filterLevel = 1
    fun setFilter(level: Int) {
        filterLevel = level.coerceIn(0,2)
        forceRedrawZoom = true
        renderHandler?.post(wakeRender)
    }

    private var gpu: GpuPresenter? = null
    private var gpuFailed = false
    @Volatile var gpuActive = false
        private set

    private fun closeGpu() {
        gpu?.close()
        gpu = null
        gpuActive = false
    }

    fun detachSurface() {
        running.set(false)
        surfaceHolder = null
        val handler = renderHandler
        val thread = renderThread
        renderHandler = null
        renderThread = null
        if (handler != null) {
            handler.removeCallbacksAndMessages(null)
            handler.post {
                choreographer?.removeFrameCallback(frameCallback)
                choreographer = null
                releaseMappingOnRenderThread()
                closeGpu()
                shmBitmap?.recycle()
                shmBitmap = null
                thread?.quitSafely()
            }
            // The renderer must not touch the Surface after surfaceDestroyed() returns.
            if (thread != null && Thread.currentThread() !== thread) {
                runCatching { thread.join(500L) }
            }
        } else {
            thread?.quitSafely()
        }
    }

    /**
     * Lifecycle hook (PlayerActivity.onStart / onStop): stops every Choreographer callback while the
     * activity is in the background so the renderer costs zero CPU; resumes VSync pacing on return.
     */
    fun setRenderingActive(active: Boolean) {
        renderingActive = active
        val handler = renderHandler ?: return
        handler.post {
            if (active) {
                scheduleNextFrame(immediate = true)
            } else {
                choreographer?.removeFrameCallback(frameCallback)
                handler.removeCallbacks(idlePollRunnable)
            }
        }
    }

    /** Real SurfaceView size (layout), used to decide whether the hardware scaler keeps the aspect. */
    private val wakeRender = Runnable { scheduleNextFrame(immediate = true) }

    fun onTouchDown() {
        renderHandler?.post(wakeRender)
    }

    fun updateViewSize(width: Int, height: Int) {
        if (viewWidth == width && viewHeight == height) return
        viewWidth = width
        viewHeight = height
        fixedBufferW = -1 // re-evaluate the hardware scaler on the next frame
        fixedBufferH = -1
        forceRedrawZoom = true
        refreshNormalizedViewport()
        renderHandler?.post(wakeRender)
    }

    /** Switches uniform center-crop zoom mode (Fit / Fill / Cinema) and triggers an immediate redraw. */
    fun setZoomMode(mode: VideoZoomMode) {
        if (zoomMode == mode) return
        zoomMode = mode
        fixedBufferW = -1
        fixedBufferH = -1
        forceRedrawZoom = true
        refreshNormalizedViewport()
        renderHandler?.post { scheduleNextFrame(immediate = true) }
    }

    private fun refreshNormalizedViewport() {
        val fw = lastShmWidth
        val fh = lastShmHeight
        if (fw > 0 && fh > 0) {
            val crop = VideoZoomTransform.computeSourceCrop(zoomMode, fw, fh, viewWidth, viewHeight)
            activeNormalizedViewport = VideoZoomTransform.toNormalizedViewport(crop, fw, fh)
        } else {
            activeNormalizedViewport = VideoZoomTransform.NormalizedViewport.FULL
        }
    }

    /**
     * Runtime was restarted (P1-10 auto-recovery): forget the old memfd mapping (the new bridge owns
     * a new one) and arm the first-frame callback again.
     */
    fun resetForRuntimeRestart() {
        val handler = renderHandler
        if (handler != null) {
            handler.post {
                releaseMappingOnRenderThread()
                lastBlitNs = 0L
            }
        } else {
            mappedBuffer = null
            mappedFileLength = 0L
            lastFrameSeq = -1
            lastBlitNs = 0L
        }
        firstFrameNotified.set(false)
    }

    private fun releaseMappingOnRenderThread() {
        mappedBuffer = null
        mappedFileLength = 0L
        mappedInode = -1L
        lastFrameSeq = -1
        lastFdRequestMs = 0L
    }

    fun updateViewport(preset: ViewportPreset) {
        viewportPreset = preset
    }

    fun updateUiScale(percent: Int) {
        uiScalePercent = percent.coerceIn(75, 200)
    }

    fun seekBySeconds(deltaSec: Int) {
        positionSec = (positionSec + deltaSec).coerceIn(0f, durationSec)
        webHudVisibleUntilMs = System.currentTimeMillis() + 4_500L
        if (!productionMode) emitPreviewTelemetryNow(0.8f)
    }

    fun setPaused(paused: Boolean) {
        isPaused = paused
        webHudVisibleUntilMs = System.currentTimeMillis() + 4_500L
        if (!productionMode) emitPreviewTelemetryNow(0.8f)
    }

    fun togglePlayPause() {
        setPaused(!isPaused)
    }

    fun isCurrentlyPaused(): Boolean = isPaused

    fun currentPositionSec(): Long = positionSec.toLong()

    fun currentDurationSec(): Long = durationSec.toLong()

    fun syncFromRealTelemetry(telemetry: PlaybackTelemetry) {
        sourceHeight = telemetry.videoHeight
        isPaused = telemetry.paused
        if (telemetry.durationSec > 0L) {
            durationSec = telemetry.durationSec.toFloat()
            positionSec = telemetry.currentTimeSec.toFloat().coerceIn(0f, durationSec)
        }
    }

    fun handlePreviewPointerEvent(action: String, x: Float, y: Float) {
        if (productionMode) return
        when (action) {
            "mousedown" -> {
                webHudVisibleUntilMs = System.currentTimeMillis() + 5_500L
                when {
                    timelineHitRect.contains(x, y) -> {
                        isScrubbingWebTimeline = true
                        scrubToX(x)
                    }
                    searchBarHitRect.contains(x, y) -> onTextInputRequested()
                    playPauseHitRect.contains(x, y) -> togglePlayPause()
                }
            }
            "mousemove" -> {
                if (isScrubbingWebTimeline) {
                    webHudVisibleUntilMs = System.currentTimeMillis() + 5_500L
                    scrubToX(x)
                }
            }
            "mouseup", "cancel" -> {
                if (isScrubbingWebTimeline) {
                    isScrubbingWebTimeline = false
                    emitPreviewTelemetryNow(0.6f)
                }
            }
        }
    }

    private fun scrubToX(x: Float) {
        if (timelineHitRect.width() <= 1f) return
        val frac = ((x - timelineHitRect.left) / timelineHitRect.width()).coerceIn(0f, 1f)
        positionSec = frac * durationSec
    }

    // ---------------------------------------------------------------------------------------
    // Choreographer-driven presentation (render HandlerThread)
    // ---------------------------------------------------------------------------------------

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos -> onVsync(frameTimeNanos) }

    private val idlePollRunnable = Runnable { scheduleNextFrame(immediate = true) }

    private fun scheduleNextFrame(immediate: Boolean) {
        val ch = choreographer ?: return
        if (!running.get() || !renderingActive) return
        ch.removeFrameCallback(frameCallback)
        renderHandler?.removeCallbacks(idlePollRunnable)
        val idle = productionMode && !immediate && lastNewFrameMs > 0L &&
            SystemClock.uptimeMillis() - lastNewFrameMs > IDLE_AFTER_MS
        if (idle) {
            if (SystemClock.uptimeMillis() - lastNewFrameMs > 1000) lastMeasuredFps = 0f
            // Static page / paused video: no need to wake on every VSync of a 120 Hz panel.
            renderHandler?.postDelayed(idlePollRunnable, IDLE_POLL_DELAY_MS)
        } else {
            ch.postFrameCallback(frameCallback)
        }
    }

    private fun trackVsyncPeriod(frameTimeNanos: Long) {
        val prev = lastVsyncNs
        lastVsyncNs = frameTimeNanos
        if (prev == 0L) return
        val delta = frameTimeNanos - prev
        if (delta in 4_000_000L..45_000_000L && delta < minDeltaWindowNs) minDeltaWindowNs = delta
        if (++vsyncSamples >= 60) {
            if (minDeltaWindowNs != Long.MAX_VALUE) {
                vsyncPeriodNs = minDeltaWindowNs
                vsyncPeriodMs = minDeltaWindowNs / 1_000_000f
            }
            minDeltaWindowNs = Long.MAX_VALUE
            vsyncSamples = 0
        }
    }

    @Volatile var targetFps = 30
        private set

    fun updateTargetFps(fps: Int) {
        require(fps in listOf(20,24,25,30,50,60))
        if (targetFps == fps) return
        targetFps = fps
        surfaceHolder?.let { applySurfaceFrameRate(it) }
    }

    // Retry next VSync if the producer has no new frame at the deadline.
    private fun onVsync(frameTimeNanos: Long) {
        if (!running.get() || !renderingActive) return
        trackVsyncPeriod(frameTimeNanos)
        val holder = surfaceHolder
        val tolerance = vsyncPeriodNs / 2
        val due = forceRedrawZoom || frameTimeNanos + tolerance >= nextDueVsyncNs
        if (due && holder != null && holder.surface.isValid) {
            val startNs = System.nanoTime()
            if (productionMode) {
                when (tryRenderSharedMemoryFrame(holder)) {
                    ShmFrameStatus.BLITTED -> {
                        nextDueVsyncNs = FrameSlots.nextDue(nextDueVsyncNs,frameTimeNanos,targetFps)
                        lastNewFrameMs = SystemClock.uptimeMillis()
                        lastMeasuredShmLatencyMs = (System.nanoTime() - startNs) / 1_000_000f
                        onFrameDrawn(frameTimeNanos)
                    }
                    ShmFrameStatus.UNCHANGED, ShmFrameStatus.UNAVAILABLE -> Unit // retry next VSync
                }
            } else {
                drawPreviewTick(holder, frameTimeNanos)
                nextDueVsyncNs = frameTimeNanos + (1_000_000_000L / targetFps)
            }
        }
        scheduleNextFrame(immediate = false)
    }

    @Volatile var lastPresentedMs = 0L
        private set
    @Volatile var hot = false
    private fun onFrameDrawn(frameTimeNanos: Long) {
        lastPresentedMs = android.os.SystemClock.elapsedRealtime()
        recordPacing(frameTimeNanos)
        framesInWindow++
        val nowMs = System.currentTimeMillis()
        if (nowMs - fpsWindowStartMs >= 1000L) {
            lastMeasuredFps = framesInWindow * 1000f / (nowMs - fpsWindowStartMs).coerceAtLeast(1L)
            framesInWindow = 0
            fpsWindowStartMs = nowMs
        }
        if (firstFrameNotified.compareAndSet(false, true)) {
            onFirstRealFrame?.invoke()
        }
    }

    private fun drawPreviewTick(holder: SurfaceHolder, frameTimeNanos: Long) {
        val prev = previewLastTickNs
        previewLastTickNs = frameTimeNanos
        val dtSec = if (prev == 0L) 0.033f else ((frameTimeNanos - prev) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
        if (!isPaused && !isScrubbingWebTimeline) {
            positionSec = min(durationSec, positionSec + dtSec)
            previewAnimPhase += dtSec
        }
        val startNs = System.nanoTime()
        val canvas = runCatching { holder.lockCanvas() }.getOrNull() ?: return
        try {
            val p = renderPaints
            drawPreviewViewport(
                canvas, p.accentColor, p.darkColor, previewAnimPhase,
                p.bgPaint, p.glowPaint, p.textPaint, p.subPaint,
                p.trackPaint, p.progressPaint, p.thumbPaint, p.chipPaint, p.chipStrokePaint
            )
        } finally {
            runCatching { holder.unlockCanvasAndPost(canvas) }
        }
        val latencyMs = (System.nanoTime() - startNs) / 1_000_000f
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastTelemetryEmitMs >= 1000L) {
            lastTelemetryEmitMs = nowMs
            emitPreviewTelemetryNow(latencyMs)
        }
    }

    private class PreviewPaints(service: StreamingService) {
        val accentColor = Color.parseColor(service.accentColorHex)
        val darkColor = Color.parseColor(service.darkSurfaceColorHex)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 224, 232, 244) }
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(95, 255, 255, 255) }
        val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
        val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 13, 16, 23) }
        val chipStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(90, 255, 255, 255)
        }
    }

    private enum class ShmFrameStatus { UNAVAILABLE, UNCHANGED, BLITTED }

    /** Interval between drawn frames (VSync timestamps) -> p50 / p95 over the last window (logged every 10 s in debug). */
    private fun recordPacing(nowNs: Long) {
        val prev = lastBlitNs
        lastBlitNs = nowNs
        if (prev == 0L) return
        val intervalMs = (nowNs - prev) / 1_000_000f
        // Idle heartbeat frames (>= 250 ms apart) are not playback pacing: keep them out of p50/p95.
        if (intervalMs >= 250f) return
        pacingRing[pacingCount % PACING_RING_SIZE] = intervalMs
        pacingCount++

        val nowMs = System.currentTimeMillis()
        if (lastPacingLogMs == 0L) lastPacingLogMs = nowMs
        if (nowMs - lastPacingLogMs < PACING_LOG_INTERVAL_MS) return
        lastPacingLogMs = nowMs
        val n = minOf(pacingCount, PACING_RING_SIZE)
        if (n < 8) return
        val sorted = pacingRing.copyOf(n).also { it.sort() }
        pacingP50Ms = sorted[(n * 0.50f).toInt().coerceAtMost(n - 1)]
        pacingP95Ms = sorted[(n * 0.95f).toInt().coerceAtMost(n - 1)]
        val torn = tornFramesDropped
        if (com.neostream.app.BuildConfig.DEBUG) {
            android.util.Log.i(
                PACING_TAG,
                String.format(
                    java.util.Locale.US,
                    "frames=%d fps=%.1f p50=%.1fms p95=%.1fms torn_dropped=%d (+%d) writer_busy_skips=%d shm=%dx%d vsync=%.2fms hw_scaler=%s zoom=%s src=memfd gpu=$gpuActive filter=${gpu?.enhanced} out=${gpu?.outputSize}",
                    n, lastMeasuredFps, pacingP50Ms, pacingP95Ms, torn, torn - tornAtLastLog,
                    writerBusySkips, lastShmWidth, lastShmHeight, vsyncPeriodMs, hardwareScalerActive, zoomMode.shortTag
                )
            )
        }
        tornAtLastLog = torn
        pacingCount = 0
    }

    /**
     * Asks the bridge for its RAM framebuffer memfd over the input socket and maps it READ_ONLY.
     * Returns the new mapping or null (bridge not up yet / old bridge without fb_fd support).
     */
    private fun requestFramebufferMapping(): Pair<MappedByteBuffer, Long>? {
        if (!bridgeSocketFile.exists()) return null
        val sock = LocalSocket()
        var fds: Array<FileDescriptor>? = null
        try {
            sock.connect(LocalSocketAddress(bridgeSocketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            sock.soTimeout = 600
            sock.outputStream.write("{\"cmd\":\"fb_fd\"}\n".toByteArray(Charsets.US_ASCII))
            sock.outputStream.flush()
            val buf = ByteArray(256)
            var total = 0
            while (total < buf.size) {
                val n = sock.inputStream.read(buf, total, buf.size - total)
                if (n <= 0) break
                if (fds == null) fds = sock.ancillaryFileDescriptors
                total += n
                if (buf[total - 1] == '\n'.code.toByte()) break
            }
            val fd = fds?.firstOrNull() ?: return null
            val st = Os.fstat(fd)
            val size = st.st_size
            if (size < SHM_HEADER_BYTES) return null
            // FileInputStream(fd) does not own the fd; the mapping stays valid after the fd is closed.
            val map = FileInputStream(fd).channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
            map.order(ByteOrder.LITTLE_ENDIAN)
            return map to st.st_ino
        } catch (_: Exception) {
            return null
        } finally {
            fds?.forEach { runCatching { Os.close(it) } }
            runCatching { sock.close() }
        }
    }

    private fun ensureMapping(): MappedByteBuffer? {
        val nowMs = SystemClock.uptimeMillis()
        val existing = mappedBuffer
        if (existing != null) {
            // At rest the bridge updates its timestamp without publishing new pixels.
            // Only request another fd when both pixels and the heartbeat have stopped.
            if (nowMs - lastNewFrameMs > IDLE_AFTER_MS) {
                val beat = existing.getLong(24)
                if (beat != lastHeartbeat) {
                    lastHeartbeat = beat
                    lastHeartbeatChangeMs = nowMs
                }
            }
            if (lastNewFrameMs > 0L && nowMs - lastNewFrameMs > STALE_REMAP_CHECK_MS &&
                nowMs - lastHeartbeatChangeMs > STALE_REMAP_CHECK_MS &&
                nowMs - lastStaleCheckMs > STALE_REMAP_CHECK_MS
            ) {
                lastStaleCheckMs = nowMs
                val fresh = requestFramebufferMapping()
                if (fresh != null && fresh.second != mappedInode) {
                    installMapping(fresh)
                    return fresh.first
                }
            }
            return existing
        }
        if (nowMs - lastFdRequestMs < FD_RETRY_MS) return null
        lastFdRequestMs = nowMs
        val fresh = requestFramebufferMapping() ?: return null
        installMapping(fresh)
        return fresh.first
    }

    private fun installMapping(fresh: Pair<MappedByteBuffer, Long>) {
        mappedBuffer = fresh.first
        mappedFileLength = fresh.first.capacity().toLong()
        mappedInode = fresh.second
        lastHeartbeatChangeMs = SystemClock.uptimeMillis()
        lastFrameSeq = -1
        if (com.neostream.app.BuildConfig.DEBUG) {
            android.util.Log.i(PACING_TAG, "memfd framebuffer mapped: ${mappedFileLength} bytes ino=${mappedInode} (RAM, no /data file)")
        }
    }

    /**
     * Hardware scaler: size the SurfaceView buffer to the active cropped source rect so
     * SurfaceFlinger / HWC up-scales it in hardware instead of per-frame GPU resampling.
     * Works for FIT (full frame) as well as FILL / CINEMA (uniform center-crop matching view aspect).
     */
    private fun maybeUpdateBufferSize(holder: SurfaceHolder, crop: VideoZoomTransform.CropRect) {
        val vw = viewWidth
        val vh = viewHeight
        val useHw = VideoZoomTransform.canUseHardwareScaler(crop, vw, vh, HW_SCALER_ASPECT_TOLERANCE)
        val wantW = if (useHw) crop.width else 0
        val wantH = if (useHw) crop.height else 0
        if (wantW == fixedBufferW && wantH == fixedBufferH) return
        fixedBufferW = wantW
        fixedBufferH = wantH
        mainHandler.post {
            if (surfaceHolder !== holder) return@post
            runCatching {
                if (useHw) holder.setFixedSize(crop.width, crop.height) else holder.setSizeFromLayout()
                hardwareScalerActive = useHw
            }
        }
    }

    private fun blitBitmapWithZoom(holder: SurfaceHolder, bmp: Bitmap?, width: Int, height: Int): Boolean {
        val mode = zoomMode
        val vw = viewWidth
        val vh = viewHeight
        val old = cachedCrop
        val crop = if (old != null && cropMode == mode && cropW == width && cropH == height &&
            cropViewW == vw && cropViewH == vh) old else {
            cropMode = mode
            cropW = width
            cropH = height
            cropViewW = vw
            cropViewH = vh
            VideoZoomTransform.computeSourceCrop(mode, width, height, vw, vh).also {
                cachedCrop = it
                activeNormalizedViewport = VideoZoomTransform.toNormalizedViewport(it, width, height)
            }
        }
        if (bmp == null) {
            val target = Upscale.gain(filterLevel, sourceHeight, hot || reduceEffects)
            // Smooth transitions instead of flashing between sharp and unfiltered output.
            effectGain = if (hot || filterLevel == 0) 0f else
                target.coerceIn(effectGain - 0.06f, effectGain + 0.06f)
            requireNotNull(gpu).present(crop, effectGain)
            return true
        }
        maybeUpdateBufferSize(holder, crop)

        val canvas = try {
            holder.lockHardwareCanvas()
        } catch (_: Throwable) {
            holder.lockCanvas()
        } ?: return false
        try {
            shmSrcRect.set(crop.left, crop.top, crop.right, crop.bottom)
            shmDstRect.set(0, 0, canvas.width, canvas.height)
            canvas.drawBitmap(bmp, shmSrcRect, shmDstRect, shmPaint)
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
        return true
    }

    private fun tryRenderSharedMemoryFrame(holder: SurfaceHolder): ShmFrameStatus {
        return try {
            val buf = ensureMapping() ?: return ShmFrameStatus.UNAVAILABLE

            buf.clear()
            val magic = buf.getInt(0)
            if (magic != SHM_MAGIC) return ShmFrameStatus.UNAVAILABLE
            val seq = buf.getInt(20)
            if (seq <= 0) return ShmFrameStatus.UNCHANGED
            if (seq == lastFrameSeq && !forceRedrawZoom) return ShmFrameStatus.UNCHANGED
            if ((seq and 1) != 0) {
                writerBusySkips++
                return ShmFrameStatus.UNCHANGED
            }
            seqFence = seq

            val width = buf.getInt(8)
            val height = buf.getInt(12)
            if (width <= 0 || height <= 0 || width > 4096 || height > 2160) {
                return ShmFrameStatus.UNAVAILABLE
            }

            val bytes = width * height * 4
            val offset = FrameSlots.offset(buf.getInt(4), seq, buf.capacity(), bytes)
            if (offset < 0) return ShmFrameStatus.UNAVAILABLE
            buf.position(offset)
            buf.limit(offset + bytes)
            var bmp: Bitmap? = null
            if (!gpuFailed) {
                try {
                    val presenter = gpu ?: GpuPresenter().also { gpu = it; it.open(holder.surface) }
                    val rect = if (buf.getInt(4) == 3 && lastFrameSeq == textureSeq)
                        FrameSlots.damage(textureSeq,seq,width,height,buf.getInt(32),buf.getInt(36),
                            buf.getInt(40),buf.getInt(44)) else null
                    // A rejected upload may have changed the texture. Force full refresh next time.
                    textureSeq = -1
                    if (presenter.upload(buf,width,height,rect)) partialUploads++ else fullUploads++
                } catch (e: Exception) {
                    android.util.Log.w(PACING_TAG, "GL upload unavailable, switching to Canvas", e)
                    closeGpu()
                    gpuFailed = true
                }
            }
            if (gpuFailed) {
                val old = shmBitmap
                bmp = if (old == null || old.width != width || old.height != height) {
                    old?.recycle()
                    Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).also { shmBitmap = it }
                } else old
                buf.position(offset)
                bmp.copyPixelsFromBuffer(buf)
            }
            buf.clear()
            // P1-1: re-read seq AFTER the copy. Any change means the bridge wrote (part of) a newer
            // frame while we were copying -> the bitmap may be torn: drop it, never draw it.
            if (seqFence != seq) return ShmFrameStatus.UNCHANGED
            val seqAfter = buf.getInt(20)
            if (seqAfter != seq) {
                tornFramesDropped++
                return ShmFrameStatus.UNCHANGED
            }
            lastShmWidth = width
            lastShmHeight = height
            forceRedrawZoom = false
            try {
                if (!blitBitmapWithZoom(holder, bmp, width, height)) return ShmFrameStatus.UNCHANGED
                gpuActive = gpu != null
            } catch (e: Exception) {
                if (gpu == null) throw e
                android.util.Log.w(PACING_TAG, "GL presentation failed, switching to Canvas", e)
                closeGpu()
                gpuFailed = true
                forceRedrawZoom = true
                return ShmFrameStatus.UNCHANGED
            }
            if (lastFrameSeq > 0 && seq > lastFrameSeq + 2)
                skippedPublications += (seq - lastFrameSeq) / 2 - 1
            textureSeq = if (gpu != null) seq else -1
            lastFrameSeq = seq
            ShmFrameStatus.BLITTED
        } catch (_: Exception) {
            mappedBuffer = null
            ShmFrameStatus.UNAVAILABLE
        }
    }

    private fun drawPreviewViewport(
        canvas: Canvas,
        accentColor: Int,
        darkColor: Int,
        phase: Float,
        bgPaint: Paint,
        glowPaint: Paint,
        textPaint: Paint,
        subPaint: Paint,
        trackPaint: Paint,
        progressPaint: Paint,
        thumbPaint: Paint,
        chipPaint: Paint,
        chipStrokePaint: Paint
    ) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        val scale = (uiScalePercent / 100f).coerceIn(0.85f, 1.6f)
        val unit = min(w, h) * 0.032f * scale

        bgPaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(Color.parseColor("#080A10"), darkColor, Color.parseColor("#0C101A")),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val cx1 = w * (0.30f + 0.08f * sin(phase * 0.7f))
        val cy1 = h * (0.42f + 0.05f * cos(phase * 0.5f))
        glowPaint.color = Color.argb(65, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        canvas.drawCircle(cx1, cy1, min(w, h) * 0.34f, glowPaint)

        val searchW = min(w * 0.34f, 360f * scale)
        val searchH = max(44f, unit * 1.45f)
        searchBarHitRect.set(w * 0.06f, h * 0.06f, w * 0.06f + searchW, h * 0.06f + searchH)
        canvas.drawRoundRect(searchBarHitRect, searchH / 2f, searchH / 2f, chipPaint)
        canvas.drawRoundRect(searchBarHitRect, searchH / 2f, searchH / 2f, chipStrokePaint)
        subPaint.textSize = max(24f, unit * 0.62f)
        canvas.drawText(
            "⌕  ${service.displayName}",
            searchBarHitRect.left + searchH * 0.45f,
            searchBarHitRect.centerY() + subPaint.textSize * 0.34f,
            subPaint
        )

        val (vpW, vpH) = viewportPreset.resolveDimensions(canvas.width, canvas.height)
        textPaint.textSize = max(36f, unit * 1.45f)
        canvas.drawText(title, w * 0.06f, h * 0.44f, textPaint)

        subPaint.textSize = max(24f, unit * 0.72f)
        canvas.drawText(
            "$subtitle  •  ${vpW}×${vpH}  •  Scale ${uiScalePercent}%",
            w * 0.06f,
            h * 0.44f + textPaint.textSize * 0.95f,
            subPaint
        )

        val barMarginX = w * 0.06f
        val barY = h * 0.84f
        val barHeight = max(10f, unit * 0.36f)
        val progressFrac = if (durationSec > 0f) (positionSec / durationSec).coerceIn(0f, 1f) else 0f

        timelineHitRect.set(barMarginX, barY - 38f, w - barMarginX, barY + 38f)
        canvas.drawRoundRect(RectF(barMarginX, barY - barHeight / 2f, w - barMarginX, barY + barHeight / 2f), barHeight / 2f, barHeight / 2f, trackPaint)
        val fillRight = barMarginX + (w - 2f * barMarginX) * progressFrac
        canvas.drawRoundRect(RectF(barMarginX, barY - barHeight / 2f, fillRight, barY + barHeight / 2f), barHeight / 2f, barHeight / 2f, progressPaint)
        canvas.drawCircle(fillRight, barY, if (isScrubbingWebTimeline) barHeight * 1.45f else barHeight * 1.05f, thumbPaint)

        val btnSize = max(56f, unit * 1.7f)
        playPauseHitRect.set(barMarginX, barY + 22f, barMarginX + btnSize * 2.3f, barY + 22f + btnSize)
        canvas.drawRoundRect(playPauseHitRect, btnSize / 2f, btnSize / 2f, chipPaint)
        canvas.drawRoundRect(playPauseHitRect, btnSize / 2f, btnSize / 2f, chipStrokePaint)
        textPaint.textSize = max(24f, unit * 0.65f)
        canvas.drawText(
            if (isPaused) "▶  PLAY" else "❚❚  PAUSE",
            playPauseHitRect.left + 26f,
            playPauseHitRect.centerY() + textPaint.textSize * 0.34f,
            textPaint
        )
        val timeText = "${MediaStatsParser.formatTimecode(positionSec.toLong())} / ${MediaStatsParser.formatTimecode(durationSec.toLong())}"
        canvas.drawText(timeText, w - barMarginX - subPaint.measureText(timeText), playPauseHitRect.centerY() + subPaint.textSize * 0.34f, subPaint)
    }

    private fun emitPreviewTelemetryNow(latencyMs: Float) {
        val holder = surfaceHolder
        val surfaceW = holder?.surfaceFrame?.width() ?: 1920
        val surfaceH = holder?.surfaceFrame?.height() ?: 1080
        val (vpW, vpH) = viewportPreset.resolveDimensions(surfaceW, surfaceH)

        onTelemetryUpdate(
            PlaybackTelemetry(
                url = contentUrl,
                isHome = true,
                title = title,
                posterUrl = "",
                videoWidth = vpW,
                videoHeight = vpH,
                currentTimeSec = positionSec.toLong(),
                durationSec = durationSec.toLong(),
                paused = isPaused,
                droppedFrames = 0L,
                totalFrames = (positionSec * 30f).toLong(),
                fps = if (isPaused) 0f else 30.0f,
                shmLatencyMs = latencyMs
            )
        )
    }
}
