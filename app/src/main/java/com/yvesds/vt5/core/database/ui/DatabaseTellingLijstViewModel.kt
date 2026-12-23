package com.yvesds.vt5.core.database.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.core.database.toServerEnvelope
import com.yvesds.vt5.core.import.CsvImportPolicy
import com.yvesds.vt5.core.opslag.ErrorLogger
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.telling.TellingRecoveryManager
import com.yvesds.vt5.features.telling.TellingStatus
import com.yvesds.vt5.features.telling.TellingUploadCore
import com.yvesds.vt5.features.telling.TellingUploadFlags
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

enum class TellingSortField { TELLINGID, ONLINEID, DATUM }

data class SiteFilterOption(
    val siteId: String?,
    val label: String,
)

data class TellingListItemUi(
    val header: TellingHeader,
    val formattedStart: String,
    val formattedEnd: String,
    val recCount: Int,
    val speciesCount: Int,
    val normalizedStatus: String,
    val isSelected: Boolean,
    val isUploadable: Boolean,
    val isMarkable: Boolean,
    val isImportLocked: Boolean,
)

data class TellingLijstUiState(
    val items: List<TellingListItemUi> = emptyList(),
    val siteOptions: List<SiteFilterOption> = emptyList(),
    val selectedSiteId: String? = null,
    val sortField: TellingSortField = TellingSortField.TELLINGID,
    val sortAsc: Boolean = true,
    val selectedCount: Int = 0,
    val uploadableSelectedCount: Int = 0,
    val markableSelectedCount: Int = 0,
    val busyMessageResId: Int? = null,
    val isInitialLoading: Boolean = true,
)

sealed interface TellingLijstEvent {
    data class ShowToast(val message: String, val isLong: Boolean = false) : TellingLijstEvent
    data class ShowDialog(val title: String, val message: String) : TellingLijstEvent
    data class ShowActiveConflictDialog(
        val targetTellingId: String,
        val otherUnfinished: List<TellingHeader>,
    ) : TellingLijstEvent
    data class ConfirmMultiUnfinishedReopen(
        val targetHeader: TellingHeader,
        val allUnfinished: List<TellingHeader>,
    ) : TellingLijstEvent
    data class LaunchReopen(val header: TellingHeader, val records: List<Waarneming>) : TellingLijstEvent
}

class DatabaseTellingLijstViewModel(application: Application) : AndroidViewModel(application) {

    private companion object {
        const val TAG = "DatabaseTellingLijstVM"
        val DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss")
    }

    private data class FilterSortState(
        val selectedSiteId: String? = null,
        val sortField: TellingSortField = TellingSortField.TELLINGID,
        val sortAsc: Boolean = true,
    )

    private data class UploadSummary(
        val successCount: Int,
        val failCount: Int,
        val skippedCount: Int,
        val errors: List<String>,
    )

    private val appContext = getApplication<Application>()
    private val database by lazy { VoiceTallyDatabase.getDatabase(appContext) }
    private val hybridRepository by lazy { HybridTellingRepository(appContext) }
    private val zoneId: ZoneId = ZoneId.systemDefault()

    private val _siteNames = MutableStateFlow<Map<String, String>>(emptyMap())
    private val _filterSort = MutableStateFlow(FilterSortState())
    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    private val _busyMessageResId = MutableStateFlow<Int?>(null)

    private val _events = MutableSharedFlow<TellingLijstEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<TellingLijstEvent> = _events.asSharedFlow()

    val uiState: StateFlow<TellingLijstUiState> = combine(
        database.tellingDao().getAllHeadersFlow(),
        _siteNames,
        _filterSort,
        _selectedIds,
        _busyMessageResId,
    ) { headers, siteNames, filterSort, selectedIds, busyMessageResId ->
        buildUiState(
            headers = headers,
            siteNames = siteNames,
            filterSort = filterSort,
            selectedIds = selectedIds,
            busyMessageResId = busyMessageResId,
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = TellingLijstUiState(),
        )

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = runCatching {
                ServerDataCache.getOrLoad(appContext)
                    .sitesById
                    .mapValues { (_, site) -> site.telpostnaam.trim() }
            }.getOrDefault(emptyMap())
            _siteNames.value = loaded
        }
    }

    fun setSelectedSite(siteId: String?) {
        val normalized = siteId?.trim()?.takeIf { it.isNotEmpty() }
        _filterSort.update { current ->
            if (current.selectedSiteId == normalized) current else current.copy(selectedSiteId = normalized)
        }
    }

    fun setSortField(field: TellingSortField) {
        _filterSort.update { current ->
            if (current.sortField == field) current else current.copy(sortField = field)
        }
    }

    fun setSortAsc(asc: Boolean) {
        _filterSort.update { current ->
            if (current.sortAsc == asc) current else current.copy(sortAsc = asc)
        }
    }

    fun toggleSelection(tellingId: String, checked: Boolean) {
        val tid = tellingId.trim()
        if (tid.isEmpty()) return
        _selectedIds.update { current ->
            if (checked) {
                if (tid in current) current else current + tid
            } else {
                if (tid !in current) current else current - tid
            }
        }
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
    }

    fun getSelectedVisibleTellingIds(): List<String> {
        return uiState.value.items.asSequence()
            .filter { it.isSelected }
            .map { it.header.tellingid }
            .toList()
    }

    fun uploadSelected() {
        if (_busyMessageResId.value != null) return
        val selected = getSelectedVisibleTellingIds()
        if (selected.isEmpty()) {
            _events.tryEmit(TellingLijstEvent.ShowToast(appContext.getString(R.string.db_telling_upload_none)))
            return
        }

        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_telling_busy_uploading
            try {
                val summary = withContext(Dispatchers.IO) {
                    val dao = database.tellingDao()
                    val uploadCore = TellingUploadCore(appContext)
                    var successCount = 0
                    var failCount = 0
                    var skippedCount = 0
                    val errors = mutableListOf<String>()

                    selected.forEach { tellingId ->
                        var currentOnlineId: String? = null
                        try {
                            val header = dao.getHeader(tellingId)
                            if (header == null) {
                                failCount++
                                errors.add("$tellingId: header ontbreekt")
                                return@forEach
                            }
                            currentOnlineId = header.onlineid
                            if (!isUploadable(header)) {
                                skippedCount++
                                return@forEach
                            }

                            hybridRepository.updateHeaderStatus(tellingId, TellingStatus.UPLOADING, header.onlineid)

                            val records = dao.getWaarnemingenList(tellingId, header.onlineid)
                            val prepared = uploadCore.prepareEnvelopeForUpload(
                                sourceEnvelope = header.toServerEnvelope(records),
                                useStoredOnlineIdWhenBlank = false,
                                now = Date(),
                            )

                            val uploadResult = uploadCore.uploadPrepared(
                                TellingUploadCore.UploadRequest(
                                    mode = TellingUploadCore.Mode.EDITOR_UPLOAD,
                                    preparedEnvelope = prepared,
                                    persistReturnedOnlineId = true,
                                    persistPreparedEnvelopeToPrefs = false,
                                    markTellingSent = false,
                                ),
                            )

                            if (uploadResult.success) {
                                val effectiveOnlineId = uploadResult.effectiveOnlineId ?: prepared.onlineid
                                hybridRepository.finalizeUploadedTellingInRoom(
                                    preparedEnvelope = uploadResult.preparedEnvelope,
                                    finalRecords = uploadResult.preparedEnvelope.data,
                                    effectiveOnlineId = effectiveOnlineId,
                                )
                                successCount++
                            } else {
                                hybridRepository.updateHeaderStatus(tellingId, TellingStatus.RETRY_NEEDED, header.onlineid)
                                TellingUploadFlags.markNotSent(appContext, tellingId, header.onlineid)
                                failCount++
                                errors.add("$tellingId: ${uploadResult.errorMessage ?: "onbekende uploadfout"}")
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            hybridRepository.updateHeaderStatus(tellingId, TellingStatus.RETRY_NEEDED, currentOnlineId)
                            TellingUploadFlags.markNotSent(appContext, tellingId, currentOnlineId)
                            logErrorSafely("Uploadfout voor telling [$tellingId]: ${e.message}", e)
                            failCount++
                            errors.add("$tellingId: ${e.message ?: "onbekende fout"}")
                        }
                    }

                    UploadSummary(successCount, failCount, skippedCount, errors)
                }

                val summaryMessage = buildString {
                    append(
                        appContext.getString(
                            R.string.db_telling_upload_summary,
                            summary.successCount,
                            summary.failCount,
                            summary.skippedCount,
                        ),
                    )
                    if (summary.errors.isNotEmpty()) {
                        append("\n\n")
                        append(summary.errors.take(5).joinToString("\n"))
                    }
                }
                _events.tryEmit(
                    TellingLijstEvent.ShowDialog(
                        title = appContext.getString(R.string.db_telling_upload_result_title),
                        message = summaryMessage,
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij bulk-upload: ${e.message}", e)
                _events.tryEmit(
                    TellingLijstEvent.ShowDialog(
                        title = appContext.getString(R.string.db_telling_upload_result_title),
                        message = appContext.getString(R.string.db_beheer_actie_fout, e.message ?: ""),
                    ),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    fun markSelectedAsUploaded() {
        if (_busyMessageResId.value != null) return
        val selected = getSelectedVisibleTellingIds()
        if (selected.isEmpty()) {
            _events.tryEmit(TellingLijstEvent.ShowToast(appContext.getString(R.string.db_telling_mark_uploaded_none)))
            return
        }

        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_telling_busy_marking
            try {
                val (changed, skipped) = withContext(Dispatchers.IO) {
                    val dao = database.tellingDao()
                    var changedCount = 0
                    var skippedCount = 0

                    selected.forEach { tellingId ->
                        val header = dao.getHeader(tellingId)
                        if (header == null) {
                            skippedCount++
                            return@forEach
                        }
                        if (!isMarkable(header)) {
                            skippedCount++
                            return@forEach
                        }
                        val updated = hybridRepository.markTellingCompletedAndCleanup(tellingId)
                        if (updated) {
                            changedCount++
                        } else {
                            skippedCount++
                        }
                    }
                    changedCount to skippedCount
                }
                _events.tryEmit(
                    TellingLijstEvent.ShowToast(
                        message = appContext.getString(R.string.db_telling_mark_uploaded_summary, changed, skipped),
                        isLong = true,
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij markeren als GEUPLOAD: ${e.message}", e)
                _events.tryEmit(
                    TellingLijstEvent.ShowDialog(
                        title = appContext.getString(R.string.db_telling_mark_uploaded_selected),
                        message = appContext.getString(R.string.db_beheer_actie_fout, e.message ?: ""),
                    ),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    fun deleteSelected() {
        if (_busyMessageResId.value != null) return
        val selected = getSelectedVisibleTellingIds()
        if (selected.isEmpty()) return

        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_telling_busy_deleting
            try {
                withContext(Dispatchers.IO) {
                    hybridRepository.deleteTellingenAtomically(selected)
                }
                clearSelection()
                _events.tryEmit(
                    TellingLijstEvent.ShowToast(appContext.getString(R.string.db_telling_delete_done)),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij verwijderen tellingen: ${e.message}", e)
                _events.tryEmit(
                    TellingLijstEvent.ShowDialog(
                        title = appContext.getString(R.string.db_telling_delete_confirm_title),
                        message = appContext.getString(R.string.db_beheer_actie_fout, e.message ?: ""),
                    ),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    fun prepareReopen(telling: TellingHeader, confirmedMultiUnfinished: Boolean = false) {
        if (_busyMessageResId.value != null) return

        viewModelScope.launch {
            _busyMessageResId.value = R.string.db_telling_busy_reopening
            try {
                val dao = database.tellingDao()
                val latestHeader = withContext(Dispatchers.IO) {
                    dao.getHeader(telling.tellingid) ?: telling
                }

                if (CsvImportPolicy.isUploadBlocked(latestHeader.status, latestHeader.bron)) {
                    _events.tryEmit(
                        TellingLijstEvent.ShowDialog(
                            title = appContext.getString(R.string.db_telling_reopen_title),
                            message = appContext.getString(R.string.db_telling_reopen_blocked_import),
                        ),
                    )
                    return@launch
                }

                val (unfinished, targetIsUnfinished) = withContext(Dispatchers.IO) {
                    hybridRepository.getUnfinishedHeaders() to hybridRepository.isHeaderUnfinished(latestHeader)
                }
                val otherUnfinished = unfinished.filter {
                    it.tellingid.trim() != latestHeader.tellingid.trim()
                }
                if (!targetIsUnfinished && otherUnfinished.isNotEmpty()) {
                    _events.tryEmit(
                        TellingLijstEvent.ShowActiveConflictDialog(
                            targetTellingId = latestHeader.tellingid,
                            otherUnfinished = otherUnfinished,
                        ),
                    )
                    return@launch
                }
                if (targetIsUnfinished && otherUnfinished.isNotEmpty() && !confirmedMultiUnfinished) {
                    _events.tryEmit(
                        TellingLijstEvent.ConfirmMultiUnfinishedReopen(
                            targetHeader = latestHeader,
                            allUnfinished = unfinished,
                        ),
                    )
                    return@launch
                }

                val reopenTarget = withContext(Dispatchers.IO) {
                    var effectiveHeader = latestHeader
                    var records = dao.getWaarnemingenList(effectiveHeader.tellingid, effectiveHeader.onlineid)

                    if (records.isEmpty() || TellingStatus.isPendingUpload(effectiveHeader.status)) {
                        val recovery = TellingRecoveryManager(appContext).recoverTelling(
                            tellingId = effectiveHeader.tellingid,
                            onlineId = effectiveHeader.onlineid,
                            includeFileBackups = true,
                        )
                        effectiveHeader = recovery.header ?: effectiveHeader
                        records = dao.getWaarnemingenList(effectiveHeader.tellingid, effectiveHeader.onlineid)
                    }
                    effectiveHeader to records
                }

                if (reopenTarget.second.isEmpty()) {
                    _events.tryEmit(
                        TellingLijstEvent.ShowToast(appContext.getString(R.string.db_telling_reopen_no_records)),
                    )
                } else {
                    _events.tryEmit(TellingLijstEvent.LaunchReopen(reopenTarget.first, reopenTarget.second))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij voorbereiden heropening [${telling.tellingid}]: ${e.message}", e)
                _events.tryEmit(
                    TellingLijstEvent.ShowToast(
                        message = appContext.getString(R.string.beheer_fout, e.message ?: ""),
                    ),
                )
            } finally {
                _busyMessageResId.value = null
            }
        }
    }

    private fun buildUiState(
        headers: List<TellingHeader>,
        siteNames: Map<String, String>,
        filterSort: FilterSortState,
        selectedIds: Set<String>,
        busyMessageResId: Int?,
    ): TellingLijstUiState {
        val distinctSites = headers.asSequence()
            .map { it.telpostid.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .toList()

        val siteOptions = buildList {
            add(SiteFilterOption(null, appContext.getString(R.string.db_telling_filter_site_all)))
            distinctSites.forEach { siteId ->
                val name = siteNames[siteId].orEmpty()
                val label = if (name.isNotBlank() && name != siteId) "$name ($siteId)" else siteId
                add(SiteFilterOption(siteId, label))
            }
        }

        val effectiveSiteId = filterSort.selectedSiteId?.takeIf { it in distinctSites }

        val filtered = if (effectiveSiteId != null) {
            headers.filter { it.telpostid.trim() == effectiveSiteId }
        } else {
            headers
        }

        val sortedBase = when (filterSort.sortField) {
            TellingSortField.TELLINGID -> filtered.sortedWith(
                compareBy<TellingHeader> { it.tellingid.trim().toLongOrNull() ?: 0L }
                    .thenBy { it.tellingid },
            )
            TellingSortField.ONLINEID -> filtered.sortedWith(
                compareBy<TellingHeader> { it.onlineid.trim().toLongOrNull() ?: 0L }
                    .thenBy { it.onlineid },
            )
            TellingSortField.DATUM -> filtered.sortedWith(
                compareBy<TellingHeader> { it.begintijd.trim().toLongOrNull() ?: 0L }
                    .thenBy { it.begintijd },
            )
        }
        val sorted = if (filterSort.sortAsc) sortedBase else sortedBase.reversed()

        var selectedCount = 0
        var uploadableSelectedCount = 0
        var markableSelectedCount = 0

        val items = sorted.map { header ->
            val selected = header.tellingid in selectedIds
            val uploadable = isUploadable(header)
            val markable = isMarkable(header)
            if (selected) {
                selectedCount++
                if (uploadable) uploadableSelectedCount++
                if (markable) markableSelectedCount++
            }
            TellingListItemUi(
                header = header,
                formattedStart = formatEpochSeconds(header.begintijd),
                formattedEnd = if (header.eindtijd.isNotBlank()) formatEpochSeconds(header.eindtijd) else "...",
                recCount = header.nrec.trim().toIntOrNull() ?: 0,
                speciesCount = header.nsoort.trim().toIntOrNull() ?: 0,
                normalizedStatus = TellingStatus.normalize(header.status),
                isSelected = selected,
                isUploadable = uploadable,
                isMarkable = markable,
                isImportLocked = CsvImportPolicy.isUploadBlocked(header.status, header.bron),
            )
        }

        return TellingLijstUiState(
            items = items,
            siteOptions = siteOptions,
            selectedSiteId = effectiveSiteId,
            sortField = filterSort.sortField,
            sortAsc = filterSort.sortAsc,
            selectedCount = selectedCount,
            uploadableSelectedCount = uploadableSelectedCount,
            markableSelectedCount = markableSelectedCount,
            busyMessageResId = busyMessageResId,
            isInitialLoading = false,
        )
    }

    private fun isUploadable(header: TellingHeader): Boolean {
        if (CsvImportPolicy.isUploadBlocked(header.status, header.bron)) return false
        val status = TellingStatus.normalize(header.status)
        if (status == TellingStatus.UPLOADING) return false
        return !TellingStatus.isUploadCompleted(status)
    }

    private fun isMarkable(header: TellingHeader): Boolean {
        return !CsvImportPolicy.isUploadBlocked(header.status, header.bron) &&
            TellingStatus.normalize(header.status) != TellingStatus.GEUPLOAD
    }

    private fun formatEpochSeconds(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val epoch = trimmed.toLongOrNull() ?: return trimmed
        return runCatching {
            Instant.ofEpochSecond(epoch).atZone(zoneId).format(DATE_TIME_FORMATTER)
        }.getOrDefault(trimmed)
    }

    private suspend fun logErrorSafely(message: String, throwable: Throwable) {
        withContext(Dispatchers.IO) {
            runCatching {
                ErrorLogger.logError(appContext, TAG, message, throwable)
            }
        }
    }
}
