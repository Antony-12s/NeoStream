package com.neostream.app.ui

/**
 * Pure clamp math for the floating gear (btnFloatingGear).
 *
 * Absolute x in [safeLeft, rootWidth - safeRight - btnWidth],
 * absolute y in [safeTop, rootHeight - safeBottom - btnHeight];
 * returned as translation range relative to the view's current layout position.
 */
object GearClamp {
    data class Range(val minX: Float, val maxX: Float, val minY: Float, val maxY: Float)

    fun translationRange(
        rootWidth: Int,
        rootHeight: Int,
        safeLeft: Int,
        safeTop: Int,
        safeRight: Int,
        safeBottom: Int,
        btnWidth: Int,
        btnHeight: Int,
        layoutLeft: Int,
        layoutTop: Int
    ): Range {
        val absMinX = safeLeft.coerceAtLeast(0)
        val absMaxX = (rootWidth - safeRight.coerceAtLeast(0) - btnWidth).coerceAtLeast(absMinX)
        val absMinY = safeTop.coerceAtLeast(0)
        val absMaxY = (rootHeight - safeBottom.coerceAtLeast(0) - btnHeight).coerceAtLeast(absMinY)
        return Range(
            minX = (absMinX - layoutLeft).toFloat(),
            maxX = (absMaxX - layoutLeft).toFloat(),
            minY = (absMinY - layoutTop).toFloat(),
            maxY = (absMaxY - layoutTop).toFloat()
        )
    }
}
