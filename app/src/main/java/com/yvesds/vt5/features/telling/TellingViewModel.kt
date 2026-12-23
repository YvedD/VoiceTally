package com.yvesds.vt5.features.telling

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.core.database.toServerEnvelope
import com.yvesds.vt5.core.database.toServerItem
import com.yvesds.vt5.core.opslag.FileLogger
import com.yvesds.vt5.features.telling.TellingScherm.SoortRow
import com.yvesds.vt5.hoofd.InstellingenScherm
import com.yvesds.vt5.net.ServerTellingDataItem
import com.yvesds.vt5.net.ServerTellingEnvelope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer

/**
 * ViewModel that coordinates with RecordsBeheer for collecting finals and exposes StateFlow for UI.
 */
class TellingViewModel : ViewModel() {

    private val _tiles = MutableStateFlow<List<SoortRow>>(emptyList())
    val tiles: StateFlow<List<SoortRow>> = _tiles.asStateFlow()

    private val _partials = MutableStateFlow<List<TellingScherm.SpeechLogRow>>(emptyList())
    val partials: StateFlow<List<TellingScherm.SpeechLogRow>> = _partials.asStateFlow()

    private val _finals = MutableStateFlow<List<TellingScherm.SpeechLogRow>>(emptyList())
    val finals: StateFlow<List<TellingScherm.SpeechLogRow>> = _finals.asStateFlow()

    private val _pendingRecords = MutableStateFlow<List<ServerTellingDataItem>>(emptyList())
    val pendingRecords: StateFlow<List<ServerTellingDataItem>> = _pendingRecords.asStateFlow()

    private val _activeEnvelope = MutableStateFlow<ServerTellingEnvelope?>(null)
    val activeEnvelope: StateFlow<ServerTellingEnvelope?> = _activeEnvelope.asStateFlow()

    // Expose repository error messages as single StateFlow string (UI can display Toast)
    private val _repoError = MutableStateFlow<String?>(null)
    val repoError: StateFlow<String?> = _repoError.asStateFlow()

    // RecordsBeheer injected at runtime
    private lateinit var recordsBeheer: RecordsBeheer
    private var recordsCollectorJob: Job? = null
    
    private val hybridRepository by lazy { HybridTellingRepository(recordsBeheer.getContext()) }
    private val fileLogger by lazy { FileLogger(recordsBeheer.getContext()) }

    fun setRecordsBeheer(rb: RecordsBeheer) {
        this.recordsBeheer = rb
        // Initial snapshot
        _pendingRecords.value = rb.getPendingRecordsSnapshot()
        
        viewModelScope.launch {
            fileLogger.info("TellingViewModel: RecordsBeheer gekoppeld")
        }
    }

    /**
     * Observes records directly from Room DB flow for the active tellingId (and optional onlineId).
     */
    fun observeRecords(tellingId: String, onlineId: String = "") {
        if (!::recordsBeheer.isInitialized) {
            android.util.Log.e("TellingViewModel", "observeRecords: recordsBeheer NOT INITIALIZED")
            return
        }
        
        recordsCollectorJob?.cancel()
        recordsCollectorJob = viewModelScope.launch {
            try {
                fileLogger.info("TellingViewModel: Start observatie uit Room DB (Telling: $tellingId, Online: $onlineId)")
                
                hybridRepository.getWaarnemingenFlow(tellingId, onlineId)
                    .map { roomRecords -> roomRecords.map { it.toServerItem() } }
                    .distinctUntilChanged()
                    .flowOn(Dispatchers.Default)
                    .collect { items ->
                        _pendingRecords.value = items
                        updateActiveEnvelope(items)
                    }
            } catch (e: Exception) {
                fileLogger.error("TellingViewModel: Fout bij observeren records: ${e.message}")
                try {
                    com.yvesds.vt5.core.opslag.ErrorLogger.logError(
                        recordsBeheer.getContext(),
                        "TellingViewModel",
                        "Fout bij observeren records uit Room DB voor [$tellingId]: ${e.message}",
                        e
                    )
                } catch (_: Exception) {}
            }
        }
    }

    fun stopObservingRecords() {
        recordsCollectorJob?.cancel()
        recordsCollectorJob = null
    }

    fun setTiles(list: List<SoortRow>) { _tiles.value = list }
    fun updateTiles(list: List<SoortRow>) { _tiles.value = list }

    fun setPartials(list: List<TellingScherm.SpeechLogRow>) { _partials.value = list }
    fun appendPartial(row: TellingScherm.SpeechLogRow) { _partials.value = _partials.value + row }

    fun setFinals(list: List<TellingScherm.SpeechLogRow>) { _finals.value = list }
    fun appendFinal(row: TellingScherm.SpeechLogRow) { _finals.value = _finals.value + row }

    /**
     * Collect a final via the repository. The ViewModel orchestrates the call and updates StateFlow.
     * UI should call this (keeps Activity thin).
     */
    fun collectFinal(soortId: String, amount: Int, explicitTijdstipSeconds: Long? = null) {
        if (!::recordsBeheer.isInitialized) {
            _repoError.value = "Repository niet geïnitialiseerd"
            return
        }

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                recordsBeheer.collectFinalAsRecord(soortId, amount, explicitTijdstipSeconds)
            }
            when (result) {
                is OperationResult.Success -> {
                    // pendingRecordsFlow will update StateFlow via collector; clear any previous error
                    _repoError.value = null
                }
                is OperationResult.Failure -> {
                    _repoError.value = result.reason
                }
            }
        }
    }

    fun setPendingRecords(list: List<ServerTellingDataItem>) { 
        _pendingRecords.value = list 
        updateActiveEnvelope(list)
    }
    fun clearPendingRecords() { 
        _pendingRecords.value = emptyList() 
        _activeEnvelope.value = null
    }

    /**
     * Set the base metadata envelope. This should be called once when starting or restoring a telling.
     */
    fun setBaseEnvelope(envelope: ServerTellingEnvelope) {
        _activeEnvelope.value = envelope.copy(data = _pendingRecords.value)
    }

    /**
     * Load base envelope from Room or SharedPreferences.
     */
    fun loadBaseEnvelope(tellingId: String, onlineId: String = "") {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val dao = VoiceTallyDatabase.getDatabase(recordsBeheer.getContext()).tellingDao()
                val header = dao.getHeader(tellingId)
                if (header != null) {
                    val effectiveOnlineId = onlineId.trim().ifBlank { header.onlineid }
                    val roomRecords = dao.getWaarnemingenList(tellingId, effectiveOnlineId)
                    val envelope = header.toServerEnvelope(roomRecords)
                    _activeEnvelope.value = envelope
                    fileLogger.info("TellingViewModel: Base envelope geladen uit Room voor $tellingId")
                } else {
                    // Fallback to SharedPreferences
                    val prefs = recordsBeheer.getContext().getSharedPreferences("vt5_prefs", 0)
                    val json = prefs.getString("pref_saved_envelope_json", null)
                    if (json != null) {
                        val list = VT5App.json.decodeFromString(ListSerializer(ServerTellingEnvelope.serializer()), json)
                        if (list.isNotEmpty()) {
                            _activeEnvelope.value = list[0]
                            fileLogger.info("TellingViewModel: Base envelope geladen uit JSON voor $tellingId")
                        }
                    }
                }
            } catch (e: Exception) {
                fileLogger.error("TellingViewModel: Fout bij laden base envelope: ${e.message}")
            }
        }
    }

    /**
     * Update the active envelope with the latest records and calculate counts.
     */
    private fun updateActiveEnvelope(records: List<ServerTellingDataItem>) {
        val current = _activeEnvelope.value ?: return
        val nrec = records.size.toString()
        val nsoort = records.asSequence()
            .map { it.soortid }
            .filter { it.isNotBlank() }
            .toSet()
            .size
            .toString()

        if (current.data == records && current.nrec == nrec && current.nsoort == nsoort) return

        _activeEnvelope.value = current.copy(
            data = records,
            nrec = nrec,
            nsoort = nsoort
        )
    }
}
