package com.neostream.app.ui

import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.Locale

/** Called on IO while playing or inspecting the HUD. Never add RSS of shared libraries. */
internal class RuntimeMeter {
    private var previous = emptyMap<String,Long>()
    private var last = 0L
    private val hz = Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1)
    private val cores = Os.sysconf(OsConstants._SC_NPROCESSORS_ONLN).coerceAtLeast(1)

    fun read(): String {
        val now = SystemClock.elapsedRealtime()
        val times = mutableMapOf<String,Long>()
        var pss = 0L
        var measured = 0
        File("/proc").listFiles()?.forEach { dir ->
            if (dir.name.toIntOrNull() == null) return@forEach
            runCatching {
                if (Os.stat(dir.path).st_uid != Process.myUid()) return@forEach
                val stat = File(dir,"stat").readText().substringAfterLast(") ").split(' ')
                times[dir.name + "/" + stat[19]] = stat[11].toLong() + stat[12].toLong()
                val kb = File(dir,"smaps_rollup").useLines { lines ->
                    lines.first { it.startsWith("Pss:") }.substringAfter(':').trim().substringBefore(' ').toLong()
                }
                pss += kb
                measured++
            }
        }
        val samples = times.filterKeys { it in previous }
        val ticks = samples.entries.sumOf { (key,value) -> (value - previous.getValue(key)).coerceAtLeast(0L) }
        val cpu = if (samples.isEmpty() || now <= last) "…" else
            String.format(Locale.US,"%.1f%%",ticks * 100000.0 / hz / cores / (now-last))
        previous = times
        last = now
        val ram = if (measured > 0 && measured == times.size) "${pss/1024} MiB" else "—"
        return "CPU $cpu • PSS $ram • ${times.size} proc"
    }
}
