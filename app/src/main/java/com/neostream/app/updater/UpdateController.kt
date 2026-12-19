package com.neostream.app.updater

import android.content.Context
import android.util.Log
import com.neostream.app.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

sealed class UpdateState {
    object Idle : UpdateState()
    data class Checking(val manual: Boolean) : UpdateState()
    /** One-shot result; the UI consumes it via [UpdateController.consumeResult]. */
    data class Checked(val outcome: CheckOutcome, val manual: Boolean) : UpdateState()
    data class Offer(val info: ReleaseInfo) : UpdateState()
    data class Downloading(val info: ReleaseInfo, val done: Long, val total: Long) : UpdateState()
    data class Verifying(val info: ReleaseInfo) : UpdateState()
    data class Ready(val info: ReleaseInfo, val file: File) : UpdateState()
    data class Failed(val info: ReleaseInfo?, val message: String) : UpdateState()
}

/**
 * Process-wide update state machine (survives MainActivity rotation / recreation).
 * Work runs on its own IO scope; it never touches the Micro-Runtime except the explicit
 * stop right before the system installer opens (see MainActivity).
 */
object UpdateController {

    private const val TAG = "NeoStreamUpdater"
    private const val PREFS = "neostream_updater"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_LATEST_TAG = "latest_tag"
    private const val KEY_DISMISSED_TAG = "dismissed_tag"
    const val AUTO_CHECK_INTERVAL_MS = 30L * 60L * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private var job: Job? = null

    /** True while a download is in flight or a verified APK waits for the installer. */
    val holdsUpdateFile: Boolean
        get() = when (_state.value) {
            is UpdateState.Downloading, is UpdateState.Verifying, is UpdateState.Ready -> true
            else -> false
        }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Cached "newer version exists" flag for the Hub badge (no network). */
    fun hasCachedNewerVersion(context: Context): Boolean =
        SemVer.isNewer(prefs(context).getString(KEY_LATEST_TAG, null), BuildConfig.VERSION_NAME)

    fun isDismissed(context: Context, tag: String): Boolean =
        prefs(context).getString(KEY_DISMISSED_TAG, null) == tag

    /** Auto-check at most once per [AUTO_CHECK_INTERVAL_MS] (GitHub unauthenticated rate limit). */
    fun maybeAutoCheck(context: Context): Boolean {
        val last = prefs(context).getLong(KEY_LAST_CHECK_MS, 0L)
        val now = System.currentTimeMillis()
        if (now >= last && now - last < AUTO_CHECK_INTERVAL_MS) return false
        return check(context, manual = false)
    }

    fun check(context: Context, manual: Boolean): Boolean {
        if (job?.isActive == true || holdsUpdateFile) return false
        val app = context.applicationContext
        prefs(app).edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
        _state.value = UpdateState.Checking(manual)
        job = scope.launch {
            val outcome = GitHubUpdater.checkLatest()
            Log.i(TAG, "check(manual=$manual) -> ${outcome.javaClass.simpleName}")
            val p = prefs(app).edit()
            when (outcome) {
                is CheckOutcome.UpdateAvailable -> p.putString(KEY_LATEST_TAG, outcome.info.tag)
                is CheckOutcome.UpToDate, CheckOutcome.NoRelease -> p.remove(KEY_LATEST_TAG)
                else -> Unit
            }
            p.apply()
            _state.value = UpdateState.Checked(outcome, manual)
        }
        return true
    }

    fun consumeResult() {
        if (_state.value is UpdateState.Checked) _state.value = UpdateState.Idle
    }

    fun offer(info: ReleaseInfo) {
        if (job?.isActive == true && _state.value !is UpdateState.Checked) return
        _state.value = UpdateState.Offer(info)
    }

    fun later(context: Context, info: ReleaseInfo) {
        prefs(context).edit().putString(KEY_DISMISSED_TAG, info.tag).apply()
        _state.value = UpdateState.Idle
    }

    fun startDownload(context: Context, info: ReleaseInfo) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        _state.value = UpdateState.Downloading(info, 0L, info.apk.size)
        job = scope.launch {
            try {
                val file = GitHubUpdater.downloadAndVerify(
                    context = app,
                    info = info,
                    onProgress = { done, total -> setIfInFlight(UpdateState.Downloading(info, done, total)) },
                    onVerifying = { setIfInFlight(UpdateState.Verifying(info)) }
                )
                if (!setIfInFlight(UpdateState.Ready(info, file))) GitHubUpdater.purgeStaleDownloads(app)
            } catch (e: CancellationException) {
                Log.i(TAG, "Download cancelled by user")
                GitHubUpdater.purgeStaleDownloads(app)
                setIfInFlight(UpdateState.Offer(info))
                throw e
            } catch (e: UpdateException) {
                setIfInFlight(UpdateState.Failed(info, e.message.orEmpty()))
            } catch (e: Exception) {
                Log.w(TAG, "download failed", e)
                setIfInFlight(UpdateState.Failed(info, "เกิดข้อผิดพลาด: ${e.javaClass.simpleName}"))
            }
        }
    }

    /** Only move forward while a download is still in flight (close() may have reset to Idle). */
    @Synchronized
    private fun setIfInFlight(next: UpdateState): Boolean {
        val cur = _state.value
        if (cur !is UpdateState.Downloading && cur !is UpdateState.Verifying) return false
        _state.value = next
        return true
    }

    fun cancelDownload() {
        job?.cancel()
    }

    /** Close the dialog; deletes any verified-but-not-installed APK. */
    @Synchronized
    fun close(context: Context) {
        _state.value = UpdateState.Idle
        job?.cancel()
        GitHubUpdater.purgeStaleDownloads(context.applicationContext)
    }
}
