package com.neostream.app.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Process as AndroidProcess
import android.system.Os
import android.os.SystemClock
import android.util.Log
import com.neostream.app.model.EngineState
import com.neostream.app.model.MediaStatsParser
import com.neostream.app.model.PlaybackTelemetry
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.InputStreamReader
import java.net.Inet4Address
import java.util.concurrent.TimeUnit

data class EngineDiagnostics(
    val engineState: EngineState,
    val manifestMode: String,
    val widevineTargetVersion: String,
    val userProfileLabel: String,
    val runtimeRootPath: String,
    val ldSoPath: String,
    val shimSoPath: String,
    val shimPresent: Boolean,
    val bridgePresent: Boolean,
    val firefoxPresent: Boolean,
    val xvfbPresent: Boolean,
    val widevinePresent: Boolean,
    val archiveBundled: Boolean,
    val lastExtractionMs: Long,
    val lastStartupMs: Long,
    val shmFramebufferPath: String,
    val shmAudioPath: String,
    val inputSocketPath: String,
    val inputSocketLengthBytes: Int,
    val enhancerStaged: Boolean,
    val lastError: String?
)

/**
 * Coordinates the real NeoStream Micro-Runtime lifecycle:
 *   libneostream_ld.so + LD_PRELOAD=libneostream_shim.so ->
 *     1. Xvfb (-fbdir SHM, -nolisten tcp, Zero Xvnc)
 *     2. PulseAudio (module-simple-protocol-unix AF_UNIX PCM, Zero TCP)
 *     3. libneostream_x11bridge.so (XDamage + XWD mmap -> neostream_fb0.shm + XTest input)
 *     4. Firefox ESR + Widevine CDM 4.10.3112.0 + neostream-enhancer.xpi
 *
 * Strictly Zero Debian, Zero proot, Zero Xvnc, Zero su, Zero android.media.MediaDrm.
 */
object MicroRuntimeManager {

    private const val TAG = "NeoStreamRuntime"
    /**
     * Default square Xvfb canvas (long edge of the Firefox viewport). The real size is picked per
     * device profile at startup (DisplaySafeAreaHelper: Phone = 1600, Automotive / Large = 1600 ceiling)
     * and passed to [startOrAttachEngine]; Xvfb, the x11bridge (reads the Xvfb screen size) and
     * PlayerActivity.resolveTargetViewport() all use that same value.
     */
    const val DEFAULT_CANVAS_SIZE = 1600

    /** Lower CPU priority for helper processes. Firefox inherits ordinary app scheduling. */
    private const val RUNTIME_NICE = 5

    /** After the user leaves PlayerActivity (Hub / Back), stop the whole runtime if not re-entered. */
    const val IDLE_SHUTDOWN_DELAY_MS = 10 * 60 * 1000L

    private const val UI_STATE_PREFIX = "[NS_UI_STATE]"
    private val lifecycleLock = Any()
    private val idleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val idleShutdownRunnable = Runnable {
        idleShutdownArmed = false
        Log.i(TAG, "Idle timer expired (${IDLE_SHUTDOWN_DELAY_MS / 60_000} min without PlayerActivity) -> stopEngine()")
        Thread({ stopEngine() }, "NeoStream-IdleShutdown").start()
    }

    @Volatile
    var activeCanvasSize: Int = DEFAULT_CANVAS_SIZE
        private set

    @Volatile
    private var idleShutdownArmed: Boolean = false

    /** SystemClock.uptimeMillis() at which the armed idle timer fires (0 = not armed). */
    @Volatile
    private var idleShutdownAtUptimeMs: Long = 0L

    /** Arms the ~10 min idle timer that calls [stopEngine] (re-arming resets it). */
    fun scheduleIdleShutdown(delayMs: Long = IDLE_SHUTDOWN_DELAY_MS) {
        idleHandler.removeCallbacks(idleShutdownRunnable)
        idleShutdownArmed = false
        idleShutdownAtUptimeMs = 0L
        if (!isEngineRunning()) return
        idleHandler.postDelayed(idleShutdownRunnable, delayMs)
        idleShutdownArmed = true
        idleShutdownAtUptimeMs = SystemClock.uptimeMillis() + delayMs
        Log.i(TAG, "Idle shutdown timer armed (${delayMs / 1000}s)")
    }

    /** Cancels the idle timer (PlayerActivity re-opened -> keep runtime for instant attach). */
    fun cancelIdleShutdown() {
        idleHandler.removeCallbacks(idleShutdownRunnable)
        if (idleShutdownArmed) {
            Log.i(TAG, "Idle shutdown timer cancelled (PlayerActivity re-opened)")
        }
        idleShutdownArmed = false
        idleShutdownAtUptimeMs = 0L
    }

    /**
     * Hub "▶ เล่นต่อได้ทันที (เหลือ M:SS)": the URL of the runtime parked behind the idle timer and
     * how long until it is released. Null when nothing is parked (not running / timer not armed).
     */
    fun parkedSession(): Pair<String, Long>? {
        val at = idleShutdownAtUptimeMs
        if (!idleShutdownArmed || at <= 0L || !isEngineRunning()) return null
        val url = lastLaunchedUrl.takeIf { it.isNotBlank() } ?: return null
        val remaining = (at - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        return url to remaining
    }

    @Volatile
    private var xvfbProcess: Process? = null

    @Volatile
    private var pulseProcess: Process? = null

    @Volatile
    private var bridgeProcess: Process? = null

    @Volatile
    private var firefoxProcess: Process? = null

    @Volatile
    private var lastState: EngineState = EngineState.READY

    @Volatile
    private var activeViewportWidth: Int = DEFAULT_CANVAS_SIZE

    @Volatile
    private var activeViewportHeight: Int = 640

    @Volatile
    private var lastLaunchedUrl: String = ""

    @Volatile
    private var lastExtractionMs: Long = 0L

    @Volatile
    private var lastStartupMs: Long = 0L

    @Volatile
    private var lastErrorMessage: String? = null

    @Volatile
    var onImeStateChanged: ((visible: Boolean) -> Unit)? = null

    @Volatile
    var onPlayerActiveChanged: ((active: Boolean) -> Unit)? = null

    @Volatile
    var onPlayerInterceptChanged: ((intercept: Boolean) -> Unit)? = null

    @Volatile
    var onTelemetryReceived: ((PlaybackTelemetry) -> Unit)? = null

    @Volatile
    var onMobileUiChanged: ((enabled: Boolean) -> Unit)? = null

    /** P1-4: content.js reported the page is rendered (not a raw spinner) or hit its 8 s fallback. */
    @Volatile
    var onPageReady: ((detail: String) -> Unit)? = null

    /**
     * P1-10 watchdog: a core process (Xvfb / X11Bridge / FirefoxESR) exited on its own while the
     * runtime was up. Never fired for [stopEngine] (idle timer, restart) or for PlayerActivity.onStop
     * (that only pauses + `capture:0`, nothing is killed).
     */
    @Volatile
    var onRuntimeProcessDied: ((name: String, exitCode: Int?) -> Unit)? = null

    /** True when the last [startOrAttachEngine] re-attached to an already running runtime. */
    @Volatile
    var lastStartWasInstantAttach: Boolean = false
        private set

    /** Bumped at every stop: a process exit from an older generation is an intentional stop. */
    @Volatile
    private var engineGeneration: Int = 0

    /** True only between a successful start and the next stop (startup failures are not "deaths"). */
    @Volatile
    private var watchdogArmed: Boolean = false

    private val watchedProcessNames = setOf("Xvfb", "X11Bridge", "FirefoxESR")

    fun updateActiveViewport(width: Int, height: Int) {
        activeViewportWidth = width.coerceIn(320, activeCanvasSize)
        activeViewportHeight = height.coerceIn(320, activeCanvasSize)
    }

    fun isProductionArchiveBundled(context: Context): Boolean {
        val manifest = MicroRuntimeExtractor.readBundledManifest(context) ?: return false
        return manifest.optString("mode") == "production" &&
            MicroRuntimeExtractor.resolveArchiveAssetPath(context, manifest) != null
    }

    fun isEngineRunning(): Boolean {
        return firefoxProcess?.isAlive == true && xvfbProcess?.isAlive == true
    }

    fun inspectDiagnostics(context: Context): EngineDiagnostics {
        val resolver = RuntimePathResolver.fromContext(context)
        val manifest = MicroRuntimeExtractor.readBundledManifest(context)
        val mode = manifest?.optString("mode", "placeholder_preview") ?: "placeholder_preview"
        val widevineVer = manifest?.optString("widevineVersion", "4.10.3112.0") ?: "4.10.3112.0"
        val archiveBundled = isProductionArchiveBundled(context)

        val shimPresent = resolver.shimSoFile.isFile
        val bridgePresent = resolver.x11BridgeFile.isFile
        val firefoxPresent = resolver.firefoxBinaryFile.isFile && resolver.ldSoFile.isFile
        val xvfbPresent = resolver.xvfbBinaryFile.isFile
        val widevinePresent = resolver.widevineCdmFile.isFile
        val enhancerStaged = resolver.extensionXpiFile.isFile ||
            File(resolver.extensionsDir, "neostream-enhancer/manifest.json").isFile

        val extractedMs = if (lastExtractionMs > 0L) lastExtractionMs
        else MicroRuntimeExtractor.readLastExtractionDurationMs(resolver)

        val computedState = when {
            isEngineRunning() -> EngineState.RUNNING
            firefoxPresent && widevinePresent && xvfbPresent -> EngineState.READY
            archiveBundled -> EngineState.READY
            lastState == EngineState.STOPPED -> EngineState.STOPPED
            else -> EngineState.PREVIEW_DEMO
        }

        return EngineDiagnostics(
            engineState = computedState,
            manifestMode = mode,
            widevineTargetVersion = widevineVer,
            userProfileLabel = resolver.userProfileLabel,
            runtimeRootPath = resolver.runtimeRoot.absolutePath,
            ldSoPath = resolver.ldSoFile.absolutePath,
            shimSoPath = resolver.shimSoFile.absolutePath,
            shimPresent = shimPresent,
            bridgePresent = bridgePresent,
            firefoxPresent = firefoxPresent,
            xvfbPresent = xvfbPresent,
            widevinePresent = widevinePresent,
            archiveBundled = archiveBundled,
            lastExtractionMs = extractedMs,
            lastStartupMs = lastStartupMs,
            shmFramebufferPath = "memfd:neostream_fb0 (RAM, via ${resolver.inputSocketFile.name})",
            shmAudioPath = resolver.shmAudioFile.absolutePath,
            inputSocketPath = resolver.inputSocketFile.absolutePath,
            inputSocketLengthBytes = resolver.inputSocketFile.absolutePath.toByteArray(Charsets.UTF_8).size,
            enhancerStaged = enhancerStaged,
            lastError = lastErrorMessage
        )
    }

    /** Last resolver used to (re)start the runtime: lets stopEngine() clean stale framebuffer files. */
    @Volatile
    private var lastResolver: RuntimePathResolver? = null

    fun prepareRuntimeWorkspace(context: Context): RuntimePathResolver {
        val resolver = RuntimePathResolver.fromContext(context)
        lastResolver = resolver
        resolver.ensureRuntimeDirectories()
        writeDynamicEtcConfigs(context, resolver)
        stageEnhancerFiles(context, resolver)
        return resolver
    }

    fun ensureRuntimeExtracted(
        context: Context,
        onProgress: ((percent: Int, entries: Int, currentName: String) -> Unit)? = null
    ): ExtractionResult {
        synchronized(lifecycleLock) {
            val resolver = RuntimePathResolver.fromContext(context)
            val result = MicroRuntimeExtractor.ensureExtracted(context, resolver, onProgress)
            if (result.durationMs > 0L) {
                lastExtractionMs = result.durationMs
            }
            return result
        }
    }

    private var activeHighRefresh = false

    fun startOrAttachEngine(
        context: Context,
        targetUrl: String,
        viewportWidth: Int,
        viewportHeight: Int,
        uiScalePercent: Int,
        mobileUiEnabled: Boolean = true,
        canvasSize: Int = DEFAULT_CANVAS_SIZE,
        highRefresh: Boolean = false,
        onStatus: ((String) -> Unit)? = null,
        onExtractProgress: ((percent: Int, entries: Int, currentName: String) -> Unit)? = null
    ): EngineState {
        synchronized(lifecycleLock) {
            val appCtx = context.applicationContext
            val resolver = prepareRuntimeWorkspace(appCtx)
            lastErrorMessage = null

            // Extract real Micro-Runtime on first launch if bundled in APK
            if (isProductionArchiveBundled(appCtx) && !MicroRuntimeExtractor.isExtractedAndUpToDate(appCtx, resolver)) {
                onStatus?.invoke("กำลังติดตั้งครั้งแรก โปรดรอสักครู่…")
                try {
                    val res = MicroRuntimeExtractor.ensureExtracted(appCtx, resolver, onExtractProgress)
                    lastExtractionMs = res.durationMs
                    Log.i(TAG, "Extracted Micro-Runtime: ${res.entriesExtracted} entries in ${res.durationMs} ms")
                } catch (t: Throwable) {
                    lastErrorMessage = "Extraction failed: ${t.message}"
                    Log.e(TAG, lastErrorMessage, t)
                    lastState = EngineState.STOPPED
                    return EngineState.STOPPED
                }
            }

            val canLaunchProduction = resolver.ldSoFile.isFile &&
                resolver.firefoxBinaryFile.isFile &&
                resolver.xvfbBinaryFile.isFile &&
                resolver.shimSoFile.isFile &&
                resolver.x11BridgeFile.isFile

            if (!canLaunchProduction) {
                lastState = EngineState.PREVIEW_DEMO
                return EngineState.PREVIEW_DEMO
            }

            val canvas = canvasSize.coerceIn(720, 2048) and 0xFFFE
            val safeW = (viewportWidth.coerceIn(320, canvas) and 0xFFFE)
            val safeH = (viewportHeight.coerceIn(320, canvas) and 0xFFFE)
            val bridgePort = 0 // Strictly Zero TCP ports; UI state flows via [NS_UI_STATE] stdout
            Log.i(TAG, "Canvas size selected: ${canvas}x$canvas (requested=$canvasSize, vp=${safeW}x${safeH})")

            // If engine is already running for the same URL + canvas, re-attach instantaneously (live resize handles orientation)
            lastStartWasInstantAttach = false
            if (isEngineRunning() && targetUrl == lastLaunchedUrl && canvas == activeCanvasSize && activeHighRefresh == highRefresh) {
                lastStartWasInstantAttach = true
                Log.i(TAG, "Micro-Firefox already running -> instant attach (canvas=${canvas}x$canvas, vp=${safeW}x${safeH}): $targetUrl")
                activeViewportWidth = safeW
                activeViewportHeight = safeH
                lastState = EngineState.RUNNING
                return EngineState.RUNNING
            }

            stopEngineLocked()
            val bootStartMs = System.currentTimeMillis()

            return try {
                writeDynamicEtcConfigs(appCtx, resolver)
                writePulseConfig(resolver)
                patchGlibcSetRobustList(resolver)
                ensureGlibcStubLibraries(resolver)
                FirefoxProfileConfigBuilder.syncProfileAndExtension(
                    context = appCtx,
                    resolver = resolver,
                    bridgePort = bridgePort,
                    initialUiScalePercent = uiScalePercent,
                    mobileUiEnabled = mobileUiEnabled,
                    highRefresh = highRefresh
                )
                cleanupStaleSocketsAndLocks(resolver)
                runCatching { Os.chmod(resolver.xdgRuntimeDir.absolutePath, 0x1C0) } // 0700
                runCatching { Os.chmod(resolver.pulseRuntimeDir.absolutePath, 0x1C0) } // 0700

                val logFile = resolver.engineLogFile
                EngineLog.open(logFile, "=== NeoStream Engine Start (canvas=${canvas}x${canvas}, vp=${safeW}x${safeH}) ===")
                activeCanvasSize = canvas
                activeHighRefresh = highRefresh
                val generation = engineGeneration

                // 1. Start headless Xvfb with the profile canvas (square) for live Portrait <-> Landscape resize
                onStatus?.invoke("กำลังเตรียมหน้าจอ…")
                // Flash I/O: Xvfb_screen0 -> RAM memfd inside the shim (Xvfb process only).
                val xvfbEnv = resolver.buildProcessEnvironment(safeW, safeH, uiScalePercent, resolver.xvfbBinaryFile) +
                    (RuntimePathResolver.ENV_XWD_MEMFD to "1")
                val xvfbTail = StringBuilder()
                val xvfb = startManagedProcess(
                    "Xvfb",
                    resolver.buildXvfbCommand(canvas, canvas),
                    resolver.homeDir,
                    xvfbEnv,
                    generation,
                    xvfbTail
                )
                xvfbProcess = xvfb

                if (!waitForFile(resolver.x11SocketFile, timeoutMs = 6_000L, proc = xvfb)) {
                    runCatching { Thread.sleep(250L) }
                    val exitCode = runCatching { xvfb.exitValue() }.getOrNull()
                    throw IllegalStateException(
                        "Xvfb failed to create X11 socket (alive=${xvfb.isAlive}, exit=$exitCode, out=${xvfbTail.toString().trim().take(300)})"
                    )
                }

                // 2. Start Zero-TCP PulseAudio (AF_UNIX simple-protocol -> neostream_audio.pcm)
                if (resolver.pulseAudioBinaryFile.isFile) {
                    onStatus?.invoke("กำลังเตรียมเสียง…")
                    val paEnv = resolver.buildProcessEnvironment(safeW, safeH, uiScalePercent, resolver.pulseAudioBinaryFile)
                    pulseProcess = startManagedProcess("PulseAudio", resolver.buildPulseAudioCommand(), resolver.homeDir, paEnv, generation)
                }

                // 3. Start Zero-TCP X11 SHM + Input Bridge (replaces Xvnc + Matchbox + xdotool)
                onStatus?.invoke("กำลังเชื่อมต่อภาพและการสัมผัส…")
                val brEnv = resolver.buildProcessEnvironment(safeW, safeH, uiScalePercent, resolver.x11BridgeFile)
                val bridge = startManagedProcess("X11Bridge", resolver.buildX11BridgeCommand(), resolver.homeDir, brEnv, generation)
                bridgeProcess = bridge
                // The framebuffer is a RAM memfd handed out over this socket ({"cmd":"fb_fd"}).
                waitForFile(resolver.inputSocketFile, timeoutMs = 4_000L, proc = bridge)

                // 4. Start Micro-Firefox ESR + Widevine CDM 4.10.3112.0
                onStatus?.invoke("กำลังเปิดบริการ…")
                val ffEnv = resolver.buildProcessEnvironment(safeW, safeH, uiScalePercent, resolver.firefoxBinaryFile)
                val ff = startManagedProcess(
                    "FirefoxESR",
                    resolver.buildLaunchCommand(targetUrl, safeW, safeH),
                    resolver.homeDir,
                    ffEnv,
                    generation
                )
                firefoxProcess = ff

                activeViewportWidth = safeW
                activeViewportHeight = safeH
                lastLaunchedUrl = targetUrl
                lastStartupMs = System.currentTimeMillis() - bootStartMs
                lastState = EngineState.RUNNING
                watchdogArmed = true
                Log.i(TAG, "Micro-Runtime started cleanly in ${lastStartupMs}ms (canvas=${canvas}x${canvas}, vp=${safeW}x${safeH}, helpers=+$RUNTIME_NICE firefox=inherited)")
                EngineState.RUNNING
            } catch (t: Throwable) {
                lastErrorMessage = t.message ?: t.javaClass.simpleName
                Log.e(TAG, "Failed to start Micro-Runtime: $lastErrorMessage", t)
                stopEngineLocked()
                lastState = EngineState.STOPPED
                EngineState.STOPPED
            }
        }
    }

    fun stopEngine() {
        synchronized(lifecycleLock) {
            stopEngineLocked()
        }
    }

    private fun stopEngineLocked() {
        Log.i(TAG, "Stopping NeoStream Micro-Runtime cleanly...")
        // Disarm the watchdog first: exits caused by this stop are intentional, not crashes.
        watchdogArmed = false
        engineGeneration++
        idleHandler.removeCallbacks(idleShutdownRunnable)
        idleShutdownArmed = false
        idleShutdownAtUptimeMs = 0L
        val procs = listOfNotNull(firefoxProcess, bridgeProcess, pulseProcess, xvfbProcess)
        procs.forEach { proc ->
            runCatching { proc.destroy() }
        }
        procs.forEach { proc ->
            runCatching {
                if (!proc.waitFor(700L, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
        firefoxProcess = null
        bridgeProcess = null
        pulseProcess = null
        xvfbProcess = null

        // Guarantee 0 lingering own-UID child processes (plugin-container, RDD, Utility, Xvfb, PulseAudio)
        reapOwnUidMicroRuntimeChildren()
        lastResolver?.let { deleteStaleFlashFramebuffers(it) }
        EngineLog.close()
        lastLaunchedUrl = ""
        lastState = EngineState.STOPPED
    }

    private fun reapOwnUidMicroRuntimeChildren() {
        val myPid = AndroidProcess.myPid()
        val targetTokens = listOf(
            "firefox-esr",
            "plugin-container",
            "libneostream_ld.so",
            "libneostream_x11bridge.so",
            "neostream_x11bridge",
            "Xvfb",
            "pulseaudio",
            "dbus-daemon",
            "xkbcomp"
        )
        runCatching {
            val procDir = File("/proc")
            procDir.listFiles()?.forEach { entry ->
                val pid = entry.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                val cmdFile = File(entry, "cmdline")
                val raw = runCatching { cmdFile.readBytes() }.getOrNull() ?: return@forEach
                if (raw.isEmpty()) return@forEach
                val cmdline = raw.toString(Charsets.UTF_8).replace('\u0000', ' ')
                if (targetTokens.any { cmdline.contains(it) }) {
                    runCatching { AndroidProcess.sendSignal(pid, AndroidProcess.SIGNAL_KILL) }
                }
            }
        }
    }

    private fun startManagedProcess(
        name: String,
        cmd: List<String>,
        workDir: File,
        env: Map<String, String>,
        generation: Int,
        captureBuf: StringBuilder? = null
    ): Process {
        val pb = ProcessBuilder(cmd)
        pb.directory(workDir)
        pb.environment().clear()
        pb.environment().putAll(env)
        pb.redirectErrorStream(true)
        // Avoid demoting the entire Firefox tree (including video decoders) at startup.
        // Keep stock Android cpusets and never request above-normal priority.
        val proc = if (name == "FirefoxESR") pb.start() else startWithNice(pb, name)
        Thread({
            var lineCount = 0
            try {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        if (line.isNotBlank() && !containsSensitiveToken(line)) {
                            val uiStateIdx = if (name == "FirefoxESR") line.indexOf(UI_STATE_PREFIX) else -1
                            if (uiStateIdx >= 0) {
                                val payload = line.substring(uiStateIdx + UI_STATE_PREFIX.length).trim()
                                dispatchUiStatePayload(payload)
                                line = reader.readLine()
                                continue
                            }
                            lineCount++
                            if (captureBuf != null && captureBuf.length < 1024) {
                                synchronized(captureBuf) {
                                    captureBuf.append(line).append(" | ")
                                }
                            }
                            if (name != "FirefoxESR" || lineCount <= 35 ||
                                line.contains("GMP", false) || line.contains("EME", false) ||
                                line.contains("Widevine", true) || line.contains("READY", false) ||
                                line.contains("error", true) || line.contains("fail", true)
                            ) {
                                Log.i(TAG, "[$name] $line")
                            }
                            EngineLog.append("[$name] $line")
                        }
                        line = reader.readLine()
                    }
                }
            } catch (_: Throwable) {
            }
            val exitCode = runCatching { proc.waitFor() }.getOrNull()
            Log.i(TAG, "[$name] process exited exit=$exitCode (lines=$lineCount)")
            EngineLog.append("[$name] process exited exit=$exitCode")
            EngineLog.flush()
            // P1-10: unexpected death of a core process while the runtime was up -> notify the UI.
            if (name in watchedProcessNames && watchdogArmed && generation == engineGeneration) {
                watchdogArmed = false // report once per runtime generation
                lastState = EngineState.STOPPED
                Log.w(TAG, "[WATCHDOG] $name died unexpectedly (exit=$exitCode) -> requesting auto-recovery")
                EngineLog.append("[WATCHDOG] $name died unexpectedly (exit=$exitCode)")
                onRuntimeProcessDied?.invoke(name, exitCode)
            }
        }, "NeoStream-Log-$name").apply {
            isDaemon = true
            start()
        }
        return proc
    }

    /**
     * Forks [pb] while the calling thread runs at nice +[RUNTIME_NICE]: the child (and every process
     * it spawns) inherits that nice value. Raising nice on our own
     * thread needs no privilege, stays below THREAD_PRIORITY_BACKGROUND (no cgroup change) and the
     * thread's original priority is restored right after fork. Never blocks the launch on failure.
     */
    private fun startWithNice(pb: ProcessBuilder, name: String): Process {
        val tid = AndroidProcess.myTid()
        val previous = runCatching { AndroidProcess.getThreadPriority(tid) }.getOrNull()
        val lowered = runCatching { AndroidProcess.setThreadPriority(RUNTIME_NICE) }.isSuccess
        try {
            return pb.start()
        } finally {
            if (lowered && previous != null) {
                runCatching { AndroidProcess.setThreadPriority(previous) }
            }
            Log.i(TAG, "[$name] launched with nice=${if (lowered) "+$RUNTIME_NICE" else "default"}")
        }
    }

    private fun dispatchUiStatePayload(rawPayload: String) {
        // Firefox devtools.console.stdout.content wraps console.log strings in quotes
        val payload = rawPayload.trim().removeSuffix("\"").trim()
        when {
            payload.startsWith("PAGE_READY") -> {
                val detail = payload.removePrefix("PAGE_READY").trim().trim('"')
                Log.i(TAG, "[UI_STATE] PAGE_READY $detail")
                EngineLog.append("[UI_STATE] PAGE_READY $detail")
                onPageReady?.invoke(detail)
            }
            payload.startsWith("IME_SHOW") -> {
                Log.i(TAG, "[UI_STATE] $payload")
                EngineLog.append("[UI_STATE] $payload")
                onImeStateChanged?.invoke(true)
            }
            payload.startsWith("IME_HIDE") -> {
                Log.i(TAG, "[UI_STATE] $payload")
                EngineLog.append("[UI_STATE] $payload")
                onImeStateChanged?.invoke(false)
            }
            payload.startsWith("PLAYER_ACTIVE=") -> {
                val value = payload.substringAfter("PLAYER_ACTIVE=").trim().trim('"')
                val active = value.startsWith("true", ignoreCase = true)
                Log.i(TAG, "[UI_STATE] PLAYER_ACTIVE=$active")
                EngineLog.append("[UI_STATE] PLAYER_ACTIVE=$active")
                onPlayerActiveChanged?.invoke(active)
            }
            payload.startsWith("PLAYER_INTERCEPT=") -> {
                val value = payload.substringAfter("PLAYER_INTERCEPT=").trim().trim('"')
                val intercept = value.startsWith("true", ignoreCase = true)
                Log.i(TAG, "[UI_STATE] PLAYER_INTERCEPT=$intercept")
                EngineLog.append("[UI_STATE] PLAYER_INTERCEPT=$intercept")
                onPlayerInterceptChanged?.invoke(intercept)
            }
            payload.startsWith("MOBILE_UI=") -> {
                val on = payload.substringAfter("MOBILE_UI=").trim().trim('"').startsWith("on", ignoreCase = true)
                Log.i(TAG, "[UI_STATE] MOBILE_UI=$on")
                EngineLog.append("[UI_STATE] MOBILE_UI=$on")
                onMobileUiChanged?.invoke(on)
            }
            payload.startsWith("FS_GUARD") -> {
                Log.i(TAG, "[UI_STATE] $payload")
                EngineLog.append("[UI_STATE] $payload")
            }
            payload.startsWith("MEDIA_EVENT=") -> {
                val event = payload.substringAfter('=')
                if (com.neostream.app.BuildConfig.DEBUG &&
                    Regex("[a-z]{4,10}(,-?[0-9]{1,15}){11}").matches(event)) {
                    Log.i("LumaEvent",event)
                }
            }
            payload.startsWith("TELEMETRY=") -> {
                val rawJson = payload.substringAfter("TELEMETRY=").trim()
                    .removeSuffix("\"")
                    .replace("\\\"", "\"")
                MediaStatsParser.parseTelemetryJson(rawJson)?.let { telemetry ->
                    onTelemetryReceived?.invoke(telemetry)
                }
            }
        }
    }

    private fun containsSensitiveToken(line: String): Boolean {
        val low = line.lowercase()
        return low.contains("cookie:") || low.contains("set-cookie") ||
            low.contains("authorization:") || low.contains("password=")
    }

    /**
     * P1-12: engine.log keeps one BufferedWriter open per runtime start instead of opening and
     * closing a FileWriter for every line. Flushed at most every ~1.5 s (and on process exit /
     * stop), capped at 512 KB like before.
     */
    private object EngineLog {
        private const val MAX_BYTES = 512 * 1024L
        private const val FLUSH_INTERVAL_MS = 1_500L
        private val lock = Any()
        private var writer: BufferedWriter? = null
        private var bytesWritten = 0L
        private var lastFlushMs = 0L

        fun open(file: File, header: String) = synchronized(lock) {
            closeLocked()
            runCatching {
                writer = BufferedWriter(FileWriter(file, false), 16 * 1024)
                bytesWritten = 0L
                lastFlushMs = SystemClock.uptimeMillis()
            }
            appendLocked(header)
            flushLocked()
        }

        fun append(line: String) = synchronized(lock) { appendLocked(line) }

        fun flush() = synchronized(lock) { flushLocked() }

        fun close() = synchronized(lock) { closeLocked() }

        private fun appendLocked(line: String) {
            val w = writer ?: return
            if (bytesWritten >= MAX_BYTES) return
            runCatching {
                w.write(line)
                w.newLine()
                bytesWritten += line.length + 1
                val now = SystemClock.uptimeMillis()
                if (now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                    w.flush()
                    lastFlushMs = now
                }
            }
        }

        private fun flushLocked() {
            runCatching { writer?.flush() }
            lastFlushMs = SystemClock.uptimeMillis()
        }

        private fun closeLocked() {
            runCatching { writer?.flush() }
            runCatching { writer?.close() }
            writer = null
        }
    }

    private fun waitForFile(target: File, timeoutMs: Long, proc: Process): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (target.exists()) return true
            if (!proc.isAlive) return false
            try {
                Thread.sleep(60L)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return target.exists()
    }

    private fun cleanupStaleSocketsAndLocks(resolver: RuntimePathResolver) {
        listOf(
            File(resolver.tmpDir, ".X${RuntimePathResolver.DISPLAY_NUMBER}-lock"),
            File(resolver.tmpDir, ".tX${RuntimePathResolver.DISPLAY_NUMBER}-lock"),
            resolver.x11SocketFile,
            resolver.inputSocketFile,
            resolver.xwdFdSocketFile,
            resolver.shmAudioFile,
            resolver.pulseNativeSocketFile,
            File(resolver.profileDir, "lock"),
            File(resolver.profileDir, ".parentlock")
        ).forEach { f ->
            runCatching { if (f.exists()) f.delete() }
        }
        deleteStaleFlashFramebuffers(resolver)
        purgeProfileJunk(resolver)
    }

    /** Removes neostream_fb0.shm / Xvfb_screen0 left on /data by builds before the memfd change. */
    private fun deleteStaleFlashFramebuffers(resolver: RuntimePathResolver) {
        resolver.staleFlashFramebufferFiles.forEach { f ->
            runCatching {
                if (f.exists() && f.delete()) Log.i(TAG, "Removed stale flash framebuffer ${f.name}")
            }
        }
    }

    /**
     * Removes regenerable Firefox junk only: `cache2`, `safebrowsing`, `thumbnails`.
     * Never touches `cookies.sqlite`, `storage/`, `prefs.js` or engine log files.
     */
    fun maintain(context: Context, switchProfile: Boolean) = synchronized(lifecycleLock) {
        stopEngineLocked()
        val r = RuntimePathResolver.fromContext(context)
        if (switchProfile) {
            for (dir in listOf(File(r.runtimeRoot, "home/visitor"), File(r.tmpDir, "visitor-cache"))) {
                check(dir.canonicalFile == dir.absoluteFile)
                if (dir.exists()) java.nio.file.Files.walk(dir.toPath()).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) }
                }
            }
            check(Sessions.prefs(context).edit().putBoolean("guest", !Sessions.guest(context)).commit())
            check(context.getSharedPreferences("visitor_options", 0).edit().clear().commit())
        } else purgeProfileJunk(r)
        Unit
    }

    private fun purgeProfileJunk(resolver: RuntimePathResolver) {
        val junkNames = listOf("cache2", "safebrowsing", "thumbnails")
        val roots = mutableListOf(resolver.profileDir)
        // Firefox may place its local cache under $XDG_CACHE_HOME/mozilla/firefox/<profile>/
        File(resolver.xdgCacheDir, "mozilla/firefox").listFiles()
            ?.filter { it.isDirectory }
            ?.let { roots.addAll(it) }
        for (root in roots) {
            for (name in junkNames) {
                val dir = File(root, name)
                runCatching { if (dir.isDirectory) dir.deleteRecursively() }
            }
        }
    }

    private fun writeDynamicEtcConfigs(context: Context, resolver: RuntimePathResolver) {
        val dnsList = mutableListOf<String>()
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeNet = cm?.activeNetwork
            val props = if (activeNet != null) cm.getLinkProperties(activeNet) else null
            props?.dnsServers?.forEach { addr ->
                if (addr is Inet4Address) {
                    val host = addr.hostAddress
                    if (!host.isNullOrBlank() && host != "127.0.0.1" && host !in dnsList) {
                        dnsList.add(host)
                    }
                }
            }
        }
        if ("1.1.1.1" !in dnsList) dnsList.add("1.1.1.1")
        if ("8.8.8.8" !in dnsList) dnsList.add("8.8.8.8")
        HashedFileWriter.writeTextIfChanged(resolver.resolvConfFile, dnsList.joinToString("\n") { "nameserver $it" } + "\n")

        HashedFileWriter.writeTextIfChanged(resolver.hostsFile, "127.0.0.1 localhost\n::1 localhost\n")

        // P1-8: grayscale AA (rgba=none) + hintslight so text upscaled onto the car display has no
        // colour fringes. Stock 51-local.conf includes these family preferences.
        HashedFileWriter.writeTextIfChanged(File(resolver.fontsConfigDir, "local.conf"), FONTCONFIG_LOCAL_CONF)

        // Write non-root Android /proc fallbacks read by libneostream_shim.so on EACCES
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val statText = buildString {
            appendLine("cpu  1000 0 1000 100000 0 0 0 0 0 0")
            for (i in 0 until cores) {
                appendLine("cpu$i 200 0 200 25000 0 0 0 0 0 0")
            }
            appendLine("intr 10000")
            appendLine("ctxt 50000")
            appendLine("btime 1700000000")
            appendLine("processes 1000")
            appendLine("procs_running 1")
            appendLine("procs_blocked 0")
        }
        HashedFileWriter.writeTextIfChanged(File(resolver.procFakesDir, "stat"), statText)
        HashedFileWriter.writeTextIfChanged(File(resolver.procFakesDir, "loadavg"), "0.15 0.12 0.10 1/200 1000\n")
        HashedFileWriter.writeTextIfChanged(File(resolver.procFakesDir, "uptime"), "3600.00 14400.00\n")
        HashedFileWriter.writeTextIfChanged(File(resolver.procFakesDir, "vmstat"), "nr_free_pages 524288\nnr_active_anon 65536\n")
        HashedFileWriter.writeTextIfChanged(File(resolver.procFakesDir, "version"), "Linux version 6.1.0-neostream #1 SMP PREEMPT aarch64\n")
    }

    private val FONTCONFIG_LOCAL_CONF = """
        <?xml version="1.0"?>
        <!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
        <!-- NeoStream (P1-8): grayscale antialiasing + slight hinting for upscaled car displays. -->
        <fontconfig>
          <alias binding="strong">
            <family>sans-serif</family>
            <prefer><family>Inter</family><family>Noto Sans Thai</family><family>Waree</family></prefer>
          </alias>
          <match target="font">
            <edit name="antialias" mode="assign"><bool>true</bool></edit>
            <edit name="rgba" mode="assign"><const>none</const></edit>
            <edit name="hinting" mode="assign"><bool>true</bool></edit>
            <edit name="hintstyle" mode="assign"><const>hintslight</const></edit>
            <edit name="lcdfilter" mode="assign"><const>lcdnone</const></edit>
          </match>
        </fontconfig>
    """.trimIndent() + "\n"

    private fun writePulseConfig(resolver: RuntimePathResolver) {
        resolver.pulseConfigFile.parentFile?.mkdirs()
        val pa = """
            load-module module-native-protocol-unix socket=${resolver.pulseNativeSocketFile.absolutePath} auth-anonymous=1
            load-module module-null-sink sink_name=neostream_sink sink_properties=device.description=NeoStreamAudio format=s16le rate=48000 channels=2
            set-default-sink neostream_sink
            load-module module-simple-protocol-unix rate=48000 format=s16le channels=2 source=neostream_sink.monitor record=true socket=${resolver.shmAudioFile.absolutePath}
        """.trimIndent() + "\n"
        HashedFileWriter.writeTextIfChanged(resolver.pulseConfigFile, pa)
    }

    /**
     * glibc's start_thread() and __libc_fork() invoke set_robust_list (99) via inline svc #0
     * while all signals (including SIGSYS) are blocked in the child thread mask. On Android 13
     * app seccomp, that forces kernel SIG_DFL -> exit=159 before LD_PRELOAD sigsys_handler can run.
     * Replace those two inline svc #0 instructions with `mov x0, #-38` (-ENOSYS).
     */
    private fun patchGlibcSetRobustList(resolver: RuntimePathResolver) {
        val patterns = listOf(
            // start_thread: mov x8, #0x63; add x0, x0, #0xe0; svc #0
            byteArrayOf(0x68, 0x0c, 0x80.toByte(), 0xd2.toByte(), 0x00, 0x80.toByte(), 0x03, 0x91.toByte(), 0x01, 0x00, 0x00, 0xd4.toByte()),
            // __libc_fork: mov x8, #0x63; stp x0, x0, [x6, #0xd8]; svc #0
            byteArrayOf(0x68, 0x0c, 0x80.toByte(), 0xd2.toByte(), 0xc0.toByte(), 0x80.toByte(), 0x0d, 0xa9.toByte(), 0x01, 0x00, 0x00, 0xd4.toByte())
        )
        val movX0Enosys = byteArrayOf(0xa0.toByte(), 0x04, 0x80.toByte(), 0x92.toByte())
        val candidates = listOf(
            File(resolver.runtimeRoot, "lib/aarch64-linux-gnu/libc.so.6"),
            File(resolver.runtimeRoot, "usr/lib/aarch64-linux-gnu/libc.so.6")
        )
        for (libc in candidates) {
            if (!libc.isFile || !libc.canWrite()) continue
            runCatching {
                val data = libc.readBytes()
                var patched = 0
                for (pat in patterns) {
                    var i = 0
                    while (i <= data.size - pat.size) {
                        var match = true
                        for (j in pat.indices) {
                            if (data[i + j] != pat[j]) { match = false; break }
                        }
                        if (match) {
                            System.arraycopy(movX0Enosys, 0, data, i + 8, 4)
                            patched++
                            i += pat.size
                        } else {
                            i++
                        }
                    }
                }
                if (patched > 0) {
                    libc.writeBytes(data)
                    Log.i(TAG, "Patched $patched set_robust_list svc sites in ${libc.name}")
                }
            }
        }
    }

    /**
     * Firefox GMPChild::RecvPreloadLibs() calls PR_LoadLibrary("librt.so.1") and aborts with
     * MOZ_CRASH("Couldn't load lib needed by media plugin") if missing. In glibc 2.34+,
     * librt.so.1 / libdl.so.2 / libpthread.so.0 are empty compatibility stubs merged into libc.so.6.
     */
    private fun ensureGlibcStubLibraries(resolver: RuntimePathResolver) {
        val libDl = File(resolver.runtimeRoot, "usr/lib/aarch64-linux-gnu/libdl.so.2")
        if (!libDl.isFile) return
        val targets = listOf(
            File(resolver.runtimeRoot, "usr/lib/aarch64-linux-gnu/librt.so.1"),
            File(resolver.runtimeRoot, "lib/aarch64-linux-gnu/librt.so.1")
        )
        for (dst in targets) {
            if (!dst.isFile) {
                runCatching {
                    dst.parentFile?.mkdirs()
                    libDl.copyTo(dst, overwrite = false)
                    dst.setReadable(true, false)
                    dst.setExecutable(true, false)
                    Log.i(TAG, "Provisioned glibc compat stub ${dst.absolutePath}")
                }
            }
        }
    }

    private fun stageEnhancerFiles(context: Context, resolver: RuntimePathResolver) {
        val destDir = File(resolver.extensionsDir, "neostream-enhancer")
        if (!destDir.exists()) destDir.mkdirs()
        val files = listOf("manifest.json", "touch_friendly.css", "content.js", "background.js")
        for (name in files) {
            runCatching {
                val bytes = context.assets.open("extensions/neostream-enhancer/$name").use { it.readBytes() }
                HashedFileWriter.writeIfChanged(File(destDir, name), bytes)
            }
        }
    }
}
