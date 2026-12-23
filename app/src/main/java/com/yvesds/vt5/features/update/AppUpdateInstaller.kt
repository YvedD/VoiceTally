package com.yvesds.vt5.features.update

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.R
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Herbruikbare delegate voor het rechtstreeks downloaden en installeren van VT5 APK-updates.
 *
 * - Enkelvoudige download-guard tegen dubbele klikken.
 * - Vraagt zo nodig eenmalig de machtiging "Onbekende apps installeren" en hervat daarna automatisch.
 * - Toont een VT5 Frosted Glass voortgangsdialoog (throttled op ~150 ms).
 * - Start de Android PackageInstaller via FileProvider.
 */
class AppUpdateInstaller(private val activity: AppCompatActivity) {

    companion object {
        private const val PROGRESS_THROTTLE_MS = 150L
    }

    private var isUpdating = false
    private var pendingAsset: AppUpdateManager.ReleaseAsset? = null
    private var pendingOnFailure: (() -> Unit)? = null
    private var hasRequestedNotificationPermission = false
    private var pendingNotificationAsset: AppUpdateManager.ReleaseAsset? = null
    private var pendingNotificationOnFailure: (() -> Unit)? = null

    private val postNotificationsLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val asset = pendingNotificationAsset
        val onFailure = pendingNotificationOnFailure
        pendingNotificationAsset = null
        pendingNotificationOnFailure = null

        if (asset == null || activity.isFinishing || activity.isDestroyed) return@registerForActivityResult
        downloadAndInstallAsset(asset, onFailure)
    }

    private val unknownSourcesLauncher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val asset = pendingAsset
        val onFailure = pendingOnFailure
        pendingAsset = null
        pendingOnFailure = null

        if (asset == null || activity.isFinishing || activity.isDestroyed) return@registerForActivityResult

        if (activity.packageManager.canRequestPackageInstalls()) {
            startUpdateWithAsset(asset, onFailure)
        } else {
            onFailure?.invoke()
            Toast.makeText(
                activity,
                activity.getString(R.string.update_permission_still_denied),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun startUpdate(asset: AppUpdateManager.ReleaseAsset?, onFailure: (() -> Unit)? = null) {
        if (isUpdating || activity.isFinishing || activity.isDestroyed) return

        if (asset != null) {
            startUpdateWithAsset(asset, onFailure)
            return
        }

        activity.lifecycleScope.launch {
            isUpdating = true
            val checkingDialog = ProgressDialogHelper.show(
                activity,
                R.string.update_checking_before_download,
                R.string.update_title
            )
            val refreshResult = try {
                AppUpdateManager.refreshFromGithub(activity, allowCache = false)
            } finally {
                ProgressDialogHelper.dismissSafely(checkingDialog)
                isUpdating = false
            }

            if (activity.isFinishing || activity.isDestroyed) return@launch

            refreshResult.onSuccess { state ->
                val resolvedAsset = state.latestAsset ?: state.allAssets.firstOrNull()
                if (resolvedAsset != null) {
                    startUpdateWithAsset(resolvedAsset, onFailure)
                } else {
                    onFailure?.invoke()
                    Toast.makeText(activity, activity.getString(R.string.update_no_versions), Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                if (err is CancellationException) return@onFailure
                onFailure?.invoke()
                Toast.makeText(
                    activity,
                    activity.getString(R.string.update_status_error, err.message ?: "onbekende fout"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun startUpdateWithAsset(asset: AppUpdateManager.ReleaseAsset, onFailure: (() -> Unit)?) {
        if (isUpdating || activity.isFinishing || activity.isDestroyed) return

        if (!activity.packageManager.canRequestPackageInstalls()) {
            pendingAsset = asset
            pendingOnFailure = onFailure
            val dlg = AlertDialog.Builder(activity)
                .setTitle(R.string.install_unknown_sources_title)
                .setMessage(R.string.update_install_permission_needed)
                .setPositiveButton(R.string.update_open_install_settings) { _, _ ->
                    launchUnknownSourcesSettings(onFailure)
                }
                .setNegativeButton(R.string.annuleer) { _, _ ->
                    pendingAsset = null
                    pendingOnFailure = null
                    onFailure?.invoke()
                }
                .setOnCancelListener {
                    if (pendingAsset == asset) {
                        pendingAsset = null
                        pendingOnFailure = null
                        onFailure?.invoke()
                    }
                }
                .show()
            DialogStyler.apply(dlg)
            return
        }

        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            !hasRequestedNotificationPermission
        ) {
            hasRequestedNotificationPermission = true
            pendingNotificationAsset = asset
            pendingNotificationOnFailure = onFailure
            try {
                postNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            } catch (_: Exception) {
                pendingNotificationAsset = null
                pendingNotificationOnFailure = null
            }
        }

        downloadAndInstallAsset(asset, onFailure)
    }

    private fun downloadAndInstallAsset(asset: AppUpdateManager.ReleaseAsset, onFailure: (() -> Unit)?) {
        if (isUpdating || activity.isFinishing || activity.isDestroyed) return

        activity.lifecycleScope.launch {
            isUpdating = true
            val progressDialog = ProgressDialogHelper.show(
                activity,
                activity.getString(R.string.update_downloading),
                activity.getString(R.string.update_title)
            )
            var lastProgressUiUpdateMs = 0L

            val result = try {
                AppUpdateManager.downloadAsset(activity, asset) { downloaded, total ->
                    val now = SystemClock.elapsedRealtime()
                    val isComplete = total > 0L && downloaded >= total
                    if (!isComplete && now - lastProgressUiUpdateMs < PROGRESS_THROTTLE_MS) return@downloadAsset
                    lastProgressUiUpdateMs = now

                    val message = formatDownloadProgress(downloaded, total)
                    activity.runOnUiThread {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            ProgressDialogHelper.updateMessage(progressDialog, message)
                        }
                    }
                }
            } finally {
                ProgressDialogHelper.dismissSafely(progressDialog)
                isUpdating = false
            }

            if (activity.isFinishing || activity.isDestroyed) return@launch

            result.onSuccess { apkFile ->
                try {
                    withContext(Dispatchers.IO) {
                        val fromVersionCode = AppUpdateManager.getInstalledVersionCode(activity.applicationContext)
                        AppDataStore.markPendingSelfUpdate(activity.applicationContext, fromVersionCode)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    Log.w("AppUpdateInstaller", "Kon pending self-update marker niet opslaan: ${ex.message}")
                }
                openPackageInstaller(apkFile)
            }.onFailure { err ->
                if (err is CancellationException) return@onFailure
                onFailure?.invoke()
                showDownloadFailureDialog(asset, err, onFailure)
            }
        }
    }

    private fun formatDownloadProgress(downloaded: Long, total: Long): String {
        val downloadedMb = String.format(Locale.getDefault(), "%.1f", downloaded / (1024.0 * 1024.0))
        return if (total > 0L) {
            val totalMb = String.format(Locale.getDefault(), "%.1f", total / (1024.0 * 1024.0))
            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
            activity.getString(R.string.update_downloading_percent, pct, downloadedMb, totalMb)
        } else {
            activity.getString(R.string.update_downloading_bytes, downloadedMb)
        }
    }

    private fun launchUnknownSourcesSettings(onFailure: (() -> Unit)?) {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${activity.packageName}".toUri()
            )
            unknownSourcesLauncher.launch(intent)
        } catch (_: Exception) {
            pendingAsset = null
            pendingOnFailure = null
            onFailure?.invoke()
            Toast.makeText(activity, activity.getString(R.string.install_error_open_settings), Toast.LENGTH_SHORT).show()
        }
    }

    private fun openPackageInstaller(apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(
                activity,
                activity.getString(R.string.update_installer_open_failed, e.message ?: "onbekende fout"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showDownloadFailureDialog(
        asset: AppUpdateManager.ReleaseAsset,
        err: Throwable,
        onFailure: (() -> Unit)?
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val msg = when {
            err.message?.contains("Checksum mismatch", ignoreCase = true) == true ->
                activity.getString(R.string.update_checksum_failed)
            err.message?.contains("APK metadata mismatch", ignoreCase = true) == true ->
                activity.getString(R.string.update_apk_version_mismatch)
            else ->
                activity.getString(R.string.update_download_failed, err.message ?: "onbekende fout")
        }

        val dlg = AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(msg)
            .setPositiveButton(R.string.update_retry) { _, _ ->
                startUpdate(asset, onFailure)
            }
            .setNegativeButton(R.string.sluiten, null)
            .show()
        DialogStyler.apply(dlg)
    }
}
