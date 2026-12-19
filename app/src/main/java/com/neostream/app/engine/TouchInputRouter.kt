package com.neostream.app.engine

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Zero-TCP Direct Touch State Machine (`TAP` / `SCROLL` / `PLAYER_TIMELINE_DRAG`),
 * Pixel-Accumulated Wheel Scroll (X11 Button 4/5 vertical & 6/7 horizontal),
 * Gentle OverScroller Fling, and Native IME Router over AF_UNIX socket.
 */
class TouchInputRouter(
    context: Context,
    private val socketFile: File,
    private val onPreviewPointer: (action: String, x: Float, y: Float) -> Unit,
    private val onCleanTapUp: ((x: Float, y: Float, surfaceWidth: Int) -> Unit)? = null,
    private val onDragDetected: (() -> Unit)? = null,
    /** Single tap on the main video area while isPlayerActive (NO X11 Button 1 is sent). */
    private val onPlayerVideoTap: ((x: Float, y: Float, surfaceWidth: Int) -> Unit)? = null,
    /** Active normalized framebuffer crop [uMin,vMin,uMax,vMax] for inverse touch mapping under zoom. */
    private val normalizedViewportProvider: () -> VideoZoomTransform.NormalizedViewport = {
        VideoZoomTransform.NormalizedViewport.FULL
    }
) {
    private enum class TouchMode {
        IDLE,
        TAP,
        SCROLL,
        PLAYER_TIMELINE_DRAG
    }

    companion object {
        /** Bottom ~22% = native web control bar / timeline (clicks & drags pass through to X11). */
        const val TIMELINE_BOTTOM_ZONE_START = 0.78f

        /** Top ~15% = web back-arrow zone (clicks pass through to X11). */
        const val BACK_TOP_ZONE_END = 0.15f

        /** Main video area = everything outside the bottom control zone and the top back zone. */
        fun isPlayerVideoZone(y: Float, surfaceHeight: Int): Boolean {
            val h = surfaceHeight.coerceAtLeast(1).toFloat()
            val f = y / h
            return f > BACK_TOP_ZONE_END && f < TIMELINE_BOTTOM_ZONE_START
        }
        /**
         * Pure JSON line for the x11bridge `key` command. The bridge reads the key from field
         * "name" (never "key") and optional "mods", e.g.
         * {"cmd":"key","name":"d","mods":"ctrl+alt+shift"}. Field order is fixed (unit-tested).
         */
        fun buildKeyCommandJson(keyName: String, mods: String? = null): String {
            val sb = StringBuilder("{\"cmd\":\"key\",\"name\":").append(jsonQuote(keyName))
            if (!mods.isNullOrBlank()) sb.append(",\"mods\":").append(jsonQuote(mods.trim()))
            return sb.append('}').toString()
        }

        private fun jsonQuote(value: String): String {
            val sb = StringBuilder(value.length + 2).append('"')
            for (c in value) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
                }
            }
            return sb.append('"').toString()
        }

        private const val FLING_TICK_MS = 16L
        private const val SCROLL_STEP_DP = 11f
        private const val FLING_VELOCITY_DAMPING = 0.63f
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val viewConfig = ViewConfiguration.get(context)
    private val touchSlopPx: Float = viewConfig.scaledTouchSlop.toFloat().coerceAtLeast(16f)
    private val minFlingVelocityPx: Float = viewConfig.scaledMinimumFlingVelocity.toFloat().coerceAtLeast(180f)
    private val maxFlingVelocityPx: Float = (viewConfig.scaledMaximumFlingVelocity * 0.45f).coerceAtLeast(1200f)
    private val scrollStepPx: Float = (SCROLL_STEP_DP * context.resources.displayMetrics.density).coerceAtLeast(22f)
    private val scroller = OverScroller(context).apply {
        setFriction(ViewConfiguration.getScrollFriction() * 1.45f)
    }

    @Volatile
    var isPlayerActive: Boolean = false

    @Volatile
    var isPlayerInterceptActive: Boolean = false

    val timelineDragging get() = mode == TouchMode.PLAYER_TIMELINE_DRAG
    private var mode: TouchMode = TouchMode.IDLE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var accumX = 0f
    private var accumY = 0f
    private var lastSurfaceW = 1
    private var lastSurfaceH = 1
    private var lastFlingX = 0
    private var lastFlingY = 0

    private var velocityTracker: VelocityTracker? = null

    @Volatile
    private var localSocket: LocalSocket? = null

    @Volatile
    private var outputStream: OutputStream? = null

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (!scroller.computeScrollOffset()) return
            val currX = scroller.currX
            val currY = scroller.currY
            val dx = (currX - lastFlingX).toFloat()
            val dy = (currY - lastFlingY).toFloat()
            lastFlingX = currX
            lastFlingY = currY

            if (dx != 0f || dy != 0f) {
                emitScrollDeltas(dx, dy, lastX, lastY, lastSurfaceW, lastSurfaceH)
            }
            if (!scroller.isFinished) {
                mainHandler.postDelayed(this, FLING_TICK_MS)
            }
        }
    }

    private fun mapSurfaceToFramebufferNorm(x: Float, y: Float, safeW: Int, safeH: Int): Pair<Float, Float> {
        val rawX = (x / safeW).coerceIn(0f, 1f)
        val rawY = (y / safeH).coerceIn(0f, 1f)
        return normalizedViewportProvider().mapTouch(rawX, rawY)
    }

    fun dispatchMotionEvent(event: MotionEvent, surfaceWidth: Int, surfaceHeight: Int): Boolean {
        val safeW = surfaceWidth.coerceAtLeast(1)
        val safeH = surfaceHeight.coerceAtLeast(1)
        lastSurfaceW = safeW
        lastSurfaceH = safeH

        val x = event.x
        val y = event.y
        val (normX, normY) = mapSurfaceToFramebufferNorm(x, y, safeW, safeH)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }

                downX = x
                downY = y
                lastX = x
                lastY = y
                accumX = 0f
                accumY = 0f

                val inTimelineZone = isPlayerActive && isPlayerInterceptActive && (y >= safeH * TIMELINE_BOTTOM_ZONE_START)
                if (inTimelineZone) {
                    mode = TouchMode.PLAYER_TIMELINE_DRAG
                    onPreviewPointer("mousedown", x, y)
                    sendPointerEvent("mousedown", normX, normY)
                } else {
                    // Do NOT send X11 Button 1 Down yet (prevents poster dragging & text selection)
                    mode = TouchMode.TAP
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)

                if (mode == TouchMode.PLAYER_TIMELINE_DRAG) {
                    lastX = x
                    lastY = y
                    onPreviewPointer("mousemove", x, y)
                    sendPointerEvent("mousemove", normX, normY)
                    return true
                }

                if (mode == TouchMode.TAP) {
                    val dist = hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
                    if (dist > touchSlopPx) {
                        mode = TouchMode.SCROLL
                        onDragDetected?.invoke()
                        // Start accumulating from current point so scroll begins smoothly without a jump
                        lastX = x
                        lastY = y
                        accumX = 0f
                        accumY = 0f
                    }
                    return true
                }

                if (mode == TouchMode.SCROLL) {
                    val dx = x - lastX
                    val dy = y - lastY
                    lastX = x
                    lastY = y
                    emitScrollDeltas(dx, dy, x, y, safeW, safeH)
                    return true
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocityPx)
                val vx = velocityTracker?.xVelocity ?: 0f
                val vy = velocityTracker?.yVelocity ?: 0f
                recycleVelocityTracker()

                when (mode) {
                    TouchMode.PLAYER_TIMELINE_DRAG -> {
                        onPreviewPointer("mouseup", x, y)
                        sendPointerEvent("mouseup", normX, normY)
                    }
                    TouchMode.TAP -> {
                        if (isPlayerActive && isPlayerInterceptActive && isPlayerVideoZone(y, safeH)) {
                            // Never let a click reach Netflix/Shaka (it would pause instantly or arm a
                            // fullscreen toggle). Only a gentle X11 Motion wakes the web control bar.
                            sendPointerEvent("mousemove", normX, normY)
                            sendPointerEvent("mousemove", (normX + 0.002f).coerceAtMost(1f), normY)
                            onPlayerVideoTap?.invoke(x, y, safeW)
                        } else {
                            // Atomic X11 Motion + Button 1 Down + Button 1 Up
                            onPreviewPointer("mousedown", x, y)
                            onPreviewPointer("mouseup", x, y)
                            sendPointerEvent("tap", normX, normY)
                            onCleanTapUp?.invoke(x, y, safeW)
                        }
                    }
                    TouchMode.SCROLL -> {
                        startGentleFling(vx, vy)
                    }
                    TouchMode.IDLE -> Unit
                }
                mode = TouchMode.IDLE
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                stopFling()
                if (mode == TouchMode.PLAYER_TIMELINE_DRAG) {
                    onPreviewPointer("cancel", x, y)
                    sendPointerEvent("cancel", normX, normY)
                }
                mode = TouchMode.IDLE
                return true
            }

            else -> return false
        }
    }

    private fun emitScrollDeltas(
        dx: Float,
        dy: Float,
        pointerX: Float,
        pointerY: Float,
        surfaceW: Int,
        surfaceH: Int
    ) {
        accumX += dx
        accumY += dy

        var ticksY = 0
        var ticksX = 0

        // Finger down (dy > 0) -> scroll up (X11 Button 4, positive ticksY)
        // Finger up (dy < 0) -> scroll down (X11 Button 5, negative ticksY)
        while (accumY >= scrollStepPx) {
            ticksY++
            accumY -= scrollStepPx
        }
        while (accumY <= -scrollStepPx) {
            ticksY--
            accumY += scrollStepPx
        }

        // Finger right (dx > 0) -> scroll left (X11 Button 6, positive ticksX)
        // Finger left (dx < 0) -> scroll right (X11 Button 7, negative ticksX)
        while (accumX >= scrollStepPx) {
            ticksX++
            accumX -= scrollStepPx
        }
        while (accumX <= -scrollStepPx) {
            ticksX--
            accumX += scrollStepPx
        }

        if (ticksY != 0 || ticksX != 0) {
            val (nx, ny) = mapSurfaceToFramebufferNorm(pointerX, pointerY, surfaceW.coerceAtLeast(1), surfaceH.coerceAtLeast(1))
            sendScrollTicks(nx, ny, ticksX, ticksY)
        }
    }

    private fun startGentleFling(vx: Float, vy: Float) {
        val absVx = abs(vx)
        val absVy = abs(vy)
        if (absVx < minFlingVelocityPx && absVy < minFlingVelocityPx) return

        // Bias dominant axis slightly so vertical page flings don't drift sideways
        val effVx = if (absVx > absVy * 0.72f) (vx * FLING_VELOCITY_DAMPING).toInt() else 0
        val effVy = if (absVy > absVx * 0.72f) (vy * FLING_VELOCITY_DAMPING).toInt() else 0
        if (effVx == 0 && effVy == 0) return

        lastFlingX = 0
        lastFlingY = 0
        scroller.fling(
            0, 0,
            effVx, effVy,
            -2400, 2400,
            -2400, 2400
        )
        mainHandler.removeCallbacks(flingRunnable)
        mainHandler.postDelayed(flingRunnable, FLING_TICK_MS)
    }

    fun stopFling() {
        mainHandler.removeCallbacks(flingRunnable)
        if (!scroller.isFinished) {
            scroller.abortAnimation()
        }
    }

    private fun sendPointerEvent(type: String, normX: Float, normY: Float) {
        if (!socketFile.exists()) return
        val payload = "{\"type\":\"$type\",\"nx\":$normX,\"ny\":$normY}\n"
        ioExecutor.execute { sendOverUnixSocket(payload) }
    }

    private fun sendScrollTicks(normX: Float, normY: Float, dxTicks: Int, dyTicks: Int) {
        if (!socketFile.exists()) return
        val payload = "{\"cmd\":\"scroll\",\"nx\":$normX,\"ny\":$normY,\"dx\":$dxTicks,\"dy\":$dyTicks}\n"
        ioExecutor.execute { sendOverUnixSocket(payload) }
    }

    fun sendText(text: String) {
        if (text.isEmpty() || !socketFile.exists()) return
        val json = JSONObject().put("cmd", "text").put("text", text).toString()
        ioExecutor.execute { sendOverUnixSocket("$json\n") }
    }

    /** Atomic IME edit: [backspaces] x BackSpace then [text] (UTF-8 / Thai code points). */
    fun sendEdit(backspaces: Int, text: String) {
        if ((backspaces <= 0 && text.isEmpty()) || !socketFile.exists()) return
        val json = JSONObject().put("cmd", "edit").put("bs", backspaces.coerceAtLeast(0)).put("text", text).toString()
        ioExecutor.execute { sendOverUnixSocket("$json\n") }
    }

    /**
     * X11 key press via neostream_x11bridge `key` (field "name", see neostream_x11bridge.c:455),
     * optionally with modifiers, e.g. sendKey("d", "ctrl+alt+shift") for Netflix stats.
     */
    fun sendKey(keyName: String, mods: String? = null) {
        if (!socketFile.exists()) return
        val json = buildKeyCommandJson(keyName, mods)
        ioExecutor.execute { sendOverUnixSocket("$json\n") }
    }

    fun sendResize(width: Int, height: Int) {
        if (!socketFile.exists()) return
        val w = width.coerceAtLeast(320) and 0xFFFE
        val h = height.coerceAtLeast(320) and 0xFFFE
        val payload = "{\"cmd\":\"resize\",\"w\":$w,\"h\":$h}\n"
        ioExecutor.execute { sendOverUnixSocket(payload) }
    }

    fun sendCommandJson(jsonLine: String) {
        if (!socketFile.exists()) return
        ioExecutor.execute { sendOverUnixSocket("$jsonLine\n") }
    }

    fun sendScale(percent: Int, result: (Boolean) -> Unit) {
        ioExecutor.execute {
            val ok = sendOverUnixSocket("{\"cmd\":\"ui_scale\",\"percent\":$percent}\n")
            mainHandler.post { result(ok) }
        }
    }

    private fun sendOverUnixSocket(line: String): Boolean {
        try {
            if (outputStream == null) {
                val sock = LocalSocket()
                sock.connect(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                localSocket = sock
                outputStream = sock.outputStream
            }
            outputStream?.write(line.toByteArray(Charsets.UTF_8))
            outputStream?.flush()
            return outputStream != null
        } catch (_: Exception) {
            closeSocketQuietly()
            return false
        }
    }

    /** Runtime restarted (P1-10): drop the stale socket so the next command connects to the new bridge. */
    fun resetConnection() {
        runCatching { ioExecutor.execute { closeSocketQuietly() } }
    }

    private fun closeSocketQuietly() {
        try {
            outputStream?.close()
            localSocket?.close()
        } catch (_: Exception) {
        } finally {
            outputStream = null
            localSocket = null
        }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    fun release() {
        stopFling()
        recycleVelocityTracker()
        // Graceful: flush already-queued commands (e.g. onStop's set_paused + capture:off) first.
        runCatching { ioExecutor.execute { closeSocketQuietly() } }
        ioExecutor.shutdown()
    }
}
