package com.neostream.app.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-TCP Direct Audio Engine (AF_UNIX / FIFO PCM -> Android AudioTrack + Audio Focus).
 *
 * Avoids PulseAudio TCP ports completely. Connects over local AF_UNIX socket
 * (`module-simple-protocol-unix` at `$NEOSTREAM_ROOT/dev/shm/neostream_audio.pcm`),
 * with FIFO FileInputStream fallback, streaming 48kHz 16-bit signed LE stereo PCM
 * directly into Android `AudioTrack` (`USAGE_MEDIA`, `CONTENT_TYPE_MOVIE`).
 */
class DirectAudioEngine(
    private val context: Context,
    private val pcmPath: File,
    /** transient = AUDIOFOCUS_LOSS_TRANSIENT (system will hand focus back), false = permanent LOSS. */
    private val onAudioFocusLost: (transient: Boolean) -> Unit,
    private val onAudioFocusGained: () -> Unit
) {
    enum class FocusResult { GRANTED, DELAYED, FAILED }

    companion object {
        private const val TAG = "NeoStreamAudio"
        const val SAMPLE_RATE_HZ = 48_000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_STEREO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val CHUNK_BYTES = 3_840 // ~20ms at 48kHz 16-bit stereo
        private const val BYTES_PER_FRAME = 4 // 16-bit stereo
        private const val BYTES_PER_MS = SAMPLE_RATE_HZ * BYTES_PER_FRAME / 1000 // 192

        // ---- P1-3 A/V backlog controller (bytes still queued in the AF_UNIX socket) ----
        /** Start trimming once the socket backlog stays above ~80 ms ... */
        private const val BACKLOG_HIGH_BYTES = 80 * BYTES_PER_MS
        /** ... and stop once it is back at ~60 ms (middle of the 40-80 ms target band). */
        private const val BACKLOG_TARGET_BYTES = 60 * BYTES_PER_MS
        /** Consecutive over-high reads before trimming starts (ignores one-off bursts). */
        private const val BACKLOG_HIGH_STREAK = 6
        /** At most ~5 ms dropped per 20 ms chunk, with 1 ms fades: inaudible, never a jump. */
        private const val TRIM_MAX_BYTES_PER_CHUNK = 5 * BYTES_PER_MS
        private const val FADE_FRAMES = SAMPLE_RATE_HZ / 1000 // 1 ms
        private const val AV_LOG_INTERVAL_MS = 15_000L
    }

    /** Last measured AF_UNIX socket backlog (bytes not yet read from PulseAudio). */
    @Volatile
    var lastBacklogBytes: Int = 0
        private set

    /** Total PCM bytes dropped by the backlog controller since start. */
    @Volatile
    var trimmedBytesTotal: Long = 0L
        private set

    /** Audio queued inside AudioTrack (written - presented frames via getTimestamp), ms. */
    @Volatile
    var trackQueuedMs: Float = 0f
        private set

    val lastBacklogMs: Float get() = lastBacklogBytes / BYTES_PER_MS.toFloat()

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val bytesStreamed = AtomicLong(0L)
    private var readerThread: Thread? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var activeUnixSocket: LocalSocket? = null
    private var focusRequest: AudioFocusRequest? = null
    private val focusLock = Any()

    /** True only while we actually hold AUDIOFOCUS_GAIN. */
    @Volatile
    var hasAudioFocus: Boolean = false
        private set

    /** True between AUDIOFOCUS_REQUEST_DELAYED and the AUDIOFOCUS_GAIN callback (stay muted). */
    @Volatile
    var isFocusPending: Boolean = false
        private set

    /** Volume the AudioTrack must use; also applied when the track is (re)created. */
    @Volatile
    private var targetVolume: Float = 0f

    val isConnected: Boolean get() = connected.get()
    val totalBytesStreamed: Long get() = bytesStreamed.get()

    private fun applyVolume(v: Float) {
        targetVolume = v
        runCatching { audioTrack?.setVolume(v) }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Permanent loss (car radio / Bluetooth music): drop the stale request so the next
                // requestAudioFocus() (onResume / Play) registers a fresh one and restores volume.
                synchronized(focusLock) {
                    hasAudioFocus = false
                    isFocusPending = false
                    focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
                    focusRequest = null
                }
                applyVolume(0f)
                Log.i(TAG, "AUDIOFOCUS_LOSS (permanent) -> muted, request abandoned")
                onAudioFocusLost(false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                applyVolume(0f)
                Log.i(TAG, "AUDIOFOCUS_LOSS_TRANSIENT -> muted")
                onAudioFocusLost(true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                applyVolume(0.25f)
                Log.i(TAG, "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck 0.25")
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                isFocusPending = false
                applyVolume(1.0f)
                Log.i(TAG, "AUDIOFOCUS_GAIN -> volume 1.0")
                onAudioFocusGained()
            }
        }
    }

    /**
     * (Re)requests AUDIOFOCUS_GAIN. Safe to call repeatedly (onResume, Play, MediaSession onPlay):
     * - already holding focus -> just make sure volume is back to 1.0
     * - GRANTED -> volume 1.0
     * - DELAYED -> stay muted until the AUDIOFOCUS_GAIN callback
     * - FAILED  -> stay muted
     */
    fun requestAudioFocus(reason: String = ""): FocusResult {
        synchronized(focusLock) {
            if (hasAudioFocus && focusRequest != null) {
                applyVolume(1.0f)
                return FocusResult.GRANTED
            }
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            val result = when (audioManager.requestAudioFocus(req)) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                    hasAudioFocus = true
                    isFocusPending = false
                    applyVolume(1.0f)
                    FocusResult.GRANTED
                }
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                    hasAudioFocus = false
                    isFocusPending = true
                    applyVolume(0f)
                    FocusResult.DELAYED
                }
                else -> {
                    hasAudioFocus = false
                    isFocusPending = false
                    applyVolume(0f)
                    FocusResult.FAILED
                }
            }
            Log.i(TAG, "requestAudioFocus($reason) -> $result")
            return result
        }
    }

    fun startPcmPump() {
        if (!running.compareAndSet(false, true)) return
        readerThread = Thread({ pumpLoop() }, "NeoStream-DirectAudio").apply {
            priority = Thread.MAX_PRIORITY - 1
            isDaemon = true
            start()
        }
    }

    private fun pumpLoop() {
        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE_HZ, CHANNEL_CONFIG, ENCODING)
            .coerceAtLeast(CHUNK_BYTES * 2)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(CHANNEL_CONFIG)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = track
        runCatching { track.setVolume(targetVolume) } // muted until focus is actually granted
        val buffer = ByteArray(CHUNK_BYTES)

        while (running.get() && !Thread.currentThread().isInterrupted) {
            if (!pcmPath.exists()) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }

            // Primary: Zero-TCP AF_UNIX LocalSocket (PulseAudio module-simple-protocol-unix)
            var handledViaSocket = false
            try {
                val sock = LocalSocket()
                sock.connect(LocalSocketAddress(pcmPath.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                activeUnixSocket = sock
                handledViaSocket = true
                connected.set(true)
                track.play()
                Log.i(TAG, "Direct Audio connected over AF_UNIX: ${pcmPath.absolutePath}")

                sock.inputStream.use { input ->
                    var highStreak = 0
                    var trimming = false
                    var fadeInNext = false
                    var framesWritten = 0L
                    var lastAvLogMs = System.currentTimeMillis()
                    val discard = ByteArray(TRIM_MAX_BYTES_PER_CHUNK)
                    val ts = AudioTimestamp()
                    while (running.get() && !Thread.currentThread().isInterrupted) {
                        var read = input.read(buffer)
                        if (read <= 0) break
                        bytesStreamed.addAndGet(read.toLong())
                        read -= read % BYTES_PER_FRAME
                        if (read <= 0) continue

                        // P1-3: how much PCM is still queued in the socket behind this chunk?
                        val backlog = runCatching { input.available() }.getOrDefault(0)
                        lastBacklogBytes = backlog
                        if (backlog > BACKLOG_HIGH_BYTES) highStreak++ else highStreak = 0
                        if (!trimming && highStreak >= BACKLOG_HIGH_STREAK) trimming = true
                        if (trimming && backlog <= BACKLOG_TARGET_BYTES) trimming = false

                        val dropBytes = if (trimming) {
                            val excess = backlog - BACKLOG_TARGET_BYTES
                            (minOf(excess, TRIM_MAX_BYTES_PER_CHUNK) / BYTES_PER_FRAME) * BYTES_PER_FRAME
                        } else 0

                        if (fadeInNext) {
                            applyFade(buffer, read, fadeIn = true)
                            fadeInNext = false
                        }
                        if (dropBytes > 0) applyFade(buffer, read, fadeIn = false)

                        var off = 0
                        while (off < read && running.get()) {
                            val w = track.write(buffer, off, read - off, AudioTrack.WRITE_BLOCKING)
                            if (w <= 0) break
                            off += w
                        }
                        framesWritten += off / BYTES_PER_FRAME

                        if (dropBytes > 0) {
                            var dropped = 0
                            while (dropped < dropBytes) {
                                val n = input.read(discard, 0, dropBytes - dropped)
                                if (n <= 0) break
                                dropped += n
                            }
                            trimmedBytesTotal += dropped
                            fadeInNext = true
                        }

                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastAvLogMs >= AV_LOG_INTERVAL_MS) {
                            lastAvLogMs = nowMs
                            logAvSync(track, ts, framesWritten, backlog)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
            } finally {
                connected.set(false)
                runCatching { activeUnixSocket?.close() }
                activeUnixSocket = null
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                    }
                }
            }

            // Secondary fallback: raw FIFO / regular PCM file if not a Unix socket
            if (!handledViaSocket && pcmPath.isFile) {
                try {
                    FileInputStream(pcmPath).use { fis ->
                        connected.set(true)
                        track.play()
                        while (running.get() && !Thread.currentThread().isInterrupted) {
                            val read = fis.read(buffer)
                            if (read <= 0) {
                                Thread.sleep(15L)
                            } else {
                                bytesStreamed.addAndGet(read.toLong())
                                track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING)
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                } finally {
                    connected.set(false)
                }
            }

            if (running.get()) {
                try {
                    Thread.sleep(300L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        runCatching {
            track.stop()
            track.release()
        }
        audioTrack = null
    }

    /** 1 ms linear fade on the head (fadeIn) or tail (fade-out) of a 16-bit LE stereo chunk. */
    private fun applyFade(buf: ByteArray, len: Int, fadeIn: Boolean) {
        val frames = len / BYTES_PER_FRAME
        val n = minOf(FADE_FRAMES, frames)
        if (n <= 0) return
        for (i in 0 until n) {
            val frame = if (fadeIn) i else frames - n + i
            val gain = if (fadeIn) (i + 1f) / n else (n - i - 1f) / n
            for (ch in 0 until 2) {
                val p = frame * BYTES_PER_FRAME + ch * 2
                val s = ((buf[p + 1].toInt() shl 8) or (buf[p].toInt() and 0xFF)).toShort()
                val v = (s * gain).toInt()
                buf[p] = (v and 0xFF).toByte()
                buf[p + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
    }

    /** Every ~15 s (debug builds only): socket backlog + AudioTrack.getTimestamp queue depth. */
    private fun logAvSync(track: AudioTrack, ts: AudioTimestamp, framesWritten: Long, backlogBytes: Int) {
        val hasTs = runCatching { track.getTimestamp(ts) }.getOrDefault(false)
        if (hasTs) {
            // Extrapolate the presented frame to "now" and compare with what we have written.
            val ageNs = System.nanoTime() - ts.nanoTime
            val presented = ts.framePosition + ageNs * SAMPLE_RATE_HZ / 1_000_000_000L
            trackQueuedMs = ((framesWritten - presented).coerceAtLeast(0L) * 1000f) / SAMPLE_RATE_HZ
        }
        if (com.neostream.app.BuildConfig.DEBUG) {
            Log.i(
                TAG,
                String.format(
                    java.util.Locale.US,
                    "A/V backlog=%dB (%.1fms) trimmed_total=%dB track_queued=%.1fms ts=%s",
                    backlogBytes, backlogBytes / BYTES_PER_MS.toFloat(), trimmedBytesTotal, trackQueuedMs,
                    if (hasTs) "frame=${ts.framePosition}@${ts.nanoTime}" else "n/a"
                )
            )
        }
    }

    fun release() {
        running.set(false)
        connected.set(false)
        runCatching { activeUnixSocket?.close() }
        activeUnixSocket = null
        readerThread?.interrupt()
        readerThread = null
        synchronized(focusLock) {
            focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
            focusRequest = null
            hasAudioFocus = false
            isFocusPending = false
        }
    }
}
