package com.yvesds.vt5.core.app

import android.content.Context
import android.util.Log
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.features.masterClient.MasterClientRuntimeStore
import com.yvesds.vt5.features.opstart.usecases.ServerJsonDownloader
import com.yvesds.vt5.features.opstart.usecases.TrektellenAuth
import com.yvesds.vt5.features.speech.MatchLogWriter

/**
 * Centrale, nette afsluiter voor de VT5-app.
 * 
 * Best practices toegepast:
 * - Sluit alle netwerk clients (OkHttp connection pools, executors)
 * - Flush logging/schrijfbuffers
 * - Cancel achtergrond-taken
 * - Voorkomt geheugenlekken door expliciete cleanup
 * - Thread-safe singleton pattern
 * 
 * Gebruik: Roep aan vanuit hoofdactiviteit vóór finishAndRemoveTask()
 */
object AppShutdown {
    private const val TAG = "AppShutdown"
    
    @Volatile
    private var isShuttingDown = false

    /**
     * Voert een volledige, veilige afsluiting van de app uit.
     * Deze methode is idempotent - meerdere aanroepen zijn veilig.
     * 
     * @param context Android context voor eventuele cleanup operaties
     */
    fun shutdownApp(context: Context) {
        // Prevent concurrent shutdown attempts
        synchronized(this) {
            if (isShuttingDown) {
                return
            }
            isShuttingDown = true
        }

        Log.i(TAG, "Start met een nette app afsluiting")

        try {
            // 1. Stop any pending logs/writes and release alarm sound resources
            try {
                MatchLogWriter.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Niet in staat om MatchLogWriter te stoppen: ${e.message}", e)
            }

            try {
                AlarmSoundHelper.cleanup()
            } catch (e: Exception) {
                Log.w(TAG, "AlarmSoundHelper niet opgeruimd: ${e.message}", e)
            }

            try {
                HourlyAlarmManager.cancelScheduledAlarm(context)
            } catch (e: Exception) {
                Log.w(TAG, "Legacy-uurlijks-alarm niet kunnen annuleren: ${e.message}", e)
            }

            // 2. Shutdown network clients (closes connection pools, stops executors)
            try {
                TrektellenAuth.shutdown()
            } catch (e: Exception) {
                Log.w(TAG, "Niet afgesloten TrektellenAuth: ${e.message}", e)
            }

            try {
                ServerJsonDownloader.shutdown()
            } catch (e: Exception) {
                Log.w(TAG, "Niet afgesloten ServerJsonDownloader: ${e.message}", e)
            }

            // 3. Cancel in-flight requests and evict idle connections on shared OkHttp singleton.
            // Do NOT call dispatcher.executorService.shutdown() on a non-recreatable lazy singleton:
            // finishAndRemoveTask() does not guarantee immediate process death, so relaunching in a
            // warm process would otherwise throw RejectedExecutionException on the next network call.
            try {
                VT5App.http.dispatcher.cancelAll()
                VT5App.http.connectionPool.evictAll()
            } catch (e: Exception) {
                Log.w(TAG, "Niet afgesloten VT5App.http: ${e.message}", e)
            }

            try {
                MasterClientRuntimeStore.clearAll()
            } catch (e: Exception) {
                Log.w(TAG, "Niet goedgekeurd MasterClient runtime: ${e.message}", e)
            }


            // 4. Future expansion points (commented out for now):
            // - Cancel WorkManager jobs: WorkManager.getInstance(context).cancelAllWork()
            // - Stop location updates if active
            // - Release sensor listeners
            // - Clear image caches (if any)
            // - Cancel pending notifications

            Log.i(TAG, "nette app afsluiting compleet")
        } catch (e: Exception) {
            Log.e(TAG, "Fout tijdens het afsluiten van de app: ${e.message}", e)
        } finally {
            isShuttingDown = false
        }
    }
}
