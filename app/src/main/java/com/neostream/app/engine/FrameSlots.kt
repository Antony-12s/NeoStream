package com.neostream.app.engine

internal object FrameSlots {
    fun offset(version: Int, seq: Int, capacity: Int, bytes: Int): Int {
        val header = if (version == 3) 48 else 32
        if (version !in 1..3 || capacity <= header || seq <= 0 || seq and 1 != 0) return -1
        val size = (capacity - header) / version
        if (bytes !in 1..size || size * version != capacity - header) return -1
        return header + ((seq / 2 - 1) % version) * size
    }

    data class Damage(val x: Int, val y: Int, val w: Int, val h: Int)

    fun damage(last: Int, seq: Int, width: Int, height: Int,
               x: Int, y: Int, right: Int, bottom: Int): Damage? {
        if (last <= 0 || seq != last + 2 || x < 0 || y < 0 ||
            right <= x || bottom <= y || right > width || bottom > height) return null
        if (right-x == width && bottom-y == height) return null
        return Damage(x,y,right-x,bottom-y)
    }

    // Preserve fractional refresh intervals (24 fps on 60 Hz alternates 2 and 3).
    fun nextDue(previous: Long, now: Long, fps: Int): Long {
        val period = 1_000_000_000L / fps
        return if (previous == 0L || now - previous >= period || previous - now > period)
            now + period else previous + period
    }
}
