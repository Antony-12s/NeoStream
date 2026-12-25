package com.neostream.app.engine

internal object Upscale {
    fun gain(level: Int, sourceHeight: Int, hot: Boolean): Float {
        if (hot || sourceHeight <= 0 || level == 0) return 0f
        val base = when {
            sourceHeight < 480 -> 0.18f
            sourceHeight < 720 -> 0.30f
            else -> 0.52f
        }
        return if (level == 2) base * 1.5f else base
    }

    fun useFullHdBuffer(w: Int, h: Int, eco: Boolean, level: Int) =
        eco && level != 0 && w >= 1920 && h >= 1080
}
