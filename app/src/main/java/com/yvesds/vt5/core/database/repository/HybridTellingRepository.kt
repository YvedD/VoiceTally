package com.yvesds.vt5.core.database.repository

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.room.withTransaction
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.core.database.toServerItem
import com.yvesds.vt5.core.import.CsvImportPolicy
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.opslag.ErrorLogger
import com.yvesds.vt5.core.opslag.FileLogger
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.telling.TellingEnvelopePersistence
import com.yvesds.vt5.features.telling.TellingRecoveryManager
import com.yvesds.vt5.features.telling.TellingStatus
import com.yvesds.vt5.features.telling.TellingUploadFlags
import com.yvesds.vt5.net.ServerTellingDataItem
import com.yvesds.vt5.net.ServerTellingEnvelope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

sealed interface TellingMutationResult<out T> {
    data class Success<out T>(val value: T) : TellingMutationResult<T>
    data class ValidationError(val message: String) : TellingMutationResult<Nothing>
    data class LockedError(val message: String) : TellingMutationResult<Nothing>
    data class NotFoundError(val message: String) : TellingMutationResult<Nothing>
    data class Failure(val message: String, val cause: Throwable? = null) : TellingMutationResult<Nothing>
}

data class DeleteTellingenResult(
    val deletedCount: Int,
    val cleanedActiveSession: Boolean
)

/**
 * HybridTellingRepository: Beheert alle Room-opslag en atomaire telling-mutaties.
 * Waarborgt dat TellingHeader-updates nooit child-waarnemingen via CASCADE wissen.
 */
class HybridTellingRepository(private val context: Context) {

    private companion object {
        const val TAG = "HybridRepo"
        const val PREFS_NAME = "vt5_prefs"
        const val PREF_TELLING_ID = "pref_telling_id"
        const val PREF_ONLINE_ID = "pref_online_id"
        const val PREF_SAVED_ENVELOPE_JSON = "pref_saved_envelope_json"
        const val KEY_EDITED_PREFIX = "telling_edited_"
        const val PENDING_INDEX_REL_PATH = "VT5/pending_index.json"

        val ALLOWED_EDITABLE_STATUSES = setOf(
            TellingStatus.ACTIEF,
            TellingStatus.EDITED,
            TellingStatus.UPLOADING,
            TellingStatus.GEUPLOAD,
            TellingStatus.RETRY_NEEDED
        )
    }

    private val database by lazy { VoiceTallyDatabase.getDatabase(context) }
    private val tellingDao by lazy { database.tellingDao() }
    private val fileLogger by lazy { FileLogger(context) }

    /**
     * Slaat een waarneming op in Room met veilige header-upsert en correcte onlineid-resolutie.
     */
    suspend fun saveWaarnemingToRoom(
        item: ServerTellingDataItem,
        force: Boolean = false,
        explicitOnlineId: String? = null
    ) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val activeTid = prefs.getString(PREF_TELLING_ID, "").orEmpty().trim()
        val activeOid = prefs.getString(PREF_ONLINE_ID, "").orEmpty().trim()

        val effectiveTid = item.tellingid.trim().ifBlank { activeTid }
        if (effectiveTid.isBlank()) {
            fileLogger.warn("ROOM: Waarneming genegeerd - tellingid is leeg")
            return@withContext
        }

        fileLogger.info("ROOM: saveWaarnemingToRoom aangeroepen (Telling: $effectiveTid, ID: ${item.idLocal})")

        try {
            var header = tellingDao.getHeader(effectiveTid)
            if (header != null && CsvImportPolicy.isUploadBlocked(header.status, header.bron)) {
                fileLogger.warn("ROOM: Waarneming GEWEIGERD — telling [$effectiveTid] is geïmporteerd/gearchiveerd (alleen-lezen).")
                return@withContext
            }
            val effectiveOnlineId = explicitOnlineId?.trim()?.takeIf { it.isNotBlank() }
                ?: header?.onlineid?.trim()?.takeIf { it.isNotBlank() }
                ?: if (activeTid == effectiveTid) activeOid else ""

            val normalizedTotal = item.totaalaantal.trim().ifBlank {
                computeTotalCount(item.aantal, item.aantalterug, item.lokaal)
            }

            val entity = Waarneming(
                idLocal = item.idLocal,
                tellingid = effectiveTid,
                onlineid = effectiveOnlineId,
                soortid = item.soortid,
                aantal = item.aantal,
                richting = item.richting,
                aantalterug = item.aantalterug,
                richtingterug = item.richtingterug,
                sightingdirection = item.sightingdirection,
                lokaal = item.lokaal,
                aantal_plus = item.aantal_plus,
                aantalterug_plus = item.aantalterug_plus,
                lokaal_plus = item.lokaal_plus,
                markeren = item.markeren,
                markerenlokaal = item.markerenlokaal,
                geslacht = item.geslacht,
                leeftijd = item.leeftijd,
                kleed = item.kleed,
                opmerkingen = item.opmerkingen,
                trektype = item.trektype,
                teltype = item.teltype,
                location = item.location,
                height = item.height,
                tijdstip = item.tijdstip,
                groupid = item.groupid,
                uploadtijdstip = item.uploadtijdstip,
                totaalaantal = normalizedTotal
            )

            // Garandeer dat de header met exacte FK tellingid bestaat (via @Upsert, zonder CASCADE-delete)
            if (header == null) {
                fileLogger.warn("ROOM: Automatisch aanmaken header voor telling [$effectiveTid]")
                header = TellingHeader(
                    tellingid = effectiveTid,
                    onlineid = effectiveOnlineId,
                    begintijd = item.tijdstip,
                    status = TellingStatus.ACTIEF
                )
                tellingDao.insertHeader(header)
            }

            tellingDao.insertWaarneming(entity)
            fileLogger.info("ROOM: Waarneming [${item.idLocal}] voor telling [$effectiveTid] succesvol opgeslagen")
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij opslaan waarneming [${item.idLocal}]: ${e.message}")
            Log.e(TAG, "DB Insert error", e)
            logErrorSafely("Fout bij opslaan waarneming [${item.idLocal}]: ${e.message}", e)
        }
    }

    /**
     * Slaat de metadata (header) op in Room via @Upsert (zonder child-records te wissen).
     * @param status Optionele status update (bijv. "geupload")
     */
    suspend fun saveHeaderToRoom(
        envelope: ServerTellingEnvelope,
        status: String = "actief",
        force: Boolean = false
    ) = withContext(Dispatchers.IO) {
        try {
            val tid = envelope.tellingid.trim()
            if (tid.isNotBlank()) {
                val existing = tellingDao.getHeader(tid)
                if (existing != null && CsvImportPolicy.isUploadBlocked(existing.status, existing.bron)) {
                    fileLogger.warn("ROOM: Header-update GEWEIGERD — telling [$tid] is geïmporteerd/gearchiveerd (alleen-lezen).")
                    return@withContext
                }
            }
            val header = envelopeToHeader(envelope, status = status)
            tellingDao.insertHeader(header)
            fileLogger.info("ROOM: Header voor telling [${envelope.tellingid}] opgeslagen (Status: ${header.status})")
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij opslaan header [${envelope.tellingid}]: ${e.message}")
            logErrorSafely("Fout bij opslaan header [${envelope.tellingid}]: ${e.message}", e)
        }
    }

    /**
     * Werkt enkel de status (en optioneel onlineId) van een bestaande header bij.
     */
    suspend fun updateHeaderStatus(
        tellingId: String,
        status: String,
        onlineId: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (tellingId.isBlank()) return@withContext false
        return@withContext try {
            val current = tellingDao.getHeader(tellingId) ?: return@withContext false
            if (CsvImportPolicy.isUploadBlocked(current.status, current.bron)) {
                fileLogger.warn("ROOM: Status-update GEWEIGERD — telling [$tellingId] is geïmporteerd/gearchiveerd (alleen-lezen).")
                return@withContext false
            }
            val updated = current.copy(
                status = TellingStatus.normalize(status),
                onlineid = onlineId?.trim()?.takeIf { it.isNotBlank() } ?: current.onlineid
            )
            tellingDao.updateHeader(updated)
            fileLogger.info("ROOM: Status van telling [$tellingId] bijgewerkt naar [${updated.status}]")
            true
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij status-update [$tellingId]: ${e.message}")
            false
        }
    }

    /**
     * Vervangt één telling-snapshot in Room binnen één atomaire transactie.
     * Voegt samen met bestaande Room-waarnemingen zodat geen enkel record verloren gaat.
     */
    suspend fun replaceTellingSnapshotInRoom(
        envelope: ServerTellingEnvelope,
        status: String = "actief"
    ) = withContext(Dispatchers.IO) {
        val tid = envelope.tellingid.trim()
        if (tid.isBlank()) return@withContext

        try {
            var maxNumericId = 0L
            var mergedSize = 0
            var wasBlocked = false
            database.withTransaction {
                val existingHeader = tellingDao.getHeader(tid)
                if (existingHeader != null && CsvImportPolicy.isUploadBlocked(existingHeader.status, existingHeader.bron)) {
                    wasBlocked = true
                    return@withTransaction
                }
                val existingRoomRecords = tellingDao.getWaarnemingenList(tid, envelope.onlineid)
                val existingOnlineIdByKey = LinkedHashMap<String, String>()
                existingRoomRecords.forEach { rec ->
                    val key = recordMergeKey(rec.idLocal, rec.groupid, rec.tijdstip, rec.soortid, rec.aantal, rec.aantalterug)
                    if (rec.onlineid.isNotBlank()) {
                        existingOnlineIdByKey[key] = rec.onlineid.trim()
                    }
                }

                val mergedMap = LinkedHashMap<String, ServerTellingDataItem>()
                envelope.data.forEach { item ->
                    val key = recordMergeKey(item.idLocal, item.groupid, item.tijdstip, item.soortid, item.aantal, item.aantalterug)
                    mergedMap[key] = item.copy(tellingid = tid)
                }
                existingRoomRecords.forEach { existing ->
                    val item = existing.toServerItem()
                    val key = recordMergeKey(item.idLocal, item.groupid, item.tijdstip, item.soortid, item.aantal, item.aantalterug)
                    if (!mergedMap.containsKey(key)) {
                        mergedMap[key] = item.copy(tellingid = tid)
                    }
                }

                val effectiveOnlineId = envelope.onlineid.trim()
                    .ifBlank { existingHeader?.onlineid?.trim().orEmpty() }

                val mergedEntities = mergedMap.entries.map { (key, item) ->
                    val itemOnlineId = effectiveOnlineId.ifBlank { existingOnlineIdByKey[key].orEmpty() }
                    val total = item.totaalaantal.trim().ifBlank {
                        computeTotalCount(item.aantal, item.aantalterug, item.lokaal)
                    }
                    Waarneming(
                        idLocal = item.idLocal,
                        tellingid = tid,
                        onlineid = itemOnlineId,
                        soortid = item.soortid,
                        aantal = item.aantal,
                        richting = item.richting,
                        aantalterug = item.aantalterug,
                        richtingterug = item.richtingterug,
                        sightingdirection = item.sightingdirection,
                        lokaal = item.lokaal,
                        aantal_plus = item.aantal_plus,
                        aantalterug_plus = item.aantalterug_plus,
                        lokaal_plus = item.lokaal_plus,
                        markeren = item.markeren,
                        markerenlokaal = item.markerenlokaal,
                        geslacht = item.geslacht,
                        leeftijd = item.leeftijd,
                        kleed = item.kleed,
                        opmerkingen = item.opmerkingen,
                        trektype = item.trektype,
                        teltype = item.teltype,
                        location = item.location,
                        height = item.height,
                        tijdstip = item.tijdstip,
                        groupid = item.groupid,
                        uploadtijdstip = item.uploadtijdstip,
                        totaalaantal = total
                    )
                }

                val nrec = mergedEntities.size.toString()
                val nsoort = mergedEntities.asSequence()
                    .map { it.soortid.trim() }
                    .filter { it.isNotBlank() }
                    .toSet()
                    .size
                    .toString()

                val header = envelopeToHeader(
                    envelope = envelope.copy(
                        tellingid = tid,
                        onlineid = effectiveOnlineId,
                        nrec = nrec,
                        nsoort = nsoort
                    ),
                    status = status
                )

                tellingDao.deleteWaarnemingenVoorTellingById(tid)
                tellingDao.insertHeader(header)
                if (mergedEntities.isNotEmpty()) {
                    tellingDao.insertWaarnemingen(mergedEntities)
                }

                maxNumericId = mergedEntities.mapNotNull { it.idLocal.trim().toLongOrNull() }.maxOrNull() ?: 0L
                mergedSize = mergedEntities.size
            }

            if (wasBlocked) {
                fileLogger.warn("ROOM: Snapshot-vervanging GEWEIGERD — telling [$tid] is geïmporteerd/gearchiveerd (alleen-lezen).")
                return@withContext
            }

            if (maxNumericId > 0L) {
                AppDataStore.ensureRecordIdAtLeast(context, tid, maxNumericId + 1L)
            }
            fileLogger.info("ROOM: Snapshot atomisch vervangen voor telling [$tid] met $mergedSize records (was ${envelope.data.size} in envelope)")
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij vervangen snapshot [$tid]: ${e.message}")
            logErrorSafely("Fout bij vervangen snapshot [$tid]: ${e.message}", e)
        }
    }

    /**
     * Markeert een telling atomisch als EDITED en herberekent nrec/nsoort op basis van Room.
     */
    suspend fun markHeaderEditedAndRecalculateCounts(tellingId: String): Boolean = withContext(Dispatchers.IO) {
        val tid = tellingId.trim()
        if (tid.isBlank()) return@withContext false

        return@withContext try {
            var onlineIdForFlags: String? = null
            val updated = database.withTransaction {
                val header = tellingDao.getHeader(tid) ?: return@withTransaction false
                if (CsvImportPolicy.isUploadBlocked(header.status, header.bron)) {
                    return@withTransaction false
                }
                val records = tellingDao.getWaarnemingenByTellingIdStrict(tid)
                val (nrec, nsoort) = computeHeaderCounts(records)
                val editedHeader = header.copy(
                    nrec = nrec,
                    nsoort = nsoort,
                    status = TellingStatus.EDITED
                )
                tellingDao.updateHeader(editedHeader)
                onlineIdForFlags = editedHeader.onlineid
                true
            }
            if (updated) {
                TellingUploadFlags.markNotSent(context, tid, onlineIdForFlags)
            }
            updated
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij markeren als edited [$tid]: ${e.message}")
            logErrorSafely("Fout bij markeren als edited [$tid]: ${e.message}", e)
            false
        }
    }

    /**
     * Finaliseert een succesvol geüploade telling in één atomaire Room-transactie.
     */
    suspend fun finalizeUploadedTellingInRoom(
        preparedEnvelope: ServerTellingEnvelope,
        finalRecords: List<ServerTellingDataItem>,
        effectiveOnlineId: String?
    ) = withContext(Dispatchers.IO) {
        val tid = preparedEnvelope.tellingid.trim()
        if (tid.isBlank()) {
            fileLogger.warn("ROOM: finalizeUploadedTellingInRoom genegeerd - tellingid is leeg")
            return@withContext
        }

        try {
            var resolvedOnlineId = ""
            database.withTransaction {
                val existingHeader = tellingDao.getHeader(tid)
                resolvedOnlineId = effectiveOnlineId?.trim()?.takeIf { it.isNotBlank() }
                    ?: preparedEnvelope.onlineid.trim().ifBlank { existingHeader?.onlineid?.trim().orEmpty() }

                val entities = finalRecords.map { item ->
                    Waarneming(
                        idLocal = item.idLocal,
                        tellingid = tid,
                        onlineid = resolvedOnlineId,
                        soortid = item.soortid,
                        aantal = item.aantal,
                        richting = item.richting,
                        aantalterug = item.aantalterug,
                        richtingterug = item.richtingterug,
                        sightingdirection = item.sightingdirection,
                        lokaal = item.lokaal,
                        aantal_plus = item.aantal_plus,
                        aantalterug_plus = item.aantalterug_plus,
                        lokaal_plus = item.lokaal_plus,
                        markeren = item.markeren,
                        markerenlokaal = item.markerenlokaal,
                        geslacht = item.geslacht,
                        leeftijd = item.leeftijd,
                        kleed = item.kleed,
                        opmerkingen = item.opmerkingen,
                        trektype = item.trektype,
                        teltype = item.teltype,
                        location = item.location,
                        height = item.height,
                        tijdstip = item.tijdstip,
                        groupid = item.groupid,
                        uploadtijdstip = item.uploadtijdstip,
                        totaalaantal = computeTotalCount(item.aantal, item.aantalterug, item.lokaal)
                    )
                }

                val (nrec, nsoort) = computeHeaderCounts(entities)
                val header = envelopeToHeader(
                    envelope = preparedEnvelope.copy(
                        tellingid = tid,
                        onlineid = resolvedOnlineId,
                        uploadtijdstip = preparedEnvelope.uploadtijdstip.ifBlank { existingHeader?.uploadtijdstip.orEmpty() },
                        nrec = nrec,
                        nsoort = nsoort
                    ),
                    status = TellingStatus.GEUPLOAD
                )
                tellingDao.insertHeader(header)
                if (entities.isNotEmpty()) {
                    tellingDao.insertWaarnemingen(entities)
                }
            }
            TellingUploadFlags.markSent(context, tid, resolvedOnlineId)
            fileLogger.info("ROOM: Telling [$tid] atomisch gefinaliseerd als geupload (onlineid=$resolvedOnlineId, records=${finalRecords.size})")
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij finaliseren geüploade telling [$tid]: ${e.message}")
            logErrorSafely("Fout bij finaliseren geüploade telling [$tid]: ${e.message}", e)
        }
    }

    /**
     * Valideert en bewaart bewerkte metadata-velden atomisch in Room.
     * Behoudt onveranderlijke sleutels en herberekent altijd nrec/nsoort uit Room.
     */
    suspend fun saveEditedHeaderAtomically(updatedHeader: TellingHeader): TellingMutationResult<TellingHeader> =
        withContext(Dispatchers.IO) {
            val tid = updatedHeader.tellingid.trim()
            if (tid.isBlank()) {
                return@withContext TellingMutationResult.ValidationError("tellingid mag niet leeg zijn.")
            }

            try {
                val result = database.withTransaction {
                    val current = tellingDao.getHeader(tid)
                        ?: return@withTransaction TellingMutationResult.NotFoundError("Telling [$tid] niet gevonden in Room.")

                    if (CsvImportPolicy.isUploadBlocked(current.status, current.bron)) {
                        return@withTransaction TellingMutationResult.LockedError(
                            "Geïmporteerde of gearchiveerde telling [$tid] is vergrendeld en mag niet worden gewijzigd."
                        )
                    }

                    val beginStr = updatedHeader.begintijd.trim()
                    val beginEpoch = beginStr.toLongOrNull()
                    if (beginEpoch == null || beginEpoch <= 0L) {
                        return@withTransaction TellingMutationResult.ValidationError("Begintijd moet een geldige positieve epoch-tijd zijn.")
                    }

                    val endStr = updatedHeader.eindtijd.trim()
                    if (endStr.isNotEmpty()) {
                        val endEpoch = endStr.toLongOrNull()
                        if (endEpoch == null || endEpoch < beginEpoch) {
                            return@withTransaction TellingMutationResult.ValidationError("Eindtijd mag niet vóór begintijd liggen.")
                        }
                    }

                    val requestedStatus = TellingStatus.normalize(updatedHeader.status)
                    if (requestedStatus !in ALLOWED_EDITABLE_STATUSES) {
                        return@withTransaction TellingMutationResult.ValidationError("Ongeldige status: '${updatedHeader.status}'.")
                    }

                    val tellersActief = validateOptionalNonNegInt("tellersactief", updatedHeader.tellersactief)
                        ?: return@withTransaction TellingMutationResult.ValidationError("tellersactief moet leeg of een geheel getal ≥ 0 zijn.")
                    val tellersAanwezig = validateOptionalNonNegInt("tellersaanwezig", updatedHeader.tellersaanwezig)
                        ?: return@withTransaction TellingMutationResult.ValidationError("tellersaanwezig moet leeg of een geheel getal ≥ 0 zijn.")
                    val metersNet = validateOptionalNonNegInt("metersnet", updatedHeader.metersnet)
                        ?: return@withTransaction TellingMutationResult.ValidationError("metersnet moet leeg of een geheel getal ≥ 0 zijn.")
                    val zicht = validateOptionalNonNegInt("zicht", updatedHeader.zicht)
                        ?: return@withTransaction TellingMutationResult.ValidationError("zicht moet leeg of een geheel getal ≥ 0 zijn.")
                    val windkracht = validateOptionalNonNegInt("windkracht", updatedHeader.windkracht)
                        ?: return@withTransaction TellingMutationResult.ValidationError("windkracht moet leeg of een geheel getal ≥ 0 zijn.")
                    val bewolking = validateOptionalNonNegInt("bewolking", updatedHeader.bewolking)
                        ?: return@withTransaction TellingMutationResult.ValidationError("bewolking moet leeg of een geheel getal ≥ 0 zijn.")
                    val temperatuur = validateOptionalSignedDecimal(updatedHeader.temperatuur)
                        ?: return@withTransaction TellingMutationResult.ValidationError("temperatuur moet leeg of een geldig decimaal getal zijn.")
                    val hpa = validateOptionalSignedDecimal(updatedHeader.hpa)
                        ?: return@withTransaction TellingMutationResult.ValidationError("hpa moet leeg of een geldig decimaal getal zijn.")

                    val records = tellingDao.getWaarnemingenByTellingIdStrict(tid)
                    val (nrec, nsoort) = computeHeaderCounts(records)

                    val candidate = current.copy(
                        onlineid = updatedHeader.onlineid.trim(),
                        telpostid = updatedHeader.telpostid.trim(),
                        begintijd = beginStr,
                        eindtijd = endStr,
                        tellers = updatedHeader.tellers.trim(),
                        weer = updatedHeader.weer.trim(),
                        windrichting = updatedHeader.windrichting.trim(),
                        windkracht = windkracht,
                        temperatuur = temperatuur,
                        bewolking = bewolking,
                        bewolkinghoogte = updatedHeader.bewolkinghoogte.trim(),
                        neerslag = updatedHeader.neerslag.trim(),
                        duurneerslag = updatedHeader.duurneerslag.trim(),
                        zicht = zicht,
                        tellersactief = tellersActief,
                        tellersaanwezig = tellersAanwezig,
                        typetelling = updatedHeader.typetelling.trim(),
                        metersnet = metersNet,
                        geluid = updatedHeader.geluid.trim(),
                        opmerkingen = updatedHeader.opmerkingen.trim(),
                        hydro = updatedHeader.hydro.trim(),
                        hpa = hpa,
                        equipment = updatedHeader.equipment.trim(),
                        uploadtijdstip = updatedHeader.uploadtijdstip.trim(),
                        nrec = nrec,
                        nsoort = nsoort,
                        status = requestedStatus
                    )

                    val metadataChanged = hasHeaderMetadataChanged(current, candidate)
                    val currentStatus = TellingStatus.normalize(current.status)
                    val finalStatus = if (metadataChanged && requestedStatus == currentStatus) {
                        TellingStatus.EDITED
                    } else {
                        requestedStatus
                    }
                    val finalHeader = candidate.copy(status = finalStatus)
                    tellingDao.updateHeader(finalHeader)
                    TellingMutationResult.Success(finalHeader)
                }

                if (result is TellingMutationResult.Success) {
                    val saved = result.value
                    if (saved.status == TellingStatus.GEUPLOAD) {
                        TellingUploadFlags.markSent(context, saved.tellingid, saved.onlineid)
                    } else if (TellingStatus.isPendingUpload(saved.status)) {
                        TellingUploadFlags.markNotSent(context, saved.tellingid, saved.onlineid)
                    }
                    fileLogger.info("ROOM: Header [$tid] atomisch opgeslagen (Status: ${saved.status}, nrec=${saved.nrec}, nsoort=${saved.nsoort})")
                }
                result
            } catch (e: Exception) {
                fileLogger.error("ROOM: Fout bij atomisch opslaan header [$tid]: ${e.message}")
                logErrorSafely("Fout bij atomisch opslaan header [$tid]: ${e.message}", e)
                TellingMutationResult.Failure(e.message ?: "Onbekende databasefout", e)
            }
        }

    /**
     * Valideert alle 27 velden en werkt een bestaande waarneming atomisch bij in Room.
     * Herberekent nrec/nsoort en zet header-status op EDITED.
     */
    suspend fun saveEditedWaarnemingAtomically(updated: Waarneming): TellingMutationResult<Waarneming> =
        withContext(Dispatchers.IO) {
            val tid = updated.tellingid.trim()
            val localId = updated.idLocal.trim()
            if (tid.isBlank() || localId.isBlank()) {
                return@withContext TellingMutationResult.ValidationError("tellingid en idLocal mogen niet leeg zijn.")
            }

            try {
                var headerOnlineIdForFlags: String? = null
                val result = database.withTransaction {
                    val header = tellingDao.getHeader(tid)
                        ?: return@withTransaction TellingMutationResult.NotFoundError("Telling [$tid] niet gevonden in Room.")

                    if (CsvImportPolicy.isUploadBlocked(header.status, header.bron)) {
                        return@withTransaction TellingMutationResult.LockedError(
                            "Geïmporteerde of gearchiveerde telling [$tid] is vergrendeld."
                        )
                    }

                    val existing = tellingDao.getWaarnemingById(localId, tid)
                        ?: return@withTransaction TellingMutationResult.NotFoundError("Waarneming [$localId] niet gevonden in telling [$tid].")

                    val validated = validateAndNormalizeWaarneming(
                        draft = updated,
                        tellingId = tid,
                        idLocal = localId,
                        defaultOnlineId = existing.onlineid.trim().ifBlank { header.onlineid.trim() },
                        fallbackGroupId = existing.groupid.trim().ifBlank { localId }
                    )
                    if (validated !is TellingMutationResult.Success) {
                        return@withTransaction validated
                    }

                    val normalized = validated.value
                    tellingDao.updateWaarneming(normalized)
                    val records = tellingDao.getWaarnemingenByTellingIdStrict(tid)
                    val (nrec, nsoort) = computeHeaderCounts(records)
                    tellingDao.updateHeader(
                        header.copy(
                            nrec = nrec,
                            nsoort = nsoort,
                            status = TellingStatus.EDITED
                        )
                    )
                    headerOnlineIdForFlags = header.onlineid
                    TellingMutationResult.Success(normalized)
                }

                if (result is TellingMutationResult.Success) {
                    TellingUploadFlags.markNotSent(context, tid, headerOnlineIdForFlags)
                    fileLogger.info("ROOM: Waarneming [$localId] in telling [$tid] atomisch bijgewerkt (totaal=${result.value.totaalaantal})")
                }
                result
            } catch (e: Exception) {
                fileLogger.error("ROOM: Fout bij bijwerken waarneming [$localId] in telling [$tid]: ${e.message}")
                logErrorSafely("Fout bij bijwerken waarneming [$localId] in telling [$tid]: ${e.message}", e)
                TellingMutationResult.Failure(e.message ?: "Onbekende databasefout", e)
            }
        }

    /**
     * Voegt een nieuwe waarneming toe met botsingsvrij idLocal binnen één atomaire transactie.
     */
    suspend fun addWaarnemingAtomically(
        tellingId: String,
        draft: Waarneming
    ): TellingMutationResult<Waarneming> = withContext(Dispatchers.IO) {
        val tid = tellingId.trim()
        if (tid.isBlank()) {
            return@withContext TellingMutationResult.ValidationError("tellingid mag niet leeg zijn.")
        }

        try {
            val initialHeader = tellingDao.getHeader(tid)
                ?: return@withContext TellingMutationResult.NotFoundError("Telling [$tid] niet gevonden in Room.")

            if (CsvImportPolicy.isUploadBlocked(initialHeader.status, initialHeader.bron)) {
                return@withContext TellingMutationResult.LockedError(
                    "Geïmporteerde of gearchiveerde telling [$tid] is vergrendeld."
                )
            }

            // Valideer eerst zodat ongeldige invoer geen record-ID's verbruikt.
            val dryRunValidation = validateAndNormalizeWaarneming(
                draft = draft,
                tellingId = tid,
                idLocal = "0",
                defaultOnlineId = initialHeader.onlineid.trim(),
                fallbackGroupId = "0"
            )
            if (dryRunValidation !is TellingMutationResult.Success) {
                return@withContext dryRunValidation
            }

            val maxLocalId = tellingDao.getMaxNumericLocalId(tid) ?: 0L
            AppDataStore.ensureRecordIdAtLeast(context, tid, maxLocalId + 1L)
            val candidateId = AppDataStore.nextRecordId(context, tid)

            var usedFallbackNextId: Long? = null
            var headerOnlineIdForFlags: String? = null
            val result = database.withTransaction {
                val header = tellingDao.getHeader(tid)
                    ?: return@withTransaction TellingMutationResult.NotFoundError("Telling [$tid] niet gevonden in Room.")

                if (CsvImportPolicy.isUploadBlocked(header.status, header.bron)) {
                    return@withTransaction TellingMutationResult.LockedError(
                        "Geïmporteerde of gearchiveerde telling [$tid] is vergrendeld."
                    )
                }

                val safeId = if (tellingDao.getWaarnemingById(candidateId, tid) != null) {
                    val txMax = tellingDao.getMaxNumericLocalId(tid) ?: 0L
                    usedFallbackNextId = txMax + 2L
                    (txMax + 1L).toString()
                } else {
                    candidateId
                }

                val validated = validateAndNormalizeWaarneming(
                    draft = draft,
                    tellingId = tid,
                    idLocal = safeId,
                    defaultOnlineId = header.onlineid.trim(),
                    fallbackGroupId = safeId
                )
                if (validated !is TellingMutationResult.Success) {
                    return@withTransaction validated
                }

                val normalized = validated.value
                tellingDao.insertWaarneming(normalized)
                val records = tellingDao.getWaarnemingenByTellingIdStrict(tid)
                val (nrec, nsoort) = computeHeaderCounts(records)
                tellingDao.updateHeader(
                    header.copy(
                        nrec = nrec,
                        nsoort = nsoort,
                        status = TellingStatus.EDITED
                    )
                )
                headerOnlineIdForFlags = header.onlineid
                TellingMutationResult.Success(normalized)
            }

            usedFallbackNextId?.let { nextMin ->
                AppDataStore.ensureRecordIdAtLeast(context, tid, nextMin)
            }
            if (result is TellingMutationResult.Success) {
                TellingUploadFlags.markNotSent(context, tid, headerOnlineIdForFlags)
                fileLogger.info("ROOM: Nieuwe waarneming [${result.value.idLocal}] atomisch toegevoegd aan telling [$tid]")
            }
            result
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij toevoegen waarneming aan telling [$tid]: ${e.message}")
            logErrorSafely("Fout bij toevoegen waarneming aan telling [$tid]: ${e.message}", e)
            TellingMutationResult.Failure(e.message ?: "Onbekende databasefout", e)
        }
    }

    /**
     * Verwijdert één waarneming atomisch uit Room, herberekent nrec/nsoort en zet status op EDITED.
     */
    suspend fun deleteWaarnemingAtomically(
        tellingId: String,
        idLocal: String
    ): TellingMutationResult<TellingHeader> = withContext(Dispatchers.IO) {
        val tid = tellingId.trim()
        val localId = idLocal.trim()
        if (tid.isBlank() || localId.isBlank()) {
            return@withContext TellingMutationResult.ValidationError("tellingid en idLocal mogen niet leeg zijn.")
        }

        try {
            val result = database.withTransaction {
                val header = tellingDao.getHeader(tid)
                    ?: return@withTransaction TellingMutationResult.NotFoundError("Telling [$tid] niet gevonden in Room.")

                if (CsvImportPolicy.isUploadBlocked(header.status, header.bron)) {
                    return@withTransaction TellingMutationResult.LockedError(
                        "Geïmporteerde of gearchiveerde telling [$tid] is vergrendeld."
                    )
                }

                val deletedRows = tellingDao.deleteWaarnemingByKey(localId, tid)
                if (deletedRows == 0) {
                    return@withTransaction TellingMutationResult.NotFoundError("Waarneming [$localId] niet gevonden in telling [$tid].")
                }

                val remaining = tellingDao.getWaarnemingenByTellingIdStrict(tid)
                val (nrec, nsoort) = computeHeaderCounts(remaining)
                val updatedHeader = header.copy(
                    nrec = nrec,
                    nsoort = nsoort,
                    status = TellingStatus.EDITED
                )
                tellingDao.updateHeader(updatedHeader)
                TellingMutationResult.Success(updatedHeader)
            }

            if (result is TellingMutationResult.Success) {
                TellingUploadFlags.markNotSent(context, tid, result.value.onlineid)
                fileLogger.info("ROOM: Waarneming [$localId] atomisch verwijderd uit telling [$tid] (nrec=${result.value.nrec})")
            }
            result
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij verwijderen waarneming [$localId] uit telling [$tid]: ${e.message}")
            logErrorSafely("Fout bij verwijderen waarneming [$localId] uit telling [$tid]: ${e.message}", e)
            TellingMutationResult.Failure(e.message ?: "Onbekende databasefout", e)
        }
    }

    /**
     * Verwijdert één of meerdere tellingen atomisch inclusief waarnemingen, ai_logs en sync_logs,
     * en ruimt daarna vlaggen, tellers en eventuele actieve sessiebestanden op.
     */
    suspend fun deleteTellingenAtomically(tellingIds: List<String>): DeleteTellingenResult =
        withContext(Dispatchers.IO) {
            val ids = tellingIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (ids.isEmpty()) return@withContext DeleteTellingenResult(0, false)

            val idSet = ids.toSet()
            val headersBeforeDelete = ids.mapNotNull { tellingDao.getHeader(it) }
            val deletedOnlineIds = headersBeforeDelete
                .map { it.onlineid.trim() }
                .filter { it.isNotBlank() }
                .toSet()

            var deletedCount = 0
            database.withTransaction {
                ids.forEach { id ->
                    tellingDao.deleteWaarnemingenVoorTellingById(id)
                    tellingDao.deleteAiLogsForTelling(id)
                    tellingDao.deleteSyncLogsForTelling(id)
                    deletedCount += tellingDao.deleteHeaderVoorTellingById(id)
                }
            }

            var cleanedActiveSession = false

            // Post-commit opruiming (best-effort zodat een bestandfout de DB-delete niet verbergt)
            runCatching {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                headersBeforeDelete.forEach { header ->
                    TellingUploadFlags.markNotSent(context, header.tellingid, header.onlineid)
                    TellingUploadFlags.clearFlag(context, header.tellingid, header.onlineid)
                }
                ids.forEach { id ->
                    TellingUploadFlags.markNotSent(context, id, null)
                    prefs.edit { remove(KEY_EDITED_PREFIX + id) }
                    AppDataStore.clearRecordIdCounter(context, id)
                }

                val activeTid = prefs.getString(PREF_TELLING_ID, "").orEmpty().trim()
                val activeOid = prefs.getString(PREF_ONLINE_ID, "").orEmpty().trim()
                val matchesActivePrefs = activeTid in idSet || (activeOid.isNotBlank() && activeOid in deletedOnlineIds)
                if (matchesActivePrefs) {
                    prefs.edit {
                        remove(PREF_TELLING_ID)
                        remove(PREF_ONLINE_ID)
                        remove(PREF_SAVED_ENVELOPE_JSON)
                    }
                    cleanedActiveSession = true
                }
            }.onFailure { e ->
                fileLogger.warn("ROOM: Waarschuwing bij prefs/flag cleanup na delete: ${e.message}")
            }

            runCatching {
                val persistence = TellingEnvelopePersistence(context, SaFStorageHelper(context))
                val savedEnvelope = persistence.loadSavedEnvelope()
                if (savedEnvelope != null) {
                    val envTid = savedEnvelope.tellingid.trim()
                    val envOid = savedEnvelope.onlineid.trim()
                    if (envTid in idSet || (envOid.isNotBlank() && envOid in deletedOnlineIds)) {
                        persistence.clearSavedEnvelope()
                        cleanedActiveSession = true
                    }
                }
            }.onFailure { e ->
                fileLogger.warn("ROOM: Waarschuwing bij active_telling.json cleanup na delete: ${e.message}")
            }

            runCatching {
                val indexFile = File(context.filesDir, PENDING_INDEX_REL_PATH)
                if (indexFile.exists()) {
                    val raw = indexFile.readText(Charsets.UTF_8)
                    if (raw.isNotBlank()) {
                        val items = VT5App.json.decodeFromString(
                            ListSerializer(ServerTellingDataItem.serializer()),
                            raw
                        )
                        val remaining = items.filterNot { it.tellingid.trim() in idSet }
                        if (remaining.size != items.size) {
                            if (remaining.isEmpty()) {
                                indexFile.delete()
                            } else {
                                val encoded = VT5App.json.encodeToString(
                                    ListSerializer(ServerTellingDataItem.serializer()),
                                    remaining
                                )
                                writeTextAtomically(indexFile, encoded)
                            }
                            cleanedActiveSession = true
                        }
                    }
                }
            }.onFailure { e ->
                fileLogger.warn("ROOM: Waarschuwing bij pending_index.json cleanup na delete: ${e.message}")
            }

            fileLogger.info("ROOM: $deletedCount telling(en) atomisch verwijderd (cleanedActiveSession=$cleanedActiveSession)")
            DeleteTellingenResult(
                deletedCount = deletedCount,
                cleanedActiveSession = cleanedActiveSession
            )
        }

    /**
     * Haalt waarnemingen uit Room als Flow.
     */
    fun getWaarnemingenFlow(tellingId: String, onlineId: String = ""): Flow<List<Waarneming>> {
        return tellingDao.getWaarnemingenFlow(tellingId, onlineId)
    }

    /**
     * Haalt alle waarnemingen voor een telling op als lijst.
     */
    suspend fun getWaarnemingenList(tellingId: String, onlineId: String = ""): List<Waarneming> =
        withContext(Dispatchers.IO) {
            return@withContext tellingDao.getWaarnemingenList(tellingId, onlineId)
        }

    /**
     * Verwijdert een waarneming uit Room.
     */
    suspend fun deleteWaarnemingFromRoom(item: ServerTellingDataItem) = withContext(Dispatchers.IO) {
        try {
            val entity = Waarneming(idLocal = item.idLocal, tellingid = item.tellingid)
            tellingDao.deleteWaarneming(entity)
            fileLogger.info("ROOM: Waarneming [${item.idLocal}] verwijderd")
        } catch (e: Exception) {
            fileLogger.error("ROOM: Fout bij verwijderen waarneming [${item.idLocal}]: ${e.message}")
        }
    }

    private fun envelopeToHeader(envelope: ServerTellingEnvelope, status: String): TellingHeader {
        return TellingHeader(
            tellingid = envelope.tellingid,
            onlineid = envelope.onlineid,
            externid = envelope.externid,
            timezoneid = envelope.timezoneid,
            bron = envelope.bron,
            telpostid = envelope.telpostid,
            begintijd = envelope.begintijd,
            eindtijd = envelope.eindtijd,
            tellers = envelope.tellers,
            weer = envelope.weer,
            windrichting = envelope.windrichting,
            windkracht = envelope.windkracht,
            temperatuur = envelope.temperatuur,
            bewolking = envelope.bewolking,
            bewolkinghoogte = envelope.bewolkinghoogte,
            neerslag = envelope.neerslag,
            duurneerslag = envelope.duurneerslag,
            zicht = envelope.zicht,
            tellersactief = envelope.tellersactief,
            tellersaanwezig = envelope.tellersaanwezig,
            typetelling = envelope.typetelling,
            metersnet = envelope.metersnet,
            geluid = envelope.geluid,
            opmerkingen = envelope.opmerkingen,
            hydro = envelope.hydro,
            hpa = envelope.hpa,
            equipment = envelope.equipment,
            uuid = envelope.uuid,
            uploadtijdstip = envelope.uploadtijdstip,
            nrec = envelope.nrec,
            nsoort = envelope.nsoort,
            status = TellingStatus.normalize(status)
        )
    }

    private fun validateAndNormalizeWaarneming(
        draft: Waarneming,
        tellingId: String,
        idLocal: String,
        defaultOnlineId: String,
        fallbackGroupId: String
    ): TellingMutationResult<Waarneming> {
        val soortId = draft.soortid.trim()
        if (soortId.isBlank()) {
            return TellingMutationResult.ValidationError("soortid mag niet leeg zijn.")
        }

        val aantal = parseNonNegativeInt(draft.aantal)
            ?: return TellingMutationResult.ValidationError("aantal moet een geheel getal ≥ 0 zijn.")
        val aantalTerug = parseNonNegativeInt(draft.aantalterug)
            ?: return TellingMutationResult.ValidationError("aantalterug moet een geheel getal ≥ 0 zijn.")
        val lokaal = parseNonNegativeInt(draft.lokaal)
            ?: return TellingMutationResult.ValidationError("lokaal moet een geheel getal ≥ 0 zijn.")
        val aantalPlus = parseNonNegativeInt(draft.aantal_plus)
            ?: return TellingMutationResult.ValidationError("aantal_plus moet een geheel getal ≥ 0 zijn.")
        val aantalTerugPlus = parseNonNegativeInt(draft.aantalterug_plus)
            ?: return TellingMutationResult.ValidationError("aantalterug_plus moet een geheel getal ≥ 0 zijn.")
        val lokaalPlus = parseNonNegativeInt(draft.lokaal_plus)
            ?: return TellingMutationResult.ValidationError("lokaal_plus moet een geheel getal ≥ 0 zijn.")

        val markeren = normalizeBooleanFlag(draft.markeren)
            ?: return TellingMutationResult.ValidationError("markeren moet '0', '1', 'true' of 'false' zijn.")
        val markerenLokaal = normalizeBooleanFlag(draft.markerenlokaal)
            ?: return TellingMutationResult.ValidationError("markerenlokaal moet '0', '1', 'true' of 'false' zijn.")

        val tijdstipStr = draft.tijdstip.trim()
        val tijdstipEpoch = tijdstipStr.toLongOrNull()
        if (tijdstipEpoch == null || tijdstipEpoch <= 0L) {
            return TellingMutationResult.ValidationError("tijdstip moet een geldige positieve epoch-tijd zijn.")
        }

        val total = (aantal + aantalTerug + lokaal).toString()
        val normalized = Waarneming(
            idLocal = idLocal,
            tellingid = tellingId,
            onlineid = draft.onlineid.trim().ifBlank { defaultOnlineId },
            soortid = soortId,
            aantal = aantal.toString(),
            richting = draft.richting.trim(),
            aantalterug = aantalTerug.toString(),
            richtingterug = draft.richtingterug.trim(),
            sightingdirection = draft.sightingdirection.trim(),
            lokaal = lokaal.toString(),
            aantal_plus = aantalPlus.toString(),
            aantalterug_plus = aantalTerugPlus.toString(),
            lokaal_plus = lokaalPlus.toString(),
            markeren = markeren,
            markerenlokaal = markerenLokaal,
            geslacht = draft.geslacht.trim(),
            leeftijd = draft.leeftijd.trim(),
            kleed = draft.kleed.trim(),
            opmerkingen = draft.opmerkingen.trim(),
            trektype = draft.trektype.trim(),
            teltype = draft.teltype.trim(),
            location = draft.location.trim(),
            height = draft.height.trim(),
            tijdstip = tijdstipStr,
            groupid = draft.groupid.trim().ifBlank { fallbackGroupId },
            uploadtijdstip = draft.uploadtijdstip.trim(),
            totaalaantal = total
        )
        return TellingMutationResult.Success(normalized)
    }

    private fun hasHeaderMetadataChanged(current: TellingHeader, candidate: TellingHeader): Boolean {
        return current.onlineid != candidate.onlineid ||
            current.telpostid != candidate.telpostid ||
            current.begintijd != candidate.begintijd ||
            current.eindtijd != candidate.eindtijd ||
            current.tellers != candidate.tellers ||
            current.weer != candidate.weer ||
            current.windrichting != candidate.windrichting ||
            current.windkracht != candidate.windkracht ||
            current.temperatuur != candidate.temperatuur ||
            current.bewolking != candidate.bewolking ||
            current.bewolkinghoogte != candidate.bewolkinghoogte ||
            current.neerslag != candidate.neerslag ||
            current.duurneerslag != candidate.duurneerslag ||
            current.zicht != candidate.zicht ||
            current.tellersactief != candidate.tellersactief ||
            current.tellersaanwezig != candidate.tellersaanwezig ||
            current.typetelling != candidate.typetelling ||
            current.metersnet != candidate.metersnet ||
            current.geluid != candidate.geluid ||
            current.opmerkingen != candidate.opmerkingen ||
            current.hydro != candidate.hydro ||
            current.hpa != candidate.hpa ||
            current.equipment != candidate.equipment ||
            current.uploadtijdstip != candidate.uploadtijdstip
    }

    private fun computeHeaderCounts(records: List<Waarneming>): Pair<String, String> {
        val nrec = records.size.toString()
        val nsoort = records.asSequence()
            .map { it.soortid.trim() }
            .filter { it.isNotBlank() }
            .toSet()
            .size
            .toString()
        return nrec to nsoort
    }

    private fun computeTotalCount(aantal: String, aantalTerug: String, lokaal: String): String {
        val main = aantal.trim().toIntOrNull() ?: 0
        val ret = aantalTerug.trim().toIntOrNull() ?: 0
        val loc = lokaal.trim().toIntOrNull() ?: 0
        return (main + ret + loc).toString()
    }

    private fun parseNonNegativeInt(raw: String): Int? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0
        val parsed = trimmed.toIntOrNull() ?: return null
        return if (parsed >= 0) parsed else null
    }

    private fun validateOptionalNonNegInt(@Suppress("UNUSED_PARAMETER") field: String, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toIntOrNull() ?: return null
        return if (parsed >= 0) parsed.toString() else null
    }

    private fun validateOptionalSignedDecimal(raw: String): String? {
        val trimmed = raw.trim().replace(',', '.')
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toDoubleOrNull() ?: return null
        return if (parsed.isFinite()) trimmed else null
    }

    private fun normalizeBooleanFlag(raw: String): String? {
        return when (raw.trim().lowercase()) {
            "", "0", "false" -> "0"
            "1", "true" -> "1"
            else -> null
        }
    }

    private fun recordMergeKey(
        idLocal: String,
        groupid: String,
        tijdstip: String,
        soortid: String,
        aantal: String,
        aantalterug: String
    ): String {
        return idLocal.takeIf { it.isNotBlank() }
            ?: groupid.takeIf { it.isNotBlank() }
            ?: "${tijdstip}_${soortid}_${aantal}_${aantalterug}"
    }

    private fun writeTextAtomically(target: File, content: String) {
        val parent = target.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()
        val temp = File(parent, "${target.name}.tmp")
        temp.writeText(content, Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    /**
     * Centrale definitie van een niet-geüploade, actieve (niet-geïmporteerde) telling.
     */
    fun isHeaderUnfinished(header: TellingHeader): Boolean {
        return !CsvImportPolicy.isUploadBlocked(header.status, header.bron) &&
            !TellingStatus.isUploadCompleted(header.status) &&
            !TellingUploadFlags.isSent(context, header.tellingid, header.onlineid)
    }

    /**
     * Haalt alle niet-geüploade, niet-geïmporteerde tellingen op, nieuwste eerst.
     */
    suspend fun getUnfinishedHeaders(): List<TellingHeader> = withContext(Dispatchers.IO) {
        tellingDao.getAllHeaders()
            .filter(::isHeaderUnfinished)
            .sortedWith(
                compareByDescending<TellingHeader> { it.begintijd.trim().toLongOrNull() ?: 0L }
                    .thenByDescending { it.tellingid.trim() }
            )
    }

    /**
     * Markeert een telling atomisch als GEUPLOAD (weigert geïmporteerde/gearchiveerde tellingen)
     * en ruimt bijbehorende pending-index, actieve sessie-prefs en active_telling.json op.
     */
    suspend fun markTellingCompletedAndCleanup(tellingId: String): Boolean = withContext(Dispatchers.IO) {
        val tid = tellingId.trim()
        if (tid.isBlank()) return@withContext false

        val saved = database.withTransaction {
            val current = tellingDao.getHeader(tid) ?: return@withTransaction null
            if (CsvImportPolicy.isUploadBlocked(current.status, current.bron)) {
                return@withTransaction null
            }
            val updated = current.copy(status = TellingStatus.GEUPLOAD)
            tellingDao.updateHeader(updated)
            updated
        } ?: run {
            fileLogger.warn("ROOM: Markeren als GEUPLOAD overgeslagen/geweigerd voor telling [$tid]")
            return@withContext false
        }

        val savedTid = saved.tellingid.trim()
        val savedOid = saved.onlineid.trim()

        TellingUploadFlags.markSent(context, savedTid, savedOid)
        runCatching {
            TellingRecoveryManager(context).clearPendingIndexForTelling(savedTid)
        }.onFailure { e ->
            fileLogger.warn("ROOM: Kon pending_index niet opschonen voor telling [$savedTid]: ${e.message}")
        }

        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val activeTid = prefs.getString(PREF_TELLING_ID, "").orEmpty().trim()
            val activeOid = prefs.getString(PREF_ONLINE_ID, "").orEmpty().trim()
            val matchesActive = activeTid == savedTid || (savedOid.isNotBlank() && activeOid == savedOid)
            if (matchesActive) {
                prefs.edit {
                    remove(PREF_TELLING_ID)
                    remove(PREF_ONLINE_ID)
                    remove(PREF_SAVED_ENVELOPE_JSON)
                }
            }
        }.onFailure { e ->
            fileLogger.warn("ROOM: Kon actieve prefs niet opschonen voor telling [$savedTid]: ${e.message}")
        }

        runCatching {
            val persistence = TellingEnvelopePersistence(context, SaFStorageHelper(context))
            val savedEnvelope = persistence.loadSavedEnvelope()
            if (savedEnvelope != null) {
                val envTid = savedEnvelope.tellingid.trim()
                val envOid = savedEnvelope.onlineid.trim()
                if (envTid == savedTid || (savedOid.isNotBlank() && envOid == savedOid)) {
                    persistence.clearSavedEnvelope()
                }
            }
        }.onFailure { e ->
            fileLogger.warn("ROOM: Kon active_telling.json niet opschonen voor telling [$savedTid]: ${e.message}")
        }

        fileLogger.info("ROOM: Telling [$savedTid] atomisch als GEUPLOAD gemarkeerd en opgeschoond")
        true
    }

    private suspend fun logErrorSafely(message: String, throwable: Throwable) {
        try {
            ErrorLogger.logError(context, TAG, message, throwable)
        } catch (_: Exception) {
        }
    }
}
