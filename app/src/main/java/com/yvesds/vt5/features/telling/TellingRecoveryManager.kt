package com.yvesds.vt5.features.telling

import android.content.Context
import android.util.Log
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.core.database.toServerEnvelope
import com.yvesds.vt5.core.database.toServerItem
import com.yvesds.vt5.core.import.CsvImportPolicy
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.net.ServerTellingDataItem
import com.yvesds.vt5.net.ServerTellingEnvelope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * TellingRecoveryManager: Centrale multi-source herstel-engine voor tellingen na crash of lege batterij.
 *
 * Bronnen (Room heeft altijd voorrang voor bestaande records zodat bewerkingen nooit overschreven worden):
 * 1. Room DB (telling_headers + waarnemingen)
 * 2. SAF én internal active_telling.json (via TellingEnvelopePersistence.loadAllSavedEnvelopes)
 * 3. vt5_prefs pref_saved_envelope_json
 * 4. filesDir/VT5/pending_index.json
 * 5. SAF én internal exports-map (*_rec_*.txt backups: JSON_ITEM, volledige JSON, of legacy Full Item fallback)
 */
class TellingRecoveryManager(private val context: Context) {

    data class ParsedBackupRecord(
        val item: ServerTellingDataItem,
        val onlineId: String = ""
    )

    data class RecoveryResult(
        val tellingId: String,
        val onlineId: String,
        val header: TellingHeader?,
        val envelope: ServerTellingEnvelope?,
        val records: List<ServerTellingDataItem>,
        val recoveredMissingCount: Int,
        val sourcesUsed: Set<String>
    )

    data class ScanRecoveryReport(
        val sessionsHealed: Int,
        val recordsRecovered: Int,
        val recoveredTellingIds: List<String>,
        val scannedBackupFiles: Int
    )

    companion object {
        private const val TAG = "TellingRecoveryManager"
        private const val PREFS_NAME = "vt5_prefs"
        private const val PREF_SAVED_ENVELOPE_JSON = "pref_saved_envelope_json"
        private const val PENDING_INDEX_REL_PATH = "VT5/pending_index.json"
        private const val EXPORTS_REL_PATH = "VT5/exports"
        private const val MAX_BACKUP_FILE_BYTES = 256L * 1024L

        private val scanMutex = Mutex()
        private val lenientJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private val SERVER_ITEM_FIELDS = listOf(
            "idLocal",
            "tellingid",
            "soortid",
            "aantal",
            "richting",
            "aantalterug",
            "richtingterug",
            "sightingdirection",
            "lokaal",
            "aantal_plus",
            "aantalterug_plus",
            "lokaal_plus",
            "markeren",
            "markerenlokaal",
            "geslacht",
            "leeftijd",
            "kleed",
            "opmerkingen",
            "trektype",
            "teltype",
            "location",
            "height",
            "tijdstip",
            "groupid",
            "uploadtijdstip",
            "totaalaantal"
        )

        /**
         * Parset een enkel record-backupbestand (JSON_ITEM-regel, pure JSON, of legacy tekstformat).
         */
        fun parseBackupRecord(text: String): ParsedBackupRecord? {
            if (text.isBlank()) return null

            val headerLines = extractHeaderLines(text)
            val headerOnlineId = headerLines["onlineid"].orEmpty().takeUnless { it == "-" }.orEmpty()
            val jsonPrefixKey = TellingBackupManager.JSON_ITEM_PREFIX.trimEnd()

            // Prioriteit 1: expliciete JSON_ITEM-regel met alle 26 velden
            val jsonLine = text.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith(jsonPrefixKey, ignoreCase = true) }
            if (jsonLine != null) {
                val payload = jsonLine.substringAfter(":").trim()
                val parsed = runCatching {
                    lenientJson.decodeFromString(ServerTellingDataItem.serializer(), payload)
                }.getOrNull()
                if (parsed != null && parsed.idLocal.isNotBlank() && parsed.soortid.isNotBlank()) {
                    return ParsedBackupRecord(
                        item = withComputedTotalIfBlank(parsed),
                        onlineId = headerOnlineId
                    )
                }
            }

            // Prioriteit 2: volledig bestand is JSON ServerTellingDataItem
            val trimmedText = text.trim()
            if (trimmedText.startsWith("{")) {
                val parsedFull = runCatching {
                    lenientJson.decodeFromString(ServerTellingDataItem.serializer(), trimmedText)
                }.getOrNull()
                if (parsedFull != null && parsedFull.idLocal.isNotBlank() && parsedFull.soortid.isNotBlank()) {
                    return ParsedBackupRecord(
                        item = withComputedTotalIfBlank(parsedFull),
                        onlineId = headerOnlineId
                    )
                }
            }

            // Prioriteit 3: legacy fallback (gelabelde kopregels + Full Item: ServerTellingDataItem(...))
            val parsedMap = parseLegacyFullItemToMap(text)
            val idLocal = parsedMap["idLocal"].orEmpty().ifBlank { headerLines["idlocal"].orEmpty() }
            val tellingId = parsedMap["tellingid"].orEmpty().ifBlank { headerLines["tellingid"].orEmpty() }
            val soortId = parsedMap["soortid"].orEmpty().ifBlank { headerLines["soortid"].orEmpty() }

            if (idLocal.isBlank() || soortId.isBlank() || (tellingId.isBlank() && headerOnlineId.isBlank())) {
                return null
            }

            val aantal = parsedMap["aantal"].orEmpty().ifBlank { headerLines["aantal"].orEmpty().ifBlank { "0" } }
            val aantalTerug = parsedMap["aantalterug"].orEmpty().ifBlank { headerLines["aantal terug"].orEmpty().ifBlank { "0" } }
            val lokaal = parsedMap["lokaal"].orEmpty().ifBlank { "0" }
            val groupId = parsedMap["groupid"].orEmpty().ifBlank { headerLines["groupid"].orEmpty().ifBlank { idLocal } }
            val timestamp = parsedMap["tijdstip"].orEmpty().ifBlank { headerLines["timestamp"].orEmpty() }

            val item = withComputedTotalIfBlank(
                ServerTellingDataItem(
                    idLocal = idLocal,
                    tellingid = tellingId,
                    soortid = soortId,
                    aantal = aantal,
                    richting = parsedMap["richting"].orEmpty(),
                    aantalterug = aantalTerug,
                    richtingterug = parsedMap["richtingterug"].orEmpty(),
                    sightingdirection = parsedMap["sightingdirection"].orEmpty(),
                    lokaal = lokaal,
                    aantal_plus = parsedMap["aantal_plus"].orEmpty(),
                    aantalterug_plus = parsedMap["aantalterug_plus"].orEmpty(),
                    lokaal_plus = parsedMap["lokaal_plus"].orEmpty(),
                    markeren = parsedMap["markeren"].orEmpty(),
                    markerenlokaal = parsedMap["markerenlokaal"].orEmpty(),
                    geslacht = parsedMap["geslacht"].orEmpty(),
                    leeftijd = parsedMap["leeftijd"].orEmpty(),
                    kleed = parsedMap["kleed"].orEmpty(),
                    opmerkingen = parsedMap["opmerkingen"].orEmpty(),
                    trektype = parsedMap["trektype"].orEmpty(),
                    teltype = parsedMap["teltype"].orEmpty(),
                    location = parsedMap["location"].orEmpty(),
                    height = parsedMap["height"].orEmpty(),
                    tijdstip = timestamp,
                    groupid = groupId,
                    uploadtijdstip = parsedMap["uploadtijdstip"].orEmpty(),
                    totaalaantal = parsedMap["totaalaantal"].orEmpty()
                )
            )
            return ParsedBackupRecord(item = item, onlineId = headerOnlineId)
        }

        private fun extractHeaderLines(text: String): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed == "---" || trimmed.startsWith("Full Item:", ignoreCase = true)) break
                val colon = trimmed.indexOf(':')
                if (colon > 0) {
                    val key = trimmed.substring(0, colon).trim().lowercase()
                    val value = trimmed.substring(colon + 1).trim()
                    if (key.isNotEmpty() && key !in map) {
                        map[key] = value
                    }
                }
            }
            return map
        }

        private fun parseLegacyFullItemToMap(text: String): Map<String, String> {
            val marker = "ServerTellingDataItem("
            val start = text.indexOf(marker)
            if (start < 0) return emptyMap()
            val bodyStart = start + marker.length
            val end = text.lastIndexOf(')')
            if (end <= bodyStart) return emptyMap()
            val body = text.substring(bodyStart, end)

            val fieldPositions = mutableListOf<Triple<String, Int, Int>>()
            var searchFrom = 0
            for (field in SERVER_ITEM_FIELDS) {
                val needle = "$field="
                var found = -1
                var cursor = searchFrom
                while (cursor < body.length) {
                    val idx = body.indexOf(needle, cursor)
                    if (idx < 0) break
                    val validBoundary = idx == 0 || (idx >= 2 && body[idx - 2] == ',' && body[idx - 1] == ' ')
                    if (validBoundary) {
                        found = idx
                        break
                    }
                    cursor = idx + 1
                }
                if (found >= 0) {
                    fieldPositions.add(Triple(field, found, found + needle.length))
                    searchFrom = found + needle.length
                }
            }

            val result = LinkedHashMap<String, String>()
            for (i in fieldPositions.indices) {
                val (field, _, valueStart) = fieldPositions[i]
                val valueEnd = if (i + 1 < fieldPositions.size) {
                    (fieldPositions[i + 1].second - 2).coerceAtLeast(valueStart)
                } else {
                    body.length
                }
                result[field] = body.substring(valueStart, valueEnd).trim()
            }
            return result
        }

        private fun withComputedTotalIfBlank(item: ServerTellingDataItem): ServerTellingDataItem {
            if (item.totaalaantal.isNotBlank()) return item
            val total = (item.aantal.trim().toIntOrNull() ?: 0) +
                (item.aantalterug.trim().toIntOrNull() ?: 0) +
                (item.lokaal.trim().toIntOrNull() ?: 0)
            return item.copy(totaalaantal = total.toString())
        }

        private fun recordMergeKey(item: ServerTellingDataItem): String {
            val localId = item.idLocal.trim()
            if (localId.isNotBlank()) return "id:$localId"
            val groupId = item.groupid.trim()
            if (groupId.isNotBlank()) return "grp:$groupId"
            return "sig:${item.tijdstip}_${item.soortid}_${item.aantal}_${item.aantalterug}"
        }

        private fun sortRecordsChronologically(records: Collection<ServerTellingDataItem>): List<ServerTellingDataItem> {
            return records.sortedWith(
                compareBy<ServerTellingDataItem> { it.tijdstip.trim().toLongOrNull() ?: 0L }
                    .thenBy { it.idLocal.trim().toLongOrNull() ?: 0L }
            )
        }
    }

    private val database by lazy { VoiceTallyDatabase.getDatabase(context) }
    private val dao by lazy { database.tellingDao() }
    private val hybridRepository by lazy { HybridTellingRepository(context) }
    private val safHelper by lazy { SaFStorageHelper(context) }
    private val envelopePersistence by lazy { TellingEnvelopePersistence(context, safHelper) }

    /**
     * Herstelt één specifieke telling via superset-merge over Room + back-ups.
     * Room-records hebben altijd voorrang zodat handmatige bewerkingen nooit worden teruggedraaid.
     */
    suspend fun recoverTelling(
        tellingId: String,
        onlineId: String = "",
        includeFileBackups: Boolean = true
    ): RecoveryResult = withContext(Dispatchers.IO) {
        val reqTid = tellingId.trim()
        val reqOid = onlineId.trim()
        val sourcesUsed = linkedSetOf<String>()

        val initialHeader = when {
            reqTid.isNotBlank() -> dao.getHeader(reqTid)
            reqOid.isNotBlank() -> dao.getHeaderByOnlineId(reqOid) ?: dao.getHeader(reqOid)
            else -> null
        }

        val effectiveTid = initialHeader?.tellingid?.trim().orEmpty().ifBlank { reqTid }
        var effectiveOid = reqOid.ifBlank { initialHeader?.onlineid?.trim().orEmpty() }
        val roomRecords = if (effectiveTid.isNotBlank() || effectiveOid.isNotBlank()) {
            dao.getWaarnemingenList(effectiveTid, effectiveOid)
        } else {
            emptyList()
        }

        if (roomRecords.isNotEmpty() || initialHeader != null) {
            sourcesUsed.add("room")
        }

        // Geïmporteerde / gearchiveerde tellingen nooit automatisch wijzigen.
        if (initialHeader != null && CsvImportPolicy.isUploadBlocked(initialHeader.status, initialHeader.bron)) {
            val items = sortRecordsChronologically(roomRecords.map { it.toServerItem() })
            return@withContext RecoveryResult(
                tellingId = effectiveTid,
                onlineId = effectiveOid,
                header = initialHeader,
                envelope = initialHeader.toServerEnvelope(roomRecords),
                records = items,
                recoveredMissingCount = 0,
                sourcesUsed = sourcesUsed
            )
        }

        val mergedMap = LinkedHashMap<String, ServerTellingDataItem>()
        roomRecords.forEach { entity ->
            val item = withComputedTotalIfBlank(entity.toServerItem().copy(tellingid = effectiveTid.ifBlank { entity.tellingid }))
            mergedMap[recordMergeKey(item)] = item
        }
        val roomKeyCount = mergedMap.size

        var backupEnvelope: ServerTellingEnvelope? = null
        val shouldScanBackups = includeFileBackups && (
            initialHeader == null ||
                TellingStatus.isPendingUpload(initialHeader.status) ||
                roomRecords.isEmpty()
            )

        if (shouldScanBackups) {
            // a) SAF + internal active_telling.json
            val savedEnvelopes = envelopePersistence.loadAllSavedEnvelopes()
            savedEnvelopes.forEach { env ->
                if (matchesTarget(env.tellingid, env.onlineid, effectiveTid, effectiveOid)) {
                    if (backupEnvelope == null || env.data.size > backupEnvelope!!.data.size) {
                        backupEnvelope = env
                    }
                    if (effectiveOid.isBlank() && env.onlineid.isNotBlank()) {
                        effectiveOid = env.onlineid.trim()
                    }
                    var added = false
                    env.data.forEach { raw ->
                        val normalized = withComputedTotalIfBlank(raw.copy(tellingid = raw.tellingid.trim().ifBlank { effectiveTid }))
                        val key = recordMergeKey(normalized)
                        if (!mergedMap.containsKey(key)) {
                            mergedMap[key] = normalized
                            added = true
                        }
                    }
                    if (added || env.data.isNotEmpty()) sourcesUsed.add("active_telling.json")
                }
            }

            // b) vt5_prefs pref_saved_envelope_json
            loadPrefEnvelopes().forEach { env ->
                if (matchesTarget(env.tellingid, env.onlineid, effectiveTid, effectiveOid)) {
                    if (backupEnvelope == null || env.data.size > backupEnvelope!!.data.size) {
                        backupEnvelope = env
                    }
                    if (effectiveOid.isBlank() && env.onlineid.isNotBlank()) {
                        effectiveOid = env.onlineid.trim()
                    }
                    var added = false
                    env.data.forEach { raw ->
                        val normalized = withComputedTotalIfBlank(raw.copy(tellingid = raw.tellingid.trim().ifBlank { effectiveTid }))
                        val key = recordMergeKey(normalized)
                        if (!mergedMap.containsKey(key)) {
                            mergedMap[key] = normalized
                            added = true
                        }
                    }
                    if (added || env.data.isNotEmpty()) sourcesUsed.add("prefs_envelope")
                }
            }

            // c) filesDir/VT5/pending_index.json
            if (effectiveTid.isNotBlank()) {
                var addedPending = false
                loadPendingIndexItems().forEach { raw ->
                    if (raw.tellingid.trim() == effectiveTid) {
                        val normalized = withComputedTotalIfBlank(raw.copy(tellingid = effectiveTid))
                        val key = recordMergeKey(normalized)
                        if (!mergedMap.containsKey(key)) {
                            mergedMap[key] = normalized
                            addedPending = true
                        }
                    }
                }
                if (addedPending) sourcesUsed.add("pending_index.json")
            }

            // d) SAF + internal exports/*_rec_*.txt
            val parsedExports = readAllRecordBackupsFromExports()
            var addedSafOrInternal = false
            parsedExports.forEach { parsed ->
                val recTid = parsed.item.tellingid.trim()
                val recOid = parsed.onlineId.trim()
                if (matchesTarget(recTid, recOid, effectiveTid, effectiveOid)) {
                    val normalizedTid = effectiveTid.ifBlank { recTid }
                    val normalized = withComputedTotalIfBlank(parsed.item.copy(tellingid = normalizedTid))
                    val key = recordMergeKey(normalized)
                    if (!mergedMap.containsKey(key)) {
                        mergedMap[key] = normalized
                        addedSafOrInternal = true
                    }
                }
            }
            if (addedSafOrInternal) sourcesUsed.add("exports_rec_backup")
        }

        val resolvedTid = effectiveTid.ifBlank { backupEnvelope?.tellingid?.trim().orEmpty() }
        val sortedRecords = sortRecordsChronologically(
            mergedMap.values.map { item ->
                if (resolvedTid.isNotBlank()) item.copy(tellingid = resolvedTid) else item
            }
        )
        val recoveredMissingCount = (sortedRecords.size - roomKeyCount).coerceAtLeast(0)

        val resolvedEnvelope: ServerTellingEnvelope? = when {
            initialHeader != null -> initialHeader.toServerEnvelope(roomRecords).copy(
                tellingid = resolvedTid.ifBlank { initialHeader.tellingid },
                onlineid = effectiveOid.ifBlank { initialHeader.onlineid },
                nrec = sortedRecords.size.toString(),
                nsoort = countDistinctSpecies(sortedRecords).toString(),
                data = sortedRecords
            )
            backupEnvelope != null -> backupEnvelope!!.copy(
                tellingid = resolvedTid.ifBlank { backupEnvelope!!.tellingid },
                onlineid = effectiveOid.ifBlank { backupEnvelope!!.onlineid },
                nrec = sortedRecords.size.toString(),
                nsoort = countDistinctSpecies(sortedRecords).toString(),
                data = sortedRecords
            )
            resolvedTid.isNotBlank() && sortedRecords.isNotEmpty() -> TellingHeader(
                tellingid = resolvedTid,
                onlineid = effectiveOid,
                begintijd = sortedRecords.first().tijdstip,
                status = TellingStatus.ACTIEF
            ).toServerEnvelope(emptyList()).copy(
                nrec = sortedRecords.size.toString(),
                nsoort = countDistinctSpecies(sortedRecords).toString(),
                data = sortedRecords
            )
            else -> null
        }

        if (resolvedTid.isNotBlank() && (recoveredMissingCount > 0 || (initialHeader == null && resolvedEnvelope != null))) {
            val targetStatus = initialHeader?.status?.let(TellingStatus::normalize) ?: TellingStatus.ACTIEF
            hybridRepository.replaceTellingSnapshotInRoom(
                envelope = resolvedEnvelope!!.copy(
                    tellingid = resolvedTid,
                    onlineid = effectiveOid,
                    data = sortedRecords
                ),
                status = targetStatus
            )
            Log.i(TAG, "Telling [$resolvedTid] hersteld (+$recoveredMissingCount ontbrekende records, bronnen=$sourcesUsed)")
        } else if (resolvedTid.isNotBlank() && sortedRecords.isNotEmpty()) {
            val maxNumericId = sortedRecords.asSequence()
                .mapNotNull { it.idLocal.trim().toLongOrNull() }
                .maxOrNull() ?: 0L
            if (maxNumericId > 0L) {
                AppDataStore.ensureRecordIdAtLeast(context, resolvedTid, maxNumericId + 1L)
            }
        }

        val freshHeader = if (resolvedTid.isNotBlank()) dao.getHeader(resolvedTid) else initialHeader
        RecoveryResult(
            tellingId = resolvedTid,
            onlineId = effectiveOid,
            header = freshHeader,
            envelope = resolvedEnvelope,
            records = sortedRecords,
            recoveredMissingCount = recoveredMissingCount,
            sourcesUsed = sourcesUsed
        )
    }

    /**
     * Scant eenmalig alle lokale back-upbronnen en herstelt ontbrekende records/headers voor
     * alle onafgewerkte sessies in Room.
     */
    suspend fun scanAndRecoverAllUnfinishedSessions(): ScanRecoveryReport = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            val allHeaders = dao.getAllHeaders()
            val headerByTid = allHeaders.associateBy { it.tellingid.trim() }
            val headerByOid = allHeaders
                .filter { it.onlineid.isNotBlank() }
                .associateBy { it.onlineid.trim() }

            val savedEnvelopes = envelopePersistence.loadAllSavedEnvelopes()
            val prefEnvelopes = loadPrefEnvelopes()
            val pendingIndexItems = loadPendingIndexItems()
            val exportBackups = readAllRecordBackupsFromExports()

            val candidateTids = linkedSetOf<String>()
            allHeaders.forEach { header ->
                val isBlocked = CsvImportPolicy.isUploadBlocked(header.status, header.bron)
                val isCompleted = TellingStatus.isUploadCompleted(header.status)
                val isSent = TellingUploadFlags.isSent(context, header.tellingid, header.onlineid)
                if (!isBlocked && !isCompleted && !isSent) {
                    candidateTids.add(header.tellingid.trim())
                }
            }
            savedEnvelopes.forEach { env ->
                env.tellingid.trim().takeIf { it.isNotBlank() }?.let { candidateTids.add(it) }
            }
            prefEnvelopes.forEach { env ->
                env.tellingid.trim().takeIf { it.isNotBlank() }?.let { candidateTids.add(it) }
            }
            pendingIndexItems.forEach { item ->
                item.tellingid.trim().takeIf { it.isNotBlank() }?.let { candidateTids.add(it) }
            }
            exportBackups.forEach { parsed ->
                val tid = parsed.item.tellingid.trim()
                    .ifBlank { parsed.onlineId.trim().takeIf { it.isNotBlank() }?.let { headerByOid[it]?.tellingid?.trim() }.orEmpty() }
                if (tid.isNotBlank()) candidateTids.add(tid)
            }

            var sessionsHealed = 0
            var recordsRecovered = 0
            val recoveredTellingIds = mutableListOf<String>()

            for (tid in candidateTids) {
                if (tid.isBlank()) continue
                val roomHeader = headerByTid[tid]
                if (roomHeader != null) {
                    if (CsvImportPolicy.isUploadBlocked(roomHeader.status, roomHeader.bron) ||
                        TellingStatus.isUploadCompleted(roomHeader.status) ||
                        TellingUploadFlags.isSent(context, roomHeader.tellingid, roomHeader.onlineid)
                    ) {
                        continue
                    }
                }

                val oidInitial = roomHeader?.onlineid?.trim().orEmpty()
                val roomRecords = dao.getWaarnemingenList(tid, oidInitial)
                val mergedMap = LinkedHashMap<String, ServerTellingDataItem>()
                roomRecords.forEach { entity ->
                    val item = withComputedTotalIfBlank(entity.toServerItem().copy(tellingid = tid))
                    mergedMap[recordMergeKey(item)] = item
                }
                val roomKeyCount = mergedMap.size

                var matchingBackupEnvelope: ServerTellingEnvelope? = null
                var effectiveOid = oidInitial

                fun mergeEnvelope(env: ServerTellingEnvelope) {
                    if (!matchesTarget(env.tellingid, env.onlineid, tid, effectiveOid)) return
                    if (matchingBackupEnvelope == null || env.data.size > matchingBackupEnvelope!!.data.size) {
                        matchingBackupEnvelope = env
                    }
                    if (effectiveOid.isBlank() && env.onlineid.isNotBlank()) {
                        effectiveOid = env.onlineid.trim()
                    }
                    env.data.forEach { raw ->
                        val normalized = withComputedTotalIfBlank(raw.copy(tellingid = tid))
                        val key = recordMergeKey(normalized)
                        if (!mergedMap.containsKey(key)) {
                            mergedMap[key] = normalized
                        }
                    }
                }

                savedEnvelopes.forEach(::mergeEnvelope)
                prefEnvelopes.forEach(::mergeEnvelope)

                pendingIndexItems.forEach { raw ->
                    if (raw.tellingid.trim() == tid) {
                        val normalized = withComputedTotalIfBlank(raw.copy(tellingid = tid))
                        val key = recordMergeKey(normalized)
                        if (!mergedMap.containsKey(key)) {
                            mergedMap[key] = normalized
                        }
                    }
                }

                exportBackups.forEach { parsed ->
                    val recTid = parsed.item.tellingid.trim()
                    val recOid = parsed.onlineId.trim()
                    if (matchesTarget(recTid, recOid, tid, effectiveOid)) {
                        val normalized = withComputedTotalIfBlank(parsed.item.copy(tellingid = tid))
                        val key = recordMergeKey(normalized)
                        if (!mergedMap.containsKey(key)) {
                            mergedMap[key] = normalized
                        }
                    }
                }

                // Sla sessies zonder Room-header over als ze al verzonden blijken te zijn
                if (roomHeader == null && TellingUploadFlags.isSent(context, tid, effectiveOid)) {
                    continue
                }

                val mergedRecords = sortRecordsChronologically(mergedMap.values)
                val missingCount = (mergedRecords.size - roomKeyCount).coerceAtLeast(0)
                val shouldPersist = missingCount > 0 || (roomHeader == null && (mergedRecords.isNotEmpty() || matchingBackupEnvelope != null))
                if (!shouldPersist) continue

                val baseEnvelope = when {
                    roomHeader != null -> roomHeader.toServerEnvelope(roomRecords)
                    matchingBackupEnvelope != null -> matchingBackupEnvelope!!
                    else -> TellingHeader(
                        tellingid = tid,
                        onlineid = effectiveOid,
                        begintijd = mergedRecords.firstOrNull()?.tijdstip.orEmpty(),
                        status = TellingStatus.ACTIEF
                    ).toServerEnvelope(emptyList())
                }

                val targetStatus = roomHeader?.status?.let(TellingStatus::normalize) ?: TellingStatus.ACTIEF
                hybridRepository.replaceTellingSnapshotInRoom(
                    envelope = baseEnvelope.copy(
                        tellingid = tid,
                        onlineid = effectiveOid.ifBlank { baseEnvelope.onlineid },
                        nrec = mergedRecords.size.toString(),
                        nsoort = countDistinctSpecies(mergedRecords).toString(),
                        data = mergedRecords
                    ),
                    status = targetStatus
                )
                sessionsHealed++
                recordsRecovered += missingCount
                recoveredTellingIds.add(tid)
            }

            ScanRecoveryReport(
                sessionsHealed = sessionsHealed,
                recordsRecovered = recordsRecovered,
                recoveredTellingIds = recoveredTellingIds,
                scannedBackupFiles = exportBackups.size
            )
        }
    }

    /**
     * Verwijdert regels van een specifieke telling uit filesDir/VT5/pending_index.json.
     */
    suspend fun clearPendingIndexForTelling(tellingId: String) = withContext(Dispatchers.IO) {
        val tid = tellingId.trim()
        if (tid.isBlank()) return@withContext
        runCatching {
            val indexFile = File(context.filesDir, PENDING_INDEX_REL_PATH)
            if (!indexFile.exists()) return@withContext
            val raw = indexFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@withContext
            val items = lenientJson.decodeFromString(ListSerializer(ServerTellingDataItem.serializer()), raw)
            val remaining = items.filterNot { it.tellingid.trim() == tid }
            if (remaining.size == items.size) return@withContext
            if (remaining.isEmpty()) {
                indexFile.delete()
            } else {
                val encoded = VT5App.json.encodeToString(ListSerializer(ServerTellingDataItem.serializer()), remaining)
                writeTextAtomically(indexFile, encoded)
            }
        }.onFailure { e ->
            Log.w(TAG, "clearPendingIndexForTelling failed for [$tid]: ${e.message}")
        }
    }

    private fun loadPrefEnvelopes(): List<ServerTellingEnvelope> {
        return runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(PREF_SAVED_ENVELOPE_JSON, null) ?: return@runCatching emptyList()
            if (raw.isBlank()) return@runCatching emptyList()
            lenientJson.decodeFromString(ListSerializer(ServerTellingEnvelope.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun loadPendingIndexItems(): List<ServerTellingDataItem> {
        return runCatching {
            val indexFile = File(context.filesDir, PENDING_INDEX_REL_PATH)
            if (!indexFile.exists()) return@runCatching emptyList()
            val raw = indexFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@runCatching emptyList()
            lenientJson.decodeFromString(ListSerializer(ServerTellingDataItem.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private suspend fun readAllRecordBackupsFromExports(): List<ParsedBackupRecord> {
        val parsedList = mutableListOf<ParsedBackupRecord>()

        // 1. SAF Documents/VT5/exports/
        runCatching {
            val exportsDir = safHelper.getExportsDirSuspend()
            if (exportsDir != null && exportsDir.isDirectory) {
                exportsDir.listFiles().forEach { doc ->
                    if (!doc.isFile) return@forEach
                    val name = doc.name ?: return@forEach
                    if (!isRecordBackupFilename(name)) return@forEach
                    val length = runCatching { doc.length() }.getOrDefault(0L)
                    if (length > MAX_BACKUP_FILE_BYTES) return@forEach
                    val text = runCatching {
                        context.contentResolver.openInputStream(doc.uri)?.use { input ->
                            input.bufferedReader(Charsets.UTF_8).readText()
                        }
                    }.getOrNull().orEmpty()
                    parseBackupRecord(text)?.let { parsedList.add(it) }
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "SAF exports scan failed: ${e.message}")
        }

        // 2. Internal filesDir/VT5/exports/
        runCatching {
            val internalDir = File(context.filesDir, EXPORTS_REL_PATH)
            if (internalDir.exists() && internalDir.isDirectory) {
                internalDir.listFiles()?.forEach { file ->
                    if (!file.isFile) return@forEach
                    if (!isRecordBackupFilename(file.name)) return@forEach
                    if (file.length() > MAX_BACKUP_FILE_BYTES) return@forEach
                    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
                    parseBackupRecord(text)?.let { parsedList.add(it) }
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "Internal exports scan failed: ${e.message}")
        }

        return parsedList
    }

    private fun isRecordBackupFilename(name: String): Boolean {
        return name.endsWith(".txt", ignoreCase = true) &&
            name.contains("_rec_", ignoreCase = true) &&
            !name.contains("_audit_", ignoreCase = true)
    }

    private fun matchesTarget(
        candidateTid: String,
        candidateOid: String,
        targetTid: String,
        targetOid: String
    ): Boolean {
        val cTid = candidateTid.trim()
        val cOid = candidateOid.trim()
        val tTid = targetTid.trim()
        val tOid = targetOid.trim()
        if (tTid.isNotBlank() && cTid.isNotBlank() && cTid == tTid) return true
        if (tOid.isNotBlank() && cOid.isNotBlank() && cOid == tOid) return true
        return false
    }

    private fun countDistinctSpecies(records: List<ServerTellingDataItem>): Int {
        return records.asSequence()
            .map { it.soortid.trim() }
            .filter { it.isNotBlank() }
            .toSet()
            .size
    }

    private fun writeTextAtomically(file: File, content: String) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: context.filesDir, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}
