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
import com.yvesds.vt5.core.import.CsvImportPolicy
import com.yvesds.vt5.core.opslag.ErrorLogger
import com.yvesds.vt5.core.opslag.FileLogger
import com.yvesds.vt5.features.annotation.AnnotationsManager
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.serverdata.model.SpeciesItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class RecordDetailUiState(
    val isLoaded: Boolean = false,
    val notFound: Boolean = false,
    val isNewMode: Boolean = false,
    val isImportLocked: Boolean = false,
    val header: TellingHeader? = null,
    val initialRecord: Waarneming? = null,
    val allSpecies: List<SpeciesItem> = emptyList(),
    val geslachtOptions: List<CodeOption> = emptyList(),
    val leeftijdOptions: List<CodeOption> = emptyList(),
    val kleedOptions: List<CodeOption> = emptyList(),
    val locationOptions: List<CodeOption> = emptyList(),
    val heightOptions: List<CodeOption> = emptyList(),
    val busyMessageResId: Int? = null,
)

sealed interface RecordDetailEvent {
    data class ShowDialog(val title: String, val message: String) : RecordDetailEvent
    data class SavedAndFinish(val message: String) : RecordDetailEvent
    data object DeletedAndFinish : RecordDetailEvent
}

class DatabaseRecordDetailViewModel(application: Application) : AndroidViewModel(application) {

    private companion object {
        const val TAG = "DatabaseRecordDetailVM"
    }

    private val appContext = getApplication<Application>()
    private val database by lazy { VoiceTallyDatabase.getDatabase(appContext) }
    private val hybridRepository by lazy { HybridTellingRepository(appContext) }
    private val fileLogger by lazy { FileLogger(appContext) }

    private val _uiState = MutableStateFlow(RecordDetailUiState())
    val uiState: StateFlow<RecordDetailUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<RecordDetailEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<RecordDetailEvent> = _events.asSharedFlow()

    private var currentTellingId: String = ""
    private var currentRecordId: String? = null
    private var loadStarted = false

    fun load(tellingId: String, recordId: String?) {
        if (loadStarted) return
        loadStarted = true
        currentTellingId = tellingId.trim()
        currentRecordId = recordId?.trim()?.takeIf { it.isNotEmpty() }
        val isNewMode = currentRecordId == null

        viewModelScope.launch {
            try {
                val loadedState = withContext(Dispatchers.IO) {
                    val dao = database.tellingDao()
                    val header = dao.getHeader(currentTellingId)
                        ?: return@withContext RecordDetailUiState(isLoaded = true, notFound = true, isNewMode = isNewMode)

                    val existingRecord = currentRecordId?.let { rid ->
                        dao.getWaarnemingById(rid, currentTellingId)
                    }
                    if (!isNewMode && existingRecord == null) {
                        return@withContext RecordDetailUiState(
                            isLoaded = true,
                            notFound = true,
                            isNewMode = false,
                            header = header,
                        )
                    }

                    val snapshot = runCatching { ServerDataCache.getOrLoad(appContext) }.getOrNull()
                    runCatching { AnnotationsManager.loadCache(appContext) }
                    val locale = Locale.getDefault()

                    val allSpecies = snapshot?.speciesById?.values
                        ?.sortedBy { it.soortnaam.lowercase(locale) }
                        .orEmpty()

                    val geslachtOptions = annotationOptionsFor("geslacht")
                    val leeftijdOptions = annotationOptionsFor("leeftijd")
                    val kleedOptions = annotationOptionsFor("kleed")

                    val siteLocations = snapshot?.siteLocationsBySite?.get(header.telpostid)
                        .orEmpty()
                        .map { item -> CodeOption(code = item.waarde.trim(), label = item.waarde.trim()) }
                        .filter { it.code.isNotEmpty() }
                    val locationOptions = mergeUniqueOptions(siteLocations, annotationOptionsFor("location"))

                    val siteHeights = snapshot?.siteHeightsBySite?.get(header.telpostid)
                        .orEmpty()
                        .map { item -> CodeOption(code = item.waarde.trim(), label = item.waarde.trim()) }
                        .filter { it.code.isNotEmpty() }
                    val heightOptions = mergeUniqueOptions(siteHeights, annotationOptionsFor("height"))

                    val initial = existingRecord ?: Waarneming(
                        idLocal = "",
                        tellingid = currentTellingId,
                        onlineid = header.onlineid,
                        aantal = "1",
                        aantalterug = "0",
                        lokaal = "0",
                        aantal_plus = "0",
                        aantalterug_plus = "0",
                        lokaal_plus = "0",
                        markeren = "0",
                        markerenlokaal = "0",
                        tijdstip = (System.currentTimeMillis() / 1000L).toString(),
                        totaalaantal = "1",
                    )

                    RecordDetailUiState(
                        isLoaded = true,
                        notFound = false,
                        isNewMode = isNewMode,
                        isImportLocked = CsvImportPolicy.isUploadBlocked(header.status, header.bron),
                        header = header,
                        initialRecord = initial,
                        allSpecies = allSpecies,
                        geslachtOptions = geslachtOptions,
                        leeftijdOptions = leeftijdOptions,
                        kleedOptions = kleedOptions,
                        locationOptions = locationOptions,
                        heightOptions = heightOptions,
                    )
                }
                _uiState.value = loadedState
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij laden waarneming-editor: ${e.message}", e)
                _uiState.update { it.copy(isLoaded = true, notFound = true) }
            }
        }
    }

    fun saveRecord(draft: Waarneming) {
        if (_uiState.value.busyMessageResId != null) return
        val isNew = _uiState.value.isNewMode

        viewModelScope.launch {
            _uiState.update { it.copy(busyMessageResId = R.string.db_record_busy_saving) }
            try {
                val result = withContext(Dispatchers.IO) {
                    if (isNew) {
                        hybridRepository.addWaarnemingAtomically(currentTellingId, draft)
                    } else {
                        hybridRepository.saveEditedWaarnemingAtomically(draft)
                    }
                }
                when (result) {
                    is TellingMutationResult.Success -> {
                        val saved = result.value
                        withContext(Dispatchers.IO) {
                            fileLogger.info(
                                if (isNew) {
                                    "GEBRUIKER: Nieuwe waarneming [${saved.idLocal}] toegevoegd aan telling [${saved.tellingid}] (soort=${saved.soortid})"
                                } else {
                                    "GEBRUIKER: Waarneming [${saved.idLocal}] in telling [${saved.tellingid}] bijgewerkt (soort=${saved.soortid})"
                                },
                            )
                        }
                        val msg = appContext.getString(
                            if (isNew) R.string.db_record_added_toast else R.string.common_saved,
                        )
                        _events.tryEmit(RecordDetailEvent.SavedAndFinish(msg))
                    }
                    is TellingMutationResult.ValidationError -> emitError(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.LockedError -> emitError(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.NotFoundError -> emitError(R.string.db_beheer_opslaan, result.message)
                    is TellingMutationResult.Failure -> emitError(
                        R.string.db_beheer_opslaan,
                        appContext.getString(R.string.common_error_format, result.message),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij opslaan waarneming: ${e.message}", e)
                emitError(
                    R.string.db_beheer_opslaan,
                    appContext.getString(R.string.common_error_format, e.message ?: ""),
                )
            } finally {
                _uiState.update { it.copy(busyMessageResId = null) }
            }
        }
    }

    fun deleteRecord() {
        val rid = currentRecordId ?: return
        if (_uiState.value.busyMessageResId != null) return

        viewModelScope.launch {
            _uiState.update { it.copy(busyMessageResId = R.string.db_record_busy_deleting) }
            try {
                when (
                    val result = withContext(Dispatchers.IO) {
                        hybridRepository.deleteWaarnemingAtomically(currentTellingId, rid)
                    }
                ) {
                    is TellingMutationResult.Success -> {
                        withContext(Dispatchers.IO) {
                            fileLogger.info("GEBRUIKER: Waarneming [$rid] verwijderd uit telling [$currentTellingId]")
                        }
                        _events.tryEmit(RecordDetailEvent.DeletedAndFinish)
                    }
                    is TellingMutationResult.ValidationError -> emitError(R.string.db_detail_delete_record_title, result.message)
                    is TellingMutationResult.LockedError -> emitError(R.string.db_detail_delete_record_title, result.message)
                    is TellingMutationResult.NotFoundError -> emitError(R.string.db_detail_delete_record_title, result.message)
                    is TellingMutationResult.Failure -> emitError(
                        R.string.db_detail_delete_record_title,
                        appContext.getString(R.string.common_error_format, result.message),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logErrorSafely("Fout bij verwijderen waarneming [$rid]: ${e.message}", e)
                emitError(
                    R.string.db_detail_delete_record_title,
                    appContext.getString(R.string.common_error_format, e.message ?: ""),
                )
            } finally {
                _uiState.update { it.copy(busyMessageResId = null) }
            }
        }
    }

    private fun annotationOptionsFor(field: String): List<CodeOption> {
        return AnnotationsManager.getEntriesFor(field)
            .mapNotNull { opt ->
                val label = opt.tekst.trim()
                val code = opt.waarde?.trim()?.takeIf { it.isNotEmpty() } ?: label
                if (code.isEmpty() || label.isEmpty()) null else CodeOption(code = code, label = label)
            }
    }

    private fun mergeUniqueOptions(primary: List<CodeOption>, secondary: List<CodeOption>): List<CodeOption> {
        val seen = LinkedHashSet<String>()
        return buildList {
            (primary + secondary).forEach { opt ->
                val key = opt.code.lowercase(Locale.getDefault())
                if (key.isNotEmpty() && seen.add(key)) {
                    add(opt)
                }
            }
        }
    }

    private fun emitError(titleResId: Int, message: String) {
        _events.tryEmit(
            RecordDetailEvent.ShowDialog(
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
