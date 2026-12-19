package com.neostream.app.ui

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.neostream.app.BuildConfig
import com.neostream.app.R
import com.neostream.app.runtime.MicroRuntimeManager
import com.neostream.app.updater.CheckOutcome
import com.neostream.app.updater.GitHubUpdater
import com.neostream.app.updater.ReleaseInfo
import com.neostream.app.updater.UpdateController
import com.neostream.app.updater.UpdateInstaller
import com.neostream.app.updater.UpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Hub-side In-App Updater UI: version label + "ตรวจหาอัปเดต" pill + Dark Automotive dialog.
 * State lives in [UpdateController] (process-wide), so rotation never drops a download.
 */
class HubUpdateUi(private val activity: AppCompatActivity) {

    private companion object {
        const val STATUS_HIDE_MS = 7_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val btnCheck: TextView? = activity.findViewById(R.id.btnCheckUpdate)
    private val tvVersion: TextView? = activity.findViewById(R.id.tvAppVersion)
    private val tvStatus: TextView? = activity.findViewById(R.id.tvUpdateStatus)
    private val dot: View? = activity.findViewById(R.id.updateDot)

    private var dialog: Dialog? = null
    private var dialogViews: DialogViews? = null
    private var notesBoundFor: String? = null
    private var installTriggeredFor: String? = null
    private var permissionPending = false

    private val hideStatus = Runnable { tvStatus?.visibility = View.GONE }

    private class DialogViews(root: View) {
        val title: TextView = root.findViewById(R.id.tvUpdTitle)
        val versions: TextView = root.findViewById(R.id.tvUpdVersions)
        val size: TextView = root.findViewById(R.id.tvUpdSize)
        val notesScroll: ScrollView = root.findViewById(R.id.svUpdNotes)
        val notes: TextView = root.findViewById(R.id.tvUpdNotes)
        val progress: LinearProgressIndicator = root.findViewById(R.id.pbUpd)
        val progressText: TextView = root.findViewById(R.id.tvUpdProgress)
        val hint: TextView = root.findViewById(R.id.tvUpdHint)
        val primary: TextView = root.findViewById(R.id.btnUpdPrimary)
        val secondary: TextView = root.findViewById(R.id.btnUpdSecondary)
    }

    fun bind() {
        tvVersion?.text = activity.getString(R.string.upd_version_label, BuildConfig.VERSION_NAME)
        if (BuildConfig.DEBUG) {
            btnCheck?.visibility = android.view.View.GONE
            return
        }
        btnCheck?.setOnClickListener {
            if (!UpdateController.check(activity, manual = true)) {
                // A download/dialog is already active: just bring the dialog back.
                render(UpdateController.state.value)
            }
        }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                UpdateController.state.collect { render(it) }
            }
        }
    }

    fun onResume() {
        if (BuildConfig.DEBUG) return
        refreshDot()
        UpdateController.maybeAutoCheck(activity)
        // Returning from "Install unknown apps": retry the installer if permission is now granted.
        val st = UpdateController.state.value
        if (permissionPending && st is UpdateState.Ready && UpdateInstaller.canInstall(activity)) {
            permissionPending = false
            beginInstall(st.file)
        }
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
        dialogViews = null
    }

    private fun refreshDot() {
        dot?.visibility = if (UpdateController.hasCachedNewerVersion(activity)) View.VISIBLE else View.GONE
    }

    private fun showStatus(text: String, autoHide: Boolean = true) {
        val tv = tvStatus ?: return
        handler.removeCallbacks(hideStatus)
        tv.text = text
        tv.visibility = View.VISIBLE
        if (autoHide) handler.postDelayed(hideStatus, STATUS_HIDE_MS)
    }

    // ------------------------------------------------------------------ state rendering

    private fun render(state: UpdateState) {
        btnCheck?.isEnabled = state !is UpdateState.Checking
        btnCheck?.alpha = if (state is UpdateState.Checking) 0.55f else 1f
        when (state) {
            UpdateState.Idle -> dismissDialog()
            is UpdateState.Checking -> {
                if (state.manual) showStatus(activity.getString(R.string.upd_checking), autoHide = false)
            }
            is UpdateState.Checked -> handleChecked(state)
            is UpdateState.Offer,
            is UpdateState.Downloading,
            is UpdateState.Verifying,
            is UpdateState.Ready,
            is UpdateState.Failed -> renderDialog(state)
        }
    }

    private fun handleChecked(state: UpdateState.Checked) {
        refreshDot()
        val o = state.outcome
        when (o) {
            is CheckOutcome.UpdateAvailable -> {
                if (state.manual) showStatus(activity.getString(R.string.upd_new_badge) + " v${o.info.version}")
                if (state.manual || !UpdateController.isDismissed(activity, o.info.tag)) {
                    UpdateController.offer(o.info)
                    return
                }
            }
            CheckOutcome.NoRelease ->
                if (state.manual) showStatus(activity.getString(R.string.upd_no_release))
            is CheckOutcome.UpToDate ->
                if (state.manual) showStatus(activity.getString(R.string.upd_up_to_date, BuildConfig.VERSION_NAME))
            is CheckOutcome.NoApkAsset ->
                if (state.manual) showStatus(activity.getString(R.string.upd_no_apk, o.tag))
            is CheckOutcome.Failed ->
                if (state.manual) showStatus(activity.getString(R.string.upd_check_failed, o.message))
        }
        if (!state.manual && tvStatus?.text == activity.getString(R.string.upd_checking)) {
            tvStatus?.visibility = View.GONE
        }
        UpdateController.consumeResult()
    }

    private fun ensureDialog(): DialogViews {
        dialogViews?.let { if (dialog?.isShowing == true) return it }
        val root = LayoutInflater.from(activity).inflate(R.layout.dialog_update, null, false)
        val views = DialogViews(root)
        val d = AlertDialog.Builder(activity).setView(root).create()
        d.setCanceledOnTouchOutside(false)
        // Back key behaves like the secondary button (ไว้ทีหลัง / ยกเลิก / ปิด).
        d.setOnCancelListener { views.secondary.performClick() }
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.show()
        val maxW = activity.resources.getDimensionPixelSize(R.dimen.upd_dialog_width)
        val screenW = activity.resources.displayMetrics.widthPixels
        d.window?.setLayout(minOf(maxW, (screenW * 0.92f).toInt()), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog = d
        dialogViews = views
        notesBoundFor = null
        return views
    }

    private fun dismissDialog() {
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
        dialogViews = null
        notesBoundFor = null
    }

    private fun bindRelease(v: DialogViews, info: ReleaseInfo) {
        if (notesBoundFor == info.tag) return
        notesBoundFor = info.tag
        v.title.text = activity.getString(R.string.upd_dialog_title)
        v.versions.text = activity.getString(R.string.upd_dialog_versions, BuildConfig.VERSION_NAME, info.version.toString())
        v.size.text = activity.getString(R.string.upd_dialog_size, GitHubUpdater.formatMb(info.apk.size))
        v.notes.text = info.notes.ifBlank { activity.getString(R.string.upd_dialog_no_notes) }
        val maxH = activity.resources.getDimensionPixelSize(R.dimen.upd_notes_max_height)
        v.notesScroll.post {
            val lp = v.notesScroll.layoutParams
            if (v.notesScroll.height > maxH && lp.height != maxH) {
                lp.height = maxH
                v.notesScroll.layoutParams = lp
            }
        }
    }

    private fun setProgress(v: DialogViews, indeterminate: Boolean, permille: Int) {
        if (v.progress.isIndeterminate != indeterminate) {
            v.progress.visibility = View.INVISIBLE
            v.progress.isIndeterminate = indeterminate
        }
        if (!indeterminate) v.progress.setProgressCompat(permille.coerceIn(0, 1000), false)
        v.progress.visibility = View.VISIBLE
    }

    private fun renderDialog(state: UpdateState) {
        val v = ensureDialog()
        v.hint.visibility = View.GONE
        v.primary.visibility = View.VISIBLE
        v.secondary.visibility = View.VISIBLE
        when (state) {
            is UpdateState.Offer -> {
                bindRelease(v, state.info)
                v.progress.visibility = View.GONE
                v.progressText.visibility = View.GONE
                v.primary.text = activity.getString(R.string.upd_btn_update)
                v.primary.setOnClickListener { UpdateController.startDownload(activity, state.info) }
                v.secondary.text = activity.getString(R.string.upd_btn_later)
                v.secondary.setOnClickListener { UpdateController.later(activity, state.info) }
            }
            is UpdateState.Downloading -> {
                bindRelease(v, state.info)
                val total = state.total.coerceAtLeast(1L)
                val permille = ((state.done * 1000L) / total).toInt()
                setProgress(v, indeterminate = state.total <= 0L, permille = permille)
                v.progressText.visibility = View.VISIBLE
                v.progressText.text = activity.getString(
                    R.string.upd_downloading, permille / 10,
                    GitHubUpdater.formatMb(state.done), GitHubUpdater.formatMb(state.total)
                )
                v.primary.visibility = View.GONE
                v.secondary.text = activity.getString(R.string.upd_btn_cancel)
                v.secondary.setOnClickListener { UpdateController.cancelDownload() }
            }
            is UpdateState.Verifying -> {
                bindRelease(v, state.info)
                setProgress(v, indeterminate = true, permille = 0)
                v.progressText.visibility = View.VISIBLE
                v.progressText.text = activity.getString(R.string.upd_verifying)
                v.primary.visibility = View.GONE
                v.secondary.text = activity.getString(R.string.upd_btn_cancel)
                v.secondary.setOnClickListener { UpdateController.close(activity) }
            }
            is UpdateState.Ready -> {
                bindRelease(v, state.info)
                setProgress(v, indeterminate = false, permille = 1000)
                v.progressText.visibility = View.VISIBLE
                if (permissionPending) {
                    showPermissionHint(v)
                } else {
                    v.progressText.text = activity.getString(R.string.upd_ready)
                }
                v.primary.text = activity.getString(R.string.upd_btn_install)
                v.primary.setOnClickListener { beginInstall(state.file) }
                v.secondary.text = activity.getString(R.string.upd_btn_close)
                v.secondary.setOnClickListener {
                    permissionPending = false
                    installTriggeredFor = null
                    UpdateController.close(activity)
                }
                val key = state.file.absolutePath
                if (installTriggeredFor != key) {
                    installTriggeredFor = key
                    beginInstall(state.file)
                }
            }
            is UpdateState.Failed -> {
                if (state.info != null) bindRelease(v, state.info)
                v.title.text = activity.getString(R.string.upd_failed_title)
                notesBoundFor = null
                v.progress.visibility = View.GONE
                v.progressText.visibility = View.VISIBLE
                v.progressText.text = state.message
                if (state.info != null) {
                    v.primary.text = activity.getString(R.string.upd_btn_retry)
                    v.primary.setOnClickListener { UpdateController.startDownload(activity, state.info) }
                } else {
                    v.primary.visibility = View.GONE
                }
                v.secondary.text = activity.getString(R.string.upd_btn_close)
                v.secondary.setOnClickListener { UpdateController.close(activity) }
            }
            else -> Unit
        }
    }

    private fun showPermissionHint(v: DialogViews) {
        v.progressText.text = activity.getString(R.string.upd_need_permission)
        v.hint.text = activity.getString(R.string.upd_need_permission_adb, Process.myUid() / 100_000)
        v.hint.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------ install

    private fun beginInstall(apk: File) {
        if (!apk.isFile) {
            UpdateController.close(activity)
            showStatus(activity.getString(R.string.upd_installer_failed))
            return
        }
        activity.lifecycleScope.launch {
            // Stop the Micro-Runtime so no child process lingers while the package is replaced.
            withContext(Dispatchers.IO) { runCatching { MicroRuntimeManager.stopEngine() } }
            if (UpdateInstaller.canInstall(activity)) {
                permissionPending = false
                if (!UpdateInstaller.launchInstaller(activity, apk)) {
                    showStatus(activity.getString(R.string.upd_installer_failed))
                }
            } else {
                permissionPending = true
                dialogViews?.let { showPermissionHint(it) }
                UpdateInstaller.openUnknownSourcesSettings(activity)
            }
        }
    }
}
