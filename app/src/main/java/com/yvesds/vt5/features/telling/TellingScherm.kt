@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.yvesds.vt5.features.telling

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.app.HourlyAlarmManager
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.core.database.toServerEnvelope
import com.yvesds.vt5.core.database.toServerItem
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.opslag.FileLogger
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.databinding.SchermTellingBinding
import com.yvesds.vt5.features.alias.AliasRepository
import com.yvesds.vt5.features.masterClient.ClientConnector
import com.yvesds.vt5.features.masterClient.ClientEventQueue
import com.yvesds.vt5.features.masterClient.MasterClientPrefs
import com.yvesds.vt5.features.masterClient.MasterClientRuntimeStore
import com.yvesds.vt5.features.masterClient.MasterEventProcessor
import com.yvesds.vt5.features.masterClient.MasterServer
import com.yvesds.vt5.features.masterClient.McNetworkUtils
import com.yvesds.vt5.features.masterClient.McQrPayload
import com.yvesds.vt5.features.masterClient.McQrPayloadCodec
import com.yvesds.vt5.features.masterClient.McRuntimePermissions
import com.yvesds.vt5.features.masterClient.PairingManager
import com.yvesds.vt5.features.masterClient.protocol.TileSyncItem
import com.yvesds.vt5.features.recent.RecentSpeciesStore
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.speech.SpeechRecognitionManager
import com.yvesds.vt5.net.ServerTellingDataItem
import com.yvesds.vt5.net.ServerTellingEnvelope
import com.yvesds.vt5.features.metadata.ui.MetadataScherm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlin.coroutines.resume
import kotlin.jvm.Volatile
import kotlin.time.Duration.Companion.milliseconds
import com.yvesds.vt5.R
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.FloatingInfoDialog
import com.yvesds.vt5.features.birdnet.BirdNetConfig
import com.yvesds.vt5.features.birdnet.BirdNetDiscovery
import com.yvesds.vt5.features.birdnet.BirdNetPendingDetection
import com.yvesds.vt5.features.birdnet.BirdNetSpeciesResolver
import com.yvesds.vt5.features.birdnet.BirdNetSseClient
import com.yvesds.vt5.features.speech.Candidate
import com.yvesds.vt5.features.speech.ObservationMode
import com.yvesds.vt5.hoofd.InstellingenScherm
import com.yvesds.vt5.hoofd.HoofdActiviteit
import com.yvesds.vt5.utils.TelpostDirectionLabelProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive

/**
 * TellingScherm.kt
 *
 * Preserves existing functionality (ASR parsing, tiles, logs, aliases) and adds:
 * - Optional ViewModel mirroring so UI state survives rotation
 * - Confirmation before Afronden
 * - Dialog text styling helper to force white text for readability in sunlight
 *
 * I did not remove any original logic; I only added mirroring calls to the ViewModel
 * and the dialog styling/confirmation.
 */
class TellingScherm : AppCompatActivity() {

    companion object {
        private const val TAG = "TellingScherm"

        // Preferences keys
        private const val PREFS_NAME = "vt5_prefs"
        private const val KEY_CLIENT_EVENT_MAP_JSON = "pref_client_event_map_json"
        private const val STATE_BIRDNET_ENABLED = "state_birdnet_enabled"
        private const val BIRDNET_PENDING_HOLD_MS = 7_000L

        private const val MAX_LOG_ROWS = 600
        private const val MAX_PARTIAL_LOG_ROWS = 80
        private const val PARTIAL_UI_DEBOUNCE_MS = 200L
        
        // Intent extra key for hourly alarm trigger
        const val EXTRA_SHOW_HUIDIGE_STAND = "SHOW_HUIDIGE_STAND"
        const val EXTRA_RESTORE_PENDING_TELLING = "RESTORE_PENDING_TELLING"
        const val EXTRA_RESTORE_TELLING_ID = "EXTRA_RESTORE_TELLING_ID"
        const val EXTRA_RESTORE_ONLINE_ID = "EXTRA_RESTORE_ONLINE_ID"
        const val EXTRA_CLIENT_QR_PAYLOAD = "EXTRA_CLIENT_QR_PAYLOAD"
    }

    // UI & adapters
    private lateinit var binding: SchermTellingBinding
    private lateinit var tilesAdapter: SpeciesTileAdapter
    private lateinit var partialsAdapter: SpeechLogAdapter
    private lateinit var finalsAdapter: SpeechLogAdapter
    private lateinit var birdNetDetectionAdapter: BirdNetDetectionAdapter
    private var birdNetPendingTickerView: TextView? = null
    private var birdNetPendingTickerJob: Job? = null
    private var birdNetPendingTickerFlushJob: Job? = null
    private var birdNetPendingTickerHoldUntilMs: Long = 0L
    private var pendingBirdNetTickerText: String? = null
    private var isBirdNetEnabled: Boolean = true
    private var birdNetIntegrationEnabled: Boolean = false
    @Volatile
    private var cachedBirdNetConfig: BirdNetConfig? = null

    // ViewModel (optional mirror for rotation persistence) - ensure TellingViewModel.kt is present
    private lateinit var viewModel: TellingViewModel

    // Helper classes for refactored code
    private lateinit var logManager: TellingLogManager
    private lateinit var dialogHelper: TellingDialogHelper
    private lateinit var backupManager: TellingBackupManager
    private lateinit var dataProcessor: TellingDataProcessor
    private lateinit var tileTapAggregationManager: TileTapAggregationManager
    private var currentTileTapGroupWindowMs: Long = TileTapAggregationManager.DEFAULT_GROUP_WINDOW_MS
    private lateinit var uiManager: TellingUiManager
    private lateinit var afrondHandler: TellingAfrondHandler
    private lateinit var tegelBeheer: TegelBeheer
    private lateinit var speechHandler: TellingSpeechHandler
    private lateinit var matchResultHandler: TellingMatchResultHandler
    private lateinit var speciesManager: TellingSpeciesManager
    private lateinit var annotationHandler: TellingAnnotationHandler
    private lateinit var initializer: TellingInitializer
    private lateinit var alarmHandler: TellingAlarmHandler
    private val hybridRepository by lazy { HybridTellingRepository(this) }

    // Continuous envelope persistence - saves full envelope after each observation
    private lateinit var envelopePersistence: TellingEnvelopePersistence


    // Legacy helpers
    private lateinit var aliasEditor: AliasEditor
    private val safHelper by lazy { SaFStorageHelper(this) }

    // Prefs
    private lateinit var prefs: android.content.SharedPreferences

    // Partial UI debounce + only keep last partial
    private var lastPartialUiUpdateMs: Long = 0L
    private var lastNoMatchUtteranceId: String? = null
    private var lastNoMatchHypothesis: String? = null
    private val parseJobsByUtteranceId = linkedMapOf<String, Job>()
    private val committedSpeechUtteranceIds = LinkedHashSet<String>()
    private val MAX_TRACKED_UTTERANCE_MATCHES = 128

    // Local pendingRecords (legacy) — we mirror to ViewModel for persistence but keep this for compatibility
    private val pendingRecords = mutableListOf<ServerTellingDataItem>()

    // Track backup files created per-record (DocumentFile or internal path strings)
    private val pendingBackupDocs = mutableListOf<DocumentFile>()
    private val pendingBackupInternalPaths = mutableListOf<String>()
    
    // Flag to show HuidigeStandScherm after tiles are loaded (triggered by hourly alarm)
    @Volatile
    private var pendingShowHuidigeStand = false

    // Restore guard to avoid applying restore multiple times
    private var restoredFromSavedEnvelope = false
    private var suppressRestorePromptOnce = false
    private var historicalReopenSession = false

    // Diff guard so PhoneticIndex / selected species map only rebuilds when species IDs change
    private var lastSyncedSpeciesIds: Set<String> = emptySet()

    // Cached direction labels & debounced envelope snapshot writer (Prio 1.1 / 1.5)
    @Volatile
    private var cachedDirectionLabels: TelpostDirectionLabelProvider.Labels? = null
    private var envelopeDebounceJob: Job? = null
    private val envelopeDebounceMs = 45_000L
    private val envelopePersistMutex = Mutex()

    // Prio 2: diff guard for MatchContext rebuild & debounced dynamic tile sorting
    @Volatile
    private var lastMatchContextTileIds: Set<String> = emptySet()
    private var tileSortDebounceJob: Job? = null
    private val tileSortDebounceMs = 2_500L
    private var hasPendingTileSort = false

    // Gecachede double-tap instelling & live spraakstatus-pill timer
    @Volatile
    private var cachedDoubleTapIncrement: Int = InstellingenScherm.DEFAULT_TILE_DOUBLE_TAP_INCREMENT
    private var speechStatusResetJob: Job? = null

    // Master-client state
    private var mcPairingManager: PairingManager? = null
    private var mcEventProcessor: MasterEventProcessor? = null
    private var mcMasterServer: MasterServer? = null
    private var mcEventQueue: ClientEventQueue? = null
    private var mcClientConnector: ClientConnector? = null
    private val mcClientEventIdByRecordId = mutableMapOf<String, String>()
    private val mcClientRecordIdByEvent = mutableMapOf<String, String>()
    private val mcClientLogPrefixByRecordId = mutableMapOf<String, String>()
    private var pendingClientConnectionPayload: McQrPayload? = null
    private var lastObservedClientState: ClientConnector.State? = null
    private var masterPairingDialog: AlertDialog? = null
    private var masterPairingConnectedClientsView: TextView? = null
    private var clientModeLocked = false

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents?.trim().orEmpty()
        if (raw.isBlank()) return@registerForActivityResult

        val payload = McQrPayloadCodec.decode(raw)
        if (payload == null) {
            Toast.makeText(this, getString(R.string.mc_pairing_qr_invalid), Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }

        promptForClientIdentity {
            handleClientQrPayload(payload)
        }
    }

    private val aliasStudioLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (!isDestroyed && ::speciesManager.isInitialized && ::speechHandler.isInitialized) {
            speciesManager.refreshAliasesRuntimeAsync(speechHandler) { context ->
                speechHandler.updateCachedMatchContext(context)
            }
        }
    }

    private val requestCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        McRuntimePermissions.cachePermissionResult(this, Manifest.permission.CAMERA, granted)
        if (granted) {
            launchPairingQrScan()
        } else {
            Toast.makeText(this, getString(R.string.mc_pairing_qr_invalid), Toast.LENGTH_SHORT).show()
        }
    }

    // BroadcastReceiver: listen for alias-reload events from AliasManager
    private val aliasReloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val success = intent?.getBooleanExtra(AliasRepository.EXTRA_RELOAD_SUCCESS, true) ?: true
            if (!success) {
                Log.w(TAG, "Received alias reload broadcast but success flag=false")
                return
            }

            lifecycleScope.launch(Dispatchers.Default) {
                try {
                    val tiles = tegelBeheer.getTiles().map { it.soortId }.toSet()
                    val mc = initializer.buildMatchContext(tiles)
                    speechHandler.updateCachedMatchContext(mc)
                } catch (ex: Exception) {
                    Log.w(TAG, "Failed rebuilding cachedMatchContext after alias reload: ${ex.message}", ex)
                }

                // Reload speech recognition aliases
                    speechHandler.loadAliases(forceReload = true)
            }
        }
    }

    // Data models
    enum class ObservationDeliveryState {
        NONE,
        PENDING,
        RECEIVED,
        REJECTED
    }

    data class SoortRow(
        val soortId: String, 
        val naam: String, 
        val countMain: Int = 0,
        val countReturn: Int = 0,
        val pendingMainCount: Int = 0
    ) {
        // Backwards compatible total count property
        val count: Int get() = countMain + countReturn
    }
    data class SpeechLogRow(
        val ts: Long,
        val tekst: String,
        val bron: String,
        val isPending: Boolean = false,
        val recordLocalId: String? = null,
        val rowKey: String? = null,
        val isError: Boolean = false,
        val deliveryState: ObservationDeliveryState = ObservationDeliveryState.NONE,
        val isClientOrigin: Boolean = false,
        val isUploadedToServer: Boolean = false
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermTellingBinding.inflate(layoutInflater)
        setContentView(binding.root)

        isBirdNetEnabled = savedInstanceState?.getBoolean(STATE_BIRDNET_ENABLED) ?: true

        // Laad in-memory auto-annotatie config in op achtergrond
        lifecycleScope.launch(Dispatchers.IO) {
            AutoAnnotationConfigManager.loadConfig(this@TellingScherm)
        }
        
        birdNetPendingTickerView = binding.tvBirdNetPendingTicker
        birdNetPendingTickerView?.isSelected = true
        setupBackPressedCallback()

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        restoreClientEventMappings()
        clientModeLocked = intent?.hasExtra(EXTRA_CLIENT_QR_PAYLOAD) == true ||
            (MasterClientPrefs.getMode(this) == MasterClientPrefs.MODE_CLIENT &&
                TellingSessionManager.preselectState.value.selectedSoortIds.isEmpty())

        // Check if this is triggered by the hourly alarm (from HourlyAlarmManager)
        // Store the flag to show HuidigeStandScherm after tiles are loaded
        if (intent.getBooleanExtra(EXTRA_SHOW_HUIDIGE_STAND, false)) {
            pendingShowHuidigeStand = true
        }
        
        // Initialize helper classes BEFORE registering launchers
        // (partial initialization for those that need it)
        backupManager = TellingBackupManager(this, safHelper)
        
        // Initialize TegelBeheer early
        tegelBeheer = TegelBeheer(object : TegelUi {
            override fun submitTiles(list: List<SoortTile>) {
                refreshTileRows(list)
            }
            override fun onTileCountUpdated(soortId: String, newCount: Int) {}
        })
        applyTileSortingPreference()
        
        // Initialize handlers that need launcher registration
        speciesManager = TellingSpeciesManager(this, this, safHelper, backupManager, tegelBeheer, PREFS_NAME)
        annotationHandler = TellingAnnotationHandler(this, backupManager, PREFS_NAME)
        
        // Register launchers before super.onCreate (required by ActivityResultContracts)
        speciesManager.registerLaunchers()
        annotationHandler.registerLauncher()
        
        // Initialize remaining helpers
        initializeHelpers()

        // Initialize legacy helpers
        aliasEditor = AliasEditor(this, safHelper)

        // Setup UI using UiManager
        setupUiWithManager()
        initializeBirdNetToggle()
        observeBirdNetIntegrationPreference()
        startHotPathCachesAndObservers()
        observeUploadedObservationState()
        restoreMasterClientRuntimeFromStore()
        setupMasterClientSupport()
        handleClientStartIntent()

        // Initialize ViewModel (if you have TellingViewModel in project)
        try {
            viewModel = ViewModelProvider(this).get(TellingViewModel::class.java)
            
            lifecycleScope.launch {
                val emergencyLogger = FileLogger(applicationContext)
                try {
                    // CRITICAL FIX: Ensure envelopePersistence is ready
                    if (!::envelopePersistence.isInitialized) {
                        initializeHelpers()
                    }

                    val rb = RecordsBeheer(applicationContext, VT5App.json, envelopePersistence)
                    viewModel.setRecordsBeheer(rb)

                    // Observe VM StateFlows and keep adapters in sync
                    lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            launch {
                                var matchContextJob: Job? = null
                                viewModel.tiles.collect { tiles ->
                                    if (tiles.isEmpty() && uiManager.getCurrentTiles().isNotEmpty()) {
                                        return@collect
                                    }
                                    uiManager.updateTiles(tiles)
                                    val tilesIds = tiles.mapTo(HashSet(tiles.size)) { it.soortId }
                                    if (tilesIds != lastMatchContextTileIds) {
                                        matchContextJob?.cancel()
                                        matchContextJob = this@repeatOnLifecycle.launch(Dispatchers.Default) {
                                            try {
                                                val mc = initializer.buildMatchContext(tilesIds)
                                                speechHandler.updateCachedMatchContext(mc)
                                                lastMatchContextTileIds = tilesIds
                                            } catch (e: Exception) {
                                                emergencyLogger.error("CachedMatchContext rebuild failed: ${e.message}")
                                            }
                                        }
                                    }
                                }
                            }
                            launch {
                                var isFirstPartial = true
                                viewModel.partials.collect { list ->
                                    if (isFirstPartial && list.isEmpty() && uiManager.getCurrentPartials().isNotEmpty()) {
                                        isFirstPartial = false
                                        return@collect
                                    }
                                    isFirstPartial = false
                                    uiManager.updatePartials(list)
                                }
                            }
                            launch {
                                var isFirstFinal = true
                                viewModel.finals.collect { list ->
                                    if (isFirstFinal && list.isEmpty() && uiManager.getCurrentFinals().isNotEmpty()) {
                                        isFirstFinal = false
                                        return@collect
                                    }
                                    isFirstFinal = false
                                    uiManager.updateFinals(list)
                                }
                            }
                            launch {
                                var isFirstRecords = true
                                viewModel.pendingRecords.collect { records ->
                                    if (isFirstRecords && records.isEmpty()) {
                                        val hasExisting = synchronized(pendingRecords) { pendingRecords.isNotEmpty() }
                                        if (hasExisting) {
                                            isFirstRecords = false
                                            return@collect
                                        }
                                    }
                                    isFirstRecords = false
                                    ensureTilesExistForRecords(records)
                                    tegelBeheer.recalculateCountsFromRecords(records, currentPendingTileCounts())
                                    synchronized(pendingRecords) {
                                        pendingRecords.clear()
                                        pendingRecords.addAll(records)
                                    }
                                }
                            }
                            launch {
                                viewModel.activeEnvelope.collect { envelope ->
                                    if (envelope != null) {
                                        scheduleDebouncedEnvelopePersist()
                                    }
                                }
                            }
                        }
                    }

                    val restoreTellingIdFromIntent = intent?.getStringExtra(EXTRA_RESTORE_TELLING_ID)?.trim().orEmpty()
                    val restoreOnlineIdFromIntent = intent?.getStringExtra(EXTRA_RESTORE_ONLINE_ID)?.trim().orEmpty()
                    val explicitRestoreOnStart = intent?.getBooleanExtra(EXTRA_RESTORE_PENDING_TELLING, false) == true &&
                        restoreTellingIdFromIntent.isNotBlank()
                    if (restoreTellingIdFromIntent.isNotBlank()) {
                        prefs.edit()
                            .putString("pref_telling_id", restoreTellingIdFromIntent)
                            .apply()
                    }
                    if (restoreOnlineIdFromIntent.isNotBlank()) {
                        prefs.edit()
                            .putString("pref_online_id", restoreOnlineIdFromIntent)
                            .apply()
                    }

                    val currentTellingId = restoreTellingIdFromIntent.ifBlank {
                        prefs.getString("pref_telling_id", null).orEmpty()
                    }

                    if (currentTellingId.isNotBlank()) {
                        if (!explicitRestoreOnStart) {
                            viewModel.observeRecords(currentTellingId)
                        }
                        viewModel.loadBaseEnvelope(currentTellingId)
                    }
                } catch (e: Exception) {
                    emergencyLogger.error("FATAL: TellingScherm initialisatie mislukt: ${e.message}")
                    android.util.Log.e(TAG, "Fatal init error", e)
                }
            }
        } catch (ex: Exception) {
            Log.w(TAG, "TellingViewModel provider failed: ${ex.message}")
        }

        // Register receiver to keep cached context and ASR in sync when AliasManager reloads index
        try {
            val filter = IntentFilter(AliasRepository.ACTION_ALIAS_RELOAD_COMPLETED)
            // minSdk is Android 13+, so use the API-33 overload and explicitly mark NOT_EXPORTED
            registerReceiver(aliasReloadReceiver, filter, RECEIVER_NOT_EXPORTED)
        } catch (ex: Exception) {
            Log.w(TAG, "Failed to register aliasReloadReceiver: ${ex.message}", ex)
        }

        // Preload tiles (if preselected) then initialize ASR
        val isRestoreOnStart = intent?.getBooleanExtra(EXTRA_RESTORE_PENDING_TELLING, false) == true
        initializer.loadPreselection(isRestoreRequest = isRestoreOnStart)

        // Check if direction aliases need training
        checkDirectionAliases()

        // Ask user if a pending, non-uploaded telling should be restored
        lifecycleScope.launch {
            if (intent?.getBooleanExtra(EXTRA_RESTORE_PENDING_TELLING, false) == true) {
                restorePendingTellingIfAvailable(
                    forcedTellingId = intent?.getStringExtra(EXTRA_RESTORE_TELLING_ID),
                    forcedOnlineId = intent?.getStringExtra(EXTRA_RESTORE_ONLINE_ID)
                )
            }
        }
    }

    /**
     * Initialize all helper classes for refactored code.
     */
    private fun initializeHelpers() {
        logManager = TellingLogManager(MAX_LOG_ROWS, MAX_PARTIAL_LOG_ROWS)
        dialogHelper = TellingDialogHelper(this, this, safHelper)
        // backupManager already initialized before super.onCreate()
        dataProcessor = TellingDataProcessor()
        refreshTileTapAggregationWindowFromSettings(force = true)
        uiManager = TellingUiManager(this, binding)
        
        // Initialize envelope persistence for continuous backup
        envelopePersistence = TellingEnvelopePersistence(this, safHelper)
        
        // Initialize afrondHandler with envelope persistence for cleanup on success
        afrondHandler = TellingAfrondHandler(this, backupManager, dataProcessor, envelopePersistence)
        
        // tegelBeheer already initialized before super.onCreate()

        // Initialize new helper classes
        speechHandler = TellingSpeechHandler(this, this, safHelper, prefs)
        matchResultHandler = TellingMatchResultHandler(this)
        // speciesManager and annotationHandler already initialized before super.onCreate()
        initializer = TellingInitializer(this)
        
        // Initialize alarm handler for hourly alarm at minute 00
        alarmHandler = TellingAlarmHandler(this, lifecycleScope)
        alarmHandler.onAlarmTriggered = {
            showHuidigeStandScherm()
        }

        // Setup callbacks for new helpers
        setupHelperCallbacks()
    }

    private fun createTileTapAggregationManager(groupWindowMs: Long): TileTapAggregationManager {
        return TileTapAggregationManager(
            scope = lifecycleScope,
            groupWindowMs = groupWindowMs,
            onPendingCountChanged = { _, _ ->
                if (!isDestroyed) {
                    runOnUiThread {
                        if (!isDestroyed) refreshTileRows()
                    }
                }
            },
            onPendingRowUpsert = { row -> upsertFinalObservationRow(row) },
            onAggregateFinalized = { aggregate, finalizedAtEpochSeconds ->
                commitTileTapAggregate(aggregate, finalizedAtEpochSeconds)
            }
        )
    }

    private fun refreshTileTapAggregationWindowFromSettings(force: Boolean = false) {
        val configuredWindowMs = InstellingenScherm.getTileTapGroupWindowSeconds(this) * 1_000L
        if (!force && ::tileTapAggregationManager.isInitialized && configuredWindowMs == currentTileTapGroupWindowMs) {
            return
        }

        val previousManager = if (::tileTapAggregationManager.isInitialized) {
            tileTapAggregationManager
        } else {
            null
        }
        currentTileTapGroupWindowMs = configuredWindowMs
        tileTapAggregationManager = createTileTapAggregationManager(configuredWindowMs)
        if (previousManager != null) {
            VT5App.appScope.launch(Dispatchers.IO) {
                withContext(NonCancellable) {
                    previousManager.flushAllAndAwait()
                }
            }
        }
    }

    /**
     * Setup callbacks for helper classes.
     */
    private fun setupHelperCallbacks() {
        // Speech handler callbacks
        speechHandler.onHypothesesReceived = { utteranceId, hypotheses, partials ->
            handleSpeechHypotheses(utteranceId, hypotheses, partials)
        }
        speechHandler.onPendingMatchResult = { utteranceId, result ->
            lifecycleScope.launch(Dispatchers.Main) {
                try {
                    matchResultHandler.handleMatchResult(result, utteranceId)
                } catch (ex: Exception) {
                    Log.w(TAG, "Pending hypotheses handling failed: ${ex.message}", ex)
                }
            }
        }
        speechHandler.onRawResult = { rawText ->
            lifecycleScope.launch(Dispatchers.Main) {
                addLog(rawText, "raw")
            }
        }
        speechHandler.onListeningStarted = {
            addLog("Luisteren...", "systeem")
        }
        speechHandler.onListeningStateChanged = { state ->
            runOnUiThread {
                if (!isDestroyed) {
                    renderSpeechStatusUi(state = state, triggerHaptic = state == SpeechRecognitionManager.ListeningState.READY)
                }
            }
        }
        speechHandler.onSpeechError = { _, message ->
            runOnUiThread {
                if (!isDestroyed) {
                    renderSpeechStatusUi(
                        state = SpeechRecognitionManager.ListeningState.IDLE,
                        errorMessage = message,
                        triggerHaptic = true
                    )
                }
            }
        }

        // Match result handler callbacks
        matchResultHandler.onAutoAccept = { utteranceId, candidate, amount, mode ->
            if (claimSpeechUtteranceOnce(utteranceId)) {
                handleRecognizedCandidate(utteranceId, candidate, amount, mode)
            }
        }
        matchResultHandler.onAutoAcceptWithPopup = { utteranceId, candidate, amount, mode ->
            if (claimSpeechUtteranceOnce(utteranceId)) {
                handleRecognizedCandidate(utteranceId, candidate, amount, mode)
            }
        }
        matchResultHandler.onMultiMatch = { utteranceId, matches, unmatchedFragments ->
            if (claimSpeechUtteranceOnce(utteranceId)) {
                matches.forEach { match ->
                    handleRecognizedCandidate(utteranceId, match.candidate, match.amount, match.mode)
                }
                unmatchedFragments
                    .map(String::trim)
                    .filter(String::isNotBlank)
                    .takeIf { it.isNotEmpty() }
                    ?.let { fragments ->
                        upsertSpeechPartialLog(utteranceId, fragments.joinToString(" | "), isError = true)
                    }
            }
        }
        matchResultHandler.onSuggestionList = { utteranceId, hypothesis, candidates, count, mode ->
            showSuggestionBottomSheet(
                candidates = candidates,
                count = count,
                mode = mode,
                rawHypothesis = hypothesis,
                utteranceId = utteranceId
            )
        }
        matchResultHandler.onNoMatch = { utteranceId, hypothesis ->
            if (!isSpeechUtteranceCommitted(utteranceId) && hypothesis.isNotBlank()) {
                val now = System.currentTimeMillis()
                val isDuplicateBurst = (now - lastPartialUiUpdateMs < PARTIAL_UI_DEBOUNCE_MS) &&
                    (
                        (utteranceId != null && utteranceId == lastNoMatchUtteranceId) ||
                            hypothesis.equals(lastNoMatchHypothesis, ignoreCase = true)
                        )
                if (!isDuplicateBurst) {
                    lastPartialUiUpdateMs = now
                    lastNoMatchUtteranceId = utteranceId
                    lastNoMatchHypothesis = hypothesis
                    upsertSpeechPartialLog(utteranceId, hypothesis, isError = true)
                }
            }
        }

        // Species manager callbacks
        speciesManager.onLogMessage = { msg, source -> addLog(msg, source) }
        speciesManager.onTilesUpdated = { updateSelectedSpeciesMap() }
        speciesManager.onSpeciesTilesAdded = { addedTiles ->
            queueClientTileAnnouncementsIfNeeded(addedTiles)
        }
        speciesManager.onRecordCollected = { item ->
            addOrReplacePendingRecord(item)
            
            if (AutoAnnotationConfigManager.isAutoAnnotate(item.soortid)) {
                val displayName = resolveSpeciesName(item.soortid)
                val countDisplay = formatAutoAnnotationCount(item)
                annotationHandler.enqueueAutoAnnotation(item.idLocal, "$displayName $countDisplay")
            }
            
            queueClientObservationIfNeeded(item)
            updateClientFinalObservationRow(
                item,
                if (isClientFlowLocked()) {
                    ObservationDeliveryState.PENDING
                } else {
                    ObservationDeliveryState.NONE
                }
            )
            refreshDailyObservationOrdering()
        }

        // Annotation handler callbacks
        annotationHandler.onAnnotationApplied = { summary -> addLog(summary, "annotatie") }
        annotationHandler.onGetFinalsList = {
            if (::viewModel.isInitialized) viewModel.finals.value else finalsAdapter.currentList
        }
        annotationHandler.onGetPendingRecords = { synchronized(pendingRecords) { pendingRecords.toList() } }
        annotationHandler.onUpdatePendingRecord = { idx, updated ->
            synchronized(pendingRecords) {
                if (idx in pendingRecords.indices) {
                    pendingRecords[idx] = updated
                    if (::viewModel.isInitialized) viewModel.setPendingRecords(pendingRecords.toList())
                    
                    // Recalculate tile counts from all pending records
                    val recordsSnapshot = pendingRecords.toList()
                    ensureTilesExistForRecords(recordsSnapshot)
                    tegelBeheer.recalculateCountsFromRecords(recordsSnapshot, currentPendingTileCounts())
                }
            }

            queueClientObservationUpdateIfNeeded(updated)
            updateClientFinalObservationRow(updated)
            syncDailyTotalsRecord(updated)
            syncDailyObservationRecord(updated)

            // Save Room shadow update on appScope + NonCancellable so closing never aborts it.
            val appContext = applicationContext
            VT5App.appScope.launch(Dispatchers.IO) {
                withContext(NonCancellable) {
                    try {
                        hybridRepository.saveWaarnemingToRoom(updated, force = true)
                        markSessionEditedInRoomSuspend(appContext)
                    } catch (ex: Exception) {
                        Log.w(TAG, "Room/Envelope persistence failed after record update: ${ex.message}", ex)
                    }
                }
            }
        }
        annotationHandler.onGetTelpostId = {
            try {
                val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val savedEnvelopeJson = prefs.getString("pref_saved_envelope_json", null)
                if (savedEnvelopeJson != null) {
                    val envelopeList = VT5App.json.decodeFromString<List<ServerTellingEnvelope>>(savedEnvelopeJson)
                    envelopeList.firstOrNull()?.telpostid
                } else {
                    null
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to get telpostid: ${e.message}")
                null
            }
        }

        // Initializer callbacks
        initializer.onTilesLoaded = { tiles ->
            val isRestoring = historicalReopenSession || restoredFromSavedEnvelope || intent?.getBooleanExtra(EXTRA_RESTORE_PENDING_TELLING, false) == true
            if (isRestoring) {
                Log.i(TAG, "Skipping preselection tile reset because an existing telling is being restored")
            } else {
                tegelBeheer.setTiles(tiles)
                refreshDailyObservationOrdering(immediate = true)

                // Check if we need to show HuidigeStandScherm (triggered by hourly alarm)
                if (pendingShowHuidigeStand) {
                    pendingShowHuidigeStand = false
                    showHuidigeStandScherm()
                }
            }
        }
        initializer.onMatchContextBuilt = { context ->
            speechHandler.updateCachedMatchContext(context)
        }
        initializer.onPermissionsGranted = {
            initializeSpeechRecognition()
            speechHandler.initializeVolumeKeyHandler()
        }
        initializer.onLogMessage = { msg, source -> addLog(msg, source) }
    }

    /**
     * Setup UI using the UiManager helper.
     */
    private fun setupUiWithManager() {
        // Setup RecyclerViews
        uiManager.setupPartialsRecyclerView()
        uiManager.setupFinalsRecyclerView()
        uiManager.setupSpeciesTilesRecyclerView()
        uiManager.setupBirdNetRecyclerView()

        // Store adapter references
        partialsAdapter = uiManager.getPartialsAdapter()
        finalsAdapter = uiManager.getFinalsAdapter()
        tilesAdapter = uiManager.getTilesAdapter()
        birdNetDetectionAdapter = uiManager.getBirdNetAdapter()
        birdNetDetectionAdapter.onDetectionAddedToCount = { detection ->
            addBirdNetDetectionToCount(detection)
        }

        // Zorg dat reeds herstelde tegels direct aan de adapter worden doorgegeven
        if (::tegelBeheer.isInitialized && tegelBeheer.getTiles().isNotEmpty()) {
            refreshTileRows(tegelBeheer.getTiles())
        }

        cachedDoubleTapIncrement = InstellingenScherm.getTileDoubleTapIncrement(this)
        tilesAdapter.updateDoubleTapEnabled(cachedDoubleTapIncrement > 0)

        binding.cardSpeechStatusPill.setOnClickListener {
            speechHandler.startListening()
        }

        // Setup callbacks for UI manager
        uiManager.onPartialTapCallback = { pos, row -> handlePartialTap(pos, row) }
        uiManager.onFinalTapCallback = { pos, row -> handleFinalTap(pos, row) }
        uiManager.onTileSingleTapCallback = { pos: Int -> handleTileTapIncrement(pos, 1) }
        uiManager.onTileDoubleTapCallback = { pos: Int ->
            if (cachedDoubleTapIncrement > 0) {
                handleTileTapIncrement(pos, cachedDoubleTapIncrement)
            }
        }
        uiManager.onTileLongPressCallback = { pos: Int ->
            val soortId = tilesAdapter.currentList.getOrNull(pos)?.soortId
            if (soortId != null) {
                lifecycleScope.launch {
                    tileTapAggregationManager.flushSpeciesAndAwait(soortId)
                    showNumberInputDialog(soortId)
                }
            }
        }
        uiManager.onAddSoortenCallback = { openSoortSelectieForAdd() }
        uiManager.onOpenAliasStudioCallback = { openAliasStudio() }
        uiManager.onAfrondenCallback = { handleAfrondenWithConfirmation() }
        uiManager.onSaveCloseCallback = { tiles -> handleSaveClose(tiles) }
        uiManager.onOpenSettingsCallback = { openInstellingenScherm() }
        uiManager.onToggleAlarmCallback = { toggleHourlyAlarm() }
        uiManager.onMasterClientConnectionCallback = { handleMasterClientPressed() }
        uiManager.onShowMasterQrCallback = { handleShowMasterQrPressed() }
        uiManager.onBirdNetCallback = { handleBirdNetPressed() }
        uiManager.onInfoTellingCallback = { showTellingInfoDialog() }

        // Setup buttons
        uiManager.setupButtons()
    }

    private fun startBirdNetPendingTickerIfNeeded() {
        if (!birdNetIntegrationEnabled) {
            stopBirdNetPendingTicker()
            uiManager.setBirdNetDetectionsVisible(false)
            return
        }
        if (!isBirdNetEnabled) {
            renderBirdNetDisabledState()
            return
        }

        birdNetPendingTickerView ?: return
        birdNetPendingTickerJob?.cancel()

        birdNetPendingTickerJob = lifecycleScope.launch {
            Log.i(TAG, "Start BirdNet process (Ticker job started)")
            
            // Stap 1: Auto-configuratie via NSD/mDNS als er nog niets is ingesteld
            var config = BirdNetConfig.load()
            cachedBirdNetConfig = config
            if (!config.isConfigured) {
                runOnUiThread { setBirdNetTickerStatus(getString(R.string.telling_birdnet_discover_progress)) }
                Log.d(TAG, "Geen configuratie gevonden, start achtergrond discovery...")
                val candidates = BirdNetDiscovery.discoverAll(this@TellingScherm, port = config.port)
                if (candidates.isNotEmpty()) {
                    // Pak de eerste NSD hit als die er is, anders de eerste mDNS
                    val best = candidates.find { it.source == "NSD" } ?: candidates.first()
                    config = best.toConfig()
                    BirdNetConfig.save(config)
                    cachedBirdNetConfig = config
                    Log.i(TAG, "Achtergrond discovery succesvol: ${config.host} (Bron: ${best.source})")
                    runOnUiThread { 
                        Toast.makeText(this@TellingScherm, "BirdNET-GO automatisch gevonden: ${config.host}", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Log.w(TAG, "Achtergrond discovery mislukt, geen apparaten gevonden.")
                    runOnUiThread { setBirdNetTickerStatus(getString(R.string.telling_birdnet_pending_not_configured)) }
                    return@launch
                }
            }

            // Stap 2: Start de gesplitste SSE-pijplijn over één HTTP-verbinding
            while (isActive && birdNetIntegrationEnabled && isBirdNetEnabled) {
                runOnUiThread {
                    setBirdNetTickerStatus(
                        getString(
                        R.string.telling_birdnet_pending_connecting,
                        config.displayLabel.ifBlank { config.host }
                        )
                    )
                    // Als er al detecties in het geheugen/adapter zitten, houd cardBirdNetDetections zichtbaar
                    if (birdNetIntegrationEnabled && isBirdNetEnabled && birdNetDetectionAdapter.itemCount > 0) {
                        uiManager.setBirdNetDetectionsVisible(true)
                    }
                }

                Log.i(TAG, "Verbinding maken met SSE stream op ${config.host}:${config.port}...")
                var receivedConnectedEvent = false

                try {
                    BirdNetSseClient.collectSplitStream(
                        config = config,
                        onStatus = { status ->
                            when (status) {
                                is BirdNetSseClient.SseStatusEvent.Connected -> {
                                    receivedConnectedEvent = true
                                    Log.i(TAG, "Verbonden met BirdNET-GO SSE!")
                                    withContext(Dispatchers.Main) {
                                        if (!birdNetIntegrationEnabled || !isBirdNetEnabled) return@withContext
                                        setBirdNetTickerStatus(getString(R.string.telling_birdnet_pending_waiting))
                                        uiManager.setBirdNetDetectionsVisible(true)
                                    }
                                }
                                is BirdNetSseClient.SseStatusEvent.Heartbeat -> {
                                    Log.v(TAG, "BirdNET Heartbeat ontvangen (pijpleiding is open)")
                                }
                                is BirdNetSseClient.SseStatusEvent.ConnectionError -> {
                                    Log.w(TAG, "BirdNET SSE Verbindingsfout: ${status.message}")
                                    throw Exception(status.message)
                                }
                            }
                        },
                        onPending = { detections ->
                            val text = formatBirdNetPendingTickerText(detections)
                            withContext(Dispatchers.Main) {
                                if (!birdNetIntegrationEnabled || !isBirdNetEnabled) return@withContext
                                scheduleBirdNetPendingTickerUpdate(text)
                            }
                        },
                        onDetection = { detection ->
                            val currentConfig = cachedBirdNetConfig ?: BirdNetConfig.load().also {
                                cachedBirdNetConfig = it
                            }
                            val pct = detection.displayConfidencePct
                            if (pct >= currentConfig.minConfidencePct) {
                                Log.d(TAG, "Live detectie ontvangen: ${detection.commonName} ($pct% >= ${currentConfig.minConfidencePct}%)")
                                withContext(Dispatchers.Main) {
                                    if (!birdNetIntegrationEnabled || !isBirdNetEnabled) return@withContext
                                    birdNetDetectionAdapter.addDetection(detection) {
                                        uiManager.scrollBirdNetToBottom()
                                    }
                                    uiManager.setBirdNetDetectionsVisible(true)
                                }
                            } else {
                                Log.d(TAG, "Detectie ${detection.commonName} genegeerd ($pct% < ${currentConfig.minConfidencePct}%)")
                            }
                        }
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (ex: Exception) {
                    if (!isActive || !birdNetIntegrationEnabled || !isBirdNetEnabled) {
                        Log.d(TAG, "Ticker job gecanceld.")
                        break
                    }
                    Log.w(TAG, "BirdNET stream onderbroken: ${ex.message}. Herverbinden over enkele seconden...")
                }

                if (!isActive || !birdNetIntegrationEnabled || !isBirdNetEnabled) break

                runOnUiThread {
                    if (!birdNetIntegrationEnabled || !isBirdNetEnabled) return@runOnUiThread
                    setBirdNetTickerStatus(getString(R.string.telling_birdnet_pending_reconnecting))
                    if (birdNetDetectionAdapter.itemCount > 0) {
                        uiManager.setBirdNetDetectionsVisible(true)
                    }
                }
                
                // Reconnect delay
                delay((if (receivedConnectedEvent) 2_000L else 5_000L).milliseconds)
            }
        }
    }

    private fun claimSpeechUtteranceOnce(utteranceId: String?): Boolean {
        if (utteranceId.isNullOrBlank()) return true
        synchronized(committedSpeechUtteranceIds) {
            if (committedSpeechUtteranceIds.contains(utteranceId)) {
                Log.d(TAG, "Skipping duplicate speech final for utteranceId=$utteranceId")
                return false
            }
            committedSpeechUtteranceIds.add(utteranceId)
            pruneCommittedSpeechUtterancesLocked()
            return true
        }
    }

    private fun isSpeechUtteranceCommitted(utteranceId: String?): Boolean {
        if (utteranceId.isNullOrBlank()) return false
        synchronized(committedSpeechUtteranceIds) {
            return committedSpeechUtteranceIds.contains(utteranceId)
        }
    }

    private fun pruneCommittedSpeechUtterancesLocked() {
        while (committedSpeechUtteranceIds.size > MAX_TRACKED_UTTERANCE_MATCHES) {
            val oldestKey = committedSpeechUtteranceIds.iterator().next()
            committedSpeechUtteranceIds.remove(oldestKey)
        }
    }

    private fun stopBirdNetPendingTicker() {
        birdNetPendingTickerJob?.cancel()
        birdNetPendingTickerJob = null
        cancelBirdNetPendingTickerHold()
    }

    private fun clearBirdNetSession() {
        stopBirdNetPendingTicker()
        uiManager.setBirdNetDetectionsVisible(false)
        birdNetDetectionAdapter.clear()
    }

    private fun handleBirdNetPressed() {
        val config = BirdNetConfig.load()
        val statusMessage = if (config.isConfigured) {
            "Huidige host: ${config.host}:${config.port}"
        } else {
            "Nog geen BirdNET-GO host ingesteld."
        }

        val options = mutableListOf("Auto-discover (NSD/mDNS)", "Handmatig IP/Host invoeren")
        if (config.isConfigured) {
            options.add("Configuratie wissen")
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("BirdNET-GO Verbinding")
            .setMessage(statusMessage)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> discoverBirdNetHost()
                    1 -> showManualBirdNetConfigDialog()
                    2 -> {
                        BirdNetConfig.clear()
                        cachedBirdNetConfig = BirdNetConfig()
                        clearBirdNetSession()
                        Toast.makeText(this, "BirdNET-GO configuratie gewist", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Annuleren", null)
            .create()
        DialogStyler.apply(dialog)
        dialog.show()
    }

    private fun showManualBirdNetConfigDialog() {
        val current = BirdNetConfig.load()
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }

        val etHost = EditText(this).apply {
            hint = "Host (bijv. 192.168.1.50 of birdnet.local)"
            setText(current.host)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val etPort = EditText(this).apply {
            hint = "Poort (standaard 8080)"
            setText(current.port.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }

        layout.addView(etHost)
        layout.addView(etPort)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Handmatige Instellingen")
            .setView(layout)
            .setPositiveButton("Opslaan & Verbinden") { _, _ ->
                val host = etHost.text.toString().trim()
                val port = etPort.text.toString().toIntOrNull() ?: 8080
                if (host.isNotBlank()) {
                    val newConfig = BirdNetConfig(host = host, port = port)
                    BirdNetConfig.save(newConfig)
                    cachedBirdNetConfig = newConfig
                    Log.i(TAG, "Handmatige configuratie opgeslagen: $host:$port")
                    if (isBirdNetEnabled) {
                        startBirdNetPendingTickerIfNeeded()
                    } else {
                        renderBirdNetDisabledState()
                    }
                }
            }
            .setNegativeButton("Terug", null)
            .create()
        DialogStyler.apply(dialog)
        dialog.show()
    }

    private fun discoverBirdNetHost() {
        if (!isBirdNetEnabled) {
            Toast.makeText(this, getString(R.string.telling_birdnet_enable_first), Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch {
            val progressDialog = ProgressDialogHelper.show(
                this@TellingScherm,
                "Zoeken naar BirdNET-GO apparaten..."
            )

            try {
                Log.i(TAG, "Start handmatige discovery via UI...")
                val currentConfig = BirdNetConfig.load()
                val candidates = BirdNetDiscovery.discoverAll(this@TellingScherm, port = currentConfig.port)
                progressDialog.dismiss()

                if (candidates.isEmpty()) {
                    Toast.makeText(this@TellingScherm, "Geen apparaten gevonden op het netwerk", Toast.LENGTH_LONG).show()
                    return@launch
                }

                val labels = candidates.map { it.displayLabel }.toTypedArray()
                val dialog = AlertDialog.Builder(this@TellingScherm)
                    .setTitle("Gevonden Apparaten")
                    .setItems(labels) { _, which ->
                        val selected = candidates[which]
                        val newConfig = selected.toConfig()
                        BirdNetConfig.save(newConfig)
                        cachedBirdNetConfig = newConfig
                        Log.i(TAG, "Nieuwe configuratie geselecteerd via discovery: ${selected.host}")
                        startBirdNetPendingTickerIfNeeded()
                    }
                    .setNegativeButton("Annuleren", null)
                    .create()
                DialogStyler.apply(dialog)
                dialog.show()

            } catch (ex: Exception) {
                progressDialog.dismiss()
                Log.w(TAG, "Handmatige discovery mislukt: ${ex.message}", ex)
                Toast.makeText(this@TellingScherm, "Fout tijdens zoeken: ${ex.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun formatBirdNetPendingTickerText(detections: List<BirdNetPendingDetection>): String {
        if (detections.isEmpty()) {
            return getString(R.string.telling_birdnet_pending_waiting)
        }

        return detections
            .sortedWith(
                compareByDescending<BirdNetPendingDetection> { it.maxConfidence }
                    .thenByDescending { it.confidence }
                    .thenByDescending { it.hitCount }
            )
            .take(10)
            .joinToString(separator = "   •   ") { detection ->
                val dutchName = detection.resolvedDutchName.ifBlank { detection.displayName }
                getString(
                    R.string.telling_birdnet_pending_item,
                    dutchName,
                    detection.displayConfidencePct,
                    detection.hitCount.coerceAtLeast(1)
                )
            }
    }

    private fun addBirdNetDetectionToCount(detection: com.yvesds.vt5.features.birdnet.BirdNetDetection) {
        val resolved = com.yvesds.vt5.features.birdnet.BirdNetSpeciesResolver.resolveSpecies(
            context = this,
            scientificName = detection.scientificName,
            commonName = detection.commonName
        )

        lifecycleScope.launch {
            // 1. Voeg de tegel toe aan het scherm indien nog niet aanwezig
            val addedNewTile = tegelBeheer.voegSoortToeIndienNodig(resolved.soortId, resolved.dutchName, 1)
            if (addedNewTile) {
                updateSelectedSpeciesMap()
            } else {
                // Tegel bestond al: verhoog het aantal met +1
                tegelBeheer.verhoogSoortAantal(resolved.soortId, 1)
            }

            // 2. Leg vast in de actieve tellingssessie (finals / records)
            speciesManager.collectFinalAsRecord(resolved.soortId, 1)

            // 3. Registreer als recent gebruikte soort voor favorieten
            RecentSpeciesStore.recordUse(this@TellingScherm, resolved.soortId)

            // 4. Feedback aan de gebruiker
            Toast.makeText(this@TellingScherm, "✓ +1 ${resolved.dutchName} opgenomen in telling", Toast.LENGTH_SHORT).show()
            Log.i(TAG, "BirdNET detectie toegevoegd aan telling: ${resolved.dutchName} (SoortID: ${resolved.soortId})")
        }
    }

    private fun openInstellingenScherm() {
        lifecycleScope.launch {
            tileTapAggregationManager.flushAllAndAwait()
            startActivity(Intent(this@TellingScherm, InstellingenScherm::class.java))
        }
    }

    private fun openAliasStudio() {
        lifecycleScope.launch {
            tileTapAggregationManager.flushAllAndAwait()
            if (::speechHandler.isInitialized) {
                speechHandler.flushMatchLogs()
            }
            suppressRestorePromptOnce = true
            aliasStudioLauncher.launch(
                Intent(this@TellingScherm, com.yvesds.vt5.features.alias.ui.AliasBeheerScherm::class.java)
            )
        }
    }

    private fun toggleHourlyAlarm() {
        val currentlyEnabled = HourlyAlarmManager.isEnabled(this)
        HourlyAlarmManager.setEnabled(this, !currentlyEnabled)
        updateAlarmToggleUi()
    }

    private fun updateAlarmToggleUi() {
        if (!::binding.isInitialized) return
        val enabled = HourlyAlarmManager.isEnabled(this)
        val color = if (enabled) Color.parseColor("#00C853") else Color.parseColor("#D50000")
        binding.btnToggleAlarm.setColorFilter(color)
        binding.btnToggleAlarm.contentDescription = getString(
            if (enabled) R.string.hoofd_alarm_enabled else R.string.hoofd_alarm_disabled
        )
    }

    private fun renderSpeechStatusUi(
        state: SpeechRecognitionManager.ListeningState,
        errorMessage: String? = null,
        triggerHaptic: Boolean = false
    ) {
        if (!::binding.isInitialized) return
        speechStatusResetJob?.cancel()
        speechStatusResetJob = null

        if (errorMessage != null) {
            val errorColor = ContextCompat.getColor(this, R.color.vt5_red)
            binding.tvSpeechStatusPill.text = errorMessage.ifBlank { getString(R.string.telling_speech_status_error) }
            binding.tvSpeechStatusPill.setTextColor(errorColor)
            binding.cardSpeechStatusPill.strokeColor = errorColor
            binding.cardSpeechPartials.strokeColor = errorColor
            if (triggerHaptic) {
                binding.cardSpeechStatusPill.performHapticFeedback(HapticFeedbackConstants.REJECT)
            }
            speechStatusResetJob = lifecycleScope.launch {
                delay(2_500.milliseconds)
                if (!isDestroyed && ::binding.isInitialized) {
                    renderSpeechStatusUi(SpeechRecognitionManager.ListeningState.IDLE)
                }
            }
            return
        }

        val (labelRes, strokeRes, textRes) = when (state) {
            SpeechRecognitionManager.ListeningState.IDLE -> Triple(
                R.string.telling_speech_status_ready,
                R.color.vt5_glass_cyan_stroke,
                R.color.vt5_glass_title_text
            )
            SpeechRecognitionManager.ListeningState.READY -> Triple(
                R.string.telling_speech_status_listening,
                R.color.vt5_glass_cyan_bright,
                R.color.vt5_glass_cyan_bright
            )
            SpeechRecognitionManager.ListeningState.SPEAKING -> Triple(
                R.string.telling_speech_status_speaking,
                R.color.vt5_green,
                R.color.vt5_green
            )
            SpeechRecognitionManager.ListeningState.PROCESSING -> Triple(
                R.string.telling_speech_status_processing,
                R.color.vt5_orange,
                R.color.vt5_orange
            )
        }
        val strokeColor = ContextCompat.getColor(this, strokeRes)
        val textColor = ContextCompat.getColor(this, textRes)
        binding.tvSpeechStatusPill.text = getString(labelRes)
        binding.tvSpeechStatusPill.setTextColor(textColor)
        binding.cardSpeechStatusPill.strokeColor = strokeColor
        binding.cardSpeechPartials.strokeColor = strokeColor

        if (triggerHaptic && state == SpeechRecognitionManager.ListeningState.READY) {
            binding.cardSpeechStatusPill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun startHotPathCachesAndObservers() {
        // Eenmalige IO warm-up voor dagtotalen, rangorde-counts, krenten-IDs, uploadmarkers, telposttitel en richtingslabels
        lifecycleScope.launch(Dispatchers.IO) {
            val activeTellingId = prefs.getString("pref_telling_id", null).orEmpty()
            val telpostId = resolveCurrentTelpostId(activeTellingId)
            if (!telpostId.isNullOrBlank() && TellingSessionManager.preselectState.value.telpostId.isNullOrBlank()) {
                TellingSessionManager.setTelpost(telpostId)
            }
            DailyDirectionTotalsStore.warmUp(this@TellingScherm, telpostId)
            DailySpeciesObservationRankStore.warmUp(this@TellingScherm)
            RecentSpeciesStore.warmUp(this@TellingScherm)
            UploadedObservationStateStore.warmUp(this@TellingScherm, activeTellingId)
            speciesManager.warmUpKrentenCache()
            BirdNetSpeciesResolver.ensureInitialized(this@TellingScherm)
            val resolvedTelpostName = resolveTelpostNameById(telpostId)
            cachedDirectionLabels = runCatching {
                TelpostDirectionLabelProvider.getForCurrentSession(this@TellingScherm)
            }.getOrNull()

            withContext(Dispatchers.Main) {
                if (::binding.isInitialized) {
                    binding.tvHeaderTitle.text = resolvedTelpostName ?: getString(R.string.telling_header_default_title)
                }
                renderDailyTotals(DailyDirectionTotalsStore.todayTotalsFlow.value)
                refreshDailyObservationOrdering(immediate = true)
                refreshFinalObservationUploadMarkers()
            }
        }

        // Reactief de telposttitel en richtingslabels bijwerken zodra de sessie-telpost wijzigt (bv. hervatten / heropenen)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TellingSessionManager.preselectState
                    .map { it.telpostId }
                    .distinctUntilChanged()
                    .collect { sessionTelpostId ->
                        refreshHeaderTelpostTitle(sessionTelpostId)
                    }
            }
        }

        // Reactieve O(1) UI-updates voor dagtotalen zonder extra IO-coroutines per waarneming
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DailyDirectionTotalsStore.todayTotalsFlow.collect { totals ->
                    renderDailyTotals(totals)
                }
            }
        }
    }

    private suspend fun resolveCurrentTelpostId(activeTellingId: String): String? {
        TellingSessionManager.preselectState.value.telpostId
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        if (::viewModel.isInitialized) {
            runCatching { viewModel.activeEnvelope.value?.telpostid }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }

        runCatching {
            val savedEnvelopeJson = prefs.getString("pref_saved_envelope_json", null)
            if (!savedEnvelopeJson.isNullOrBlank()) {
                VT5App.json.decodeFromString(
                    ListSerializer(ServerTellingEnvelope.serializer()),
                    savedEnvelopeJson
                ).firstOrNull()?.telpostid
            } else {
                null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }

        if (activeTellingId.isNotBlank()) {
            runCatching {
                VoiceTallyDatabase.getDatabase(applicationContext)
                    .tellingDao()
                    .getHeader(activeTellingId)
                    ?.telpostid
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }

        return runCatching {
            AppDataStore.getEffectiveTelpostForToday(applicationContext)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private suspend fun resolveTelpostNameById(telpostId: String?): String? {
        val siteId = telpostId?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            ServerDataCache.getOrLoad(this@TellingScherm).sitesById[siteId]?.telpostnaam
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun refreshHeaderTelpostTitle(explicitTelpostId: String?) {
        lifecycleScope.launch(Dispatchers.IO) {
            val activeTellingId = prefs.getString("pref_telling_id", null).orEmpty()
            val telpostId = explicitTelpostId?.takeIf { it.isNotBlank() }
                ?: resolveCurrentTelpostId(activeTellingId)
            val resolvedName = resolveTelpostNameById(telpostId)
            val refreshedLabels = if (!telpostId.isNullOrBlank()) {
                runCatching {
                    TelpostDirectionLabelProvider.getForCurrentSession(this@TellingScherm)
                }.getOrNull()
            } else {
                null
            }
            if (refreshedLabels != null) {
                cachedDirectionLabels = refreshedLabels
            }
            withContext(Dispatchers.Main) {
                if (::binding.isInitialized && !isDestroyed) {
                    binding.tvHeaderTitle.text = resolvedName ?: getString(R.string.telling_header_default_title)
                    if (refreshedLabels != null) {
                        renderDailyTotals(DailyDirectionTotalsStore.todayTotalsFlow.value)
                    }
                }
            }
        }
    }

    private fun showTellingInfoDialog() {
        val rawBody = buildString {
            append(getString(R.string.telling_info_body_base))
            if (birdNetIntegrationEnabled) {
                append("\n\n")
                append(getString(R.string.telling_info_body_birdnet))
            }
        }
        val iconTokens = buildMap {
            put("[ICON_MIC]", R.drawable.ic_telling_mic_red)
            put("[ICON_ALARM]", android.R.drawable.ic_lock_idle_alarm)
            put("[ICON_MC]", R.drawable.ic_mc_wifi)
            put("[ICON_QR]", R.drawable.ic_qr_code)
            put("[ICON_SETTINGS]", R.drawable.ic_gear)
            put("[ICON_SUM]", R.drawable.ic_action_sum)
            put("[ICON_ADD]", R.drawable.ic_action_add)
            put("[ICON_ALIAS]", R.drawable.ic_alias_studio_header)
            put("[ICON_UPLOAD]", R.drawable.ic_action_upload)
            put("[ICON_COMPASS]", R.drawable.ic_compass)
            if (birdNetIntegrationEnabled) {
                put("[ICON_BIRDNET]", R.drawable.ic_birdnet_go)
            }
        }
        val sectionHeadings = buildList {
            add("De knoppen in het tellingscherm:")
            add("Spraakinvoer & [+ Volume]-knop")
            add("Uurlijks belsignaal")
            add("Samen tellen (Master-Client)")
            add("QR-code")
            add("Instellingen")
            add("Huidige stand van zaken")
            add("Soort toevoegen")
            add("Alias Studio")
            add("Afronden & uploaden")
            add("Tellen met je stem (trekkend, tegenrichting & lokaal):")
            add("Wat gebeurt er als je ergens op tikt?")
            add("Soort-tegel aantikken:")
            add("Partials-tekstregel aantikken (bovenste logvak):")
            add("Finals-tekstregel aantikken (onderste logvak):")
            add("Slimme functies onder de motorkap:")
            add("Ingebouwd live kompas:")
            if (birdNetIntegrationEnabled) {
                add("BirdNET-GO (live geluidsdetectie):")
            }
        }
        val styledBody = FloatingInfoDialog.buildBodyWithInlineIcons(
            context = this,
            rawText = rawBody,
            iconTokens = iconTokens,
            sectionHeadings = sectionHeadings
        )
        FloatingInfoDialog.show(
            context = this,
            title = getString(R.string.telling_info_title),
            bodyText = styledBody,
            iconResId = R.drawable.ic_info_circle_exclamation,
            headerDrawableResId = R.drawable.kraanvogels_bckgrnd,
            closeButtonText = getString(R.string.sluiten)
        )
    }

    private fun renderDailyTotals(totals: DailyDirectionTotalsStore.Totals) {
        if (!::binding.isInitialized) return
        val labels = cachedDirectionLabels
            ?: TelpostDirectionLabelProvider.Labels(null, null, "Aantal :", "Aantal terug :")
        binding.tvDailyMainTotal.text = getString(
            R.string.telling_daily_total_item,
            labels.mainShort ?: getString(R.string.telling_daily_total_main_fallback),
            totals.mainTotal
        )
        binding.tvDailyReturnTotal.text = getString(
            R.string.telling_daily_total_item,
            labels.returnShort ?: getString(R.string.telling_daily_total_return_fallback),
            totals.returnTotal
        )
    }

    private fun refreshDailyTotalsUi() {
        if (!::binding.isInitialized) return
        DailyDirectionTotalsStore.refreshTotalsFlow()
        renderDailyTotals(DailyDirectionTotalsStore.getTodayTotalsForCurrentSession(this))
        if (cachedDirectionLabels == null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val loaded = runCatching {
                    TelpostDirectionLabelProvider.getForCurrentSession(this@TellingScherm)
                }.getOrNull()
                if (loaded != null) {
                    cachedDirectionLabels = loaded
                    withContext(Dispatchers.Main) {
                        renderDailyTotals(DailyDirectionTotalsStore.todayTotalsFlow.value)
                    }
                }
            }
        }
    }

    private fun checkDirectionAliases() {
        lifecycleScope.launch(Dispatchers.IO) {
            // Wait for startup rebuild to complete to ensure we have the latest index
            com.yvesds.vt5.VT5App.awaitStartupAliasRefresh()

            val repo = com.yvesds.vt5.features.alias.AliasRepository.getInstance(this@TellingScherm)
            if (!repo.isDataLoaded) {
                repo.loadAliasData()
            }
            val aliases = repo.getAliasesForSpecies(com.yvesds.vt5.features.alias.SPECIES_ID_DIR_RETURN)
            // Show tip if no user-trained aliases are present for direction
            val hasUserTrained = aliases.any { it.source == "user_field_training" }
            if (!hasUserTrained) {
                withContext(Dispatchers.Main) {
                    addLog("Tip: Train richtings-woorden door een richting in te spreken na het aantal (bijv. 'Buizerd 5 NOORD') en tik op de tekst om 'NOORD' als richting aan te leren (koppel aan 'Richting: Terug').", "systeem")
                }
            }
        }
    }

    private fun syncDailyTotalsRecord(item: ServerTellingDataItem) {
        DailyDirectionTotalsStore.upsertRecord(
            context = this,
            telpostId = TellingSessionManager.preselectState.value.telpostId,
            record = item
        )
    }

    private fun syncDailyObservationRecord(item: ServerTellingDataItem, refreshOrder: Boolean = true) {
        DailySpeciesObservationRankStore.upsertRecord(this, item)
        if (refreshOrder) {
            refreshDailyObservationOrdering()
        }
    }

    private fun refreshDailyObservationOrdering(immediate: Boolean = false) {
        if (!::tegelBeheer.isInitialized) return
        if (immediate) {
            tileSortDebounceJob?.cancel()
            tileSortDebounceJob = null
            hasPendingTileSort = false
            tegelBeheer.setDailyObservationCounts(DailySpeciesObservationRankStore.getTodayCounts(this))
            return
        }
        hasPendingTileSort = true
        tileSortDebounceJob?.cancel()
        tileSortDebounceJob = lifecycleScope.launch {
            delay(tileSortDebounceMs.milliseconds)
            hasPendingTileSort = false
            tegelBeheer.setDailyObservationCounts(DailySpeciesObservationRankStore.getTodayCounts(this@TellingScherm))
        }
    }

    private fun applyTileSortingPreference() {
        if (!::tegelBeheer.isInitialized) return
        tegelBeheer.setDynamicObservationSortingEnabled(
            InstellingenScherm.isDynamicTileSortingEnabled(this)
        )
    }

    /* ---------- UI Callback Handlers ---------- */

    /**
     * Handle tap on partial log entry - show alias dialog.
     */
    private fun handlePartialTap(@Suppress("UNUSED_PARAMETER") _pos: Int, row: SpeechLogRow) {
        when (row.bron) {
            "partial", "raw" -> {
                val (nameOnly, cnt) = parseNameAndCountFromDisplay(row.tekst)
                
                // Provide the full phrase and individual tokens as alias candidates
                val rawText = row.tekst.replace("(?i)^asr:\\s*".toRegex(), "").trim()
                val tokens = rawText.split("\\s+".toRegex())
                val aliasCandidates = mutableListOf<String>()
                if (nameOnly.isNotBlank()) aliasCandidates.add(nameOnly)
                tokens.forEach { t ->
                    val norm = com.yvesds.vt5.utils.TextUtils.normalizeLowerNoDiacritics(t)
                    if (norm.isNotBlank() && !com.yvesds.vt5.features.speech.NumberPatterns.isNumberWord(norm) && t.toIntOrNull() == null) {
                        if (!aliasCandidates.contains(t)) aliasCandidates.add(t)
                    }
                }

                ensureAvailableSpeciesFlat { flat ->
                    dialogHelper.showAddAliasDialog(aliasCandidates, cnt, flat,
                        onAliasAdded = { speciesId, canonical, count ->
                            addLog("Alias toegevoegd: '$canonical'", "alias")
                            Toast.makeText(this@TellingScherm, getString(R.string.telling_alias_saved_index_updated), Toast.LENGTH_SHORT).show()

                            // AliasManager.addSingleUserAlias heeft JSON, CBOR, BIN en interne cache al synchroon bijgewerkt
                            speciesManager.refreshAliasesRuntimeAsync(speechHandler) { context ->
                                speechHandler.updateCachedMatchContext(context)
                            }
                            
                            if (count > 0 && !com.yvesds.vt5.features.alias.isReservedDirectionSpecies(speciesId)) {
                                lifecycleScope.launch {
                                    // Add species to tiles (creates tile if not present, or increases count)
                                    speciesManager.addSpeciesToTilesIfNeeded(speciesId, canonical, count)
                                    // Collect record; onRecordCollected will render the single finals row.
                                    speciesManager.collectFinalAsRecord(speciesId, count)
                                }
                            }
                        },
                        fragmentManager = supportFragmentManager
                    )
                }
            }
        }
    }

    /**
     * Handle tap on final log entry - open annotation screen.
     */
    private fun handleFinalTap(pos: Int, row: SpeechLogRow) {
        if (row.bron == "final" && !row.isPending) {
            annotationHandler.launchAnnotatieScherm(
                text = row.tekst,
                timestamp = row.ts,
                rowPosition = pos,
                recordLocalId = row.recordLocalId,
                recordGroupId = row.rowKey
            )
        }
    }

    /**
     * Handle Afronden button with confirmation dialog.
     * Shows a popup to allow editing begintijd, eindtijd, and opmerkingen.
     */
    private fun handleAfrondenWithConfirmation() {
        if (isClientFlowLocked()) {
            handleClientStopRequest()
            return
        }

        // Get current envelope data to show as defaults in dialog
        val envelopeData = getCurrentEnvelopeData()
        
        val dialog = AfrondConfirmDialog.newInstance(
            begintijdEpoch = envelopeData.begintijd,
            eindtijdEpoch = envelopeData.eindtijd,
            opmerkingen = envelopeData.opmerkingen
        )
        
        dialog.listener = object : AfrondConfirmDialog.AfrondConfirmListener {
            override fun onAfrondConfirmed(begintijdEpoch: String, eindtijdEpoch: String, opmerkingen: String) {
                lifecycleScope.launch {
                    val progressDialog = ProgressDialogHelper.show(this@TellingScherm, "Bezig met afronden upload...")
                    try { 
                        handleAfronden(
                            MetadataUpdates(
                                begintijd = begintijdEpoch,
                                eindtijd = eindtijdEpoch,
                                opmerkingen = opmerkingen
                            )
                        )
                    } finally { 
                        progressDialog.dismiss() 
                    }
                }
            }
            
            override fun onAfrondCancelled() {
                // User cancelled - do nothing
            }
        }
        
        dialog.show(supportFragmentManager, "afrondConfirm")
    }
    
    /**
     * Data class to hold current envelope metadata for the confirm dialog.
     */
    private data class EnvelopeData(
        val begintijd: String,
        val eindtijd: String,
        val opmerkingen: String
    )
    
    /**
     * Get current envelope data from saved preferences.
     */
    private fun getCurrentEnvelopeData(): EnvelopeData {
        return try {
            val savedEnvelopeJson = prefs.getString("pref_saved_envelope_json", null)
            if (savedEnvelopeJson.isNullOrBlank()) {
                // Return defaults with current time
                val nowEpoch = (System.currentTimeMillis() / 1000L).toString()
                return EnvelopeData(nowEpoch, nowEpoch, "")
            }
            
            val envelopeList = VT5App.json.decodeFromString(
                ListSerializer(ServerTellingEnvelope.serializer()),
                savedEnvelopeJson
            )
            
            if (envelopeList.isEmpty()) {
                val nowEpoch = (System.currentTimeMillis() / 1000L).toString()
                return EnvelopeData(nowEpoch, nowEpoch, "")
            }
            
            val envelope = envelopeList[0]
            EnvelopeData(
                begintijd = envelope.begintijd,
                eindtijd = envelope.eindtijd.ifBlank { (System.currentTimeMillis() / 1000L).toString() },
                opmerkingen = envelope.opmerkingen
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get envelope data: ${e.message}")
            val nowEpoch = (System.currentTimeMillis() / 1000L).toString()
            EnvelopeData(nowEpoch, nowEpoch, "")
        }
    }

    /**
     * Handle Save/Close button - show current status screen (incl. local counts from pendingRecords).
     */
    private fun handleSaveClose(tiles: List<SoortRow>) {
        val localBySpecies = LinkedHashMap<String, Int>()
        synchronized(pendingRecords) {
            for (record in pendingRecords) {
                val localCount = record.lokaal.toIntOrNull() ?: 0
                if (localCount > 0 && record.soortid.isNotBlank()) {
                    localBySpecies[record.soortid] = (localBySpecies[record.soortid] ?: 0) + localCount
                }
            }
        }

        val ids = ArrayList<String>(tiles.size)
        val names = ArrayList<String>(tiles.size)
        val countsMain = ArrayList<String>(tiles.size)
        val countsReturn = ArrayList<String>(tiles.size)
        val countsLocal = ArrayList<String>(tiles.size)
        val seenIds = HashSet<String>(tiles.size)
        for (row in tiles) {
            ids.add(row.soortId)
            names.add(row.naam)
            countsMain.add(row.countMain.toString())
            countsReturn.add(row.countReturn.toString())
            countsLocal.add((localBySpecies[row.soortId] ?: 0).toString())
            seenIds.add(row.soortId)
        }

        // Edge-case: lokale records waarvan geen tegel aanwezig is toch meenemen in het overzicht
        for ((soortId, localCount) in localBySpecies) {
            if (soortId !in seenIds && localCount > 0) {
                ids.add(soortId)
                names.add(resolveSpeciesName(soortId))
                countsMain.add("0")
                countsReturn.add("0")
                countsLocal.add(localCount.toString())
            }
        }

        // Get the telling begintijd (epoch seconds) for correct season determination
        val begintijdEpoch = getTellingBegintijdEpoch()

        val intent = Intent(this, HuidigeStandScherm::class.java).apply {
            putStringArrayListExtra(HuidigeStandScherm.EXTRA_SOORT_IDS, ids)
            putStringArrayListExtra(HuidigeStandScherm.EXTRA_SOORT_NAMEN, names)
            putStringArrayListExtra(HuidigeStandScherm.EXTRA_SOORT_AANTALLEN_MAIN, countsMain)
            putStringArrayListExtra(HuidigeStandScherm.EXTRA_SOORT_AANTALLEN_RETURN, countsReturn)
            putStringArrayListExtra(HuidigeStandScherm.EXTRA_SOORT_AANTALLEN_LOCAL, countsLocal)
            if (begintijdEpoch > 0) {
                putExtra(HuidigeStandScherm.EXTRA_TELLING_BEGINTIJD_EPOCH, begintijdEpoch)
            }
        }
        startActivity(intent)
    }
    
    /**
     * Get the telling begintijd (start time) as epoch seconds from the saved envelope.
     * This is needed to correctly determine the season for column mapping in HuidigeStandScherm.
     * 
     * @return The begintijd as epoch seconds, or -1L if not available
     */
    private fun getTellingBegintijdEpoch(): Long {
        return try {
            val savedEnvelopeJson = prefs.getString("pref_saved_envelope_json", null)
            if (savedEnvelopeJson.isNullOrBlank()) return -1L
            
            val envelopeList = VT5App.json.decodeFromString(
                ListSerializer(ServerTellingEnvelope.serializer()),
                savedEnvelopeJson
            )
            
            if (envelopeList.isEmpty()) return -1L

            // The begintijd field is a string containing epoch seconds
            envelopeList[0].begintijd.toLongOrNull() ?: -1L
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get telling begintijd: ${e.message}")
            -1L
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Check if this is triggered by the hourly alarm
        if (intent.getBooleanExtra(EXTRA_SHOW_HUIDIGE_STAND, false)) {
            showHuidigeStandScherm()
        }
        if (intent.hasExtra(EXTRA_CLIENT_QR_PAYLOAD)) {
            clientModeLocked = true
            handleClientStartIntent()
        }
        updateAlarmToggleUi()
    }
    
    /**
     * Show the HuidigeStandScherm with the current tile data.
     * Called by hourly alarm (via onCreate or onNewIntent).
     */
    private fun showHuidigeStandScherm() {
        if (::tegelBeheer.isInitialized) {
            val tiles = tegelBeheer.getTiles()
            val rows = tiles.map { tile ->
                SoortRow(
                    soortId = tile.soortId,
                    naam = tile.naam,
                    countMain = tile.countMain,
                    countReturn = tile.countReturn
                )
            }
            handleSaveClose(rows)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (::initializer.isInitialized) {
            initializer.onPermissionResult(requestCode, grantResults)
        }
    }
    
    override fun onResume() {
        super.onResume()
        if (::speechHandler.isInitialized) {
            speechHandler.onHostResume()
        }
        // Start alarm monitoring when the screen is visible
        if (::alarmHandler.isInitialized) {
            alarmHandler.startMonitoring()
        }

        updateAlarmToggleUi()
        ensurePendingTellingPromptOnRestore()

        // Refresh log text size/color from settings (batch-update triggers at most 1 redraw per adapter)
        val partialsSize = InstellingenScherm.getPartialsTextSizeSp(this)
        val finalsSize = InstellingenScherm.getFinalsTextSizeSp(this)
        val partialsColor = InstellingenScherm.getPartialsTextColor(this)
        val unmatchedPartialsColor = InstellingenScherm.getUnmatchedPartialsTextColor(this)
        val finalsColor = InstellingenScherm.getFinalsTextColor(this)
        partialsAdapter.applyStyleSettings(
            partialsTextSizeSp = partialsSize,
            finalsTextSizeSp = finalsSize,
            partialsTextColor = partialsColor,
            unmatchedPartialsTextColor = unmatchedPartialsColor,
            finalsTextColor = finalsColor
        )
        finalsAdapter.applyStyleSettings(
            partialsTextSizeSp = partialsSize,
            finalsTextSizeSp = finalsSize,
            partialsTextColor = partialsColor,
            unmatchedPartialsTextColor = unmatchedPartialsColor,
            finalsTextColor = finalsColor
        )

        val tilesSize = InstellingenScherm.getLettergroottTegelsSp(this)
        cachedDoubleTapIncrement = InstellingenScherm.getTileDoubleTapIncrement(this)
        tilesAdapter.updateDoubleTapEnabled(cachedDoubleTapIncrement > 0)
        refreshTileTapAggregationWindowFromSettings()
        if (::speciesManager.isInitialized) {
            speciesManager.refreshMaxRecentsFromSettings()
        }
        tilesAdapter.updateTextSize(tilesSize)

        uiManager.updatePartials(uiManager.getCurrentPartials())
        uiManager.updateFinals(uiManager.getCurrentFinals())
        updateMasterClientConnectionUi()
        maybeContinuePendingClientConnection()
        refreshFinalObservationUploadMarkers()
        refreshDailyTotalsUi()
        applyTileSortingPreference()
        refreshDailyObservationOrdering(immediate = true)
        lifecycleScope.launch(Dispatchers.IO) {
            speciesManager.warmUpKrentenCache(forceRefresh = true)
        }

        // Herstel BirdNET detectiekaart & sessie-data enkel wanneer de integratie actief is
        if (birdNetIntegrationEnabled) {
            val latestConfig = BirdNetConfig.load()
            val configChanged = cachedBirdNetConfig != latestConfig
            cachedBirdNetConfig = latestConfig
            if (::birdNetDetectionAdapter.isInitialized) {
                birdNetDetectionAdapter.restoreFromSession {
                    if (birdNetIntegrationEnabled && isBirdNetEnabled && birdNetDetectionAdapter.itemCount > 0) {
                        uiManager.setBirdNetDetectionsVisible(true)
                        uiManager.scrollBirdNetToBottom()
                    }
                }
            }
            if (isBirdNetEnabled) {
                if (configChanged || birdNetPendingTickerJob?.isActive != true) {
                    startBirdNetPendingTickerIfNeeded()
                }
            } else {
                renderBirdNetDisabledState()
            }
        } else {
            stopBirdNetPendingTicker()
            uiManager.setBirdNetDetectionsVisible(false)
        }
    }

    private fun observeBirdNetIntegrationPreference() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppDataStore.isBirdNetIntegrationEnabledFlow(applicationContext)
                    .distinctUntilChanged()
                    .collect { enabled ->
                        applyBirdNetIntegrationState(enabled)
                    }
            }
        }
    }

    private fun applyBirdNetIntegrationState(enabled: Boolean) {
        if (!::binding.isInitialized) return
        birdNetIntegrationEnabled = enabled

        if (!enabled) {
            binding.cardBirdNetHeader.visibility = View.GONE
            binding.dividerBirdNet.visibility = View.GONE
            binding.btnBirdNet.visibility = View.GONE
            stopBirdNetPendingTicker()
            uiManager.setBirdNetDetectionsVisible(false)
            return
        }

        binding.cardBirdNetHeader.visibility = View.VISIBLE
        binding.dividerBirdNet.visibility = View.VISIBLE
        binding.btnBirdNet.visibility = View.VISIBLE
        binding.swBirdNetEnabled.isChecked = isBirdNetEnabled
        cachedBirdNetConfig = BirdNetConfig.load()

        if (::birdNetDetectionAdapter.isInitialized) {
            birdNetDetectionAdapter.restoreFromSession {
                if (birdNetIntegrationEnabled && isBirdNetEnabled && birdNetDetectionAdapter.itemCount > 0) {
                    uiManager.setBirdNetDetectionsVisible(true)
                    uiManager.scrollBirdNetToBottom()
                }
            }
        }

        if (isBirdNetEnabled) {
            if (birdNetPendingTickerJob?.isActive != true) {
                startBirdNetPendingTickerIfNeeded()
            }
        } else {
            renderBirdNetDisabledState()
        }
    }

    private fun initializeBirdNetToggle() {
        binding.swBirdNetEnabled.setOnCheckedChangeListener(null)
        binding.swBirdNetEnabled.isChecked = isBirdNetEnabled
        binding.swBirdNetEnabled.setOnCheckedChangeListener { _, checked ->
            if (!birdNetIntegrationEnabled) return@setOnCheckedChangeListener
            if (checked == isBirdNetEnabled) return@setOnCheckedChangeListener
            isBirdNetEnabled = checked
            if (checked) {
                birdNetPendingTickerView?.setTextColor(ContextCompat.getColor(this, R.color.vt5_white))
                startBirdNetPendingTickerIfNeeded()
            } else {
                renderBirdNetDisabledState()
            }
        }

        if (birdNetIntegrationEnabled && !isBirdNetEnabled) {
            renderBirdNetDisabledState()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_BIRDNET_ENABLED, isBirdNetEnabled)
        super.onSaveInstanceState(outState)
    }

    private fun renderBirdNetDisabledState() {
        stopBirdNetPendingTicker()
        uiManager.setBirdNetDetectionsVisible(false)
        birdNetPendingTickerView?.let { ticker ->
            ticker.text = getString(R.string.telling_birdnet_disabled)
            ticker.setTextColor(ContextCompat.getColor(this, R.color.vt5_on_surface))
        }
    }

    private fun setBirdNetTickerStatus(text: String) {
        birdNetPendingTickerView?.let { ticker ->
            ticker.setTextColor(ContextCompat.getColor(this, R.color.vt5_white))
            ticker.text = text
        }
        cancelBirdNetPendingTickerHold()
    }

    private fun scheduleBirdNetPendingTickerUpdate(text: String) {
        if (!isBirdNetEnabled) return
        val ticker = birdNetPendingTickerView ?: return
        val now = System.currentTimeMillis()

        if (now >= birdNetPendingTickerHoldUntilMs) {
            ticker.setTextColor(ContextCompat.getColor(this, R.color.vt5_white))
            ticker.text = text
            birdNetPendingTickerHoldUntilMs = now + BIRDNET_PENDING_HOLD_MS
            pendingBirdNetTickerText = null
            birdNetPendingTickerFlushJob?.cancel()
            birdNetPendingTickerFlushJob = null
            return
        }

        pendingBirdNetTickerText = text
        if (birdNetPendingTickerFlushJob?.isActive == true) return

        val delayMs = (birdNetPendingTickerHoldUntilMs - now).coerceAtLeast(0L)
        birdNetPendingTickerFlushJob = lifecycleScope.launch {
            delay(delayMs)
            val latestText = pendingBirdNetTickerText ?: return@launch
            if (!isBirdNetEnabled) return@launch
            birdNetPendingTickerView?.let { pendingTicker ->
                pendingTicker.setTextColor(ContextCompat.getColor(this@TellingScherm, R.color.vt5_white))
                pendingTicker.text = latestText
                birdNetPendingTickerHoldUntilMs = System.currentTimeMillis() + BIRDNET_PENDING_HOLD_MS
            }
            pendingBirdNetTickerText = null
            birdNetPendingTickerFlushJob = null
        }
    }

    private fun cancelBirdNetPendingTickerHold() {
        birdNetPendingTickerFlushJob?.cancel()
        birdNetPendingTickerFlushJob = null
        pendingBirdNetTickerText = null
        birdNetPendingTickerHoldUntilMs = 0L
    }

    private fun ensurePendingTellingPromptOnRestore() {
        if (suppressRestorePromptOnce) {
            suppressRestorePromptOnce = false
            return
        }
        if (intent?.getBooleanExtra(EXTRA_RESTORE_PENDING_TELLING, false) == true) return
        if (restoredFromSavedEnvelope) return
        if (pendingRecords.isNotEmpty()) return

        lifecycleScope.launch {
            try {
                if (!envelopePersistence.hasSavedEnvelope()) return@launch
                val savedEnvelope = envelopePersistence.loadSavedEnvelope() ?: return@launch
                if (savedEnvelope.data.isEmpty()) return@launch
                if (TellingUploadFlags.isSent(this@TellingScherm, savedEnvelope.tellingid, savedEnvelope.onlineid)) return@launch

                // Redirect to HoofdActiviteit so the resume prompt can be shown there.
                val intent = Intent(this@TellingScherm, HoofdActiviteit::class.java)
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
                finish()
            } catch (e: Exception) {
                Log.w(TAG, "ensurePendingTellingPromptOnRestore failed: ${e.message}", e)
            }
        }
    }

    private fun maybeContinuePendingClientConnection() {
        val payload = pendingClientConnectionPayload ?: return
        if (!McNetworkUtils.isWifiTransportActive(this)) return
        pendingClientConnectionPayload = null
        connectClientToMaster(payload.ip, payload.session)
    }

    private fun setupBackPressedCallback() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val pendingCount = pendingClientObservationCount()
                if (pendingCount > 0) {
                    showPendingClientObservationsDialog(pendingCount)
                    return
                }

                Toast.makeText(
                    this@TellingScherm,
                    getString(R.string.telling_back_disabled_toast),
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
    }

    private fun pendingClientObservationCount(): Int {
        return if (isClientFlowLocked()) {
            mcEventQueue?.totalUnacknowledged() ?: 0
        } else {
            0
        }
    }

    private fun isClientFlowLocked(): Boolean = clientModeLocked && mcMasterServer == null

    private fun showPendingClientObservationsDialog(pendingCount: Int) {
        if (pendingCount > 0) {
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.mc_dialog_leave_pending_title)
                .setMessage(getString(R.string.mc_dialog_leave_pending_message, pendingCount))
                .setPositiveButton(android.R.string.ok, null)
                .create()
            DialogStyler.apply(dialog)
            dialog.show()
        }
    }

    private fun handleClientStopRequest() {
        lifecycleScope.launch {
            val progressDialog = ProgressDialogHelper.show(
                this@TellingScherm,
                getString(R.string.mc_client_stop_progress)
            )
            try {
                tileTapAggregationManager.flushAllAndAwait()
                mcClientConnector?.flushQueue()

                val pendingCount = awaitClientObservationDrain()
                if (pendingCount > 0) {
                    showPendingClientObservationsDialog(pendingCount)
                    updateMasterClientConnectionUi()
                    return@launch
                }
            } finally {
                progressDialog.dismiss()
            }

            showClientStopConfirmationDialog()
        }
    }

    private suspend fun awaitClientObservationDrain(timeoutMs: Long = 2_500L): Int {
        if (!isClientFlowLocked()) return 0

        val deadline = System.currentTimeMillis() + timeoutMs
        var pendingCount = pendingClientObservationCount()
        while (pendingCount > 0 && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(200L)
            mcClientConnector?.flushQueue()
            pendingCount = pendingClientObservationCount()
        }
        return pendingCount
    }

    private fun showClientStopConfirmationDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.mc_dialog_leave_title)
            .setMessage(R.string.mc_dialog_leave_message)
            .setPositiveButton(R.string.mc_dialog_leave_confirm) { _, _ ->
                completeClientStopAndNavigateHome()
            }
            .setNegativeButton(R.string.mc_dialog_leave_cancel, null)
            .create()
        DialogStyler.apply(dialog)
        dialog.show()
    }

    private fun completeClientStopAndNavigateHome() {
        val connector = mcClientConnector
        if (isClientFlowLocked() && connector?.leaveSession("gebruiker gestopt met tellen") == false) {
            val pendingCount = pendingClientObservationCount()
            if (pendingCount > 0) {
                showPendingClientObservationsDialog(pendingCount)
            }
            updateMasterClientConnectionUi()
            return
        }

        connector?.stop()
        mcClientConnector = null
        mcEventQueue = null
        clientModeLocked = false
        pendingClientConnectionPayload = null
        lastObservedClientState = ClientConnector.State.DISCONNECTED

        MasterClientRuntimeStore.clearClientRuntime(stopClient = false)
        MasterClientRuntimeStore.clearPreserveAcrossTellings()
        MasterClientPrefs.resetToSolo(this)
        TellingSessionManager.clear()

        prefs.edit()
            .remove("pref_saved_envelope_json")
            .remove("pref_online_id")
            .remove("pref_telling_id")
            .apply()

        updateMasterClientConnectionUi()
        Toast.makeText(this, getString(R.string.mc_toast_left_session), Toast.LENGTH_SHORT).show()

        val intent = Intent(this, HoofdActiviteit::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        finish()
    }

    override fun onPause() {
        super.onPause()
        if (::speechHandler.isInitialized) {
            speechHandler.onHostPause()
        }
        stopBirdNetPendingTicker()
        if (::alarmHandler.isInitialized) {
            alarmHandler.stopMonitoring()
        }
        envelopeDebounceJob?.cancel()
        envelopeDebounceJob = null
        tileSortDebounceJob?.cancel()
        tileSortDebounceJob = null
        hasPendingTileSort = false
        val appContext = applicationContext
        val hasTileTapManager = ::tileTapAggregationManager.isInitialized
        val hasSpeechHandler = ::speechHandler.isInitialized
        VT5App.appScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                if (hasTileTapManager) {
                    tileTapAggregationManager.flushAllAndAwait()
                }
                if (hasSpeechHandler) {
                    speechHandler.flushMatchLogs()
                }
                RecentSpeciesStore.flushPendingWrites(appContext)
                DailyDirectionTotalsStore.flushPendingWrites(appContext)
                DailySpeciesObservationRankStore.flushPendingWrites(appContext)
                flushEnvelopeSnapshotNow()

                try {
                    val db = VoiceTallyDatabase.getDatabase(appContext)
                    db.openHelper.writableDatabase.execSQL("PRAGMA wal_checkpoint(PASSIVE)")
                } catch (ex: Exception) {
                    Log.w(TAG, "WAL checkpoint failed onPause: ${ex.message}", ex)
                }
            }
        }
    }

    override fun onDestroy() {
        envelopeDebounceJob?.cancel()
        envelopeDebounceJob = null
        tileSortDebounceJob?.cancel()
        tileSortDebounceJob = null
        hasPendingTileSort = false
        speechStatusResetJob?.cancel()
        speechStatusResetJob = null
        stopBirdNetPendingTicker()
        dismissMasterPairingDialog()
        synchronized(committedSpeechUtteranceIds) {
            committedSpeechUtteranceIds.clear()
        }
        try {
            unregisterReceiver(aliasReloadReceiver)
        } catch (_: Exception) {}
        try {
            if (::speechHandler.isInitialized) {
                speechHandler.cleanup()
            }
        } catch (_: Exception) {}
        parseJobsByUtteranceId.values.forEach { it.cancel() }
        parseJobsByUtteranceId.clear()
        try {
            if (::alarmHandler.isInitialized) {
                alarmHandler.cleanup()
            }
        } catch (_: Exception) {}
        try {
            if (!MasterClientRuntimeStore.isPreservingAcrossTellings()) {
                mcMasterServer?.stop()
                mcClientConnector?.stop()
                MasterClientRuntimeStore.clearAll()
            }
        } catch (_: Exception) {}
        super.onDestroy()
    }

    /* ---------- UI setup (now delegated to UiManager) ---------- */

    // Ensure availableSpeciesFlat is loaded; onReady is invoked on Main with the flat list.
    private fun ensureAvailableSpeciesFlat(onReady: (List<String>) -> Unit) {
        speciesManager.ensureAvailableSpeciesFlat(onReady)
    }

    /* ---------- TILE click dialog (adds to existing count) ---------- */
    private fun showNumberInputDialog(soortId: String) {
        val row = tilesAdapter.currentList.firstOrNull { it.soortId == soortId }
            ?: tegelBeheer.getTiles().firstOrNull { it.soortId == soortId }?.let { tile ->
                SoortRow(tile.soortId, tile.naam, tile.countMain, tile.countReturn)
            }
            ?: return
        dialogHelper.showNumberInputDialog(row) { targetSoortId, mainDelta, returnDelta ->
            lifecycleScope.launch {
                // Use tegelBeheer to update tile counts
                val naam = tegelBeheer.findNaamBySoortId(targetSoortId) ?: "Unknown"
                if (mainDelta > 0) {
                    tegelBeheer.verhoogSoortAantal(targetSoortId, mainDelta)
                    speciesManager.collectFinalAsRecord(targetSoortId, mainDelta)
                }
                if (returnDelta > 0) {
                    tegelBeheer.verhoogSoortAantalReturn(targetSoortId, returnDelta)
                    speciesManager.collectFinalAsRecord(targetSoortId, 0, returnDelta)
                }

                RecentSpeciesStore.recordUse(
                    this@TellingScherm,
                    targetSoortId,
                    maxEntries = speciesManager.getCachedMaxRecents()
                )
            }
        }
    }

    private fun handleTileTapIncrement(position: Int, delta: Int) {
        val row = tilesAdapter.currentList.getOrNull(position) ?: return
        if (delta <= 0) return

        if (hasPendingTileSort) {
            refreshDailyObservationOrdering(immediate = false)
        }
        tileTapAggregationManager.registerTap(
            row.soortId,
            row.naam,
            delta,
            notifyPendingCountChanged = false
        )
        speciesManager.updateSoortCountInternal(row.soortId, delta)
    }





    private fun initializeSpeechRecognition() {
        try {
            speechHandler.initialize()
            updateSelectedSpeciesMap()
            addLog("Spraakherkenning geactiveerd - protocol: 'Soortnaam Aantal'", "systeem")
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing speech recognition", e)
            Toast.makeText(this, getString(R.string.telling_speech_init_error, e.message ?: ""), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Handle speech recognition hypotheses and process match results.
     */
    private fun handleSpeechHypotheses(
        utteranceId: String,
        hypotheses: List<Pair<String, Float>>,
        partials: List<String>
    ) {
        val job = lifecycleScope.launch(Dispatchers.Default) {
            try {
                val matchContext = speechHandler.getCachedMatchContext() ?: run {
                    val tiles = tegelBeheer.getTiles().map { it.soortId }.toSet()
                    val mc = initializer.buildMatchContext(tiles)
                    speechHandler.updateCachedMatchContext(mc)
                    mc
                }

                val result = speechHandler.parseSpokenWithHypotheses(utteranceId, hypotheses, matchContext, partials, asrWeight = 0.4)

                withContext(Dispatchers.Main) {
                    try {
                        matchResultHandler.handleMatchResult(result, utteranceId)
                    } catch (ex: Exception) {
                        Log.w(TAG, "Hypotheses handling (UI) failed: ${ex.message}", ex)
                    }
                }
            } catch (ex: Exception) {
                Log.w(TAG, "Hypotheses handling (background) failed: ${ex.message}", ex)
            } finally {
                withContext(Dispatchers.Main) {
                    parseJobsByUtteranceId.remove(utteranceId)
                }
            }
        }

        parseJobsByUtteranceId[utteranceId] = job
    }



    /**
     * Record a species count (update tile counters for migration only, collect record).
     */
    private fun recordSpeciesCount(
        utteranceId: String?,
        speciesId: String,
        displayName: String,
        count: Int,
        mode: ObservationMode = ObservationMode.MAIN
    ) {
        if (count <= 0) return
        lifecycleScope.launch {
            tileTapAggregationManager.flushSpeciesAndAwait(speciesId)
            when (mode) {
                ObservationMode.MAIN -> {
                    speciesManager.updateSoortCountInternal(speciesId, count)
                    speciesManager.collectFinalAsRecord(speciesId, count, 0, 0)
                }
                ObservationMode.RETURN -> {
                    speciesManager.updateSoortCountReturnInternal(speciesId, count)
                    speciesManager.collectFinalAsRecord(speciesId, 0, count, 0)
                }
                ObservationMode.LOCAL -> {
                    // Lokale vogels verschijnen bewust niet in de aantallen op de soorttegels
                    speciesManager.registerLocalSpeciesUse(speciesId)
                    speciesManager.collectFinalAsRecord(speciesId, 0, 0, count)
                }
            }
        }
    }

    private fun handleRecognizedCandidate(
        utteranceId: String?,
        candidate: Candidate,
        count: Int,
        mode: ObservationMode = ObservationMode.MAIN
    ) {
        clearSpeechPartialLog(utteranceId)
        if (count <= 0) return
        when {
            candidate.isInTiles -> recordSpeciesCount(utteranceId, candidate.speciesId, candidate.displayName, count, mode)
            candidate.autoAddToTiles -> autoAddRecognizedSpecies(utteranceId, candidate.speciesId, candidate.displayName, count, mode)
            else -> showAddSpeciesConfirmationDialog(utteranceId, candidate.speciesId, candidate.displayName, count, mode)
        }
    }

    private fun autoAddRecognizedSpecies(
        utteranceId: String?,
        speciesId: String,
        displayName: String,
        count: Int,
        mode: ObservationMode = ObservationMode.MAIN
    ) {
        if (count <= 0) return
        lifecycleScope.launch {
            tileTapAggregationManager.flushSpeciesAndAwait(speciesId)
            speciesManager.addSpeciesToTiles(speciesId, displayName, count, mode)
            when (mode) {
                ObservationMode.MAIN -> speciesManager.collectFinalAsRecord(speciesId, count, 0, 0)
                ObservationMode.RETURN -> speciesManager.collectFinalAsRecord(speciesId, 0, count, 0)
                ObservationMode.LOCAL -> speciesManager.collectFinalAsRecord(speciesId, 0, 0, count)
            }
        }
    }

    /**
     * Show confirmation dialog for adding a new species to tiles.
     */
    private fun showAddSpeciesConfirmationDialog(
        utteranceId: String?,
        speciesId: String,
        displayName: String,
        count: Int,
        mode: ObservationMode = ObservationMode.MAIN
    ) {
        if (count <= 0) return
        val modeSuffix = when (mode) {
            ObservationMode.MAIN -> ""
            ObservationMode.RETURN -> " (terug)"
            ObservationMode.LOCAL -> " (lokaal)"
        }
        val cachedMc = if (::speechHandler.isInitialized) speechHandler.getCachedMatchContext() else null
        val isOutsideSite = cachedMc != null &&
            cachedMc.siteAllowedIds.isNotEmpty() &&
            speciesId !in cachedMc.siteAllowedIds
        val msg = if (isOutsideSite) {
            "Soort \"$displayName\" herkend met aantal $count$modeSuffix.\n\nToevoegen aan je tegels en bewaren voor deze telpost?"
        } else {
            "Soort \"$displayName\" herkend met aantal $count$modeSuffix.\n\nToevoegen?"
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_add_species))
            .setMessage(msg)
            .setPositiveButton("Ja") { _, _ ->
                lifecycleScope.launch {
                    speciesManager.addSpeciesToTiles(speciesId, displayName, count, mode)
                    when (mode) {
                        ObservationMode.MAIN -> speciesManager.collectFinalAsRecord(speciesId, count, 0, 0)
                        ObservationMode.RETURN -> speciesManager.collectFinalAsRecord(speciesId, 0, count, 0)
                        ObservationMode.LOCAL -> speciesManager.collectFinalAsRecord(speciesId, 0, 0, count)
                    }
                }
                if (isOutsideSite) {
                    val appContext = applicationContext
                    val activeTid = prefs.getString("pref_telling_id", null).orEmpty()
                    VT5App.appScope.launch(Dispatchers.IO) {
                        withContext(NonCancellable) {
                            val telpostId = resolveCurrentTelpostId(activeTid)
                            com.yvesds.vt5.features.serverdata.helpers.LocalSiteSpeciesStore.addSpeciesForTelpost(
                                context = appContext,
                                saf = safHelper,
                                telpostId = telpostId,
                                soortId = speciesId
                            )
                        }
                    }
                    if (::speechHandler.isInitialized) {
                        val currentMc = speechHandler.getCachedMatchContext()
                        if (currentMc != null && speciesId !in currentMc.siteAllowedIds) {
                            speechHandler.updateCachedMatchContext(
                                currentMc.copy(
                                    tilesSpeciesIds = currentMc.tilesSpeciesIds + speciesId,
                                    siteAllowedIds = currentMc.siteAllowedIds + speciesId
                                )
                            )
                        }
                    }
                }
            }
            .setNegativeButton("Nee", null)
            .show()
        DialogStyler.apply(dlg)
    }

    /* ---------- Helper log functions (delegated to logManager) ---------- */

    // Primary addLog implementation: delegate to logManager then update UI
    private fun addLog(msgIn: String, bron: String) {
        val newList = logManager.addLog(msgIn, bron)
        if (newList != null) {
            updateLogsUi(newList, bron)
        }
    }

    // Parse a text using logManager
    private fun parseNameAndCountFromDisplay(text: String): Pair<String, Int> {
        return logManager.parseNameAndCountFromDisplay(text)
    }

    // Update logs UI after changes
    // Routing: "final" → finals adapter, everything else → partials adapter (matching 4e5359e behavior)
    private fun updateLogsUi(newList: List<SpeechLogRow>, bron: String) {
        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                // UPDATE VIEWMODEL ONLY — observers will update adapters once.
                if (bron == "final") {
                    viewModel.setFinals(newList)
                } else {
                    // raw, partial, systeem all go to partials
                    viewModel.setPartials(newList)
                }
            } else {
                // Fallback: no ViewModel — update adapter via uiManager
                if (bron == "final") {
                    uiManager.updateFinals(newList)
                } else {
                    // raw, partial, systeem all go to partials
                    uiManager.updatePartials(newList)
                }
            }
        }
    }

    // Insert or replace the single partial log entry (bron = "partial")
    // Now ignores blanks and formats partial display to include count when present.
    // Delegate to logManager for upsertPartialLog
    private fun upsertPartialLog(text: String) {
        val newList = logManager.upsertPartialLog(text)
        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                viewModel.setPartials(newList)
            } else {
                uiManager.updatePartials(newList)
            }
        }
    }

    private fun upsertSpeechPartialLog(utteranceId: String?, text: String, isError: Boolean = false) {
        val newList = if (!utteranceId.isNullOrBlank()) {
            logManager.upsertSpeechPartialLog(utteranceId, text, isError)
        } else {
            logManager.upsertPartialLog(text)
        }

        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                viewModel.setPartials(newList)
            } else {
                uiManager.updatePartials(newList)
            }
        }
    }

    private fun clearSpeechPartialLog(utteranceId: String?) {
        if (utteranceId.isNullOrBlank()) return
        val updatedPartials = logManager.clearSpeechPartialLogIfPresent(utteranceId) ?: return
        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                viewModel.setPartials(updatedPartials)
            } else {
                uiManager.updatePartials(updatedPartials)
            }
        }
    }

    // Delegate to logManager for addFinalLog
    private fun addFinalLog(text: String, speechUtteranceId: String? = null) {
        val updatedFinals = logManager.addFinalLog(text)
        val updatedPartials = if (!speechUtteranceId.isNullOrBlank()) {
            logManager.clearSpeechPartialLog(speechUtteranceId)
        } else {
            logManager.getPartials()
        }
        
        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                viewModel.setFinals(updatedFinals)
                viewModel.setPartials(updatedPartials)
            } else {
                uiManager.updateFinals(updatedFinals)
                uiManager.updatePartials(updatedPartials)
            }
        }
    }

    private fun upsertFinalObservationRow(row: SpeechLogRow) {
        val updatedFinals = logManager.getFinals().toMutableList()
        val existingIdx = updatedFinals.indexOfFirst { existing ->
            when {
                !row.rowKey.isNullOrBlank() -> existing.rowKey == row.rowKey
                !row.recordLocalId.isNullOrBlank() -> {
                    existing.recordLocalId == row.recordLocalId ||
                        (existing.recordLocalId.isNullOrBlank() && existing.bron == row.bron && existing.tekst == row.tekst)
                }
                else -> existing.ts == row.ts && existing.tekst.substringBefore(" ->") == row.tekst.substringBefore(" ->")
            }
        }
        if (existingIdx >= 0) {
            updatedFinals[existingIdx] = row
        } else {
            updatedFinals.add(row)
        }
        logManager.setFinals(updatedFinals)

        val updatedPartials = logManager.getPartials()
        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                viewModel.setFinals(updatedFinals)
                viewModel.setPartials(updatedPartials)
            } else {
                uiManager.updateFinals(updatedFinals)
                uiManager.updatePartials(updatedPartials)
            }
        }
    }

    private fun removeFinalObservationRowByKey(rowKey: String?) {
        if (rowKey.isNullOrBlank()) return
        val updatedFinals = logManager.getFinals().filterNot { it.rowKey == rowKey }
        logManager.setFinals(updatedFinals)

        val updatedPartials = logManager.getPartials()
        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                viewModel.setFinals(updatedFinals)
                viewModel.setPartials(updatedPartials)
            } else {
                uiManager.updateFinals(updatedFinals)
                uiManager.updatePartials(updatedPartials)
            }
        }
    }

    /* ---------- Suggestion / Add / Tiles helpers (unchanged flows) ---------- */
    private fun showSuggestionBottomSheet(
        candidates: List<Candidate>,
        count: Int,
        mode: ObservationMode = ObservationMode.MAIN,
        rawHypothesis: String? = null,
        utteranceId: String? = null
    ) {
        val items = candidates.map { "${it.displayName} (score: ${"%.2f".format(it.score)})" }.toTypedArray()
        val title = when (mode) {
            ObservationMode.MAIN -> "Kies soort"
            ObservationMode.RETURN -> "Kies soort ($count terug)"
            ObservationMode.LOCAL -> "Kies soort ($count lokaal)"
        }

        val dlgList = AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items) { _, which ->
                if (!claimSpeechUtteranceOnce(utteranceId)) return@setItems
                val chosen = candidates[which]
                handleRecognizedCandidate(utteranceId, chosen, count, mode)
            }
            .setNegativeButton("Annuleer", null)
            .show()

        if (!rawHypothesis.isNullOrBlank()) {
            upsertSpeechPartialLog(utteranceId, rawHypothesis, isError = false)
        }

        // Ensure the list dialog itself is also styled.
        DialogStyler.apply(dlgList)
    }





    // Afronden: build counts_save envelope with saved metadata + pendingRecords, POST and handle response
    /**
     * Handle Afronden (finalize and upload) using afrondHandler.
     * 
     * @param metadataUpdates Optional updates to begintijd, eindtijd, and opmerkingen
     */
    private suspend fun handleAfronden(metadataUpdates: MetadataUpdates? = null) {
        tileTapAggregationManager.flushAllAndAwait()
        
        val hotEnvelope = if (::viewModel.isInitialized) viewModel.activeEnvelope.value else null
        
        val result = afrondHandler.handleAfronden(
            pendingRecordsSnapshot = synchronized(pendingRecords) { ArrayList(pendingRecords) },
            pendingBackupDocs = pendingBackupDocs,
            pendingBackupInternalPaths = pendingBackupInternalPaths,
            metadataUpdates = metadataUpdates,
            hotEnvelope = hotEnvelope
        )

        withContext(Dispatchers.Main) {
            when (result) {
                is TellingAfrondHandler.AfrondResult.Success -> {
                    // Cleanup local state
                    synchronized(pendingRecords) { pendingRecords.clear() }
                    pendingBackupDocs.clear()
                    pendingBackupInternalPaths.clear()
                    if (::viewModel.isInitialized) viewModel.clearPendingRecords()

                    // Store the eindtijd for potential vervolgtelling
                    val eindtijdForVervolg = metadataUpdates?.eindtijd?.ifBlank { null }
                        ?: (System.currentTimeMillis() / 1000L).toString()

                    // OPTIMIZATION: Removed fixed 2s delay and blocking dialog.
                    // Show a snackbar and move directly to follow-up options.
                    com.google.android.material.snackbar.Snackbar.make(
                        binding.root, 
                        R.string.afrond_upload_success, 
                        com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                    ).show()
                    
                    showVervolgtellingDialog(eindtijdForVervolg)
                }
                is TellingAfrondHandler.AfrondResult.Failure -> {
                    // Show failure dialog
                    val dlg = AlertDialog.Builder(this@TellingScherm)
                        .setTitle(result.title)
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .show()
                    DialogStyler.apply(dlg)
                }
            }
        }
    }
    
    /**
     * Show dialog asking if user wants to create a follow-up telling.
     * 
     * @param eindtijdEpoch The eindtijd to use as begintijd for the follow-up telling
     */
    private fun showVervolgtellingDialog(eindtijdEpoch: String) {
        showActualVervolgtellingDialog(eindtijdEpoch)
    }

    private fun showActualVervolgtellingDialog(eindtijdEpoch: String) {
        val dlg = AlertDialog.Builder(this@TellingScherm)
            .setTitle(getString(R.string.afrond_vervolgtelling_titel))
            .setMessage(getString(R.string.afrond_vervolgtelling_msg))
            .setPositiveButton("OK") { _, _ ->
                // Navigate to MetadataScherm with begintijd preset to eindtijd of the previous telling
                val intent = Intent(this@TellingScherm, MetadataScherm::class.java)
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                intent.putExtra(MetadataScherm.EXTRA_VERVOLG_BEGINTIJD_EPOCH, eindtijdEpoch)
                intent.putExtra(MetadataScherm.EXTRA_PRESERVE_MASTER_CLIENT_SESSION, true)
                startActivity(intent)
                finish()
            }
            .setNegativeButton(getString(R.string.dlg_cancel)) { _, _ ->
                // Navigate to HoofdActiviteit (main screen) so user can close app or edit tellingen
                MasterClientRuntimeStore.clearAll()
                
                // NIEUW: Toon het AI Teldag Verslag bij het definitief afsluiten
                com.yvesds.vt5.ai.AiEvaluator.showEndOfDayReport(this@TellingScherm)
                
                val intent = Intent(this@TellingScherm, com.yvesds.vt5.hoofd.HoofdActiviteit::class.java)
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
                finish()
            }
            .setCancelable(false)
            .show()
        DialogStyler.apply(dlg)
    }

    // Write pretty envelope JSON to SAF as "<timestamp>_count_<onlineid>.json"




    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::speechHandler.isInitialized && speechHandler.handleKeyDown(keyCode, event)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun updateSelectedSpeciesMap() {
        if (!::speechHandler.isInitialized || !speechHandler.isInitialized()) return
        val speciesMap = tegelBeheer.buildSelectedSpeciesMap()
        val currentIds = speciesMap.keys
        if (currentIds == lastSyncedSpeciesIds) return
        lastSyncedSpeciesIds = currentIds.toSet()
        speechHandler.buildSelectedSpeciesMap(speciesMap)
    }

    // Launch soort selectie
    private fun openSoortSelectieForAdd() {
        speciesManager.launchSpeciesSelection()
    }

    private suspend fun restorePendingTellingIfAvailable(
        forcedTellingId: String? = null,
        forcedOnlineId: String? = null
    ) {
        if (restoredFromSavedEnvelope) return
        try {
            val explicitRestoreRequest = !forcedTellingId.isNullOrBlank()
            historicalReopenSession = explicitRestoreRequest
            var tellingId = forcedTellingId?.trim().orEmpty()
            var onlineId = forcedOnlineId?.trim().orEmpty()
            var savedRecords: List<ServerTellingDataItem> = emptyList()
            var restoredEnvelope: ServerTellingEnvelope? = null

            val dao = VoiceTallyDatabase.getDatabase(this@TellingScherm).tellingDao()

            fun tryRestoreFromPrefsEnvelope(candidateTellingId: String?): Boolean {
                val raw = prefs.getString("pref_saved_envelope_json", null) ?: return false
                val list = runCatching {
                    VT5App.json.decodeFromString(ListSerializer(ServerTellingEnvelope.serializer()), raw)
                }.getOrNull() ?: return false
                if (list.isEmpty()) return false

                val chosen = when {
                    candidateTellingId.isNullOrBlank() -> list.firstOrNull()
                    else -> list.firstOrNull { it.tellingid == candidateTellingId }
                } ?: return false

                val normalizedRecords = chosen.data.map { item ->
                    item.copy(tellingid = item.tellingid.ifBlank { chosen.tellingid })
                }
                if (normalizedRecords.isEmpty()) return false

                savedRecords = normalizedRecords
                tellingId = chosen.tellingid
                if (onlineId.isBlank()) {
                    onlineId = chosen.onlineid
                }
                restoredEnvelope = chosen.copy(data = normalizedRecords)
                return true
            }

            suspend fun tryRestoreFromRoom(candidateTellingId: String, candidateOnlineId: String = ""): Boolean {
                val header = withContext(Dispatchers.IO) {
                    dao.getHeader(candidateTellingId)
                        ?: if (candidateOnlineId.isNotBlank()) dao.getHeader(candidateOnlineId) else null
                } ?: return false

                val effectiveTid = header.tellingid
                val effectiveOid = if (candidateOnlineId.isNotBlank()) candidateOnlineId else header.onlineid
                val roomRecords = withContext(Dispatchers.IO) { dao.getWaarnemingenList(effectiveTid, effectiveOid) }

                savedRecords = roomRecords.map { it.toServerItem() }
                restoredEnvelope = header.toServerEnvelope(roomRecords)
                tellingId = header.tellingid
                if (onlineId.isBlank()) {
                    onlineId = header.onlineid
                }
                return true
            }

            // Primair inlezen rechtstreeks uit Room DB op basis van tellingId én onlineId (countid)
            if (tellingId.isNotBlank()) {
                tryRestoreFromRoom(tellingId, onlineId)
            }

            if (savedRecords.isEmpty() && explicitRestoreRequest && tellingId.isNotBlank()) {
                tryRestoreFromPrefsEnvelope(tellingId)
            }

            if (savedRecords.isEmpty()) {
                val prefTellingId = prefs.getString("pref_telling_id", "").orEmpty().trim()
                val prefOnlineId = prefs.getString("pref_online_id", "").orEmpty().trim()
                if (prefTellingId.isNotBlank() && prefTellingId != tellingId) {
                    if (!explicitRestoreRequest) {
                        tryRestoreFromRoom(prefTellingId, prefOnlineId)
                    }
                    if (savedRecords.isEmpty()) {
                        tryRestoreFromPrefsEnvelope(prefTellingId)
                    }
                }
            }

            if (savedRecords.isEmpty() && !explicitRestoreRequest && tellingId.isBlank()) {
                tryRestoreFromPrefsEnvelope(null)
            }

            if (savedRecords.isEmpty()) {
                val savedEnvelope = envelopePersistence.loadSavedEnvelope()
                if (savedEnvelope != null && (tellingId.isBlank() || savedEnvelope.tellingid == tellingId)) {
                    savedRecords = savedEnvelope.data
                    tellingId = savedEnvelope.tellingid
                    if (onlineId.isBlank()) {
                        onlineId = savedEnvelope.onlineid
                    }
                    restoredEnvelope = savedEnvelope
                }
            }

            // Automatische Fallback-Scanner voor .txt/.json bestanden in Documents/VT5/exports/
            if (savedRecords.isEmpty() && (tellingId.isNotBlank() || onlineId.isNotBlank())) {
                val recoveredFromExports = tryRecoverFromExportsFolder(tellingId, onlineId)
                if (recoveredFromExports.isNotEmpty()) {
                    savedRecords = recoveredFromExports
                    if (tellingId.isBlank() && recoveredFromExports.firstOrNull()?.tellingid?.isNotBlank() == true) {
                        tellingId = recoveredFromExports.first().tellingid
                    }
                }
            }

            if (tellingId.isBlank()) return

            // Sorteer de opgeslagen waarnemingen chronologisch op tijdstip / idLocal
            savedRecords = savedRecords.sortedWith(
                compareBy<ServerTellingDataItem> { it.tijdstip.toLongOrNull() ?: 0L }
                    .thenBy { it.idLocal.toLongOrNull() ?: 0L }
            )

            val restoredSpeciesIds = savedRecords
                .asSequence()
                .map { it.soortid.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .toList()
            restoredEnvelope?.telpostid
                ?.takeIf { it.isNotBlank() }
                ?.let { TellingSessionManager.setTelpost(it) }
            TellingSessionManager.setPreselectedSoorten(restoredSpeciesIds)

            // Alleen de automatische pending-resume moet geskipt worden wanneer reeds verzonden.
            // Bij expliciet heropenen vanuit beheer moet reconstructie altijd doorgaan.
            if (!explicitRestoreRequest && TellingUploadFlags.isSent(this, tellingId, onlineId)) {
                Log.i(TAG, "Pending envelope already marked as sent; skipping automatic restore")
                return
            }

            // Restore tiles based on saved records
            val snapshot = withContext(Dispatchers.IO) {
                com.yvesds.vt5.features.serverdata.model.ServerDataCache.getOrLoad(this@TellingScherm)
            }
            val speciesById = snapshot.speciesById
            val countsBySoort = savedRecords.groupBy { it.soortid }

            val restoredTiles = countsBySoort.map { (soortId, items) ->
                val soortNaam = speciesById[soortId]?.soortnaam ?: soortId
                val countMain = items.sumOf { it.aantal.toIntOrNull() ?: 0 }
                val countReturn = items.sumOf { it.aantalterug.toIntOrNull() ?: 0 }
                SoortTile(soortId, soortNaam, countMain, countReturn)
            }.sortedBy { it.naam.lowercase() }

            withContext(Dispatchers.Main) {
                if (restoredTiles.isNotEmpty()) {
                    tegelBeheer.setTiles(restoredTiles)
                    updateSelectedSpeciesMap()
                }
                ensureTilesExistForRecords(savedRecords)
                tegelBeheer.recalculateCountsFromRecords(savedRecords, currentPendingTileCounts())
                refreshTileRows(tegelBeheer.getTiles())

                // Restore pending records and reflect to ViewModel (with merge to prevent data loss)
                synchronized(pendingRecords) {
                    val existing = pendingRecords.toList()
                    val mergedMap = LinkedHashMap<String, ServerTellingDataItem>()
                    savedRecords.forEach { rec ->
                        val key = rec.idLocal.takeIf { it.isNotBlank() }
                            ?: rec.groupid.takeIf { it.isNotBlank() }
                            ?: "${rec.tijdstip}_${rec.soortid}_${rec.aantal}_${rec.aantalterug}"
                        mergedMap[key] = rec
                    }
                    existing.forEach { rec ->
                        val key = rec.idLocal.takeIf { it.isNotBlank() }
                            ?: rec.groupid.takeIf { it.isNotBlank() }
                            ?: "${rec.tijdstip}_${rec.soortid}_${rec.aantal}_${rec.aantalterug}"
                        if (!mergedMap.containsKey(key)) {
                            mergedMap[key] = rec
                        }
                    }
                    val finalCombinedRecords = mergedMap.values.sortedWith(
                        compareBy<ServerTellingDataItem> { it.tijdstip.toLongOrNull() ?: 0L }
                            .thenBy { it.idLocal.toLongOrNull() ?: 0L }
                    )
                    pendingRecords.clear()
                    pendingRecords.addAll(finalCombinedRecords)
                    savedRecords = finalCombinedRecords
                }
                if (::viewModel.isInitialized) {
                    viewModel.setPendingRecords(savedRecords)
                    restoredEnvelope?.let { envelope ->
                        viewModel.setBaseEnvelope(envelope.copy(data = savedRecords))
                    }
                }
                savedRecords.forEach { syncDailyTotalsRecord(it) }
                savedRecords.forEach { syncDailyObservationRecord(it, refreshOrder = false) }
                refreshDailyObservationOrdering(immediate = true)

                // Restore finals log from records (partials remain empty)
                val restoredFinals = savedRecords.map { rec ->
                    buildFinalObservationRow(rec)
                }
                logManager.setFinals(restoredFinals)
                logManager.setPartials(emptyList())
                uiManager.updateFinals(restoredFinals)
                uiManager.updatePartials(emptyList())
                if (::viewModel.isInitialized) {
                    viewModel.setFinals(restoredFinals)
                    viewModel.setPartials(emptyList())
                }
            }

            prefs.edit()
                .putString("pref_telling_id", tellingId)
                .putString("pref_online_id", onlineId)
                .apply()

            restoredEnvelope?.let { envelope ->
                runCatching {
                    TellingUploadCore(this).persistPreparedEnvelopeToPrefs(envelope.copy(data = savedRecords))
                }.onFailure { ex ->
                    Log.w(TAG, "Failed to persist reconstructed envelope in prefs: ${ex.message}")
                }
            }

            if (explicitRestoreRequest) {
                restoredEnvelope?.let { envelope ->
                    runCatching {
                        val synced = envelope.copy(
                            tellingid = tellingId,
                            onlineid = onlineId,
                            data = savedRecords.map { it.copy(tellingid = tellingId) }
                        )
                        hybridRepository.replaceTellingSnapshotInRoom(synced, status = "actief")
                    }.onFailure { ex ->
                        Log.w(TAG, "Failed to sync reopened telling snapshot to Room: ${ex.message}", ex)
                    }
                }
            }

            if (explicitRestoreRequest && ::viewModel.isInitialized) {
                viewModel.observeRecords(tellingId)
            }

            if (explicitRestoreRequest) {
                TellingUploadFlags.markNotSent(this, tellingId, onlineId)
            }

            restoredFromSavedEnvelope = true
            Toast.makeText(this, getString(R.string.pending_telling_restored), Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.w(TAG, "restorePendingTellingIfAvailable failed: ${e.message}", e)
            try {
                com.yvesds.vt5.core.opslag.ErrorLogger.logError(
                    this,
                    TAG,
                    "Heropenen/herstellen van telling [$forcedTellingId] mislukt: ${e.message}",
                    e
                )
            } catch (_: Exception) {}
        }
    }

    private suspend fun tryRecoverFromExportsFolder(tid: String, oid: String): List<ServerTellingDataItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<ServerTellingDataItem>()
        try {
            val exportsDir = safHelper.getExportsDirSuspend() ?: return@withContext emptyList()
            val files = exportsDir.listFiles().filter { it.isFile }
            val tidClean = tid.trim()
            val oidClean = oid.trim()
            val dao = VoiceTallyDatabase.getDatabase(this@TellingScherm).tellingDao()

            for (file in files) {
                val name = file.name ?: continue
                if (!name.endsWith(".txt") && !name.endsWith(".json")) continue

                val text = contentResolver.openInputStream(file.uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                } ?: continue

                if (text.isBlank()) continue

                var matchFound = false
                if (tidClean.isNotBlank() && (text.contains("TellingId: $tidClean", ignoreCase = true) || text.contains("tellingid=$tidClean", ignoreCase = true))) {
                    matchFound = true
                }
                if (!matchFound && oidClean.isNotBlank() && (text.contains("Onlineid: $oidClean", ignoreCase = true) || text.contains("onlineid=$oidClean", ignoreCase = true))) {
                    matchFound = true
                }

                if (!matchFound) continue

                val parsed = parseTxtBackupRecordItem(text) ?: continue
                items.add(parsed)

                val effectiveTid = parsed.tellingid.ifBlank { tidClean }
                val effectiveOid = oidClean

                // Re-insert into Room DB so Room DB is healed
                val entity = com.yvesds.vt5.core.database.entities.Waarneming(
                    idLocal = parsed.idLocal,
                    tellingid = effectiveTid,
                    onlineid = effectiveOid,
                    soortid = parsed.soortid,
                    aantal = parsed.aantal,
                    richting = parsed.richting,
                    aantalterug = parsed.aantalterug,
                    richtingterug = parsed.richtingterug,
                    sightingdirection = parsed.sightingdirection,
                    lokaal = parsed.lokaal,
                    geslacht = parsed.geslacht,
                    leeftijd = parsed.leeftijd,
                    kleed = parsed.kleed,
                    opmerkingen = parsed.opmerkingen,
                    tijdstip = parsed.tijdstip
                )
                dao.insertWaarneming(entity)
            }
        } catch (e: Exception) {
            Log.w(TAG, "tryRecoverFromExportsFolder failed: ${e.message}")
        }
        return@withContext items
    }

    private fun parseTxtBackupRecordItem(text: String): ServerTellingDataItem? {
        if (text.isBlank()) return null
        val jsonParsed = runCatching {
            VT5App.json.decodeFromString(ServerTellingDataItem.serializer(), text)
        }.getOrNull()
        if (jsonParsed != null && jsonParsed.idLocal.isNotBlank()) return jsonParsed

        try {
            var tellingId = ""
            var onlineId = ""
            var idLocal = ""
            var soortId = ""
            var aantal = "0"
            var aantalterug = "0"
            var timestamp = ""
            var groupId = ""

            val lines = text.lines()
            for (line in lines) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("TellingId:", ignoreCase = true) -> tellingId = trimmed.substringAfter(":").trim()
                    trimmed.startsWith("Onlineid:", ignoreCase = true) -> onlineId = trimmed.substringAfter(":").trim()
                    trimmed.startsWith("IdLocal:", ignoreCase = true) -> idLocal = trimmed.substringAfter(":").trim()
                    trimmed.startsWith("SoortId:", ignoreCase = true) -> soortId = trimmed.substringAfter(":").trim()
                    trimmed.startsWith("Aantal:", ignoreCase = true) -> aantal = trimmed.substringAfter(":").trim()
                    trimmed.startsWith("Aantal terug:", ignoreCase = true) -> aantalterug = trimmed.substringAfter(":").trim()
                    trimmed.startsWith("Timestamp:", ignoreCase = true) -> timestamp = trimmed.substringAfter(":").trim()
                    trimmed.startsWith("GroupId:", ignoreCase = true) -> groupId = trimmed.substringAfter(":").trim()
                }
            }

            if (idLocal.isBlank() && text.contains("idLocal=")) {
                idLocal = text.substringAfter("idLocal=").substringBefore(",").trim()
            }
            if (tellingId.isBlank() && text.contains("tellingid=")) {
                tellingId = text.substringAfter("tellingid=").substringBefore(",").trim()
            }
            if (soortId.isBlank() && text.contains("soortid=")) {
                soortId = text.substringAfter("soortid=").substringBefore(",").trim()
            }
            if (timestamp.isBlank() && text.contains("tijdstip=")) {
                timestamp = text.substringAfter("tijdstip=").substringBefore(",").trim()
            }
            if (aantalterug.isBlank() && text.contains("aantalterug=")) {
                aantalterug = text.substringAfter("aantalterug=").substringBefore(",").trim()
            }

            if (idLocal.isNotBlank() && (tellingId.isNotBlank() || onlineId.isNotBlank())) {
                return ServerTellingDataItem(
                    idLocal = idLocal,
                    tellingid = tellingId,
                    soortid = soortId,
                    aantal = aantal,
                    aantalterug = aantalterug,
                    tijdstip = timestamp,
                    groupid = groupId.ifBlank { idLocal }
                )
            }
        } catch (_: Exception) {}
        return null
    }

    private fun setupMasterClientSupport() {
        updateMasterClientConnectionUi()
    }

    private fun restoreMasterClientRuntimeFromStore() {
        mcPairingManager = MasterClientRuntimeStore.getPairingManager()
        mcEventProcessor = MasterClientRuntimeStore.getMasterEventProcessor()
        mcMasterServer = MasterClientRuntimeStore.getMasterServer()
        mcClientConnector = MasterClientRuntimeStore.getClientConnector()
        mcEventQueue = MasterClientRuntimeStore.getClientEventQueue()

        mcMasterServer?.let { server ->
            mcEventProcessor?.let { processor ->
                bindMasterRuntimeCallbacks(server, processor)
            }
        }
        mcClientConnector?.let { connector ->
            bindClientRuntimeCallbacks(connector)
        }

        if (mcMasterServer != null || mcClientConnector != null) {
            updateMasterClientConnectionUi()
        }
    }

    private fun bindMasterRuntimeCallbacks(server: MasterServer, eventProcessor: MasterEventProcessor) {
        eventProcessor.onObservationReceived = { clientId, clientEventId, isUpdate, soortId, amount, aantalterug, tijdstip, geslacht, leeftijd, kleed, opmerkingen, recordPayload ->
            handleLiveClientEvent(
                clientId = clientId,
                clientEventId = clientEventId,
                isUpdate = isUpdate,
                soortId = soortId,
                amount = amount,
                aantalterug = aantalterug,
                tijdstip = tijdstip,
                geslacht = geslacht,
                leeftijd = leeftijd,
                kleed = kleed,
                opmerkingen = opmerkingen,
                recordPayload = recordPayload
            )
        }
        server.onPairingRequest = { _, clientName -> requestClientApproval(clientName) }
        server.onClientConnected = { clientName ->
            runOnUiThread {
                Toast.makeText(this, getString(R.string.mc_master_handshake_success, clientName), Toast.LENGTH_SHORT).show()
                updateMasterClientConnectionUi()
                dismissMasterPairingDialog()
            }
        }
        server.onClientLeft = { clientName, reason ->
            runOnUiThread {
                Log.i(TAG, "Client $clientName verliet de master-sessie: $reason")
                updateMasterClientConnectionUi()
                updateMasterPairingDialogStatus()
            }
        }
        server.onTilesSnapshot = { buildTileSyncItems() }
    }

    private fun bindClientRuntimeCallbacks(connector: ClientConnector) {
        connector.onTileSyncReceived = { tiles ->
            runOnUiThread { applyTileSync(tiles) }
        }
        connector.onObservationAcknowledged = { clientEventId ->
            runOnUiThread {
                markClientObservationStateByEventId(clientEventId, ObservationDeliveryState.RECEIVED)
                updateMasterClientConnectionUi()
            }
        }
        connector.onObservationRejected = { clientEventId, _ ->
            runOnUiThread {
                Toast.makeText(this, getString(R.string.mc_observation_retry_master), Toast.LENGTH_SHORT).show()
                markClientObservationStateByEventId(clientEventId, ObservationDeliveryState.REJECTED)
                updateMasterClientConnectionUi()
            }
        }
        connector.onSessionEnded = { _ ->
            runOnUiThread {
                Toast.makeText(this, getString(R.string.mc_status_session_ended), Toast.LENGTH_LONG).show()
                mcClientConnector?.stop()
                mcClientConnector = null
                mcEventQueue = null
                MasterClientRuntimeStore.clearClientRuntime(stopClient = false)
                MasterClientRuntimeStore.clearPreserveAcrossTellings()
                MasterClientPrefs.clearSession(this)
                updateMasterClientConnectionUi()
            }
        }
    }

    private fun handleMasterClientPressed() {
        val mode = MasterClientPrefs.getMode(this)
        when {
            mcClientConnector != null || clientModeLocked -> beginClientPairingFlow()
            mcMasterServer != null || mode == MasterClientPrefs.MODE_MASTER -> prepareMasterMode()
            else -> showMasterClientRoleChooser()
        }
    }

    private fun handleShowMasterQrPressed() {
        val mode = MasterClientPrefs.getMode(this)
        if (mode != MasterClientPrefs.MODE_MASTER && mcMasterServer == null) {
            Toast.makeText(this, getString(R.string.mc_qr_only_for_master), Toast.LENGTH_SHORT).show()
            return
        }

        startMasterServerOnDemand {
            showMasterPairingDialog()
        }
    }

    private fun showMasterClientRoleChooser() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.mc_dialog_choose_role_title)
            .setMessage(R.string.mc_dialog_choose_role_message)
            .setPositiveButton(R.string.mc_dialog_choose_master) { _, _ ->
                MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_MASTER)
                updateMasterClientConnectionUi()
                prepareMasterMode()
            }
            .setNegativeButton(R.string.mc_dialog_choose_client) { _, _ ->
                beginClientPairingFlow()
            }
            .setNeutralButton(R.string.mc_dialog_choose_cancel, null)
            .create()
        DialogStyler.apply(dialog)
        dialog.show()
    }

    private fun beginClientPairingFlow() {
        clientModeLocked = true
        ensureClientMode()
        launchPairingQrScan()
    }

    private fun prepareMasterMode() {
        clientModeLocked = false
        MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_MASTER)
        if (!McNetworkUtils.isWifiTransportActive(this)) {
            Toast.makeText(this, getString(R.string.mc_existing_wifi_required_master), Toast.LENGTH_LONG).show()
            updateMasterClientConnectionUi()
            return
        }

        startMasterServerOnDemand {
            cacheCurrentMasterConnectionDetails()
            Toast.makeText(this, getString(R.string.mc_master_network_ready_existing_wifi), Toast.LENGTH_SHORT).show()
            updateMasterClientConnectionUi()
        }
    }

    private fun ensureClientWifiReady(): Boolean {
        if (McNetworkUtils.isWifiTransportActive(this)) return true
        Toast.makeText(this, getString(R.string.mc_existing_wifi_required_client), Toast.LENGTH_LONG).show()
        updateMasterClientConnectionUi()
        return false
    }

    private fun handleClientStartIntent() {
        val rawPayload = intent?.getStringExtra(EXTRA_CLIENT_QR_PAYLOAD)?.trim().orEmpty()
        if (rawPayload.isBlank()) return

        intent?.removeExtra(EXTRA_CLIENT_QR_PAYLOAD)
        val payload = McQrPayloadCodec.decode(rawPayload)
        if (payload == null) {
            Toast.makeText(this, getString(R.string.mc_pairing_qr_invalid), Toast.LENGTH_SHORT).show()
            return
        }

        handleClientQrPayload(payload)
    }

    private fun handleClientQrPayload(payload: McQrPayload) {
        clientModeLocked = true
        MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_CLIENT)
        MasterClientPrefs.setMasterIp(this, payload.ip)
        MasterClientPrefs.setMasterPort(this, payload.port)
        MasterClientPrefs.setBootstrapSession(this, payload.session)

        ensureClientMode()
        pendingClientConnectionPayload = payload
        if (!ensureClientWifiReady()) {
            return
        }

        pendingClientConnectionPayload = null
        connectClientToMaster(payload.ip, payload.session)
    }

    private fun ensureClientMode() {
        clientModeLocked = true
        val storedConnector = MasterClientRuntimeStore.getClientConnector()
        val storedQueue = MasterClientRuntimeStore.getClientEventQueue()
        if (storedConnector != null && storedQueue != null) {
            mcClientConnector = storedConnector
            mcEventQueue = storedQueue
            bindClientRuntimeCallbacks(storedConnector)
            MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_CLIENT)
            updateMasterClientConnectionUi()
            return
        }

        if (mcClientConnector != null) {
            bindClientRuntimeCallbacks(mcClientConnector!!)
            MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_CLIENT)
            updateMasterClientConnectionUi()
            return
        }

        val queue = ClientEventQueue(applicationContext)
        val connector = ClientConnector(applicationContext, queue)
        mcEventQueue = queue
        mcClientConnector = connector
        MasterClientRuntimeStore.storeClientRuntime(connector, queue)
        MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_CLIENT)

        bindClientRuntimeCallbacks(connector)

        lifecycleScope.launch {
            connector.state.collect { state ->
                runOnUiThread {
                    if (state == ClientConnector.State.PAIRED && lastObservedClientState != ClientConnector.State.PAIRED) {
                        Toast.makeText(this@TellingScherm, getString(R.string.mc_client_handshake_success), Toast.LENGTH_SHORT).show()
                    }
                    lastObservedClientState = state
                    updateMasterClientConnectionUi()
                }
            }
        }

        updateMasterClientConnectionUi()
    }

    private fun launchPairingQrScan() {
        val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }

        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setBeepEnabled(false)
            setOrientationLocked(true)
            setPrompt(getString(R.string.mc_pairing_scan_qr))
        }
        qrScanLauncher.launch(options)
    }

    private fun promptForClientIdentity(onConfirmed: () -> Unit) {
        val input = EditText(this).apply {
            hint = getString(R.string.mc_client_identity_hint)
            setSingleLine(true)
            setText(MasterClientPrefs.getClientAlias(this@TellingScherm))
            setSelection(text?.length ?: 0)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.mc_client_identity_title)
            .setMessage(R.string.mc_client_identity_message)
            .setView(input)
            .setPositiveButton(R.string.mc_client_identity_continue) { _, _ ->
                MasterClientPrefs.setClientAlias(this, input.text?.toString().orEmpty())
                onConfirmed()
            }
            .setNegativeButton(R.string.annuleer, null)
            .create()
        DialogStyler.apply(dialog)
        dialog.show()
    }

    private fun promoteCurrentTellingToMaster() {
        prepareMasterMode()
    }


    private fun startMasterServerOnDemand(onStarted: (() -> Unit)? = null) {
        val storedServer = MasterClientRuntimeStore.getMasterServer()
        val storedProcessor = MasterClientRuntimeStore.getMasterEventProcessor()
        val storedPairing = MasterClientRuntimeStore.getPairingManager()
        if (storedServer != null && storedProcessor != null && storedPairing != null) {
            mcPairingManager = storedPairing
            mcEventProcessor = storedProcessor
            mcMasterServer = storedServer
            bindMasterRuntimeCallbacks(storedServer, storedProcessor)
            MasterClientRuntimeStore.markPreserveAcrossTellings()
            cacheCurrentMasterConnectionDetails()
            updateMasterClientConnectionUi()
            onStarted?.invoke()
            return
        }

        if (mcMasterServer != null) {
            mcEventProcessor?.let { bindMasterRuntimeCallbacks(mcMasterServer!!, it) }
            updateMasterClientConnectionUi()
            onStarted?.invoke()
            return
        }

        try {
            val pairingManager = PairingManager()
            val eventProcessor = MasterEventProcessor()
            eventProcessor.onObservationReceived = { clientId, clientEventId, isUpdate, soortId, amount, aantalterug, tijdstip, geslacht, leeftijd, kleed, opmerkingen, recordPayload ->
                handleLiveClientEvent(
                    clientId = clientId,
                    clientEventId = clientEventId,
                    isUpdate = isUpdate,
                    soortId = soortId,
                    amount = amount,
                    aantalterug = aantalterug,
                    tijdstip = tijdstip,
                    geslacht = geslacht,
                    leeftijd = leeftijd,
                    kleed = kleed,
                    opmerkingen = opmerkingen,
                    recordPayload = recordPayload
                )
            }

            val server = MasterServer(
                context = applicationContext,
                pairingManager = pairingManager,
                eventProcessor = eventProcessor
            )
            server.onPairingRequest = { _, clientName -> requestClientApproval(clientName) }
            server.onClientConnected = { clientName ->
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.mc_master_handshake_success, clientName), Toast.LENGTH_SHORT).show()
                    updateMasterClientConnectionUi()
                    dismissMasterPairingDialog()
                }
            }
            server.onTilesSnapshot = { buildTileSyncItems() }
            server.start()

            mcPairingManager = pairingManager
            mcEventProcessor = eventProcessor
            mcMasterServer = server
            MasterClientRuntimeStore.storeMasterRuntime(server, pairingManager, eventProcessor)
            MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_MASTER)
            cacheCurrentMasterConnectionDetails()

            lifecycleScope.launch {
                server.connectedClients.collect {
                    runOnUiThread {
                        updateMasterClientConnectionUi()
                        updateMasterPairingDialogStatus()
                    }
                }
            }

            updateMasterClientConnectionUi()
            onStarted?.invoke()
        } catch (e: Exception) {
            Log.e(TAG, "startMasterServerOnDemand fout: ${e.message}", e)
            Toast.makeText(this, getString(R.string.mc_error_server_start, e.message ?: "Onbekende fout"), Toast.LENGTH_LONG).show()
            updateMasterClientConnectionUi()
        }
    }

    private suspend fun requestClientApproval(clientName: String): Boolean =
        suspendCancellableCoroutine { cont ->
            runOnUiThread {
                val dialog = AlertDialog.Builder(this)
                    .setTitle(R.string.mc_pairing_permission_title)
                    .setMessage(getString(R.string.mc_pairing_permission_message, clientName))
                    .setPositiveButton(R.string.mc_pairing_permission_allow) { _, _ ->
                        if (cont.isActive) cont.resume(true)
                    }
                    .setNegativeButton(R.string.mc_pairing_permission_deny) { _, _ ->
                        if (cont.isActive) cont.resume(false)
                    }
                    .setOnCancelListener {
                        if (cont.isActive) cont.resume(false)
                    }
                    .create()
                DialogStyler.apply(dialog)
                dialog.show()
            }
        }

    private fun updateMasterClientConnectionUi() {
        if (!::binding.isInitialized) return
        val mode = MasterClientPrefs.getMode(this)
        val clientState = mcClientConnector?.state?.value ?: lastObservedClientState
        val isClient = clientModeLocked || clientState == ClientConnector.State.CONNECTING || clientState == ClientConnector.State.PAIRED
        val isMaster = mode == MasterClientPrefs.MODE_MASTER || mcMasterServer != null
        val active = isMaster || isClient
        val tint = if (active) ContextCompat.getColor(this, R.color.vt5_green) else Color.parseColor("#808080")
        binding.btnMasterClientConnection?.setColorFilter(tint)
        binding.btnMasterClientConnection?.contentDescription = getString(
            if (active) R.string.mc_master_mode_active else R.string.mc_enable_master_mode
        )
        binding.btnShowMasterQr?.visibility = if (isMaster) View.VISIBLE else View.GONE
        binding.btnShowMasterQr?.setColorFilter(
            if (mcMasterServer != null) ContextCompat.getColor(this, R.color.vt5_green) else Color.parseColor("#808080")
        )
        val clientStopMode = isClientFlowLocked()
        binding.btnAfronden?.text = ""
        binding.btnAfronden?.contentDescription = getString(
            if (clientStopMode) R.string.telling_stop_icon_description else R.string.telling_finish_icon_description
        )
        binding.btnAfronden?.setIconResource(
            if (clientStopMode) R.drawable.ic_action_stop else R.drawable.ic_action_upload
        )
        binding.btnAfronden?.isEnabled = true
        binding.btnAfronden?.alpha = 1.0f

        val statusText = when {
            isMaster && !McNetworkUtils.isWifiTransportActive(this) -> getString(R.string.mc_existing_wifi_required_master_short)
            isMaster -> {
                val count = mcMasterServer?.connectedClients?.value?.size ?: 0
                if (count > 0) getString(R.string.mc_status_bar_master, count)
                else getString(R.string.mc_status_bar_master_no_clients)
            }
            isClient && pendingClientConnectionPayload != null && !McNetworkUtils.isWifiTransportActive(this) -> getString(R.string.mc_existing_wifi_required_client_short)
            clientState == ClientConnector.State.PAIRED -> {
                val pending = mcEventQueue?.totalUnacknowledged() ?: 0
                if (pending > 0) getString(R.string.mc_status_bar_client_pending, pending)
                else getString(R.string.mc_status_bar_client_connected)
            }
            clientState == ClientConnector.State.CONNECTING -> getString(R.string.mc_status_bar_client_connecting)
            clientState == ClientConnector.State.ERROR -> {
                val detail = mcClientConnector?.lastError?.value?.trim().orEmpty()
                if (detail.isBlank()) getString(R.string.mc_status_bar_client_error)
                else getString(R.string.mc_status_bar_client_error_detail, detail)
            }
            clientModeLocked -> getString(R.string.mc_existing_wifi_required_client_short)
            else -> ""
        }
        binding.tvMasterClientStatus?.text = statusText
        binding.tvMasterClientStatus?.visibility = if (statusText.isBlank()) View.GONE else View.VISIBLE
        updateMasterPairingDialogStatus()
    }

    private fun updateMasterPairingDialogStatus() {
        val target = masterPairingConnectedClientsView ?: return
        val clients = mcMasterServer?.connectedClients?.value.orEmpty().values.toList().sorted()
        target.text = if (clients.isEmpty()) {
            getString(R.string.mc_pairing_no_clients)
        } else {
            getString(R.string.mc_pairing_connected_clients_names, clients.joinToString(", "))
        }
    }

    private fun dismissMasterPairingDialog() {
        val dialog = masterPairingDialog
        if (dialog != null && dialog.isShowing) dialog.dismiss()
        masterPairingDialog = null
        masterPairingConnectedClientsView = null
    }

    private fun showMasterPairingDialog() {
        val server = mcMasterServer ?: run {
            Toast.makeText(this, getString(R.string.mc_error_no_telling), Toast.LENGTH_SHORT).show()
            return
        }

        if (!McNetworkUtils.isWifiTransportActive(this)) {
            Toast.makeText(this, getString(R.string.mc_existing_wifi_required_master), Toast.LENGTH_LONG).show()
            updateMasterClientConnectionUi()
            return
        }

        cacheCurrentMasterConnectionDetails()
        val masterIp = MasterClientPrefs.getMasterIp(this)
        if (masterIp.isBlank()) {
            Toast.makeText(this, getString(R.string.mc_pairing_master_no_ip), Toast.LENGTH_SHORT).show()
            return
        }

        val pairingManager = mcPairingManager
        val pairingSession = pairingManager?.getCurrentSessionId().orEmpty()
            .ifBlank { pairingManager?.openPairingSession().orEmpty() }
        if (pairingSession.isBlank()) {
            Toast.makeText(this, getString(R.string.mc_qr_generation_failed), Toast.LENGTH_SHORT).show()
            return
        }
        MasterClientPrefs.setBootstrapSession(this, pairingSession)
        dismissMasterPairingDialog()

        val dialogView = layoutInflater.inflate(R.layout.dialog_master_qr_codes, null)
        val ivPairingQr = dialogView.findViewById<ImageView>(R.id.ivPairingQr)
        val tvPairingInfo = dialogView.findViewById<TextView>(R.id.tvPairingQrInfo)
        val tvConnectedClients = dialogView.findViewById<TextView>(R.id.tvConnectedClients)
        val btnRefreshQr = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnRefreshQr)
        val btnClose = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnClose)

        updatePairingQrView(
            ivPairingQr = ivPairingQr,
            tvPairingInfo = tvPairingInfo,
            masterIp = masterIp,
            masterPort = server.port,
            bootstrapSession = pairingSession
        )

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .create()
        btnRefreshQr.setOnClickListener {
            val refreshedSession = pairingManager?.rotatePairingSession().orEmpty()
            if (refreshedSession.isBlank()) {
                Toast.makeText(this, getString(R.string.mc_qr_generation_failed), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MasterClientPrefs.setBootstrapSession(this, refreshedSession)
            updatePairingQrView(
                ivPairingQr = ivPairingQr,
                tvPairingInfo = tvPairingInfo,
                masterIp = masterIp,
                masterPort = server.port,
                bootstrapSession = refreshedSession
            )
        }
        btnClose.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (masterPairingDialog === dialog) {
                masterPairingDialog = null
                masterPairingConnectedClientsView = null
            }
        }
        masterPairingDialog = dialog
        masterPairingConnectedClientsView = tvConnectedClients
        updateMasterPairingDialogStatus()
        dialog.show()
        DialogStyler.apply(dialog)
    }

    private fun updatePairingQrView(
        ivPairingQr: ImageView,
        tvPairingInfo: android.widget.TextView,
        masterIp: String,
        masterPort: Int,
        bootstrapSession: String
    ) {
        when {
            masterIp.isBlank() -> {
                tvPairingInfo.text = getString(R.string.mc_pairing_master_no_ip)
                ivPairingQr.setImageDrawable(null)
            }
            bootstrapSession.isBlank() -> {
                tvPairingInfo.text = getString(R.string.mc_qr_generation_failed)
                ivPairingQr.setImageDrawable(null)
            }
            else -> {
                val payload = McQrPayload(
                    ip = masterIp,
                    port = masterPort,
                    session = bootstrapSession
                )
                val qrData = McQrPayloadCodec.encode(payload)
                val bitmap = BarcodeEncoder().encodeBitmap(qrData, com.google.zxing.BarcodeFormat.QR_CODE, 350, 350)
                ivPairingQr.setImageBitmap(bitmap)
                tvPairingInfo.text = getString(R.string.mc_pairing_qr_info_existing_wifi, masterIp, masterPort)
            }
        }
    }

    private fun showMasterWifiNetworkPicker() {
        prepareMasterMode()
    }

    private fun cacheCurrentMasterConnectionDetails() {
        MasterClientPrefs.setMasterIp(this, McNetworkUtils.getLocalIpv4().orEmpty())
        MasterClientPrefs.setMasterPort(this, mcMasterServer?.port ?: MasterClientPrefs.DEFAULT_PORT)
    }

    private fun connectClientToMaster(ip: String, bootstrapSession: String = "") {
        ensureClientMode()
        MasterClientPrefs.setMode(this, MasterClientPrefs.MODE_CLIENT)
        val connector = mcClientConnector ?: return
        if (ip.isBlank()) {
            Toast.makeText(this, getString(R.string.mc_error_no_ip), Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureClientWifiReady()) {
            pendingClientConnectionPayload = McQrPayload(ip = ip, port = MasterClientPrefs.getMasterPort(this), session = bootstrapSession)
            return
        }

        MasterClientPrefs.setMasterIp(this, ip)
        MasterClientPrefs.setBootstrapSession(this, bootstrapSession)
        connector.setBootstrapSession(bootstrapSession)
        connector.start()
        updateMasterClientConnectionUi()
    }

    private fun buildTileSyncItems(): List<TileSyncItem> {
        return tegelBeheer.getTiles().map { tile ->
            TileSyncItem(
                soortid = tile.soortId,
                naam = tile.naam,
                countMain = tile.countMain,
                countReturn = tile.countReturn
            )
        }
    }

    private fun applyTileSync(items: List<TileSyncItem>) {
        val tiles = items.map {
            SoortTile(
                soortId = it.soortid,
                naam = it.naam,
                countMain = it.countMain,
                countReturn = it.countReturn
            )
        }.sortedBy { it.naam.lowercase() }

        tegelBeheer.setTiles(tiles)
        updateSelectedSpeciesMap()
        if (items.isNotEmpty()) {
            Toast.makeText(this, getString(R.string.mc_tile_sync_toast), Toast.LENGTH_SHORT).show()
        }
    }

    private fun broadcastTileSyncIfMaster(tiles: List<SoortTile>) {
        mcMasterServer?.broadcastTileSync(
            tiles.map {
                TileSyncItem(
                    soortid = it.soortId,
                    naam = it.naam,
                    countMain = it.countMain,
                    countReturn = it.countReturn
                )
            }
        )
    }

    private fun queueClientObservationIfNeeded(item: ServerTellingDataItem) {
        val connector = mcClientConnector ?: return
        if (mcMasterServer != null) return

        val clientEventId = connector.queueObservation(
            soortid = item.soortid,
            aantal = item.aantal.toIntOrNull() ?: 0,
            aantalterug = item.aantalterug.toIntOrNull() ?: 0,
            tijdstip = item.tijdstip.toLongOrNull() ?: (System.currentTimeMillis() / 1000L),
            geslacht = item.geslacht,
            leeftijd = item.leeftijd,
            kleed = item.kleed,
            opmerkingen = item.opmerkingen,
            recordPayload = encodeObservationRecordPayload(item)
        )

        if (!clientEventId.isNullOrBlank()) {
            mcClientEventIdByRecordId[item.idLocal] = clientEventId
            mcClientRecordIdByEvent[clientEventId] = item.idLocal
            persistClientEventMappings()
            updateClientFinalObservationRow(item, ObservationDeliveryState.PENDING)
            updateMasterClientConnectionUi()
        }
    }

    private fun queueClientObservationUpdateIfNeeded(item: ServerTellingDataItem) {
        val connector = mcClientConnector ?: return
        if (mcMasterServer != null) return

        val clientEventId = mcClientEventIdByRecordId[item.idLocal] ?: return
        connector.queueObservationUpdate(
            clientEventId = clientEventId,
            soortid = item.soortid,
            aantal = item.aantal.toIntOrNull() ?: 0,
            aantalterug = item.aantalterug.toIntOrNull() ?: 0,
            tijdstip = item.tijdstip.toLongOrNull() ?: (System.currentTimeMillis() / 1000L),
            geslacht = item.geslacht,
            leeftijd = item.leeftijd,
            kleed = item.kleed,
            opmerkingen = item.opmerkingen,
            recordPayload = encodeObservationRecordPayload(item)
        )
        updateClientFinalObservationRow(item, ObservationDeliveryState.PENDING)
    }

    private fun queueClientTileAnnouncementsIfNeeded(tiles: List<TellingSpeciesManager.AddedTileInfo>) {
        val connector = mcClientConnector ?: return
        if (mcMasterServer != null) return
        if (!isClientFlowLocked()) return

        tiles.asSequence()
            .filter { it.initialCount == 0 }
            .filter { it.soortId.isNotBlank() }
            .forEach { tile ->
                connector.queueObservation(
                    soortid = tile.soortId,
                    aantal = 0,
                    aantalterug = 0,
                    tijdstip = System.currentTimeMillis() / 1000L,
                    recordPayload = ""
                )
            }
        updateMasterClientConnectionUi()
    }

    private fun restoreClientEventMappings() {
        val raw = prefs.getString(KEY_CLIENT_EVENT_MAP_JSON, null) ?: return
        try {
            val json = org.json.JSONObject(raw)
            val keys = json.keys()
            while (keys.hasNext()) {
                val recordId = keys.next()
                val eventId = json.optString(recordId)
                if (recordId.isNotBlank() && eventId.isNotBlank()) {
                    mcClientEventIdByRecordId[recordId] = eventId
                    mcClientRecordIdByEvent[eventId] = recordId
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Kon client event mapping niet herstellen: ${e.message}", e)
        }
    }

    private fun persistClientEventMappings() {
        try {
            val json = org.json.JSONObject()
            mcClientEventIdByRecordId.forEach { (recordId, eventId) ->
                json.put(recordId, eventId)
            }
            prefs.edit().putString(KEY_CLIENT_EVENT_MAP_JSON, json.toString()).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Kon client event mapping niet bewaren: ${e.message}", e)
        }
    }

    private fun encodeObservationRecordPayload(record: ServerTellingDataItem): String {
        return try {
            VT5App.json.encodeToString(ServerTellingDataItem.serializer(), record)
        } catch (ex: Exception) {
            Log.w(TAG, "Kon client record payload niet serialiseren: ${ex.message}", ex)
            ""
        }
    }

    private suspend fun handleLiveClientEvent(
        clientId: String,
        clientEventId: String,
        isUpdate: Boolean,
        soortId: String,
        amount: Int,
        aantalterug: Int,
        tijdstip: Long,
        geslacht: String,
        leeftijd: String,
        kleed: String,
        opmerkingen: String,
        recordPayload: String
    ) {
        val eventKey = "$clientId::$clientEventId"
        val clientLogPrefix = resolveClientLogPrefix(clientId)
        val payloadRecord = runCatching {
            VT5App.json.decodeFromString(ServerTellingDataItem.serializer(), recordPayload)
        }.getOrNull()
        val isTileAnnouncementOnly = payloadRecord == null && amount <= 0 && aantalterug <= 0

        withContext(Dispatchers.Main.immediate) {
            val existingIdLocal = mcClientRecordIdByEvent[eventKey]
            if (isUpdate && !existingIdLocal.isNullOrBlank()) {
                mcClientLogPrefixByRecordId[existingIdLocal] = clientLogPrefix
                applyClientRecordUpdate(clientId, eventKey, existingIdLocal, soortId, amount, aantalterug, tijdstip, geslacht, leeftijd, kleed, opmerkingen, recordPayload)
                return@withContext
            }

            if (isUpdate && existingIdLocal.isNullOrBlank()) {
                applyClientRecordUpdate(clientId, eventKey, null, soortId, amount, aantalterug, tijdstip, geslacht, leeftijd, kleed, opmerkingen, recordPayload)
                return@withContext
            }

            val displayName = resolveSpeciesName(soortId)
            val tileAdded = tegelBeheer.voegSoortToeIndienNodig(soortId, displayName, 0)
            if (tileAdded) {
                updateSelectedSpeciesMap()
            }

            if (isTileAnnouncementOnly) {
                return@withContext
            }

            val tellingId = prefs.getString("pref_telling_id", null) ?: return@withContext
            val idLocal = com.yvesds.vt5.features.network.DataUploader.getAndIncrementRecordId(this@TellingScherm, tellingId)
            val uploadTimestamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", resources.configuration.locales[0]).format(java.util.Date())
            val item = buildMasterClientRecord(
                idLocal = idLocal,
                tellingId = tellingId,
                fallbackSoortId = soortId,
                fallbackAmount = amount,
                fallbackAantalterug = aantalterug,
                fallbackTijdstip = tijdstip,
                fallbackGeslacht = geslacht,
                fallbackLeeftijd = leeftijd,
                fallbackKleed = kleed,
                fallbackOpmerkingen = opmerkingen,
                groupId = eventKey,
                uploadtijdstip = uploadTimestamp,
                payloadRecord = payloadRecord
            )

            addOrReplacePendingRecord(item)
            mcClientRecordIdByEvent[eventKey] = idLocal
            mcClientLogPrefixByRecordId[idLocal] = clientLogPrefix
            if ((item.aantal.toIntOrNull() ?: 0) > 0) {
                speciesManager.updateSoortCountInternal(item.soortid, item.aantal.toIntOrNull() ?: 0)
            }
            if ((item.aantalterug.toIntOrNull() ?: 0) > 0) {
                tegelBeheer.verhoogSoortAantalReturn(item.soortid, item.aantalterug.toIntOrNull() ?: 0)
            }
            upsertFinalObservationRow(buildFinalObservationRow(item, isClientOrigin = true, clientLogPrefix = clientLogPrefix))
            refreshDailyObservationOrdering()
        }
    }

    private suspend fun applyClientRecordUpdate(
        clientId: String,
        eventKey: String,
        idLocal: String?,
        soortId: String,
        amount: Int,
        aantalterug: Int,
        tijdstip: Long,
        geslacht: String,
        leeftijd: String,
        kleed: String,
        opmerkingen: String,
        recordPayload: String
    ) {
        val idx = synchronized(pendingRecords) {
            when {
                !idLocal.isNullOrBlank() -> pendingRecords.indexOfFirst { it.idLocal == idLocal || it.groupid == eventKey }
                else -> pendingRecords.indexOfFirst { it.groupid == eventKey }
            }
        }
        if (idx < 0) return

        val resolvedIdLocal = synchronized(pendingRecords) { pendingRecords[idx].idLocal }
        val clientLogPrefix = mcClientLogPrefixByRecordId[resolvedIdLocal]
            ?: resolveClientLogPrefix(clientId).also { mcClientLogPrefixByRecordId[resolvedIdLocal] = it }

        val existing = synchronized(pendingRecords) { pendingRecords[idx] }
        val payloadRecord = runCatching {
            VT5App.json.decodeFromString(ServerTellingDataItem.serializer(), recordPayload)
        }.getOrNull()
        val updated = mergeClientRecordUpdate(
            existing = existing,
            fallbackSoortId = soortId,
            fallbackAmount = amount,
            fallbackAantalterug = aantalterug,
            fallbackTijdstip = tijdstip,
            fallbackGeslacht = geslacht,
            fallbackLeeftijd = leeftijd,
            fallbackKleed = kleed,
            fallbackOpmerkingen = opmerkingen,
            payloadRecord = payloadRecord
        )

        synchronized(pendingRecords) { pendingRecords[idx] = updated }
        if (::viewModel.isInitialized) {
            viewModel.setPendingRecords(synchronized(pendingRecords) { pendingRecords.toList() })
        }
        val recordsSnapshot = synchronized(pendingRecords) { pendingRecords.toList() }
        ensureTilesExistForRecords(recordsSnapshot)
        tegelBeheer.recalculateCountsFromRecords(recordsSnapshot, currentPendingTileCounts())
        // persistEnvelopeAsync() // UITGESCHAKELD
        syncDailyTotalsRecord(updated)
        syncDailyObservationRecord(updated)

        if (hasClientAnnotationChanges(existing, updated) || existing.aantal != updated.aantal || existing.aantalterug != updated.aantalterug) {
            upsertFinalObservationRow(buildFinalObservationRow(updated, isClientOrigin = true, clientLogPrefix = clientLogPrefix))
        }
    }

    private fun buildFinalObservationRow(
        item: ServerTellingDataItem,
        deliveryState: ObservationDeliveryState = ObservationDeliveryState.NONE,
        isClientOrigin: Boolean = false,
        clientLogPrefix: String? = null
    ): SpeechLogRow {
        val name = resolveSpeciesName(item.soortid)
        val main = item.aantal.toIntOrNull() ?: 0
        val ret = item.aantalterug.toIntOrNull() ?: 0
        val local = item.lokaal.toIntOrNull() ?: 0
        val normalizedPrefix = clientLogPrefix?.trim().orEmpty().ifBlank {
            if (isClientOrigin) getString(R.string.mc_log_client_prefix).trim().removePrefix("[").removeSuffix("]") else ""
        }
        val prefix = normalizedPrefix.takeIf { it.isNotBlank() }?.let { "[$it] " } ?: ""
        val statusSuffix = when (deliveryState) {
            ObservationDeliveryState.PENDING -> " ⏳"
            ObservationDeliveryState.RECEIVED -> " ✅"
            ObservationDeliveryState.REJECTED -> " ❌"
            ObservationDeliveryState.NONE -> ""
        }
        val annotationSuffix = if (hasAnnotationData(item)) " 📝" else ""
        val display = when {
            main > 0 && ret <= 0 && local <= 0 -> "$prefix$name -> +$main$annotationSuffix$statusSuffix"
            main <= 0 && ret > 0 && local <= 0 -> "$prefix$name (tegenrichting) -> +$ret$annotationSuffix$statusSuffix"
            main <= 0 && ret <= 0 && local > 0 -> "$prefix$name (lokaal) -> +$local$annotationSuffix$statusSuffix"
            else -> {
                val parts = buildList {
                    if (main > 0) add("+$main")
                    if (ret > 0) add("+$ret terug")
                    if (local > 0) add("+$local lokaal")
                }
                val summary = if (parts.isNotEmpty()) parts.joinToString(" / ") else "+$main / +$ret"
                "$prefix$name -> $summary$annotationSuffix$statusSuffix"
            }
        }
        val isUploadedToServer = UploadedObservationStateStore.isCurrentRecordUploaded(
            context = this,
            tellingId = item.tellingid,
            record = item
        )
        return SpeechLogRow(
            ts = item.tijdstip.toLongOrNull() ?: (System.currentTimeMillis() / 1000L),
            tekst = display,
            bron = "final",
            isPending = deliveryState == ObservationDeliveryState.PENDING,
            recordLocalId = item.idLocal,
            rowKey = item.idLocal.ifBlank { item.groupid },
            deliveryState = deliveryState,
            isClientOrigin = normalizedPrefix.isNotBlank() || isClientOrigin,
            isUploadedToServer = isUploadedToServer
        )
    }

    private fun formatAutoAnnotationCount(item: ServerTellingDataItem): String {
        val main = item.aantal.toIntOrNull() ?: 0
        val ret = item.aantalterug.toIntOrNull() ?: 0
        val local = item.lokaal.toIntOrNull() ?: 0
        return when {
            local > 0 && main <= 0 && ret <= 0 -> "+$local (lokaal)"
            ret > 0 && main <= 0 && local <= 0 -> "+$ret (terug)"
            main > 0 && ret <= 0 && local <= 0 -> "+$main"
            else -> buildList {
                if (main > 0) add("+$main")
                if (ret > 0) add("+$ret terug")
                if (local > 0) add("+$local lokaal")
            }.joinToString(" / ").ifBlank { "+$main" }
        }
    }

    private fun hasAnnotationData(item: ServerTellingDataItem): Boolean {
        return item.leeftijd.isNotBlank() ||
            item.geslacht.isNotBlank() ||
            item.kleed.isNotBlank() ||
            item.location.isNotBlank() ||
            item.height.isNotBlank() ||
            item.sightingdirection.isNotBlank() ||
            item.opmerkingen.isNotBlank() ||
            item.markeren == "1" ||
            item.markerenlokaal == "1" ||
            item.teltype.isNotBlank()
    }

    private fun observeUploadedObservationState() {
        lifecycleScope.launch {
            UploadedObservationStateStore.updates().collect { changedTellingId ->
                val activeTellingId = prefs.getString("pref_telling_id", null).orEmpty()
                    .ifBlank { synchronized(pendingRecords) { pendingRecords.firstOrNull()?.tellingid }.orEmpty() }
                if (activeTellingId.isBlank() || activeTellingId != changedTellingId) return@collect
                refreshFinalObservationUploadMarkers()
            }
        }
    }

    private fun refreshFinalObservationUploadMarkers() {
        val recordsById = synchronized(pendingRecords) {
            pendingRecords
                .filter { it.idLocal.isNotBlank() }
                .associateBy { it.idLocal }
        }
        if (recordsById.isEmpty()) return

        val currentFinals = logManager.getFinals()
        if (currentFinals.isEmpty()) return

        val updatedFinals = currentFinals.map { existing ->
            val recordId = existing.recordLocalId.orEmpty()
            val record = recordsById[recordId] ?: return@map existing
            buildFinalObservationRow(
                item = record,
                deliveryState = existing.deliveryState,
                isClientOrigin = existing.isClientOrigin,
                clientLogPrefix = mcClientLogPrefixByRecordId[recordId] ?: extractClientLogPrefix(existing.tekst)
            )
        }

        if (updatedFinals == currentFinals) return

        logManager.setFinals(updatedFinals)
        val updatedPartials = logManager.getPartials()
        lifecycleScope.launch(Dispatchers.Main) {
            if (::viewModel.isInitialized) {
                viewModel.setFinals(updatedFinals)
                viewModel.setPartials(updatedPartials)
            } else {
                uiManager.updateFinals(updatedFinals)
                uiManager.updatePartials(updatedPartials)
            }
        }
    }

    private fun extractClientLogPrefix(displayText: String): String? {
        if (!displayText.startsWith("[")) return null
        val endIdx = displayText.indexOf("] ")
        if (endIdx <= 1) return null
        return displayText.substring(1, endIdx)
    }

    private fun resolveClientLogPrefix(clientId: String): String {
        return mcMasterServer?.getClientLogPrefix(clientId).orEmpty().ifBlank {
            "CL:${clientId.take(6)}"
        }
    }

    private fun updateClientFinalObservationRow(
        item: ServerTellingDataItem,
        deliveryState: ObservationDeliveryState = existingDeliveryStateForRecord(item.idLocal)
    ) {
        upsertFinalObservationRow(buildFinalObservationRow(item = item, deliveryState = deliveryState, isClientOrigin = false))
    }

    private fun existingDeliveryStateForRecord(recordLocalId: String): ObservationDeliveryState {
        return logManager.getFinals().firstOrNull { it.recordLocalId == recordLocalId }?.deliveryState
            ?: ObservationDeliveryState.NONE
    }

    private fun markClientObservationStateByEventId(eventId: String, state: ObservationDeliveryState) {
        val recordLocalId = mcClientRecordIdByEvent[eventId].orEmpty()
        if (recordLocalId.isBlank()) return
        val currentRecord = synchronized(pendingRecords) { pendingRecords.firstOrNull { it.idLocal == recordLocalId } }
        if (currentRecord != null) {
            updateClientFinalObservationRow(currentRecord, state)
            return
        }
        val existingRow = logManager.getFinals().firstOrNull { it.recordLocalId == recordLocalId } ?: return
        upsertFinalObservationRow(existingRow.copy(isPending = state == ObservationDeliveryState.PENDING, deliveryState = state))
    }

    private fun ensureTilesExistForRecords(records: List<ServerTellingDataItem>) {
        records.asSequence()
            .map { it.soortid }
            .filter { it.isNotBlank() }
            .distinct()
            .forEach { soortId ->
                tegelBeheer.voegSoortToeIndienNodig(soortId, resolveSpeciesName(soortId), 0)
            }
    }

    private fun resolveSpeciesName(soortId: String): String {
        tegelBeheer.findNaamBySoortId(soortId)?.let { return it }
        return runCatching {
            com.yvesds.vt5.features.serverdata.model.ServerDataCache.getCachedOrNull()?.speciesById?.get(soortId)?.soortnaam
        }.getOrNull().orEmpty().ifBlank { soortId }
    }

    private fun buildMasterClientRecord(
        idLocal: String,
        tellingId: String,
        fallbackSoortId: String,
        fallbackAmount: Int,
        fallbackAantalterug: Int,
        fallbackTijdstip: Long,
        fallbackGeslacht: String,
        fallbackLeeftijd: String,
        fallbackKleed: String,
        fallbackOpmerkingen: String,
        groupId: String,
        uploadtijdstip: String,
        payloadRecord: ServerTellingDataItem?
    ): ServerTellingDataItem {
        val source = payloadRecord
        val soortid = source?.soortid?.ifBlank { fallbackSoortId } ?: fallbackSoortId
        val aantal = source?.aantal?.ifBlank { fallbackAmount.toString() } ?: fallbackAmount.toString()
        val aantalterug = source?.aantalterug?.ifBlank { fallbackAantalterug.toString() } ?: fallbackAantalterug.toString()
        val lokaal = source?.lokaal ?: "0"
        return ServerTellingDataItem(
            idLocal = idLocal,
            tellingid = tellingId,
            soortid = soortid,
            aantal = aantal,
            richting = source?.richting ?: "",
            aantalterug = aantalterug,
            richtingterug = source?.richtingterug ?: "",
            sightingdirection = source?.sightingdirection ?: "",
            lokaal = lokaal,
            aantal_plus = source?.aantal_plus ?: "0",
            aantalterug_plus = source?.aantalterug_plus ?: "0",
            lokaal_plus = source?.lokaal_plus ?: "0",
            markeren = source?.markeren ?: "0",
            markerenlokaal = source?.markerenlokaal ?: "0",
            geslacht = source?.geslacht ?: fallbackGeslacht,
            leeftijd = source?.leeftijd ?: fallbackLeeftijd,
            kleed = source?.kleed ?: fallbackKleed,
            opmerkingen = source?.opmerkingen ?: fallbackOpmerkingen,
            trektype = source?.trektype ?: "",
            teltype = source?.teltype ?: "",
            location = source?.location ?: "",
            height = source?.height ?: "",
            tijdstip = source?.tijdstip?.ifBlank { fallbackTijdstip.toString() } ?: fallbackTijdstip.toString(),
            groupid = source?.groupid?.ifBlank { groupId } ?: groupId,
            uploadtijdstip = source?.uploadtijdstip?.ifBlank { uploadtijdstip } ?: uploadtijdstip,
            totaalaantal = source?.totaalaantal?.ifBlank { calculateObservationTotal(aantal, aantalterug, lokaal) }
                ?: calculateObservationTotal(aantal, aantalterug, lokaal)
        )
    }

    private fun mergeClientRecordUpdate(
        existing: ServerTellingDataItem,
        fallbackSoortId: String,
        fallbackAmount: Int,
        fallbackAantalterug: Int,
        fallbackTijdstip: Long,
        fallbackGeslacht: String,
        fallbackLeeftijd: String,
        fallbackKleed: String,
        fallbackOpmerkingen: String,
        payloadRecord: ServerTellingDataItem?
    ): ServerTellingDataItem {
        val source = payloadRecord
        val soortid = source?.soortid?.ifBlank { fallbackSoortId } ?: fallbackSoortId
        val aantal = source?.aantal?.ifBlank { fallbackAmount.toString() } ?: fallbackAmount.toString()
        val aantalterug = source?.aantalterug?.ifBlank { fallbackAantalterug.toString() } ?: fallbackAantalterug.toString()
        val lokaal = source?.lokaal ?: existing.lokaal
        return existing.copy(
            soortid = soortid,
            aantal = aantal,
            richting = source?.richting ?: existing.richting,
            aantalterug = aantalterug,
            richtingterug = source?.richtingterug ?: existing.richtingterug,
            sightingdirection = source?.sightingdirection ?: existing.sightingdirection,
            lokaal = lokaal,
            aantal_plus = source?.aantal_plus ?: existing.aantal_plus,
            aantalterug_plus = source?.aantalterug_plus ?: existing.aantalterug_plus,
            lokaal_plus = source?.lokaal_plus ?: existing.lokaal_plus,
            markeren = source?.markeren ?: existing.markeren,
            markerenlokaal = source?.markerenlokaal ?: existing.markerenlokaal,
            geslacht = source?.geslacht ?: fallbackGeslacht,
            leeftijd = source?.leeftijd ?: fallbackLeeftijd,
            kleed = source?.kleed ?: fallbackKleed,
            opmerkingen = source?.opmerkingen ?: fallbackOpmerkingen,
            trektype = source?.trektype ?: existing.trektype,
            teltype = source?.teltype ?: existing.teltype,
            location = source?.location ?: existing.location,
            height = source?.height ?: existing.height,
            tijdstip = source?.tijdstip?.ifBlank { fallbackTijdstip.toString() } ?: fallbackTijdstip.toString(),
            uploadtijdstip = source?.uploadtijdstip ?: existing.uploadtijdstip,
            totaalaantal = source?.totaalaantal?.ifBlank { calculateObservationTotal(aantal, aantalterug, lokaal) }
                ?: calculateObservationTotal(aantal, aantalterug, lokaal)
        )
    }

    private fun hasClientAnnotationChanges(existing: ServerTellingDataItem, updated: ServerTellingDataItem): Boolean {
        return existing.geslacht != updated.geslacht ||
            existing.leeftijd != updated.leeftijd ||
            existing.kleed != updated.kleed ||
            existing.opmerkingen != updated.opmerkingen ||
            existing.location != updated.location ||
            existing.height != updated.height ||
            existing.lokaal != updated.lokaal
    }

    private fun calculateObservationTotal(aantal: String, aantalterug: String, lokaal: String): String {
        return ((aantal.toIntOrNull() ?: 0) + (aantalterug.toIntOrNull() ?: 0) + (lokaal.toIntOrNull() ?: 0)).toString()
    }

    private fun refreshTileRows(sourceTiles: List<SoortTile>? = null) {
        if (!::tilesAdapter.isInitialized) return
        val tiles = sourceTiles ?: tegelBeheer.getTiles()
        val rows = tiles.map { tile ->
            val pendingMain = if (::tileTapAggregationManager.isInitialized) {
                tileTapAggregationManager.getPendingMainCount(tile.soortId)
            } else {
                0
            }
            SoortRow(
                soortId = tile.soortId,
                naam = tile.naam,
                countMain = tile.countMain,
                countReturn = tile.countReturn,
                pendingMainCount = pendingMain
            )
        }
        if (::viewModel.isInitialized) {
            viewModel.setTiles(rows)
        } else {
            tilesAdapter.submitList(rows)
        }
        broadcastTileSyncIfMaster(tiles)
    }

    private fun currentPendingTileCounts(): Map<String, Int> {
        return if (::tileTapAggregationManager.isInitialized) {
            tileTapAggregationManager.getAllPendingMainCounts()
        } else {
            emptyMap()
        }
    }

    private fun updatePendingRecordStateAndDailyStores(item: ServerTellingDataItem) {
        synchronized(pendingRecords) {
            val index = pendingRecords.indexOfFirst { it.idLocal == item.idLocal }
            if (index >= 0) {
                pendingRecords[index] = item
            } else {
                pendingRecords.add(item)
            }
            if (::viewModel.isInitialized) {
                viewModel.setPendingRecords(pendingRecords.toList())
            }
        }
        syncDailyTotalsRecord(item)
        syncDailyObservationRecord(item, refreshOrder = false)
    }

    private fun addOrReplacePendingRecord(item: ServerTellingDataItem) {
        updatePendingRecordStateAndDailyStores(item)

        // Room shadow write op appScope + NonCancellable zodat sluiten/rotatie nooit een write afbreekt
        val appContext = applicationContext
        VT5App.appScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                hybridRepository.saveWaarnemingToRoom(item, force = true)
                markSessionEditedInRoomSuspend(appContext)
            }
        }
    }

    private suspend fun addOrReplacePendingRecordAndSave(item: ServerTellingDataItem) {
        updatePendingRecordStateAndDailyStores(item)

        val appContext = applicationContext
        withContext(Dispatchers.IO + NonCancellable) {
            hybridRepository.saveWaarnemingToRoom(item, force = true)
            markSessionEditedInRoomSuspend(appContext)
        }
    }

    private suspend fun markSessionEditedInRoomSuspend(appContext: Context) {
        if (!historicalReopenSession) return
        val tellingId = prefs.getString("pref_telling_id", null).orEmpty()
        if (tellingId.isBlank()) return

        withContext(Dispatchers.IO + NonCancellable) {
            runCatching {
                val dao = VoiceTallyDatabase.getDatabase(appContext).tellingDao()
                val header = dao.getHeader(tellingId) ?: return@withContext
                val records = dao.getWaarnemingenList(tellingId)
                hybridRepository.saveHeaderToRoom(
                    envelope = header.toServerEnvelope(records),
                    status = "edited",
                    force = true
                )
            }.onFailure { ex ->
                Log.w(TAG, "Failed to mark session as edited in Room: ${ex.message}", ex)
            }
        }
    }

    private fun scheduleDebouncedEnvelopePersist() {
        envelopeDebounceJob?.cancel()
        envelopeDebounceJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(envelopeDebounceMs.milliseconds)
            flushEnvelopeSnapshotNow()
        }
    }

    private suspend fun flushEnvelopeSnapshotNow() = withContext(Dispatchers.IO + NonCancellable) {
        envelopePersistMutex.withLock {
            try {
                val records = synchronized(pendingRecords) { pendingRecords.toList() }
                    .ifEmpty {
                        if (::viewModel.isInitialized) {
                            viewModel.pendingRecords.value.ifEmpty {
                                viewModel.activeEnvelope.value?.data.orEmpty()
                            }
                        } else {
                            emptyList()
                        }
                    }
                if (records.isNotEmpty()) {
                    envelopePersistence.saveEnvelopeWithRecords(records)
                }
            } catch (ex: Exception) {
                Log.w(TAG, "Envelope persistence failed: ${ex.message}", ex)
            }
        }
    }

    private suspend fun backupObservationRecord(item: ServerTellingDataItem) {
        withContext(Dispatchers.IO) {
            try {
                backupManager.writeRecordBackupSaf(item.tellingid, item)
                    ?: backupManager.writeRecordBackupInternal(item.tellingid, item)
            } catch (ex: Exception) {
                Log.w(TAG, "Record backup failed during tile tap aggregation: ${ex.message}", ex)
            }
        }
    }

    private suspend fun commitTileTapAggregate(
        aggregate: TileTapAggregationManager.PendingAggregate,
        finalizedAtEpochSeconds: Long
    ) {
        if (!isDestroyed) {
            runCatching {
                withContext(Dispatchers.Main.immediate) {
                    if (!isDestroyed) {
                        removeFinalObservationRowByKey(aggregate.pendingKey)
                    }
                }
            }
        }

        val record = speciesManager.buildObservationRecord(
            soortId = aggregate.speciesId,
            amountMain = aggregate.totalMainCount,
            amountReturn = 0,
            explicitTimestampSeconds = finalizedAtEpochSeconds
        )

        if (record != null) {
            addOrReplacePendingRecordAndSave(record)
            
            if (AutoAnnotationConfigManager.isAutoAnnotate(record.soortid)) {
                val displayName = resolveSpeciesName(record.soortid)
                val countDisplay = formatAutoAnnotationCount(record)
                annotationHandler.enqueueAutoAnnotation(record.idLocal, "$displayName $countDisplay")
            }
            
            backupObservationRecord(record)
            queueClientObservationIfNeeded(record)
            val deliveryState = if (isClientFlowLocked()) {
                ObservationDeliveryState.PENDING
            } else {
                ObservationDeliveryState.NONE
            }
            if (!isDestroyed) {
                runCatching {
                    withContext(Dispatchers.Main.immediate) {
                        if (!isDestroyed) {
                            updateClientFinalObservationRow(record, deliveryState)
                        }
                    }
                }
            }
        } else if (!isDestroyed) {
            runCatching {
                withContext(Dispatchers.Main.immediate) {
                    if (!isDestroyed) {
                        addLog("Gegroepeerde tegelwaarneming kon niet als record opgeslagen worden", "systeem")
                    }
                }
            }
        }

        if (record == null) {
            if (!isDestroyed) {
                runCatching {
                    withContext(Dispatchers.Main.immediate) {
                        if (!isDestroyed) {
                            upsertFinalObservationRow(
                                SpeechLogRow(
                                    ts = finalizedAtEpochSeconds,
                                    tekst = "${aggregate.displayName} -> +${aggregate.totalMainCount}",
                                    bron = "final",
                                    isPending = false,
                                    rowKey = aggregate.pendingKey
                                )
                            )
                            refreshTileRows()
                        }
                    }
                }
            }
            return
        }
        if (!isFinishing && !isDestroyed) {
            runCatching {
                withContext(Dispatchers.Main.immediate) {
                    if (!isFinishing && !isDestroyed) {
                        refreshDailyObservationOrdering()
                    }
                }
            }
        }
    }
}
