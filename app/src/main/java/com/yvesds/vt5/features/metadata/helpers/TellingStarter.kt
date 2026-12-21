package com.yvesds.vt5.features.metadata.helpers

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.features.recent.SpeciesUsageScoreStore
import com.yvesds.vt5.features.serverdata.model.DataSnapshot
import com.yvesds.vt5.features.telling.TellingUploadCore
import com.yvesds.vt5.features.telling.TellingUploadFlags
import com.yvesds.vt5.net.StartTellingApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TellingStarter: Handles starting a new telling session.
 *
 * Reads all UI values from an immutable [MetadataFormSnapshot] captured on Dispatchers.Main
 * so no View references are ever accessed from Dispatchers.IO.
 */
class TellingStarter(
    private val context: Context,
    private val prefs: SharedPreferences
) {

    companion object {
        private const val TAG = "TellingStarter"
        private const val PREF_TELLING_ID = "pref_telling_id"
        private const val PREF_ONLINE_ID = "pref_online_id"
    }

    data class StartResult(
        val success: Boolean,
        val onlineId: String?,
        val errorMessage: String?
    )

    private val hybridRepository by lazy { HybridTellingRepository(context) }

    /**
     * Start a new telling session.
     * Returns StartResult with success status and online ID or error message.
     */
    suspend fun startTelling(
        telpostId: String,
        username: String,
        password: String,
        formSnapshot: MetadataFormSnapshot,
        @Suppress("UNUSED_PARAMETER") snapshot: DataSnapshot
    ): StartResult = withContext(Dispatchers.IO) {
        try {
            // Generate telling ID
            val tellingId = VT5App.nextTellingId()

            // Build envelope (live mode = true so eindtijd == "")
            val envelope = StartTellingApi.buildEnvelopeFromUi(
                tellingId = tellingId,
                telpostId = telpostId,
                begintijdEpochSec = formSnapshot.begintijdEpochSec,
                eindtijdEpochSec = 0L,
                windrichtingLabel = formSnapshot.windrichtingLabel,
                windkrachtBftOnly = formSnapshot.windkrachtBft,
                temperatuurC = formSnapshot.temperatuurC,
                bewolkingAchtstenOnly = formSnapshot.bewolkingAchtsten,
                neerslagCode = formSnapshot.neerslagCode,
                zichtMeters = formSnapshot.zichtMeters,
                typetellingCode = formSnapshot.typetellingCode,
                telers = formSnapshot.tellers,
                weerOpmerking = formSnapshot.weerOpmerking,
                opmerkingen = formSnapshot.opmerkingen,
                luchtdrukHpaRaw = formSnapshot.luchtdrukHpaRaw,
                liveMode = true
            )

            // Start a new session for score-based favorites windowing (last N sessions)
            SpeciesUsageScoreStore.startNewSession(context)

            val uploadCore = TellingUploadCore(context)
            val preparedEnvelope = uploadCore.prepareEnvelopeForUpload(
                sourceEnvelope = envelope.first(),
                useStoredOnlineIdWhenBlank = false
            )
            val uploadResult = uploadCore.uploadPrepared(
                TellingUploadCore.UploadRequest(
                    mode = TellingUploadCore.Mode.START,
                    preparedEnvelope = preparedEnvelope,
                    credentials = TellingUploadCore.Credentials(username, password),
                    persistReturnedOnlineId = true,
                    persistPreparedEnvelopeToPrefs = true,
                    markTellingSent = false
                )
            )

            if (!uploadResult.success) {
                val reason = uploadResult.errorMessage ?: uploadResult.responseText.ifBlank { "Onbekende uploadfout" }
                Log.w(TAG, "counts_save failed: $reason")
                return@withContext StartResult(false, null, reason)
            }

            val onlineId = uploadResult.effectiveOnlineId
            if (onlineId.isNullOrBlank()) {
                Log.w(TAG, "Could not parse onlineId from response: ${uploadResult.responseText}")
                return@withContext StartResult(false, null, "Could not parse online ID: ${uploadResult.responseText}")
            }
            if (onlineId == tellingId) {
                Log.w(TAG, "Parsed onlineId matches local tellingId; refusing corrupted session start. response=${uploadResult.responseText}")
                return@withContext StartResult(
                    false,
                    null,
                    "Server online ID kon niet betrouwbaar worden gelezen (lokale tellingid werd teruggevonden i.p.v. onlineid)."
                )
            }

            // Store in preferences
            prefs.edit {
                putString(PREF_TELLING_ID, tellingId)
                putString(PREF_ONLINE_ID, onlineId)
            }

            // Mark this telling as not sent yet
            TellingUploadFlags.markNotSent(context, tellingId, onlineId)

            // Room shadow write: Save the header with the returned online ID
            // IMPORTANT: Use uploadResult.preparedEnvelope which contains the onlineId from server
            hybridRepository.saveHeaderToRoom(uploadResult.preparedEnvelope)

            return@withContext StartResult(true, onlineId, null)
        } catch (e: Exception) {
            Log.e(TAG, "startTelling failed: ${e.message}", e)
            return@withContext StartResult(false, null, e.message ?: "Unknown error")
        }
    }
}
