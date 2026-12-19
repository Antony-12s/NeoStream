package com.neostream.app.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.max
import kotlin.math.roundToInt

data class SafeAreaInsetsPx(
    val startPx: Int,
    val topPx: Int,
    val endPx: Int,
    val bottomPx: Int,
    val lockLandscape: Boolean,
    val isEx5Profile: Boolean
)

/** Device/orientation class used by the automatic safe-area calculator. */
enum class SafeAreaMode { PHONE_PORTRAIT, PHONE_LANDSCAPE, AUTO_LANDSCAPE }

/** Pure (Android-free) padding result in px, so the rules are unit-testable. */
data class SafeAreaPaddingPx(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun toRect(): Rect = Rect(left, top, right, bottom)
    override fun toString(): String = "($left,$top,$right,$bottom)"
}

/**
 * Automatic display safe-area calculator for phones (e.g. S20 FE) and automotive / large screens
 * (e.g. Geely EX5 Flyme Auto, Android 11 / API 30).
 *
 * Insets are read with `getInsetsIgnoringVisibility(...)` so status/navigation bars and the camera
 * cutout are always reserved, even while immersive mode hides the bars.
 */
object DisplaySafeAreaHelper {
    const val TAG = "NeoStreamSafeArea"

    // Legacy EX5 profile constants (kept for computeSafeAreaPx / existing tests).
    const val EX5_START_DP = 24f
    const val EX5_END_DP = 80f
    const val EX5_TOP_DP = 16f
    const val EX5_BOTTOM_DP = 24f

    fun isGeelyEx5Device(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        model: String = Build.MODEL.orEmpty(),
        detectedUserId: Int = 0
    ): Boolean {
        if (detectedUserId == 11) return true
        val combined = "$manufacturer $brand $model".lowercase()
        return combined.contains("geely") ||
            combined.contains("ecarx") ||
            combined.contains("flymeauto") ||
            combined.contains("ex5")
    }

    /** Legacy fixed-profile calculator (unchanged behaviour). */
    fun computeSafeAreaPx(
        systemStartPx: Int,
        systemTopPx: Int,
        systemEndPx: Int,
        systemBottomPx: Int,
        density: Float,
        useEx5Profile: Boolean
    ): SafeAreaInsetsPx {
        if (!useEx5Profile) {
            return SafeAreaInsetsPx(
                startPx = systemStartPx.coerceAtLeast(0),
                topPx = systemTopPx.coerceAtLeast(0),
                endPx = systemEndPx.coerceAtLeast(0),
                bottomPx = systemBottomPx.coerceAtLeast(0),
                lockLandscape = false,
                isEx5Profile = false
            )
        }
        return SafeAreaInsetsPx(
            startPx = max(systemStartPx, (EX5_START_DP * density).roundToInt()),
            topPx = max(systemTopPx, (EX5_TOP_DP * density).roundToInt()),
            endPx = max(systemEndPx, (EX5_END_DP * density).roundToInt()),
            bottomPx = max(systemBottomPx, (EX5_BOTTOM_DP * density).roundToInt()),
            lockLandscape = true,
            isEx5Profile = true
        )
    }

    /** Automotive / large-screen detection (FEATURE_AUTOMOTIVE, or sw>=600dp && w>=840dp). */
    fun isAutomotiveOrLargeScreen(
        hasAutomotiveFeature: Boolean,
        smallestScreenWidthDp: Int,
        screenWidthDp: Int
    ): Boolean = hasAutomotiveFeature || (smallestScreenWidthDp >= 600 && screenWidthDp >= 840)

    fun resolveMode(isAutomotive: Boolean, isLandscape: Boolean): SafeAreaMode = when {
        isAutomotive -> SafeAreaMode.AUTO_LANDSCAPE
        isLandscape -> SafeAreaMode.PHONE_LANDSCAPE
        else -> SafeAreaMode.PHONE_PORTRAIT
    }

    /**
     * Core rules (all values in px).
     * [bars] = systemBars insets, [cutout] = displayCutout insets, both ignoring visibility.
     */
    fun computeAppliedPadding(
        mode: SafeAreaMode,
        bars: SafeAreaPaddingPx,
        cutout: SafeAreaPaddingPx,
        density: Float,
        windowHeightPx: Int,
        realDisplayHeightPx: Int
    ): SafeAreaPaddingPx {
        fun dp(v: Int): Int = (v * density).roundToInt()
        return when (mode) {
            SafeAreaMode.PHONE_PORTRAIT -> SafeAreaPaddingPx(
                left = max(bars.left, cutout.left),
                top = maxOf(bars.top, cutout.top, dp(28)) + dp(4),
                right = max(bars.right, cutout.right),
                bottom = max(bars.bottom, dp(16)) + dp(4)
            )
            SafeAreaMode.PHONE_LANDSCAPE -> SafeAreaPaddingPx(
                left = max(bars.left, cutout.left) + dp(4),
                top = max(bars.top, dp(16)),
                right = max(bars.right, cutout.right) + dp(4),
                bottom = max(bars.bottom, dp(8))
            )
            SafeAreaMode.AUTO_LANDSCAPE -> {
                // OS already reserved the car bars if the app window is shorter than the panel.
                val osReservedBars = windowHeightPx in 1 until realDisplayHeightPx
                val top = when {
                    bars.top > 0 -> bars.top + dp(8)
                    osReservedBars -> dp(8)
                    else -> max(dp(56), (realDisplayHeightPx * 0.06f).toInt())
                }
                val bottom = when {
                    bars.bottom > 0 -> bars.bottom + dp(8)
                    osReservedBars -> dp(10)
                    else -> max(dp(84), (realDisplayHeightPx * 0.09f).toInt())
                }
                SafeAreaPaddingPx(
                    left = max(bars.left, dp(8)),
                    top = top,
                    right = max(bars.right, dp(8)),
                    bottom = bottom
                )
            }
        }
    }

    /**
     * Splits [applied] padding between the SurfaceView container and the HUD container.
     * - PHONE_LANDSCAPE: full-bleed SurfaceView (0,0,0,0), safe-area padding kept on HUD only.
     * - AUTO_LANDSCAPE (Geely EX5) & PHONE_PORTRAIT: safe-area padding stays on the outer
     *   container so both SurfaceView and HUD respect car bars / portrait bars (unchanged).
     */
    fun resolveContainerPaddings(
        mode: SafeAreaMode,
        applied: SafeAreaPaddingPx
    ): Pair<SafeAreaPaddingPx, SafeAreaPaddingPx> {
        val zero = SafeAreaPaddingPx(0, 0, 0, 0)
        return when (mode) {
            SafeAreaMode.PHONE_LANDSCAPE -> zero to applied
            SafeAreaMode.AUTO_LANDSCAPE,
            SafeAreaMode.PHONE_PORTRAIT -> applied to zero
        }
    }

    /**
     * Xvfb square canvas (ceiling) for automotive / large screens (Geely EX5). The viewport itself
     * still starts from a 1440 long edge; the 1600 ceiling only lets the A1 Min-720p rule widen it
     * (e.g. 1494x720 / 1546x720 on a 2560x1440 panel) without being clamped (see [ViewportSizing]).
     */
    const val CANVAS_SIZE_AUTOMOTIVE = 1600

    /** Xvfb square canvas for phones (S20 FE: 1080p stream upscaled ~1.34x). */
    const val CANVAS_SIZE_PHONE = 1600

    /** Pure canvas rule (unit-testable): Automotive / Large Screen = 1600 ceiling, Phone = 1600. */
    fun canvasSizeFor(isAutomotive: Boolean): Int =
        if (isAutomotive) CANVAS_SIZE_AUTOMOTIVE else CANVAS_SIZE_PHONE

    /** Device-profile check shared by [detectMode] and [resolveCanvasSize] (orientation-independent). */
    fun isAutomotiveProfile(activity: Activity, forceEx5Profile: Boolean, detectedUserId: Int): Boolean {
        val cfg = activity.resources.configuration
        return forceEx5Profile ||
            isGeelyEx5Device(detectedUserId = detectedUserId) ||
            isAutomotiveOrLargeScreen(
                hasAutomotiveFeature = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE),
                smallestScreenWidthDp = cfg.smallestScreenWidthDp,
                screenWidthDp = cfg.screenWidthDp
            )
    }

    /** Canvas size for the runtime, chosen once at startup from the device profile. */
    fun resolveCanvasSize(activity: Activity, forceEx5Profile: Boolean, detectedUserId: Int): Int {
        val automotive = isAutomotiveProfile(activity, forceEx5Profile, detectedUserId)
        val size = canvasSizeFor(automotive)
        Log.i(TAG, "canvas profile=${if (automotive) "AUTOMOTIVE" else "PHONE"} canvas=${size}x$size")
        return size
    }

    /** Landscape from the real window bounds (not Configuration, which can lag a rotation). */
    fun isWindowLandscape(windowWidthPx: Int, windowHeightPx: Int): Boolean = windowWidthPx > windowHeightPx

    /** Mode detection for a live activity (also honours the forced EX5 setting / EX5 user 11). */
    fun detectMode(activity: Activity, forceEx5Profile: Boolean, detectedUserId: Int): SafeAreaMode {
        val automotive = isAutomotiveProfile(activity, forceEx5Profile, detectedUserId)
        val win = windowSize(activity)
        val landscape = if (win.x > 0 && win.y > 0) {
            isWindowLandscape(win.x, win.y)
        } else {
            activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
        return resolveMode(automotive, landscape)
    }

    @Suppress("DEPRECATION")
    private fun realDisplaySize(activity: Activity): Point {
        val p = Point()
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display else activity.windowManager.defaultDisplay
        display?.getRealSize(p)
        if (p.x <= 0 || p.y <= 0) {
            val dm = activity.resources.displayMetrics
            p.set(dm.widthPixels, dm.heightPixels)
        }
        return p
    }

    private fun windowSize(activity: Activity): Point {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = activity.windowManager.currentWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) return Point(b.width(), b.height())
        }
        val decor = activity.window?.decorView
        if (decor != null && decor.width > 0 && decor.height > 0) return Point(decor.width, decor.height)
        val dm = activity.resources.displayMetrics
        return Point(dm.widthPixels, dm.heightPixels)
    }

    /** Full calculation from live WindowInsets; returns the padding Rect (px) and logs one line. */
    fun computeForInsets(
        activity: Activity,
        windowInsets: WindowInsetsCompat,
        forceEx5Profile: Boolean,
        detectedUserId: Int
    ): Pair<SafeAreaMode, Rect> {
        val mode = detectMode(activity, forceEx5Profile, detectedUserId)
        val barsI = windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
        val cutI = windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())
        val bars = SafeAreaPaddingPx(barsI.left, barsI.top, barsI.right, barsI.bottom)
        val cutout = SafeAreaPaddingPx(cutI.left, cutI.top, cutI.right, cutI.bottom)
        val real = realDisplaySize(activity)
        val win = windowSize(activity)
        val applied = computeAppliedPadding(
            mode = mode,
            bars = bars,
            cutout = cutout,
            density = activity.resources.displayMetrics.density,
            windowHeightPx = win.y,
            realDisplayHeightPx = real.y
        )
        val line = "mode=$mode real=${real.x}x${real.y} win=${win.x}x${win.y} " +
            "insets=$bars appliedPadding=$applied"
        logOnce(activity, line)
        return mode to applied.toRect()
    }

    private val lastLogged = java.util.WeakHashMap<Activity, String>()

    private fun logOnce(activity: Activity, line: String) {
        synchronized(lastLogged) {
            if (lastLogged[activity] == line) return
            lastLogged[activity] = line
        }
        Log.i(TAG, line)
    }

    /**
     * Applies the automatic safe area as padding on [rootView] (re-evaluated on every insets
     * dispatch, i.e. on rotation / bar changes). When [hudView] is provided, [SafeAreaMode.PHONE_LANDSCAPE]
     * keeps [rootView] full-bleed (0 padding) and routes safe-area padding to [hudView] so the
     * video SurfaceView spans edge-to-edge while HUD/Gear stay clear of cutouts and rounded edges.
     * [SafeAreaMode.AUTO_LANDSCAPE] (Geely EX5) and [SafeAreaMode.PHONE_PORTRAIT] remain unchanged.
     */
    fun applyToActivity(
        activity: Activity,
        rootView: View,
        forceEx5Profile: Boolean,
        detectedUserId: Int,
        overrideOrientation: Boolean = true,
        hudView: View? = null,
        onApplied: ((SafeAreaMode, Rect) -> Unit)? = null
    ) {
        if (overrideOrientation) {
            val lockLandscape = forceEx5Profile || isGeelyEx5Device(detectedUserId = detectedUserId)
            activity.requestedOrientation = if (lockLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
            val (mode, pad) = computeForInsets(activity, windowInsets, forceEx5Profile, detectedUserId)
            val (rootPad, hudPad) = if (hudView != null) {
                resolveContainerPaddings(mode, SafeAreaPaddingPx(pad.left, pad.top, pad.right, pad.bottom))
            } else {
                SafeAreaPaddingPx(pad.left, pad.top, pad.right, pad.bottom) to SafeAreaPaddingPx(0, 0, 0, 0)
            }
            if (view.paddingLeft != rootPad.left || view.paddingTop != rootPad.top ||
                view.paddingRight != rootPad.right || view.paddingBottom != rootPad.bottom
            ) {
                view.setPadding(rootPad.left, rootPad.top, rootPad.right, rootPad.bottom)
            }
            if (hudView != null && (hudView.paddingLeft != hudPad.left || hudView.paddingTop != hudPad.top ||
                    hudView.paddingRight != hudPad.right || hudView.paddingBottom != hudPad.bottom)
            ) {
                hudView.setPadding(hudPad.left, hudPad.top, hudPad.right, hudPad.bottom)
            }
            onApplied?.invoke(mode, pad)
            windowInsets
        }
        ViewCompat.requestApplyInsets(rootView)
    }
}
