package com.yvesds.vt5.features.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.opslag.AppDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Ontvangt [Intent.ACTION_MY_PACKAGE_REPLACED] (beschermde systeem-broadcast) na een pakketvervanging.
 *
 * - Ruimt oude gedownloade APK's in cacheDir op en wist een eventueel achterhaalde update-badge.
 * - Toont uitsluitend bij een bevestigde in-app GitHub-upgrade (`markPendingSelfUpdate` + hogere
 *   `longVersionCode`) een heads-up melding die [com.yvesds.vt5.hoofd.HoofdActiviteit] schoon opent.
 * - Probeert op Android 13–15 alleen direct `startActivity(...)` wanneer een echte BAL-uitzondering
 *   geldt (`Settings.canDrawOverlays`), omdat directe starts vanuit een receiver anders stilzwijgend
 *   zonder exception worden geblokkeerd.
 */
class PackageReplacedReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "PackageReplacedReceiver"
        private const val RECEIVER_TIMEOUT_MS = 4_000L
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val scope = runCatching { VT5App.appScope }
            .getOrElse { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

        scope.launch(Dispatchers.IO) {
            try {
                withTimeoutOrNull(RECEIVER_TIMEOUT_MS.milliseconds) {
                    runCatching { AppUpdateManager.cleanupCachedApks(appContext) }
                        .onFailure { Log.w(TAG, "APK-cache opschonen mislukt: ${it.message}") }

                    runCatching {
                        val cached = AppUpdateManager.getCachedState(appContext)
                        if (!cached.updateAvailable) {
                            AppDataStore.clearUpdateAvailableFlag(appContext)
                        }
                    }.onFailure { Log.w(TAG, "Update-badge bijwerken mislukt: ${it.message}") }

                    val currentVersionCode = AppUpdateManager.getInstalledVersionCode(appContext)
                    val currentVersionName = AppUpdateManager.getInstalledVersionName(appContext)

                    val isConfirmedUpgrade = AppDataStore.consumePendingSelfUpdateIfUpgraded(
                        context = appContext,
                        currentVersionCode = currentVersionCode
                    )
                    if (!isConfirmedUpgrade) {
                        Log.i(TAG, "Geen bevestigde in-app GitHub-upgrade; melding overgeslagen")
                        return@withTimeoutOrNull
                    }

                    AppUpdateNotificationHelper.showAppUpdatedNotification(appContext, currentVersionName)

                    if (Settings.canDrawOverlays(appContext)) {
                        withContext(Dispatchers.Main) {
                            runCatching {
                                appContext.startActivity(AppUpdateNotificationHelper.buildLaunchMainIntent(appContext))
                            }.onFailure {
                                Log.w(TAG, "Direct openen van HoofdActiviteit mislukt: ${it.message}")
                            }
                        }
                    }
                }
            } catch (ex: Exception) {
                Log.w(TAG, "Afhandeling ACTION_MY_PACKAGE_REPLACED mislukt: ${ex.message}", ex)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
