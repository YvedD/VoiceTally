package com.yvesds.vt5.features.telling

import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.core.database.toServerEnvelope
import com.yvesds.vt5.core.import.CsvImportPolicy
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.opslag.ErrorLogger
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Date

/**
 * Start een asynchrone, herstel-veilige reconstructie van een bestaande telling in TellingScherm.
 * Handhaaft harde alleen-lezen vergrendeling voor geïmporteerde/gearchiveerde tellingen en voorkomt
 * het openen van een afgesloten telling zolang andere niet-geüploade tellingen actief zijn.
 */
object RoomTellingReopenLauncher {
    private const val TAG = "RoomTellingReopenLauncher"

    private sealed interface PrepareOutcome {
        data class Ready(val tellingId: String, val onlineId: String) : PrepareOutcome
        data object BlockedImport : PrepareOutcome
        data object BlockedConflict : PrepareOutcome
    }

    suspend fun launch(
        activity: AppCompatActivity,
        header: TellingHeader,
        records: List<Waarneming>,
        finishCurrent: Boolean = false
    ) {
        val appContext = activity.applicationContext
        try {
            val outcome = withContext(Dispatchers.IO) {
                val dao = VoiceTallyDatabase.getDatabase(appContext).tellingDao()
                val latestHeader = dao.getHeader(header.tellingid) ?: header

                if (CsvImportPolicy.isUploadBlocked(latestHeader.status, latestHeader.bron)) {
                    Log.w(
                        TAG,
                        "Heropenen GEBLOKKEERD: telling [${latestHeader.tellingid}] is geïmporteerd/gearchiveerd " +
                            "(status=${latestHeader.status}, bron=${latestHeader.bron})."
                    )
                    return@withContext PrepareOutcome.BlockedImport
                }

                val repo = HybridTellingRepository(appContext)
                val unfinished = repo.getUnfinishedHeaders()
                val otherUnfinished = unfinished.filter {
                    it.tellingid.trim() != latestHeader.tellingid.trim()
                }
                val targetIsUnfinished = repo.isHeaderUnfinished(latestHeader)
                if (!targetIsUnfinished && otherUnfinished.isNotEmpty()) {
                    Log.w(
                        TAG,
                        "Heropenen GEBLOKKEERD: telling [${latestHeader.tellingid}] kan niet worden geopend " +
                            "omdat ${otherUnfinished.size} andere telling(en) nog niet zijn geüpload."
                    )
                    return@withContext PrepareOutcome.BlockedConflict
                }

                val shouldHeal = TellingStatus.isPendingUpload(latestHeader.status) || records.isEmpty()
                val recovery = TellingRecoveryManager(appContext).recoverTelling(
                    tellingId = latestHeader.tellingid,
                    onlineId = latestHeader.onlineid,
                    includeFileBackups = shouldHeal
                )

                val effectiveHeader = recovery.header ?: latestHeader
                if (CsvImportPolicy.isUploadBlocked(effectiveHeader.status, effectiveHeader.bron)) {
                    Log.w(
                        TAG,
                        "Heropenen GEBLOKKEERD na recovery: telling [${effectiveHeader.tellingid}] is alleen-lezen."
                    )
                    return@withContext PrepareOutcome.BlockedImport
                }

                val effectiveRoomRecords = if (recovery.recoveredMissingCount > 0 || records.isEmpty()) {
                    dao.getWaarnemingenList(effectiveHeader.tellingid, effectiveHeader.onlineid)
                } else {
                    records
                }

                val uploadCore = TellingUploadCore(appContext)
                val preparedBase = uploadCore.prepareEnvelopeForUpload(
                    sourceEnvelope = effectiveHeader.toServerEnvelope(effectiveRoomRecords),
                    useStoredOnlineIdWhenBlank = false,
                    now = Date()
                )

                val tid = preparedBase.tellingid.trim().ifBlank { effectiveHeader.tellingid.trim() }
                val oid = preparedBase.onlineid.trim().ifBlank { effectiveHeader.onlineid.trim() }
                val prepared = preparedBase.copy(
                    tellingid = tid,
                    onlineid = oid,
                    data = preparedBase.data.map { item ->
                        item.copy(tellingid = item.tellingid.ifBlank { tid })
                    }
                )

                val maxLocalId = prepared.data.asSequence()
                    .mapNotNull { it.idLocal.trim().toLongOrNull() }
                    .maxOrNull() ?: 0L
                if (tid.isNotBlank() && maxLocalId > 0L) {
                    AppDataStore.ensureRecordIdAtLeast(appContext, tid, maxLocalId + 1L)
                }

                uploadCore.persistPreparedEnvelopeToPrefs(prepared)
                appContext.getSharedPreferences("vt5_prefs", Context.MODE_PRIVATE).edit {
                    putString("pref_telling_id", tid)
                    putString("pref_online_id", oid)
                }

                TellingEnvelopePersistence(appContext, SaFStorageHelper(appContext))
                    .saveEnvelopeDirectly(prepared)

                val reconstructedSpeciesIds = prepared.data
                    .asSequence()
                    .map { it.soortid.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .toList()

                prepared.telpostid
                    .takeIf { it.isNotBlank() }
                    ?.let { TellingSessionManager.setTelpost(it) }
                TellingSessionManager.setPreselectedSoorten(reconstructedSpeciesIds)

                PrepareOutcome.Ready(tid, oid)
            }

            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                when (outcome) {
                    PrepareOutcome.BlockedImport -> {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.db_telling_reopen_blocked_import),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    PrepareOutcome.BlockedConflict -> {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.db_telling_reopen_conflict_title),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is PrepareOutcome.Ready -> {
                        val intent = Intent(activity, TellingScherm::class.java).apply {
                            putExtra(TellingScherm.EXTRA_RESTORE_PENDING_TELLING, true)
                            putExtra(TellingScherm.EXTRA_RESTORE_TELLING_ID, outcome.tellingId)
                            putExtra(TellingScherm.EXTRA_RESTORE_ONLINE_ID, outcome.onlineId)
                            putExtra(TellingScherm.EXTRA_HISTORICAL_REOPEN, true)
                        }
                        activity.startActivity(intent)
                        if (finishCurrent && !activity.isFinishing && !activity.isDestroyed) {
                            activity.finish()
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Log.e(TAG, "Fout bij reconstrueren/heropenen van telling [${header.tellingid}]: ${ex.message}", ex)
            withContext(Dispatchers.IO) {
                runCatching {
                    ErrorLogger.logError(
                        appContext,
                        TAG,
                        "Reconstructie van telling [${header.tellingid}] mislukt: ${ex.message}",
                        ex
                    )
                }
            }
            withContext(Dispatchers.Main) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.telling_reopen_error, ex.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }
}
