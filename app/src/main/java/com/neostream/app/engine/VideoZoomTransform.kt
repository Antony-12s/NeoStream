package com.neostream.app.engine

import com.neostream.app.model.VideoZoomMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure (Android-free) uniform center-crop & inverse touch-mapping math for [VideoZoomMode].
 *
 * Preserves aspect ratio strictly (no stretching) by cropping a centered rectangle of the
 * X11 framebuffer matching the destination SurfaceView aspect ratio, and maps SurfaceView
 * touch points inversely back into framebuffer normalized coordinates [0, 1] x [0, 1].
 */
object VideoZoomTransform {
    private const val STANDARD_VIDEO_ASPECT = 16f / 9f
    private const val CINEMA_VIDEO_ASPECT = 2.39f
    private const val MIN_FILL_ZOOM = 1.12f
    private const val MAX_FILL_ZOOM = 1.48f
    private const val MIN_CINEMA_ZOOM = 1.25f
    private const val MAX_CINEMA_ZOOM = 1.55f

    data class CropRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = (right - left).coerceAtLeast(1)
        val height: Int get() = (bottom - top).coerceAtLeast(1)
    }

    data class NormalizedViewport(
        val uMin: Float,
        val vMin: Float,
        val uMax: Float,
        val vMax: Float
    ) {
        fun mapTouch(surfaceNormX: Float, surfaceNormY: Float): Pair<Float, Float> {
            val fx = surfaceNormX.coerceIn(0f, 1f)
            val fy = surfaceNormY.coerceIn(0f, 1f)
            val u = (uMin + fx * (uMax - uMin)).coerceIn(0f, 1f)
            val v = (vMin + fy * (vMax - vMin)).coerceIn(0f, 1f)
            return u to v
        }

        companion object {
            val FULL = NormalizedViewport(0f, 0f, 1f, 1f)
        }
    }

    /**
     * Resolves the uniform center-crop zoom factor for [mode] given framebuffer dimensions.
     *
     * Examples on S20 FE landscape (2400x1080 -> 1600x720 framebuffer, aspect 2.2222):
     * - FIT:    1.000x (full 1600x720, zero crop)
     * - FILL:   1.250x (1280x576 crop -> removes 16:9 pillarboxes)
     * - CINEMA: 1.344x (1190x536 crop -> removes 2.35:1-2.39:1 4-sided windowboxing)
     */
    fun resolveZoomFactor(mode: VideoZoomMode, frameWidth: Int, frameHeight: Int): Float {
        if (mode == VideoZoomMode.FIT || frameWidth <= 0 || frameHeight <= 0) return 1.0f
        val aspect = frameWidth.toFloat() / frameHeight.toFloat()
        if (aspect <= 1.05f) return 1.0f // Never crop portrait views

        val fillRatio = if (aspect >= STANDARD_VIDEO_ASPECT) {
            aspect / STANDARD_VIDEO_ASPECT
        } else {
            STANDARD_VIDEO_ASPECT / aspect
        }
        val fillZoom = max(fillRatio, MIN_FILL_ZOOM).coerceAtMost(MAX_FILL_ZOOM)

        return when (mode) {
            VideoZoomMode.FIT -> 1.0f
            VideoZoomMode.FILL -> fillZoom
            VideoZoomMode.CINEMA -> {
                val cinemaHeightZoom = if (aspect >= STANDARD_VIDEO_ASPECT) {
                    CINEMA_VIDEO_ASPECT / STANDARD_VIDEO_ASPECT
                } else {
                    CINEMA_VIDEO_ASPECT / aspect
                }
                max(fillZoom, cinemaHeightZoom).coerceIn(MIN_CINEMA_ZOOM, MAX_CINEMA_ZOOM)
            }
        }
    }

    /**
     * Computes a centered [CropRect] inside [frameWidth]x[frameHeight] matching [viewWidth]x[viewHeight].
     */
    fun computeSourceCrop(
        mode: VideoZoomMode,
        frameWidth: Int,
        frameHeight: Int,
        viewWidth: Int = frameWidth,
        viewHeight: Int = frameHeight
    ): CropRect {
        val fw = frameWidth.coerceAtLeast(1)
        val fh = frameHeight.coerceAtLeast(1)
        val zoom = resolveZoomFactor(mode, fw, fh)
        if (zoom <= 1.001f) {
            return CropRect(0, 0, fw, fh)
        }

        val targetAspect = if (viewWidth > 0 && viewHeight > 0) {
            viewWidth.toFloat() / viewHeight.toFloat()
        } else {
            fw.toFloat() / fh.toFloat()
        }

        val minW = 64.coerceAtMost(fw)
        val minH = 64.coerceAtMost(fh)
        var cropW = (fw / zoom).roundToInt().coerceIn(minW, fw)
        if (cropW > 64) cropW = cropW and 0xFFFE
        var cropH = (cropW / targetAspect).roundToInt().coerceIn(minH, fh)
        if (cropH > 64) cropH = cropH and 0xFFFE

        if (cropH > fh) {
            cropH = if (fh > 64) fh and 0xFFFE else fh
            cropW = (cropH * targetAspect).roundToInt().coerceIn(minW, fw)
            if (cropW > 64) cropW = cropW and 0xFFFE
        }

        val left = ((fw - cropW) / 2).coerceAtLeast(0)
        val top = ((fh - cropH) / 2).coerceAtLeast(0)
        return CropRect(
            left = left,
            top = top,
            right = (left + cropW).coerceAtMost(fw),
            bottom = (top + cropH).coerceAtMost(fh)
        )
    }

    fun toNormalizedViewport(crop: CropRect, frameWidth: Int, frameHeight: Int): NormalizedViewport {
        if (frameWidth <= 0 || frameHeight <= 0) return NormalizedViewport.FULL
        return NormalizedViewport(
            uMin = (crop.left.toFloat() / frameWidth).coerceIn(0f, 1f),
            vMin = (crop.top.toFloat() / frameHeight).coerceIn(0f, 1f),
            uMax = (crop.right.toFloat() / frameWidth).coerceIn(0f, 1f),
            vMax = (crop.bottom.toFloat() / frameHeight).coerceIn(0f, 1f)
        )
    }

    fun canUseHardwareScaler(
        crop: CropRect,
        viewWidth: Int,
        viewHeight: Int,
        tolerance: Float = 0.02f
    ): Boolean {
        if (viewWidth <= 0 || viewHeight <= 0 || crop.width <= 0 || crop.height <= 0) return false
        val cropAspect = crop.width.toFloat() / crop.height.toFloat()
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        return abs(cropAspect - viewAspect) / viewAspect <= tolerance
    }
}
