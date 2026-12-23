package com.yvesds.vt5.core.database.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.core.database.repository.TellingMutationResult
import com.yvesds.vt5.core.database.toServerEnvelope
import com.yvesds.vt5.core.import.CsvImportPolicy
import com.yvesds.vt5.core.opslag.ErrorLogger
import com.yvesds.vt5.core.opslag.FileLogger
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.telling.TellingRecoveryManager
import com.yvesds.vt5.features.telling.TellingStatus
import com.yvesds.vt5.features.telling.TellingUploadCore
import com.yvesds.vt5.features.telling.TellingUploadFlags
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.Locale

data class TellingDetailReferenceData(
    val isLoaded: Boolean = false,
    val telpostOptions: List<CodeOption> = emptyList(),
    val windOptions: List<CodeOption> = emptyList(),
    val rainOptions: List<CodeOption> = emptyList(),
    val typeTellingOptions: List<CodeOption> = emptyList(),
    val speciesNameById: Map<String, String> = emptyMap(),
)

data class TellingDetailUiState(
    val isLoaded: Boolean = false,
    val header: TellingHeader? = null,
    val records: List<WaarnemingDetailItemUi> = emptyList(),
    val totalBirds: Int = 0,
    val uniqueSpeciesCount: Int = 0,
    val isImportLocked: Boolean = false,
    val referenceData: TellingDetailReferenceData = TellingDetailReferenceData(),
    val busyMessageResId: Int? = null,
)

sealed interface TellingDetailEvent {
    data class ShowToast(val message: String, val isLong: Boolean = false) : TellingDetailEvent
    data class ShowDialog(val title: String, val message: String) : TellingDetailEvent
    data object MetadataSaved : TellingDetailEvent
    data class ShowActiveConflictDialog(
        val targetTellingId: String,
        val otherUnfinished: List<TellingHeader>,
    ) : TellingDetailEvent
    data class ConfirmMultiUnfinishedReopen(
        val targetHeader: TellingHeader,
        val allUnfinished: List<TellingHeader>,
    ) : TellingDetailEvent
    data class LaunchReopen(val header: TellingHeader, val records: List<Waarneming>) : TellingDetailEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class DatabaseTellingDetailViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "DatabaseTellingDetailVM"

        val STATUS_OPTIONS: List<CodeOption> = listOf(
            CodeOption(TellingStatus.ACTIEF, TellingStatus.ACTIEF),
            CodeOption(TellingStatus.EDITED, TellingStatus.EDITED),
            CodeOption(TellingStatus.UPLOADING, TellingStatus.UPLOADING),
            CodeOption(TellingStatus.GEUPLOAD, TellingStatus.GEUPLOAD),
            CodeOption(TellingStatus.RETRY_NEEDED, TellingStatus.RETRY_NEEDED),
        )

        val WIND_FORCE_OPTIONS: List<CodeOption> = buildList {
            add(CodeOption("0", "<1bf"))
            for (bft in 1..12) {
                add(CodeOption(bft.toString(), "${bft}bf"))
            }
        }

        val CLOUD_OPTIONS: List<CodeOption> = (0..8).map { oktas ->
            CodeOption(oktas.toString(), "$oktas/8")
        }
    }

    private val appContext = getApplication<Application>()
    private val database by lazy { VoiceTallyDatabase.getDatabase(appContext) }
    private val hybridRepository by lazy { HybridTellingRepository(appContext) }
    private val fileLogger by lazy { FileLogger(appContext) }

    private val _tellingId = MutableStateFlow<String?>(null)
    private val _referenceData = MutableStateFlow(TellingDetailReferenceData())
    private val _busyMessageResId = MutableStateFlow<Int?>(null)

    private val _events = MutableSharedFlow<TellingDetailEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<TellingDetailEvent> = _events.asSharedFlow()

    private val headerAndRecordsFlow = _tellingId
        .filterNotNull()
        .distinctUntilChanged()
        .flatMapLatest { tid ->
            val dao = database.tellingDao()
            dao.getHeaderFlow(tid).flatMapLatest { header ->
                val onlineId = header?.onlineid.orEmpty()
                dao.getWaarnemingenFlow(tid, onlineId).map { records ->
                    header to records
                }
            }
        }

    val uiState: StateFlow<TellingDetailUiState> = combine(
        headerAndRecordsFlow,
        _referenceData,
        _busyMessageResId,
    ) { (header, records), refData, busyMessageResId ->
        buildUiState(
            header = header,
            records = records,
            referenceData = refData,
            busyMessageResId = busyMessageResId,
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = TellingDetailUiState(),
        )

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = runCatching {
                val snapshot = ServerDataCache.getOrLoad(appContext)
                val locale = Locale.getDefault()

                val telpostOptions = snapshot.sitesById.values
                    .sortedBy { it.telpostnaam.lowercase(locale) }
                    .map { site ->
                        val label = if (site.telpostnaam.isNotBlank() && site.telpostnaam != site.telpostid) {
                            "${site.telpostnaam} (${site.telpostid})"
                        } else {
                            site.telpostid
                        }
                        CodeOption(code = site.telpostid, label = label)
                    }

                val windOptions = snapshot.codesByCategory["wind"].orEmpty()
                    .sortedBy { it.text.lowercase(locale) }
                    .map { CodeOption(code = it.value, label = it.text) }

                val rainOptions = snapshot.codesByCategory["neerslag"].orEmpty()
                    .sortedBy { it.text.lowercase(locale) }
                    .map { CodeOption(code = it.value, label = it.text) }

                val typeTellingOptions = snapshot.codesByCategory["typetelling_trek"].orEmpty()
                    .filterNot { code ->
                        val key = code.key.orEmpty()
                        key.contains("_sound") ||
                            key.contains("_ringen") ||
                            key.startsWith("samplingrate_") ||
                            key.startsWith("gain_") ||
                            key.startsWith("verstoring_")
                    }
                    .sortedBy { it.text.lowercase(locale) }
                    .map { CodeOption(code = it.value, label = it.text) }

                val speciesNameById = snapshot.speciesById.mapValues { (_, item) -> item.soortnaam }

                TellingDetailReferenceData(
                    isLoaded = true,
                    telpostOptions = telpostOptions,
                    windOptions = windOptions,
                    rainOptions = rainOptions,
                    typeTellingOptions = typeTellingOptions,
                    speciesNameById = speciesNameById,
                )
            }.getOrElse {
                TellingDetailReferenceData(isLoaded = true)
            }
            _referenceData.value = loaded
        }
    }

    fun initTelling(tellingId: String) {
        val tid = tellingId.trim()
        if (tid.isEmpty()) return
        if (_tellingId.value != tid) {
            _tellingId.value = tid
        }
    }

    fun saveMetadata(draft: TellingHeader) {
        if (_busyMessageResId.value != null) return
        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_detail_busy_saving
            try {
                when (val result = withContext(Dispatchers.IO) { hybridRepository.saveEditedHeaderAtomically(draft) }) {
                    is TellingMutationResult.Success -> {
                        withContext(Dispatchers.IO) {
                            fileLogger.info("GEBRUIKER: Metadata telling [${result.value.tellingid}] atomisch opgeslagen (status=${result.value.status})")
                        }
                        _events.tryEmit(TellingDetailEvent.MetadataSaved)
                        _events.tryEmit(TellingDetailEvent.ShowToast(appContext.getString(R.string.common_saved)))
                    }
                    is TellingMutationResult.ValidationError -> {
                        _events.tryEmit(
                            TellingDetailEvent.ShowDialog(
                                title = appContext.getString(R.string.db_beheer_opslaan),
                                message = result.message,
                            ),
                        )
                    }
                    is TellingMutationResult.LockedError -> {
                        _events.tryEmit(
                            TellingDetailEvent.ShowDialog(
                                title = appContext.getString(R.string.db_beheer_opslaan),
                                message = result.message,
                            ),
                        )
                    }
                    is TellingMutationResult.NotFoundError -> {
                        _events.tryEmit(
                            TellingDetailEvent.ShowDialog(
                                title = appContext.getString(R.string.db_beheer_opslaan),
                                message = result.message,
                            ),
                        )
                    }
                    is TellingMutationResult.Failure -> {
                        _events.tryEmit(
                            TellingDetailEvent.ShowDialog(
                                title = appContext.getString(R.string.db_beheer_opslaan),
                                message = appContext.getString(R.string.common_error_format, result.message),
                            ),
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij opslaan metadata: ${e.message}", e)
                _events.tryEmit(
                    TellingDetailEvent.ShowDialog(
                        title = appContext.getString(R.string.db_beheer_opslaan),
                        message = appContext.getString(R.string.common_error_format, e.message ?: ""),
                    ),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    fun deleteRecord(record: Waarneming) {
        if (_busyMessageResId.value != null) return
        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_detail_busy_deleting_record
            try {
                when (
                    val result = withContext(Dispatchers.IO) {
                        hybridRepository.deleteWaarnemingAtomically(record.tellingid, record.idLocal)
                    }
                ) {
                    is TellingMutationResult.Success -> {
                        withContext(Dispatchers.IO) {
                            fileLogger.info("GEBRUIKER: Waarneming [${record.idLocal}] verwijderd uit telling [${record.tellingid}]")
                        }
                        _events.tryEmit(TellingDetailEvent.ShowToast(appContext.getString(R.string.db_detail_delete_record_done)))
                    }
                    is TellingMutationResult.ValidationError -> emitErrorDialog(R.string.db_detail_delete_record_title, result.message)
                    is TellingMutationResult.LockedError -> emitErrorDialog(R.string.db_detail_delete_record_title, result.message)
                    is TellingMutationResult.NotFoundError -> emitErrorDialog(R.string.db_detail_delete_record_title, result.message)
                    is TellingMutationResult.Failure -> emitErrorDialog(
                        R.string.db_detail_delete_record_title,
                        appContext.getString(R.string.common_error_format, result.message),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij verwijderen waarneming [${record.idLocal}]: ${e.message}", e)
                emitErrorDialog(
                    R.string.db_detail_delete_record_title,
                    appContext.getString(R.string.common_error_format, e.message ?: ""),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    fun uploadToServer() {
        if (_busyMessageResId.value != null) return
        val header = uiState.value.header ?: return

        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_detail_busy_syncing
            try {
                runUploadSuspend(header)
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    fun saveMetadataAndUpload(draft: TellingHeader) {
        if (_busyMessageResId.value != null) return
        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_detail_busy_saving
            try {
                when (val result = withContext(Dispatchers.IO) { hybridRepository.saveEditedHeaderAtomically(draft) }) {
                    is TellingMutationResult.Success -> {
                        withContext(Dispatchers.IO) {
                            fileLogger.info("GEBRUIKER: Metadata telling [${result.value.tellingid}] opgeslagen vóór sync (status=${result.value.status})")
                        }
                        _events.tryEmit(TellingDetailEvent.MetadataSaved)
                        _busyMessageResId.value = R.string.db_detail_busy_syncing
                        runUploadSuspend(result.value)
                    }
                    is TellingMutationResult.ValidationError -> emitErrorDialog(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.LockedError -> emitErrorDialog(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.NotFoundError -> emitErrorDialog(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.Failure -> emitErrorDialog(
                        R.string.db_beheer_opslaan,
                        appContext.getString(R.string.common_error_format, result.message),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij opslaan metadata vóór sync: ${e.message}", e)
                emitErrorDialog(
                    R.string.db_beheer_opslaan,
                    appContext.getString(R.string.common_error_format, e.message ?: ""),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    private suspend fun runUploadSuspend(header: TellingHeader) {
        val tid = header.tellingid

        if (CsvImportPolicy.isUploadBlocked(header.status, header.bron)) {
            _events.tryEmit(
                TellingDetailEvent.ShowToast(
                    message = appContext.getString(R.string.db_telling_upload_blocked_toast),
                    isLong = true,
                ),
            )
            return
        }

        try {
            val uploadOutcome = withContext(Dispatchers.IO) {
                hybridRepository.updateHeaderStatus(tid, TellingStatus.UPLOADING, header.onlineid)
                val records = database.tellingDao().getWaarnemingenList(tid, header.onlineid)
                val envelope = header.toServerEnvelope(records)
                val uploadCore = TellingUploadCore(appContext)
                val prepared = uploadCore.prepareEnvelopeForUpload(
                    sourceEnvelope = envelope,
                    useStoredOnlineIdWhenBlank = false,
                    now = Date(),
                )
                val result = uploadCore.uploadPrepared(
                    TellingUploadCore.UploadRequest(
                        mode = TellingUploadCore.Mode.EDITOR_UPLOAD,
                        preparedEnvelope = prepared,
                        persistReturnedOnlineId = true,
                        persistPreparedEnvelopeToPrefs = false,
                        markTellingSent = true,
                    ),
                )
                if (result.success) {
                    val effectiveOnlineId = result.effectiveOnlineId ?: prepared.onlineid
                    hybridRepository.finalizeUploadedTellingInRoom(
                        preparedEnvelope = result.preparedEnvelope,
                        finalRecords = result.preparedEnvelope.data,
                        effectiveOnlineId = effectiveOnlineId,
                    )
                    fileLogger.info("DATABASE SYNC: Telling [$tid] succesvol gepushed naar server")
                    true to null
                } else {
                    hybridRepository.updateHeaderStatus(tid, TellingStatus.RETRY_NEEDED, header.onlineid)
                    TellingUploadFlags.markNotSent(appContext, tid, header.onlineid)
                    false to (result.errorMessage ?: "")
                }
            }

            if (uploadOutcome.first) {
                _events.tryEmit(TellingDetailEvent.MetadataSaved)
                _events.tryEmit(
                    TellingDetailEvent.ShowToast(
                        message = appContext.getString(R.string.db_telling_sync_success_toast),
                        isLong = true,
                    ),
                )
            } else {
                _events.tryEmit(
                    TellingDetailEvent.ShowToast(
                        message = appContext.getString(R.string.db_telling_sync_failed_toast, uploadOutcome.second.orEmpty()),
                        isLong = true,
                    ),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            withContext(Dispatchers.IO) {
                hybridRepository.updateHeaderStatus(tid, TellingStatus.RETRY_NEEDED, header.onlineid)
            }
            TellingUploadFlags.markNotSent(appContext, tid, header.onlineid)
            logErrorSafely("Sync-fout voor telling [$tid]: ${e.message}", e)
            _events.tryEmit(
                TellingDetailEvent.ShowToast(
                    message = appContext.getString(R.string.db_telling_sync_error_toast, e.message ?: ""),
                    isLong = true,
                ),
            )
        }
    }

    fun prepareReopen(confirmedMultiUnfinished: Boolean = false) {
        if (_busyMessageResId.value != null) return
        val header = uiState.value.header ?: return

        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_detail_busy_reopening
            try {
                runPrepareReopenSuspend(header, confirmedMultiUnfinished)
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    fun saveMetadataAndPrepareReopen(draft: TellingHeader) {
        if (_busyMessageResId.value != null) return
        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_detail_busy_saving
            try {
                when (val result = withContext(Dispatchers.IO) { hybridRepository.saveEditedHeaderAtomically(draft) }) {
                    is TellingMutationResult.Success -> {
                        withContext(Dispatchers.IO) {
                            fileLogger.info("GEBRUIKER: Metadata telling [${result.value.tellingid}] opgeslagen vóór heropening")
                        }
                        _events.tryEmit(TellingDetailEvent.MetadataSaved)
                        _busyMessageResId.value = R.string.db_detail_busy_reopening
                        runPrepareReopenSuspend(result.value, confirmedMultiUnfinished = false)
                    }
                    is TellingMutationResult.ValidationError -> emitErrorDialog(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.LockedError -> emitErrorDialog(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.NotFoundError -> emitErrorDialog(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.Failure -> emitErrorDialog(
                        R.string.db_beheer_opslaan,
                        appContext.getString(R.string.common_error_format, result.message),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij opslaan metadata vóór heropening: ${e.message}", e)
                emitErrorDialog(
                    R.string.db_beheer_opslaan,
                    appContext.getString(R.string.common_error_format, e.message ?: ""),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    private suspend fun runPrepareReopenSuspend(header: TellingHeader, confirmedMultiUnfinished: Boolean) {
        try {
            val dao = database.tellingDao()
            val latestHeader = withContext(Dispatchers.IO) {
                dao.getHeader(header.tellingid) ?: header
            }

            if (CsvImportPolicy.isUploadBlocked(latestHeader.status, latestHeader.bron)) {
                emitErrorDialog(
                    R.string.db_telling_reopen_title,
                    appContext.getString(R.string.db_telling_reopen_blocked_import),
                )
                return
            }

            val (unfinished, targetIsUnfinished) = withContext(Dispatchers.IO) {
                hybridRepository.getUnfinishedHeaders() to hybridRepository.isHeaderUnfinished(latestHeader)
            }
            val otherUnfinished = unfinished.filter {
                it.tellingid.trim() != latestHeader.tellingid.trim()
            }
            if (!targetIsUnfinished && otherUnfinished.isNotEmpty()) {
                _events.tryEmit(
                    TellingDetailEvent.ShowActiveConflictDialog(
                        targetTellingId = latestHeader.tellingid,
                        otherUnfinished = otherUnfinished,
                    ),
                )
                return
            }
            if (targetIsUnfinished && otherUnfinished.isNotEmpty() && !confirmedMultiUnfinished) {
                _events.tryEmit(
                    TellingDetailEvent.ConfirmMultiUnfinishedReopen(
                        targetHeader = latestHeader,
                        allUnfinished = unfinished,
                    ),
                )
                return
            }

            val (effectiveHeader, records) = withContext(Dispatchers.IO) {
                var current = latestHeader
                var recs = dao.getWaarnemingenList(current.tellingid, current.onlineid)
                if (recs.isEmpty() || TellingStatus.isPendingUpload(current.status)) {
                    val recovery = TellingRecoveryManager(appContext).recoverTelling(
                        tellingId = current.tellingid,
                        onlineId = current.onlineid,
                        includeFileBackups = true,
                    )
                    current = recovery.header ?: current
                    recs = dao.getWaarnemingenList(current.tellingid, current.onlineid)
                }
                current to recs
            }
            if (records.isEmpty()) {
                _events.tryEmit(
                    TellingDetailEvent.ShowToast(appContext.getString(R.string.db_telling_reopen_no_records)),
                )
            } else {
                _events.tryEmit(TellingDetailEvent.LaunchReopen(effectiveHeader, records))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logErrorSafely("Fout bij voorbereiden heropening [${header.tellingid}]: ${e.message}", e)
            _events.tryEmit(
                TellingDetailEvent.ShowToast(appContext.getString(R.string.beheer_fout, e.message ?: "")),
            )
        }
    }

    private fun buildUiState(
        header: TellingHeader?,
        records: List<Waarneming>,
        referenceData: TellingDetailReferenceData,
        busyMessageResId: Int?,
    ): TellingDetailUiState {
        if (header == null) {
            return TellingDetailUiState(
                isLoaded = true,
                header = null,
                referenceData = referenceData,
                busyMessageResId = busyMessageResId,
            )
        }

        val isLocked = CsvImportPolicy.isUploadBlocked(header.status, header.bron)
        var totalBirds = 0
        val speciesSet = HashSet<String>()

        val itemUis = records.mapIndexed { index, rec ->
            val main = rec.aantal.trim().toIntOrNull() ?: 0
            val ret = rec.aantalterug.trim().toIntOrNull() ?: 0
            val local = rec.lokaal.trim().toIntOrNull() ?: 0
            totalBirds += (main + ret + local)

            val sid = rec.soortid.trim()
            if (sid.isNotEmpty()) {
                speciesSet.add(sid)
            }

            val speciesName = referenceData.speciesNameById[sid]
                ?.takeIf { it.isNotBlank() }
                ?: sid.ifBlank { "Onbekend" }

            val timePart = DatabaseEditorFormHelper.formatTimeOnly(rec.tijdstip)
                .ifBlank { DatabaseEditorFormHelper.formatEpochDisplay(rec.tijdstip) }

            val detailsParts = buildList {
                if (timePart.isNotBlank()) add(timePart)
                if (rec.richting.isNotBlank()) add(rec.richting.trim())
                if (local > 0) add("lok:$local")
                val annot = listOf(rec.geslacht.trim(), rec.leeftijd.trim(), rec.kleed.trim())
                    .filter { it.isNotBlank() }
                    .joinToString("/")
                if (annot.isNotBlank()) add(annot)
                add("#${rec.idLocal}")
            }

            WaarnemingDetailItemUi(
                record = rec,
                indexOneBased = index + 1,
                speciesName = speciesName,
                detailsLine = detailsParts.joinToString(" • "),
                mainCountText = if (main > 0 || (ret == 0 && local == 0)) main.toString() else "lok:$local",
                returnCount = ret,
                canDelete = !isLocked,
            )
        }

        return TellingDetailUiState(
            isLoaded = true,
            header = header,
            records = itemUis,
            totalBirds = totalBirds,
            uniqueSpeciesCount = speciesSet.size,
            isImportLocked = isLocked,
            referenceData = referenceData,
            busyMessageResId = busyMessageResId,
        )
    }

    private fun emitErrorDialog(titleResId: Int, message: String) {
        _events.tryEmit(
            TellingDetailEvent.ShowDialog(
                title = appContext.getString(titleResId),
                message = message,
            ),
        )
    }

    private suspend fun logErrorSafely(message: String, throwable: Throwable) {
        withContext(Dispatchers.IO) {
            runCatching {
                ErrorLogger.logError(appContext, TAG, message, throwable)
            }
        }
    }
}
