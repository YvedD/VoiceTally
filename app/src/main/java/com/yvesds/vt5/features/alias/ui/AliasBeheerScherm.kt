package com.yvesds.vt5.features.alias.ui

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.yvesds.vt5.R
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.FloatingInfoDialog
import com.yvesds.vt5.features.alias.AliasManager
import com.yvesds.vt5.features.alias.AliasMaster
import com.yvesds.vt5.features.alias.SPECIES_ID_DIR_RETURN
import com.yvesds.vt5.features.alias.SpeciesEntry
import com.yvesds.vt5.features.alias.helpers.AliasMasterIO
import com.yvesds.vt5.features.alias.helpers.AliasTrainingParser
import com.yvesds.vt5.features.alias.helpers.MissedUtteranceAnalyzer
import com.yvesds.vt5.features.recent.RecentSpeciesStore
import com.yvesds.vt5.features.speech.SpeechRecognitionManager
import com.yvesds.vt5.features.speech.VolumeKeyHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * AliasBeheerScherm (Alias Studio):
 * - Spraakgestuurde Alias-Trainer met doorlopende inspreek-lus per gekozen soort
 * - Live parsing, fonetische preview en conflictafhandeling (incl. verplaatsen van user-aliassen)
 * - Eenvoudig wissen van oude/foute eigen verhaspelingen via chips
 * - Tab "Gemist in veld" gevoed uit recente match_logs
 * - Atomaire synchronisatie naar JSON, CBOR, interne cache én VT5BIN10 (.bin)
 * - Floating Information Screen als snelgids voor nieuwe gebruikers
 */
class AliasBeheerScherm : AppCompatActivity() {

    companion object {
        private const val PREFS_STUDIO = "alias_studio_prefs"
        private const val KEY_HIDE_WELCOME_INFO = "hide_welcome_info_v1"
        private const val PREFS_VT5 = "vt5_prefs"
        private const val PREF_ASR_SILENCE_MS = "pref_asr_silence_ms"
        private const val DEFAULT_SILENCE_MS = 1500
    }

    private enum class ActiveTab { TRAINER, MISSED }
    private enum class SpeciesFilter { RECENT, USER_ALIASES, DIRECTION, ALL }

    // Views - header & tabs
    private lateinit var progressBar: ProgressBar
    private lateinit var btnTabTrainer: MaterialButton
    private lateinit var btnTabMissed: MaterialButton
    private lateinit var containerTrainerTab: View
    private lateinit var containerMissedTab: View

    // Views - species picker
    private lateinit var containerSpeciesPicker: View
    private lateinit var searchInput: EditText
    private lateinit var btnFilterRecent: MaterialButton
    private lateinit var btnFilterUser: MaterialButton
    private lateinit var btnFilterDirection: MaterialButton
    private lateinit var btnFilterAll: MaterialButton
    private lateinit var recyclerViewSpecies: RecyclerView

    // Views - trainer workspace
    private lateinit var containerTrainerWorkspace: View
    private lateinit var tvWorkspaceEmptyPrompt: TextView
    private lateinit var layoutActiveSpeciesContent: View
    private lateinit var tvSelectedSpeciesName: TextView
    private lateinit var tvSelectedSpeciesMeta: TextView
    private lateinit var btnChangeSpecies: MaterialButton
    private lateinit var btnSpeakAlias: MaterialButton
    private lateinit var tvSpeechFeedback: TextView
    private lateinit var tvCandidatesHeader: TextView
    private lateinit var containerCandidates: LinearLayout
    private lateinit var etManualAlias: EditText
    private lateinit var btnAddManualAlias: MaterialButton
    private lateinit var tvNoUserAliases: TextView
    private lateinit var chipGroupUserAliases: ChipGroup
    private lateinit var tvSeedAliases: TextView

    // Views - missed tab
    private lateinit var tvMissedEmpty: TextView
    private lateinit var recyclerViewMissed: RecyclerView
    private lateinit var btnRestoreDismissed: MaterialButton

    // Adapters & helpers
    private lateinit var speciesAdapter: SpeciesAliasAdapter
    private lateinit var missedAdapter: MissedUtteranceAdapter
    private val saf by lazy { SaFStorageHelper(this) }

    // Speech
    private var speechManager: SpeechRecognitionManager? = null
    private var volumeKeyHandler: VolumeKeyHandler? = null
    private var pendingStartSpeechAfterPermission = false

    // State
    private var isTwoPane = false
    private var activeTab = ActiveTab.TRAINER
    private var activeFilter = SpeciesFilter.RECENT
    private var currentMaster: AliasMaster? = null
    private var allSpecies: List<SpeciesEntry> = emptyList()
    private var filteredSpecies: List<SpeciesEntry> = emptyList()
    private var recentSpeciesOrder: Map<String, Int> = emptyMap()
    private var selectedSpeciesId: String? = null
    private var missedUtterances: List<MissedUtteranceAnalyzer.MissedUtterance> = emptyList()
    private var lastCandidates: List<AliasTrainingParser.EvaluatedCandidate> = emptyList()
    private var isBusySaving = false
    private var lastVoiceToggleAtMs = 0L

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (pendingStartSpeechAfterPermission) {
                pendingStartSpeechAfterPermission = false
                startVoiceInput()
            }
        } else {
            pendingStartSpeechAfterPermission = false
            Toast.makeText(this, getString(R.string.alias_studio_mic_permission_needed), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_alias_beheer)

        bindViews()
        isTwoPane = containerTrainerTab is LinearLayout
        setupListeners()
        setupSpeechRecognition()
        setupBackNavigation()

        loadMasterAndMissed(initialLoad = true)
        maybeShowFirstTimeInfoDialog()
    }

    override fun onResume() {
        super.onResume()
        runCatching { volumeKeyHandler?.register() }
    }

    override fun onPause() {
        super.onPause()
        runCatching { volumeKeyHandler?.unregister() }
        speechManager?.stopListening()
    }

    override fun onDestroy() {
        runCatching { volumeKeyHandler?.unregister() }
        runCatching { speechManager?.destroy() }
        speechManager = null
        volumeKeyHandler = null
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val vk = volumeKeyHandler
        if (vk != null &&
            vk.isVolumeUpEvent(keyCode) &&
            activeTab == ActiveTab.TRAINER &&
            selectedSpeciesId != null
        ) {
            toggleVoiceInput()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun bindViews() {
        progressBar = findViewById(R.id.progressBar)
        btnTabTrainer = findViewById(R.id.btnTabTrainer)
        btnTabMissed = findViewById(R.id.btnTabMissed)
        containerTrainerTab = findViewById(R.id.containerTrainerTab)
        containerMissedTab = findViewById(R.id.containerMissedTab)

        containerSpeciesPicker = findViewById(R.id.containerSpeciesPicker)
        searchInput = findViewById(R.id.etSearch)
        btnFilterRecent = findViewById(R.id.btnFilterRecent)
        btnFilterUser = findViewById(R.id.btnFilterUser)
        btnFilterDirection = findViewById(R.id.btnFilterDirection)
        btnFilterAll = findViewById(R.id.btnFilterAll)
        recyclerViewSpecies = findViewById(R.id.recyclerViewSpecies)

        containerTrainerWorkspace = findViewById(R.id.containerTrainerWorkspace)
        tvWorkspaceEmptyPrompt = findViewById(R.id.tvWorkspaceEmptyPrompt)
        layoutActiveSpeciesContent = findViewById(R.id.layoutActiveSpeciesContent)
        tvSelectedSpeciesName = findViewById(R.id.tvSelectedSpeciesName)
        tvSelectedSpeciesMeta = findViewById(R.id.tvSelectedSpeciesMeta)
        btnChangeSpecies = findViewById(R.id.btnChangeSpecies)
        btnSpeakAlias = findViewById(R.id.btnSpeakAlias)
        tvSpeechFeedback = findViewById(R.id.tvSpeechFeedback)
        tvCandidatesHeader = findViewById(R.id.tvCandidatesHeader)
        containerCandidates = findViewById(R.id.containerCandidates)
        etManualAlias = findViewById(R.id.etManualAlias)
        btnAddManualAlias = findViewById(R.id.btnAddManualAlias)
        tvNoUserAliases = findViewById(R.id.tvNoUserAliases)
        chipGroupUserAliases = findViewById(R.id.chipGroupUserAliases)
        tvSeedAliases = findViewById(R.id.tvSeedAliases)

        tvMissedEmpty = findViewById(R.id.tvMissedEmpty)
        recyclerViewMissed = findViewById(R.id.recyclerViewMissed)
        btnRestoreDismissed = findViewById(R.id.btnRestoreDismissed)

        speciesAdapter = SpeciesAliasAdapter()
        recyclerViewSpecies.layoutManager = LinearLayoutManager(this)
        recyclerViewSpecies.adapter = speciesAdapter

        missedAdapter = MissedUtteranceAdapter()
        recyclerViewMissed.layoutManager = LinearLayoutManager(this)
        recyclerViewMissed.adapter = missedAdapter
    }

    private fun setupListeners() {
        findViewById<MaterialButton>(R.id.btnTerug).setOnClickListener { handleBackAction() }
        findViewById<MaterialButton>(R.id.btnRefresh).setOnClickListener { loadMasterAndMissed(initialLoad = false) }
        findViewById<ImageView>(R.id.btnInfoAliasStudio).setOnClickListener { showInfoDialog(isAutomatic = false) }

        btnTabTrainer.setOnClickListener { switchTab(ActiveTab.TRAINER) }
        btnTabMissed.setOnClickListener { switchTab(ActiveTab.MISSED) }

        btnFilterRecent.setOnClickListener { setSpeciesFilter(SpeciesFilter.RECENT) }
        btnFilterUser.setOnClickListener { setSpeciesFilter(SpeciesFilter.USER_ALIASES) }
        btnFilterDirection.setOnClickListener { setSpeciesFilter(SpeciesFilter.DIRECTION) }
        btnFilterAll.setOnClickListener { setSpeciesFilter(SpeciesFilter.ALL) }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                applyFilter()
            }
        })

        btnChangeSpecies.setOnClickListener {
            speechManager?.stopListening()
            selectedSpeciesId = null
            lastCandidates = emptyList()
            renderTrainerPaneVisibility()
            speciesAdapter.notifyDataSetChanged()
        }

        btnSpeakAlias.setOnClickListener { toggleVoiceInput() }

        btnAddManualAlias.setOnClickListener { submitManualAlias() }
        etManualAlias.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitManualAlias()
                true
            } else {
                false
            }
        }

        btnRestoreDismissed.setOnClickListener {
            MissedUtteranceAnalyzer.clearDismissed(this)
            refreshMissedUtterances()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackAction()
            }
        })
    }

    private fun handleBackAction() {
        if (activeTab == ActiveTab.MISSED) {
            switchTab(ActiveTab.TRAINER)
            return
        }
        if (!isTwoPane && selectedSpeciesId != null) {
            speechManager?.stopListening()
            selectedSpeciesId = null
            lastCandidates = emptyList()
            renderTrainerPaneVisibility()
            speciesAdapter.notifyDataSetChanged()
            return
        }
        finish()
    }

    private fun setupSpeechRecognition() {
        val mgr = SpeechRecognitionManager(this)
        mgr.initialize()

        val prefs = getSharedPreferences(PREFS_VT5, MODE_PRIVATE)
        val savedSilenceMs = prefs.getInt(PREF_ASR_SILENCE_MS, DEFAULT_SILENCE_MS)
        mgr.setSilenceStopMillis(maxOf(savedSilenceMs, DEFAULT_SILENCE_MS).toLong())

        mgr.setOnListeningStateListener { state ->
            runOnUiThread { updateMicButtonForState(state) }
        }

        mgr.setOnErrorListener { _, message ->
            runOnUiThread {
                updateMicButtonForState(SpeechRecognitionManager.ListeningState.IDLE)
                tvSpeechFeedback.text = getString(R.string.alias_studio_speech_error, message)
                tvSpeechFeedback.setTextColor(ContextCompat.getColor(this, R.color.vt5_orange))
            }
        }

        mgr.setOnHypothesesListener { hypotheses, partials ->
            val topRaw = hypotheses.firstOrNull()?.first.orEmpty()
            handleSpokenHypotheses(topRaw, hypotheses, partials)
        }

        speechManager = mgr

        val vk = VolumeKeyHandler(this)
        vk.setOnVolumeUpListener {
            if (activeTab == ActiveTab.TRAINER && selectedSpeciesId != null) {
                runOnUiThread { toggleVoiceInput() }
            }
        }
        volumeKeyHandler = vk
    }

    private fun maybeShowFirstTimeInfoDialog() {
        val prefs = getSharedPreferences(PREFS_STUDIO, MODE_PRIVATE)
        val hideAuto = prefs.getBoolean(KEY_HIDE_WELCOME_INFO, false)
        if (!hideAuto) {
            showInfoDialog(isAutomatic = true)
        }
    }

    private fun showInfoDialog(isAutomatic: Boolean) {
        val prefs = getSharedPreferences(PREFS_STUDIO, MODE_PRIVATE)
        val initialHide = prefs.getBoolean(KEY_HIDE_WELCOME_INFO, false)

        FloatingInfoDialog.show(
            context = this,
            title = getString(R.string.alias_info_title),
            bodyText = getString(R.string.alias_info_body),
            iconResId = R.drawable.ic_info_circle_exclamation,
            headerDrawableResId = R.drawable.kraanvogels_bckgrnd,
            closeButtonText = getString(R.string.sluiten),
            showDontShowAgainOption = isAutomatic || initialHide,
            dontShowAgainText = getString(R.string.alias_studio_info_dont_show),
            initialDontShowAgainChecked = initialHide,
            onDontShowAgainChecked = { checked ->
                prefs.edit { putBoolean(KEY_HIDE_WELCOME_INFO, checked) }
            }
        )
    }

    private fun loadMasterAndMissed(initialLoad: Boolean) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val vt5 = saf.getVt5DirIfExists()
            if (vt5 == null) {
                progressBar.visibility = View.GONE
                Toast.makeText(this@AliasBeheerScherm, getString(R.string.alias_beheer_error_no_saf), Toast.LENGTH_LONG).show()
                return@launch
            }

            val loadedMaster = withContext(Dispatchers.IO) {
                val raw = AliasMasterIO.readMasterFromAssets(this@AliasBeheerScherm, vt5)
                    ?: AliasMasterIO.readMasterFromBinaries(this@AliasBeheerScherm, vt5)
                raw?.let { AliasManager.ensureDirectionSpecies(it) }
            }

            if (loadedMaster == null) {
                progressBar.visibility = View.GONE
                Toast.makeText(this@AliasBeheerScherm, getString(R.string.alias_beheer_error_no_master), Toast.LENGTH_LONG).show()
                return@launch
            }

            // Ensure matcher index is warm for live phonetic evaluation
            withContext(Dispatchers.IO) {
                runCatching { AliasManager.ensureIndexLoadedSuspend(this@AliasBeheerScherm, saf) }
            }

            val recentIds = withContext(Dispatchers.IO) {
                RecentSpeciesStore.getRecentSpeciesIds30Days(this@AliasBeheerScherm)
            }
            recentSpeciesOrder = recentIds.withIndex().associate { (idx, id) -> id to idx }

            applyLoadedMaster(loadedMaster)

            if (initialLoad && recentSpeciesOrder.isEmpty()) {
                activeFilter = SpeciesFilter.ALL
            }
            updateFilterButtonsUi()
            applyFilter()
            renderTrainerPaneVisibility()
            renderSelectedSpeciesWorkspace()

            refreshMissedUtterances()
            progressBar.visibility = View.GONE
        }
    }

    private fun applyLoadedMaster(master: AliasMaster) {
        currentMaster = master
        allSpecies = master.species.sortedBy { it.canonical.lowercase() }
    }

    private fun refreshMissedUtterances() {
        lifecycleScope.launch {
            val list = MissedUtteranceAnalyzer.loadMissedUtterances(
                context = this@AliasBeheerScherm,
                saf = saf,
                master = currentMaster
            )
            missedUtterances = list
            missedAdapter.notifyDataSetChanged()

            btnTabMissed.text = if (list.isEmpty()) {
                getString(R.string.alias_studio_tab_missed)
            } else {
                getString(R.string.alias_studio_tab_missed_count, list.size)
            }

            tvMissedEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            recyclerViewMissed.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE

            val dismissedCount = MissedUtteranceAnalyzer.getDismissedCount(this@AliasBeheerScherm)
            if (dismissedCount > 0) {
                btnRestoreDismissed.visibility = View.VISIBLE
                btnRestoreDismissed.text = getString(R.string.alias_studio_missed_restore, dismissedCount)
            } else {
                btnRestoreDismissed.visibility = View.GONE
            }
        }
    }

    private fun switchTab(tab: ActiveTab) {
        if (activeTab == tab) return
        if (tab != ActiveTab.TRAINER) {
            speechManager?.stopListening()
        }
        activeTab = tab
        updateTabButtonsUi()

        containerTrainerTab.visibility = if (tab == ActiveTab.TRAINER) View.VISIBLE else View.GONE
        containerMissedTab.visibility = if (tab == ActiveTab.MISSED) View.VISIBLE else View.GONE

        if (tab == ActiveTab.MISSED) {
            refreshMissedUtterances()
        }
    }

    private fun updateTabButtonsUi() {
        val activeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
        val inactiveColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_dark_gray))

        btnTabTrainer.backgroundTintList = if (activeTab == ActiveTab.TRAINER) activeColor else inactiveColor
        btnTabMissed.backgroundTintList = if (activeTab == ActiveTab.MISSED) activeColor else inactiveColor
    }

    private fun setSpeciesFilter(filter: SpeciesFilter) {
        activeFilter = filter
        updateFilterButtonsUi()
        applyFilter()
    }

    private fun updateFilterButtonsUi() {
        val activeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
        val inactiveColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_dark_gray))

        btnFilterRecent.backgroundTintList = if (activeFilter == SpeciesFilter.RECENT) activeColor else inactiveColor
        btnFilterUser.backgroundTintList = if (activeFilter == SpeciesFilter.USER_ALIASES) activeColor else inactiveColor
        btnFilterDirection.backgroundTintList = if (activeFilter == SpeciesFilter.DIRECTION) activeColor else inactiveColor
        btnFilterAll.backgroundTintList = if (activeFilter == SpeciesFilter.ALL) activeColor else inactiveColor
    }

    private fun applyFilter() {
        val query = searchInput.text?.toString().orEmpty().trim().lowercase()

        // Als de gebruiker actief zoekt, zoeken we altijd over alle soorten zodat niets verborgen blijft
        val baseList = if (query.isNotBlank()) {
            allSpecies.filter { entry ->
                entry.canonical.lowercase().contains(query) ||
                    (entry.tilename?.lowercase()?.contains(query) == true) ||
                    entry.speciesId.lowercase().contains(query) ||
                    entry.aliases.any { it.text.lowercase().contains(query) || it.norm.contains(query) }
            }
        } else {
            when (activeFilter) {
                SpeciesFilter.RECENT -> {
                    val recents = allSpecies
                        .filter { it.speciesId in recentSpeciesOrder }
                        .sortedBy { recentSpeciesOrder[it.speciesId] ?: Int.MAX_VALUE }
                    recents.ifEmpty { allSpecies }
                }
                SpeciesFilter.USER_ALIASES -> {
                    allSpecies
                        .filter { sp -> sp.aliases.any { it.source == AliasManager.SOURCE_USER_TRAINING } }
                        .sortedByDescending { sp -> sp.aliases.count { it.source == AliasManager.SOURCE_USER_TRAINING } }
                }
                SpeciesFilter.DIRECTION -> {
                    allSpecies.filter { it.speciesId == SPECIES_ID_DIR_RETURN }
                }
                SpeciesFilter.ALL -> allSpecies
            }
        }

        filteredSpecies = baseList
        speciesAdapter.notifyDataSetChanged()
    }

    private fun selectSpecies(entry: SpeciesEntry) {
        speechManager?.stopListening()
        selectedSpeciesId = entry.speciesId
        lastCandidates = emptyList()
        etManualAlias.setText("")

        renderTrainerPaneVisibility()
        renderSelectedSpeciesWorkspace()
        resetSpeechPromptArea()
        speciesAdapter.notifyDataSetChanged()
    }

    private fun getSelectedSpeciesEntry(): SpeciesEntry? {
        val id = selectedSpeciesId ?: return null
        return allSpecies.firstOrNull { it.speciesId == id }
    }

    private fun renderTrainerPaneVisibility() {
        val hasSelection = getSelectedSpeciesEntry() != null
        if (isTwoPane) {
            containerSpeciesPicker.visibility = View.VISIBLE
            containerTrainerWorkspace.visibility = View.VISIBLE
            tvWorkspaceEmptyPrompt.visibility = if (hasSelection) View.GONE else View.VISIBLE
            layoutActiveSpeciesContent.visibility = if (hasSelection) View.VISIBLE else View.GONE
            btnChangeSpecies.visibility = View.GONE
        } else {
            containerSpeciesPicker.visibility = if (hasSelection) View.GONE else View.VISIBLE
            containerTrainerWorkspace.visibility = if (hasSelection) View.VISIBLE else View.GONE
            tvWorkspaceEmptyPrompt.visibility = View.GONE
            layoutActiveSpeciesContent.visibility = if (hasSelection) View.VISIBLE else View.GONE
            btnChangeSpecies.visibility = View.VISIBLE
        }
    }

    private fun renderSelectedSpeciesWorkspace() {
        val entry = getSelectedSpeciesEntry() ?: return

        val userAliases = entry.aliases
            .filter { it.source == AliasManager.SOURCE_USER_TRAINING }
            .distinctBy { it.norm }
            .sortedBy { it.text }
        val seedAliases = entry.aliases
            .filter { it.source != AliasManager.SOURCE_USER_TRAINING }
            .map { it.text.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        tvSelectedSpeciesName.text = entry.canonical
        val metaText = getString(
            R.string.alias_beheer_species_meta,
            entry.speciesId,
            userAliases.size,
            entry.aliases.size
        )
        val tileName = entry.tilename?.takeIf { it.isNotBlank() }
        tvSelectedSpeciesMeta.text = if (tileName != null) {
            "Tegel: $tileName • $metaText"
        } else {
            metaText
        }

        // Render eigen getrainde aliassen als verwijderbare Chips
        chipGroupUserAliases.removeAllViews()
        if (userAliases.isEmpty()) {
            tvNoUserAliases.visibility = View.VISIBLE
        } else {
            tvNoUserAliases.visibility = View.GONE
            for (alias in userAliases) {
                val chip = Chip(this).apply {
                    text = alias.text
                    isCloseIconVisible = true
                    setCloseIconResource(R.drawable.ic_close_small)
                    closeIconTint = ColorStateList.valueOf(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_white))
                    chipBackgroundColor = ColorStateList.valueOf(0xFF23384C.toInt())
                    chipStrokeColor = ColorStateList.valueOf(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_green))
                    chipStrokeWidth = 2f
                    setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_white))
                    setOnCloseIconClickListener {
                        confirmDeleteUserAlias(entry, alias.text)
                    }
                    setOnClickListener {
                        confirmDeleteUserAlias(entry, alias.text)
                    }
                }
                chipGroupUserAliases.addView(chip)
            }
        }

        tvSeedAliases.text = if (seedAliases.isEmpty()) {
            getString(R.string.alias_beheer_dialog_none)
        } else {
            seedAliases.joinToString(separator = "  •  ")
        }
    }

    private fun resetSpeechPromptArea() {
        tvSpeechFeedback.text = getString(R.string.alias_studio_candidates_empty)
        tvSpeechFeedback.setTextColor(0xD0FFFFFF.toInt())
        tvCandidatesHeader.visibility = View.GONE
        containerCandidates.removeAllViews()
    }

    // ---------- Spraakinvoer (doorlopende lus) ----------

    private fun toggleVoiceInput() {
        if (isBusySaving) return
        val now = System.currentTimeMillis()
        if (now - lastVoiceToggleAtMs < 300L) return
        lastVoiceToggleAtMs = now

        val mgr = speechManager ?: return
        if (mgr.isCurrentlyListening()) {
            mgr.stopListening()
            updateMicButtonForState(SpeechRecognitionManager.ListeningState.IDLE)
        } else {
            startVoiceInput()
        }
    }

    private fun startVoiceInput() {
        if (getSelectedSpeciesEntry() == null) return

        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPermission) {
            pendingStartSpeechAfterPermission = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        val mgr = speechManager ?: return
        updateMicButtonForState(SpeechRecognitionManager.ListeningState.READY)
        mgr.startListening()
    }

    private fun updateMicButtonForState(state: SpeechRecognitionManager.ListeningState) {
        when (state) {
            SpeechRecognitionManager.ListeningState.IDLE -> {
                btnSpeakAlias.text = getString(R.string.alias_studio_mic_idle)
                btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
            }
            SpeechRecognitionManager.ListeningState.READY -> {
                btnSpeakAlias.text = getString(R.string.alias_studio_mic_ready)
                btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_orange))
            }
            SpeechRecognitionManager.ListeningState.SPEAKING -> {
                btnSpeakAlias.text = getString(R.string.alias_studio_mic_speaking)
                btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_orange))
            }
            SpeechRecognitionManager.ListeningState.PROCESSING -> {
                btnSpeakAlias.text = getString(R.string.alias_studio_mic_processing)
                btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_gray))
            }
        }
    }

    private fun handleSpokenHypotheses(
        rawTop: String,
        hypotheses: List<Pair<String, Float>>,
        partials: List<String>
    ) {
        val entry = getSelectedSpeciesEntry() ?: return
        val master = currentMaster ?: return

        lifecycleScope.launch {
            val rawCandidates = AliasTrainingParser.extractCandidates(
                hypotheses = hypotheses,
                partials = partials,
                rawFallback = rawTop
            )

            if (rawCandidates.isEmpty()) {
                tvSpeechFeedback.text = if (rawTop.isNotBlank()) {
                    getString(R.string.alias_studio_last_raw_format, rawTop) + " — geen geldige alias herkend."
                } else {
                    getString(R.string.alias_studio_speech_error, "Geen spraak herkend")
                }
                tvSpeechFeedback.setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_orange))
                tvCandidatesHeader.visibility = View.GONE
                containerCandidates.removeAllViews()
                return@launch
            }

            val evaluated = AliasTrainingParser.evaluateCandidates(
                candidates = rawCandidates,
                targetSpeciesId = entry.speciesId,
                master = master,
                context = this@AliasBeheerScherm,
                saf = saf
            )

            lastCandidates = evaluated
            tvSpeechFeedback.text = getString(R.string.alias_studio_last_raw_format, rawTop.ifBlank { rawCandidates.first() })
            tvSpeechFeedback.setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_white))
            renderEvaluatedCandidates(entry, evaluated)
        }
    }

    private fun renderEvaluatedCandidates(
        targetEntry: SpeciesEntry,
        candidates: List<AliasTrainingParser.EvaluatedCandidate>
    ) {
        containerCandidates.removeAllViews()
        if (candidates.isEmpty()) {
            tvCandidatesHeader.visibility = View.GONE
            return
        }

        tvCandidatesHeader.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(this)

        for (item in candidates) {
            val row = inflater.inflate(R.layout.item_alias_candidate, containerCandidates, false)
            val card = row.findViewById<MaterialCardView>(R.id.cardCandidate)
            val tvText = row.findViewById<TextView>(R.id.tvCandidateText)
            val tvStatus = row.findViewById<TextView>(R.id.tvCandidateStatus)
            val btnAction = row.findViewById<MaterialButton>(R.id.btnCandidateAction)

            tvText.text = item.text

            when (item.status) {
                AliasTrainingParser.CandidateStatus.NEW_CANDIDATE -> {
                    card.strokeColor = ContextCompat.getColor(this, R.color.vt5_light_blue)
                    tvStatus.text = getString(R.string.alias_studio_status_new)
                    tvStatus.setTextColor(0xFFB8E2FF.toInt())
                    btnAction.visibility = View.VISIBLE
                    btnAction.isEnabled = true
                    btnAction.text = getString(R.string.alias_studio_btn_save)
                    btnAction.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
                    btnAction.setOnClickListener {
                        saveSingleAlias(targetEntry, item.text, replaceConflict = false, fromMissedTab = false)
                    }
                }

                AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_TARGET -> {
                    val pct = ((item.fuzzyScore ?: 0.0) * 100.0).roundToInt()
                    card.strokeColor = ContextCompat.getColor(this, R.color.vt5_green)
                    tvStatus.text = getString(R.string.alias_studio_status_phonetic_target, pct)
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.vt5_green))
                    btnAction.visibility = View.VISIBLE
                    btnAction.isEnabled = true
                    btnAction.text = getString(R.string.alias_studio_btn_save_exact)
                    btnAction.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
                    btnAction.setOnClickListener {
                        saveSingleAlias(targetEntry, item.text, replaceConflict = false, fromMissedTab = false)
                    }
                }

                AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_OTHER -> {
                    val pct = ((item.fuzzyScore ?: 0.0) * 100.0).roundToInt()
                    val otherName = item.matchedSpeciesName ?: "?"
                    card.strokeColor = ContextCompat.getColor(this, R.color.vt5_orange)
                    tvStatus.text = getString(R.string.alias_studio_status_phonetic_other, otherName, pct)
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.vt5_orange))
                    btnAction.visibility = View.VISIBLE
                    btnAction.isEnabled = true
                    btnAction.text = getString(R.string.alias_studio_btn_save)
                    btnAction.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
                    btnAction.setOnClickListener {
                        saveSingleAlias(targetEntry, item.text, replaceConflict = false, fromMissedTab = false)
                    }
                }

                AliasTrainingParser.CandidateStatus.ALREADY_ON_TARGET -> {
                    card.strokeColor = ContextCompat.getColor(this, R.color.vt5_green)
                    tvStatus.text = getString(R.string.alias_studio_status_already_target)
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.vt5_green))
                    btnAction.visibility = View.GONE
                }

                AliasTrainingParser.CandidateStatus.CONFLICT_OTHER_SPECIES -> {
                    val ownerName = item.matchedSpeciesName ?: "?"
                    if (item.ownerIsSeed) {
                        card.strokeColor = ContextCompat.getColor(this, R.color.vt5_red)
                        tvStatus.text = getString(R.string.alias_studio_status_conflict_seed, ownerName)
                        tvStatus.setTextColor(ContextCompat.getColor(this, R.color.vt5_orange))
                        btnAction.visibility = View.GONE
                    } else {
                        card.strokeColor = ContextCompat.getColor(this, R.color.vt5_orange)
                        tvStatus.text = getString(R.string.alias_studio_status_conflict_user, ownerName)
                        tvStatus.setTextColor(ContextCompat.getColor(this, R.color.vt5_orange))
                        btnAction.visibility = View.VISIBLE
                        btnAction.isEnabled = true
                        btnAction.text = getString(R.string.alias_studio_btn_move)
                        btnAction.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_orange))
                        btnAction.setOnClickListener {
                            showConflictMoveDialog(
                                aliasText = item.text,
                                ownerName = ownerName,
                                targetEntry = targetEntry,
                                fromMissedTab = false
                            )
                        }
                    }
                }
            }

            containerCandidates.addView(row)
        }
    }

    private fun submitManualAlias() {
        val entry = getSelectedSpeciesEntry() ?: return
        val raw = etManualAlias.text?.toString().orEmpty().trim()
        if (raw.isBlank()) return
        val cleaned = AliasTrainingParser.cleanUtteranceToAliasPhrase(raw).ifBlank { raw.lowercase() }
        saveSingleAlias(entry, cleaned, replaceConflict = false, fromMissedTab = false, clearManualInput = true)
    }

    // ---------- Atomaire opslag (JSON + CBOR + BIN) + Conflictafhandeling ----------

    private fun saveSingleAlias(
        targetEntry: SpeciesEntry,
        aliasText: String,
        replaceConflict: Boolean,
        fromMissedTab: Boolean,
        clearManualInput: Boolean = false
    ) {
        if (isBusySaving) return
        isBusySaving = true
        progressBar.visibility = View.VISIBLE

        lifecycleScope.launch {
            val result = AliasManager.addSingleUserAlias(
                context = this@AliasBeheerScherm,
                saf = saf,
                speciesId = targetEntry.speciesId,
                aliasText = aliasText,
                canonical = targetEntry.canonical,
                tilename = targetEntry.tilename,
                replaceConflictIfUserOwned = replaceConflict
            )

            progressBar.visibility = View.GONE
            isBusySaving = false

            when (result) {
                is AliasManager.SingleAliasResult.Added -> {
                    applyLoadedMaster(result.updatedMaster)
                    applyFilter()
                    renderSelectedSpeciesWorkspace()
                    refreshMissedUtterances()
                    if (clearManualInput) etManualAlias.setText("")

                    val msg = if (result.movedFromSpeciesName != null) {
                        getString(
                            R.string.alias_studio_moved_single,
                            result.alias.text,
                            result.movedFromSpeciesName,
                            targetEntry.canonical
                        )
                    } else {
                        getString(
                            R.string.alias_studio_saved_single,
                            result.alias.text,
                            targetEntry.canonical
                        )
                    }

                    if (!fromMissedTab) {
                        // Klaar voor de volgende uitspraak op dezelfde soort!
                        lastCandidates = emptyList()
                        tvCandidatesHeader.visibility = View.GONE
                        containerCandidates.removeAllViews()
                        tvSpeechFeedback.text = msg
                        tvSpeechFeedback.setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_green))
                    } else {
                        Toast.makeText(this@AliasBeheerScherm, msg, Toast.LENGTH_LONG).show()
                    }
                }

                is AliasManager.SingleAliasResult.AlreadyExistsForSpecies -> {
                    Toast.makeText(
                        this@AliasBeheerScherm,
                        getString(R.string.alias_studio_already_exists, result.existingText),
                        Toast.LENGTH_SHORT
                    ).show()
                }

                is AliasManager.SingleAliasResult.ConflictWithOtherSpecies -> {
                    if (result.ownerIsSeed) {
                        val dlg = AlertDialog.Builder(this@AliasBeheerScherm)
                            .setTitle(R.string.alias_studio_conflict_dialog_title)
                            .setMessage(
                                getString(
                                    R.string.alias_studio_conflict_seed_message,
                                    result.existingText,
                                    result.ownerSpeciesName
                                )
                            )
                            .setPositiveButton(R.string.sluiten, null)
                            .create()
                        dlg.show()
                        DialogStyler.apply(dlg)
                    } else {
                        showConflictMoveDialog(
                            aliasText = aliasText,
                            ownerName = result.ownerSpeciesName,
                            targetEntry = targetEntry,
                            fromMissedTab = fromMissedTab
                        )
                    }
                }

                is AliasManager.SingleAliasResult.Invalid -> {
                    Toast.makeText(this@AliasBeheerScherm, result.reason, Toast.LENGTH_SHORT).show()
                }

                is AliasManager.SingleAliasResult.Error -> {
                    Toast.makeText(
                        this@AliasBeheerScherm,
                        getString(R.string.alias_beheer_save_failed) + " (${result.message})",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showConflictMoveDialog(
        aliasText: String,
        ownerName: String,
        targetEntry: SpeciesEntry,
        fromMissedTab: Boolean
    ) {
        val dlg = AlertDialog.Builder(this)
            .setTitle(R.string.alias_studio_conflict_dialog_title)
            .setMessage(
                getString(
                    R.string.alias_studio_conflict_move_message,
                    aliasText,
                    ownerName,
                    targetEntry.canonical
                )
            )
            .setNegativeButton(R.string.annuleer, null)
            .setPositiveButton(R.string.alias_studio_conflict_confirm_move) { _, _ ->
                saveSingleAlias(
                    targetEntry = targetEntry,
                    aliasText = aliasText,
                    replaceConflict = true,
                    fromMissedTab = fromMissedTab
                )
            }
            .create()
        dlg.show()
        DialogStyler.apply(dlg)
    }

    // ---------- Oude verhaspelingen wissen ----------

    private fun confirmDeleteUserAlias(entry: SpeciesEntry, aliasText: String) {
        if (isBusySaving) return
        val dlg = AlertDialog.Builder(this)
            .setTitle(R.string.alias_studio_delete_dialog_title)
            .setMessage(getString(R.string.alias_studio_delete_dialog_message, aliasText, entry.canonical))
            .setNegativeButton(R.string.annuleer, null)
            .setPositiveButton(R.string.alias_studio_delete_confirm) { _, _ ->
                performDeleteUserAlias(entry, aliasText)
            }
            .create()
        dlg.show()
        DialogStyler.apply(dlg)
    }

    private fun performDeleteUserAlias(entry: SpeciesEntry, aliasText: String) {
        if (isBusySaving) return
        isBusySaving = true
        progressBar.visibility = View.VISIBLE

        lifecycleScope.launch {
            val result = AliasManager.removeSingleUserAlias(
                context = this@AliasBeheerScherm,
                saf = saf,
                speciesId = entry.speciesId,
                aliasTextOrNorm = aliasText
            )

            progressBar.visibility = View.GONE
            isBusySaving = false

            when (result) {
                is AliasManager.RemoveAliasResult.Removed -> {
                    applyLoadedMaster(result.updatedMaster)
                    applyFilter()
                    renderSelectedSpeciesWorkspace()
                    refreshMissedUtterances()
                    val msg = getString(R.string.alias_studio_removed_single, result.removedText, entry.canonical)
                    tvSpeechFeedback.text = msg
                    tvSpeechFeedback.setTextColor(0xFFB8E2FF.toInt())
                    Toast.makeText(this@AliasBeheerScherm, msg, Toast.LENGTH_SHORT).show()
                }
                is AliasManager.RemoveAliasResult.SeedProtected -> {
                    Toast.makeText(this@AliasBeheerScherm, "Standaardnamen kunnen niet worden gewist.", Toast.LENGTH_SHORT).show()
                }
                is AliasManager.RemoveAliasResult.NotFound -> {
                    Toast.makeText(this@AliasBeheerScherm, getString(R.string.alias_beheer_no_changes), Toast.LENGTH_SHORT).show()
                }
                is AliasManager.RemoveAliasResult.Error -> {
                    Toast.makeText(this@AliasBeheerScherm, getString(R.string.alias_beheer_save_failed), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ---------- Soortkiezer-dialoog voor "Gemist in veld" ----------

    private fun openSpeciesPickerForMissed(item: MissedUtteranceAnalyzer.MissedUtterance) {
        val view = layoutInflater.inflate(R.layout.dialog_alias_species_picker, null)
        val etPickerSearch = view.findViewById<EditText>(R.id.etPickerSearch)
        val rvPicker = view.findViewById<RecyclerView>(R.id.rvPickerSpecies)

        // Prioriteer: 1) huidig gekozen soort, 2) recente soorten, 3) rest alfabetisch
        val prioritized = allSpecies.sortedWith(
            compareBy<SpeciesEntry>(
                { if (it.speciesId == selectedSpeciesId) 0 else 1 },
                { recentSpeciesOrder[it.speciesId] ?: Int.MAX_VALUE },
                { it.canonical.lowercase() }
            )
        )
        var currentList = prioritized

        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.alias_studio_pick_species_for_alias, item.phrase))
            .setView(view)
            .setNegativeButton(R.string.annuleer, null)
            .create()

        val pickerAdapter = object : RecyclerView.Adapter<PickerHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PickerHolder {
                val v = LayoutInflater.from(parent.context).inflate(R.layout.item_alias_species, parent, false)
                return PickerHolder(v)
            }

            override fun onBindViewHolder(holder: PickerHolder, position: Int) {
                val sp = currentList[position]
                val userCount = sp.aliases.count { it.source == AliasManager.SOURCE_USER_TRAINING }
                holder.tvName.text = sp.canonical
                holder.tvMeta.text = getString(R.string.alias_beheer_species_meta, sp.speciesId, userCount, sp.aliases.size)
                holder.tvBadge.visibility = View.GONE
                holder.itemView.setOnClickListener {
                    dlg.dismiss()
                    saveSingleAlias(
                        targetEntry = sp,
                        aliasText = item.phrase,
                        replaceConflict = false,
                        fromMissedTab = true
                    )
                }
            }

            override fun getItemCount(): Int = currentList.size
        }

        rvPicker.layoutManager = LinearLayoutManager(this)
        rvPicker.adapter = pickerAdapter

        etPickerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty().trim().lowercase()
                currentList = if (q.isBlank()) {
                    prioritized
                } else {
                    prioritized.filter { sp ->
                        sp.canonical.lowercase().contains(q) ||
                            (sp.tilename?.lowercase()?.contains(q) == true) ||
                            sp.speciesId.lowercase().contains(q)
                    }
                }
                pickerAdapter.notifyDataSetChanged()
            }
        })

        dlg.show()
        DialogStyler.apply(dlg)
    }

    // ---------- Adapters ----------

    private class PickerHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvSpeciesName)
        val tvMeta: TextView = view.findViewById(R.id.tvSpeciesMeta)
        val tvBadge: TextView = view.findViewById(R.id.tvUserBadge)
    }

    private inner class SpeciesAliasAdapter : RecyclerView.Adapter<SpeciesAliasAdapter.Holder>() {

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val card: MaterialCardView = view.findViewById(R.id.cardSpecies)
            val tvName: TextView = view.findViewById(R.id.tvSpeciesName)
            val tvMeta: TextView = view.findViewById(R.id.tvSpeciesMeta)
            val tvBadge: TextView = view.findViewById(R.id.tvUserBadge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_alias_species, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = filteredSpecies[position]
            val userCount = entry.aliases.count { it.source == AliasManager.SOURCE_USER_TRAINING }
            val totalCount = entry.aliases.size

            holder.tvName.text = entry.canonical
            holder.tvMeta.text = getString(R.string.alias_beheer_species_meta, entry.speciesId, userCount, totalCount)

            if (userCount > 0) {
                holder.tvBadge.visibility = View.VISIBLE
                holder.tvBadge.text = "+$userCount"
            } else {
                holder.tvBadge.visibility = View.GONE
            }

            val isSelected = entry.speciesId == selectedSpeciesId
            holder.card.strokeColor = if (isSelected) {
                ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_green)
            } else {
                0x335D748C
            }
            holder.card.strokeWidth = if (isSelected) 4 else 2

            holder.itemView.setOnClickListener { selectSpecies(entry) }
        }

        override fun getItemCount(): Int = filteredSpecies.size
    }

    private inner class MissedUtteranceAdapter : RecyclerView.Adapter<MissedUtteranceAdapter.Holder>() {

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val tvPhrase: TextView = view.findViewById(R.id.tvMissedPhrase)
            val tvMeta: TextView = view.findViewById(R.id.tvMissedMeta)
            val btnAssign: MaterialButton = view.findViewById(R.id.btnMissedAssign)
            val btnDismiss: ImageView = view.findViewById(R.id.btnMissedDismiss)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_alias_missed, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = missedUtterances[position]
            holder.tvPhrase.text = item.phrase
            holder.tvMeta.text = getString(R.string.alias_studio_missed_meta, item.count, item.rawExample)

            holder.btnAssign.setOnClickListener {
                openSpeciesPickerForMissed(item)
            }

            holder.btnDismiss.setOnClickListener {
                MissedUtteranceAnalyzer.dismissUtterance(this@AliasBeheerScherm, item.norm)
                refreshMissedUtterances()
            }
        }

        override fun getItemCount(): Int = missedUtterances.size
    }
}
