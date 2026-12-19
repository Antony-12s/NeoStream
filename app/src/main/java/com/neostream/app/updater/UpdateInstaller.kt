package com.neostream.app.updater

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

/** Hands a verified APK to the system package installer through FileProvider. */
object UpdateInstaller {

    private const val TAG = "NeoStreamUpdater"

    fun authority(context: Context) = "${context.packageName}.updates.fileprovider"

    fun canInstall(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun launchInstaller(activity: Activity, apk: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(activity, authority(activity), apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, GitHubUpdater.APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchInstaller failed", e)
            false
        }
    }

    /** Opens "Install unknown apps" for NeoStream. Returns false when the car UI hides it. */
    fun openUnknownSourcesSettings(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val perApp = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${activity.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            activity.startActivity(perApp)
            true
        } catch (e: ActivityNotFoundException) {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            } catch (e2: Exception) {
                Log.w(TAG, "Unknown-sources settings unavailable", e2)
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unknown-sources settings failed", e)
            false
        }
    }
}
