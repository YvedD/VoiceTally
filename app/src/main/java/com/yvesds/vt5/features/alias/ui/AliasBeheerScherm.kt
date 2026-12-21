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
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.yvesds.vt5.R
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.FloatingInfoDialog
import com.yvesds.vt5.databinding.ActivityAliasBeheerBinding
import com.yvesds.vt5.databinding.DialogAliasSpeciesPickerBinding
import com.yvesds.vt5.databinding.ItemAliasMissedBinding
import com.yvesds.vt5.databinding.ItemAliasSpeciesBinding
import com.yvesds.vt5.features.alias.AliasManager
import com.yvesds.vt5.features.alias.AliasMaster
import com.yvesds.vt5.features.alias.SPECIES_ID_DIR_LOCAL
import com.yvesds.vt5.features.alias.SpeciesEntry
import com.yvesds.vt5.features.alias.isForbiddenLocalAlias
import com.yvesds.vt5.features.alias.isReservedDirectionSpecies
import com.yvesds.vt5.features.alias.toAliasIndex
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
 * - Multi-select chips om meerdere verhaspelingen in één batch toe te voegen of te verwijderen
 * - Live parsing, fonetische preview en conflictafhandeling (incl. verplaatsen van user-aliassen)
 * - Tab "Gemist in veld" gevoed uit recente match_logs
 * - Atomaire synchronisatie naar JSON, CBOR, interne cache én VT5BIN10 (.bin)
 * - Floating Information Screen als snelgids voor nieuwe gebruikers
 */
class AliasBeheerScherm : AppCompatActivity() {

    companion object {
        private const val PREFS_STUDIO = "alias_studio_prefs"
        private const val KEY_HIDE_WELCOME_INFO = "hide_welcome_info_v1"
        private const val KEY_HIDE_LOCAL_INFO = "hide_local_direction_info_v1"
        private const val PREFS_VT5 = "vt5_prefs"
        private const val PREF_ASR_SILENCE_MS = "pref_asr_silence_ms"
        private const val DEFAULT_SILENCE_MS = 1500
    }

    private enum class ActiveTab { TRAINER, MISSED }
    private enum class SpeciesFilter { RECENT, USER_ALIASES, DIRECTION, ALL }

    private lateinit var binding: ActivityAliasBeheerBinding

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
    private var recentSpeciesOrder: Map<String, Int> = emptyMap()
    private var selectedSpeciesId: String? = null
    private var lastCandidates: List<AliasTrainingParser.EvaluatedCandidate> = emptyList()
    private val selectedCandidateNorms = linkedSetOf<String>()
    private val selectedUserAliasesForDelete = linkedSetOf<String>()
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
        binding = ActivityAliasBeheerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecyclerViews()
        isTwoPane = binding.containerTrainerTab is LinearLayout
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

    private fun setupRecyclerViews() {
        speciesAdapter = SpeciesAliasAdapter()
        binding.recyclerViewSpecies.layoutManager = LinearLayoutManager(this)
        binding.recyclerViewSpecies.adapter = speciesAdapter

        missedAdapter = MissedUtteranceAdapter()
        binding.recyclerViewMissed.layoutManager = LinearLayoutManager(this)
        binding.recyclerViewMissed.adapter = missedAdapter
    }

    private fun setupListeners() {
        binding.btnTerug.setOnClickListener { handleBackAction() }
        binding.btnRefresh.setOnClickListener { loadMasterAndMissed(initialLoad = false) }
        binding.btnInfoAliasStudio.setOnClickListener {
            if (selectedSpeciesId == SPECIES_ID_DIR_LOCAL) {
                showLocalDirectionInfoDialog(isAutomatic = false)
            } else {
                showInfoDialog(isAutomatic = false)
            }
        }

        binding.btnTabTrainer.setOnClickListener { switchTab(ActiveTab.TRAINER) }
        binding.btnTabMissed.setOnClickListener { switchTab(ActiveTab.MISSED) }

        binding.btnFilterRecent.setOnClickListener { setSpeciesFilter(SpeciesFilter.RECENT) }
        binding.btnFilterUser.setOnClickListener { setSpeciesFilter(SpeciesFilter.USER_ALIASES) }
        binding.btnFilterDirection.setOnClickListener { setSpeciesFilter(SpeciesFilter.DIRECTION) }
        binding.btnFilterAll.setOnClickListener { setSpeciesFilter(SpeciesFilter.ALL) }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                applyFilter()
            }
        })

        binding.btnChangeSpecies.setOnClickListener {
            clearSelectedSpecies()
        }

        binding.btnSpeakAlias.setOnClickListener { toggleVoiceInput() }

        binding.btnSaveSelectedCandidates.setOnClickListener { saveSelectedCandidates() }
        binding.btnToggleAllCandidates.setOnClickListener { toggleSelectAllCandidates() }

        binding.btnAddManualAlias.setOnClickListener { submitManualAlias() }
        binding.etManualAlias.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitManualAlias()
                true
            } else {
                false
            }
        }

        binding.btnDeleteSelectedAliases.setOnClickListener {
            val entry = getSelectedSpeciesEntry() ?: return@setOnClickListener
            val toDelete = selectedUserAliasesForDelete.toList()
            if (toDelete.isNotEmpty()) {
                confirmDeleteUserAliases(entry, toDelete)
            }
        }

        binding.btnClearDeleteSelection.setOnClickListener {
            selectedUserAliasesForDelete.clear()
            renderSelectedSpeciesWorkspace()
        }

        binding.btnRestoreDismissed.setOnClickListener {
            MissedUtteranceAnalyzer.clearDismissed(this)
            refreshMissedUtterances()
        }
    }

    private fun clearSelectedSpecies() {
        speechManager?.stopListening()
        selectedSpeciesId = null
        lastCandidates = emptyList()
        selectedCandidateNorms.clear()
        selectedUserAliasesForDelete.clear()
        renderTrainerPaneVisibility()
        applyFilter()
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
            clearSelectedSpecies()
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
                binding.tvSpeechFeedback.text = getString(R.string.alias_studio_speech_error, message)
                binding.tvSpeechFeedback.setTextColor(ContextCompat.getColor(this, R.color.vt5_orange))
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

    private fun maybeShowLocalDirectionInfoDialog() {
        val prefs = getSharedPreferences(PREFS_STUDIO, MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_HIDE_LOCAL_INFO, false)) {
            showLocalDirectionInfoDialog(isAutomatic = true)
        }
    }

    private fun showLocalDirectionInfoDialog(isAutomatic: Boolean) {
        val prefs = getSharedPreferences(PREFS_STUDIO, MODE_PRIVATE)
        val initialHide = prefs.getBoolean(KEY_HIDE_LOCAL_INFO, false)

        FloatingInfoDialog.show(
            context = this,
            title = getString(R.string.alias_local_info_title),
            bodyText = getString(R.string.alias_local_info_body),
            iconResId = R.drawable.ic_info_circle_exclamation,
            headerDrawableResId = R.drawable.kraanvogels_bckgrnd,
            closeButtonText = getString(R.string.sluiten),
            showDontShowAgainOption = isAutomatic || initialHide,
            dontShowAgainText = getString(R.string.alias_local_info_dont_show),
            initialDontShowAgainChecked = initialHide,
            onDontShowAgainChecked = { checked ->
                prefs.edit { putBoolean(KEY_HIDE_LOCAL_INFO, checked) }
            }
        )
    }

    private fun loadMasterAndMissed(initialLoad: Boolean) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val vt5 = withContext(Dispatchers.IO) { saf.getVt5DirIfExists() }
            if (vt5 == null) {
                binding.progressBar.visibility = View.GONE
                Toast.makeText(this@AliasBeheerScherm, getString(R.string.alias_beheer_error_no_saf), Toast.LENGTH_LONG).show()
                return@launch
            }

            val (rawMaster, loadedMaster) = withContext(Dispatchers.IO) {
                val raw = AliasMasterIO.readMasterFromAssets(this@AliasBeheerScherm, vt5)
                    ?: AliasMasterIO.readMasterFromBinaries(this@AliasBeheerScherm, vt5)
                raw to raw?.let { AliasManager.ensureDirectionSpecies(it) }
            }

            if (loadedMaster == null) {
                binding.progressBar.visibility = View.GONE
                Toast.makeText(this@AliasBeheerScherm, getString(R.string.alias_beheer_error_no_master), Toast.LENGTH_LONG).show()
                return@launch
            }

            withContext(Dispatchers.IO) {
                if (loadedMaster !== rawMaster) {
                    runCatching {
                        AliasMasterIO.writeMasterAndCbor(this@AliasBeheerScherm, loadedMaster, vt5, saf)
                        AliasManager.publishIndex(loadedMaster.toAliasIndex())
                    }
                } else {
                    runCatching { AliasManager.ensureIndexLoadedSuspend(this@AliasBeheerScherm, saf) }
                    if (AliasManager.indexFlow.value?.json?.none { it.speciesid == SPECIES_ID_DIR_LOCAL } == true) {
                        runCatching { AliasManager.publishIndex(loadedMaster.toAliasIndex()) }
                    }
                }
            }

            val recentIds = withContext(Dispatchers.IO) {
                RecentSpeciesStore.getRecentSpeciesIds30Days(this@AliasBeheerScherm)
            }
            recentSpeciesOrder = recentIds.withIndex().associate { (idx, id) -> id to idx }

            applyLoadedMaster(loadedMaster)
            selectedUserAliasesForDelete.clear()

            if (initialLoad && recentSpeciesOrder.isEmpty()) {
                activeFilter = SpeciesFilter.ALL
            }
            updateFilterButtonsUi()
            applyFilter()
            renderTrainerPaneVisibility()
            renderSelectedSpeciesWorkspace()

            refreshMissedUtterances()
            binding.progressBar.visibility = View.GONE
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
            missedAdapter.submitList(list)

            binding.btnTabMissed.text = if (list.isEmpty()) {
                getString(R.string.alias_studio_tab_missed)
            } else {
                getString(R.string.alias_studio_tab_missed_count, list.size)
            }

            binding.tvMissedEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            binding.recyclerViewMissed.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE

            val dismissedCount = MissedUtteranceAnalyzer.getDismissedCount(this@AliasBeheerScherm)
            if (dismissedCount > 0) {
                binding.btnRestoreDismissed.visibility = View.VISIBLE
                binding.btnRestoreDismissed.text = getString(R.string.alias_studio_missed_restore, dismissedCount)
            } else {
                binding.btnRestoreDismissed.visibility = View.GONE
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

        binding.containerTrainerTab.visibility = if (tab == ActiveTab.TRAINER) View.VISIBLE else View.GONE
        binding.containerMissedTab.visibility = if (tab == ActiveTab.MISSED) View.VISIBLE else View.GONE

        if (tab == ActiveTab.MISSED) {
            refreshMissedUtterances()
        }
    }

    private fun updateTabButtonsUi() {
        val activeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
        val inactiveColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_dark_gray))

        binding.btnTabTrainer.backgroundTintList = if (activeTab == ActiveTab.TRAINER) activeColor else inactiveColor
        binding.btnTabMissed.backgroundTintList = if (activeTab == ActiveTab.MISSED) activeColor else inactiveColor
    }

    private fun setSpeciesFilter(filter: SpeciesFilter) {
        activeFilter = filter
        updateFilterButtonsUi()
        applyFilter()
    }

    private fun updateFilterButtonsUi() {
        val activeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
        val inactiveColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_dark_gray))

        binding.btnFilterRecent.backgroundTintList = if (activeFilter == SpeciesFilter.RECENT) activeColor else inactiveColor
        binding.btnFilterUser.backgroundTintList = if (activeFilter == SpeciesFilter.USER_ALIASES) activeColor else inactiveColor
        binding.btnFilterDirection.backgroundTintList = if (activeFilter == SpeciesFilter.DIRECTION) activeColor else inactiveColor
        binding.btnFilterAll.backgroundTintList = if (activeFilter == SpeciesFilter.ALL) activeColor else inactiveColor
    }

    private fun applyFilter() {
        val query = binding.etSearch.text?.toString().orEmpty().trim().lowercase()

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
                    allSpecies.filter { isReservedDirectionSpecies(it.speciesId) }
                }
                SpeciesFilter.ALL -> allSpecies
            }
        }

        val rows = baseList.map { entry ->
            SpeciesListItem(
                entry = entry,
                userCount = entry.aliases.count { it.source == AliasManager.SOURCE_USER_TRAINING },
                totalCount = entry.aliases.size,
                isSelected = entry.speciesId == selectedSpeciesId
            )
        }
        speciesAdapter.submitList(rows)
    }

    private fun selectSpecies(entry: SpeciesEntry) {
        speechManager?.stopListening()
        selectedSpeciesId = entry.speciesId
        lastCandidates = emptyList()
        selectedCandidateNorms.clear()
        selectedUserAliasesForDelete.clear()
        binding.etManualAlias.setText("")

        renderTrainerPaneVisibility()
        renderSelectedSpeciesWorkspace()
        resetSpeechPromptArea()
        applyFilter()

        if (entry.speciesId == SPECIES_ID_DIR_LOCAL) {
            maybeShowLocalDirectionInfoDialog()
        }
    }

    private fun getSelectedSpeciesEntry(): SpeciesEntry? {
        val id = selectedSpeciesId ?: return null
        return allSpecies.firstOrNull { it.speciesId == id }
    }

    private fun renderTrainerPaneVisibility() {
        val hasSelection = getSelectedSpeciesEntry() != null
        if (isTwoPane) {
            binding.containerSpeciesPicker.visibility = View.VISIBLE
            binding.containerTrainerWorkspace.visibility = View.VISIBLE
            binding.tvWorkspaceEmptyPrompt.visibility = if (hasSelection) View.GONE else View.VISIBLE
            binding.layoutActiveSpeciesContent.visibility = if (hasSelection) View.VISIBLE else View.GONE
            binding.btnChangeSpecies.visibility = View.GONE
        } else {
            binding.containerSpeciesPicker.visibility = if (hasSelection) View.GONE else View.VISIBLE
            binding.containerTrainerWorkspace.visibility = if (hasSelection) View.VISIBLE else View.GONE
            binding.tvWorkspaceEmptyPrompt.visibility = View.GONE
            binding.layoutActiveSpeciesContent.visibility = if (hasSelection) View.VISIBLE else View.GONE
            binding.btnChangeSpecies.visibility = View.VISIBLE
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

        // Verwijder eventueel niet langer bestaande selecties
        val validUserTexts = userAliases.map { it.text }.toSet()
        selectedUserAliasesForDelete.retainAll(validUserTexts)

        binding.tvSelectedSpeciesName.text = entry.canonical
        val metaText = getString(
            R.string.alias_beheer_species_meta,
            entry.speciesId,
            userAliases.size,
            entry.aliases.size
        )
        val tileName = entry.tilename?.takeIf { it.isNotBlank() }
        binding.tvSelectedSpeciesMeta.text = if (tileName != null) {
            "Tegel: $tileName • $metaText"
        } else {
            metaText
        }

        // Render eigen getrainde aliassen als multi-select Chips (tik om te selecteren, × om direct te wissen)
        binding.chipGroupUserAliases.removeAllViews()
        if (userAliases.isEmpty()) {
            binding.tvNoUserAliases.visibility = View.VISIBLE
            selectedUserAliasesForDelete.clear()
        } else {
            binding.tvNoUserAliases.visibility = View.GONE
            val whiteColor = ContextCompat.getColor(this, R.color.vt5_white)
            val greenColor = ContextCompat.getColor(this, R.color.vt5_green)
            val redColor = ContextCompat.getColor(this, R.color.vt5_red)

            for (alias in userAliases) {
                val isMarkedForDelete = alias.text in selectedUserAliasesForDelete
                val chip = Chip(this).apply {
                    text = alias.text
                    isCheckable = true
                    isCheckedIconVisible = true
                    checkedIconTint = ColorStateList.valueOf(whiteColor)
                    isCloseIconVisible = true
                    setCloseIconResource(R.drawable.ic_close_small)
                    closeIconTint = ColorStateList.valueOf(whiteColor)
                    setTextColor(whiteColor)
                    isChecked = isMarkedForDelete
                    applyUserAliasChipStyle(this, isMarkedForDelete, greenColor, redColor)

                    setOnCheckedChangeListener { _, checked ->
                        if (checked) {
                            selectedUserAliasesForDelete.add(alias.text)
                        } else {
                            selectedUserAliasesForDelete.remove(alias.text)
                        }
                        applyUserAliasChipStyle(this, checked, greenColor, redColor)
                        updateDeleteBatchActionsUi()
                    }

                    setOnCloseIconClickListener {
                        if (selectedUserAliasesForDelete.isEmpty()) {
                            confirmDeleteUserAliases(entry, listOf(alias.text))
                        } else {
                            isChecked = !isChecked
                        }
                    }
                }
                binding.chipGroupUserAliases.addView(chip)
            }
        }
        updateDeleteBatchActionsUi()

        binding.tvSeedAliases.text = if (seedAliases.isEmpty()) {
            getString(R.string.alias_beheer_dialog_none)
        } else {
            seedAliases.joinToString(separator = "  •  ")
        }
    }

    private fun applyUserAliasChipStyle(chip: Chip, selectedForDelete: Boolean, greenColor: Int, redColor: Int) {
        chip.chipBackgroundColor = ColorStateList.valueOf(
            if (selectedForDelete) 0xFF5A1E24.toInt() else 0xFF23384C.toInt()
        )
        chip.chipStrokeColor = ColorStateList.valueOf(
            if (selectedForDelete) redColor else greenColor
        )
        chip.chipStrokeWidth = if (selectedForDelete) 3.5f else 2f
    }

    private fun updateDeleteBatchActionsUi() {
        val count = selectedUserAliasesForDelete.size
        if (count > 0) {
            binding.layoutDeleteBatchActions.visibility = View.VISIBLE
            binding.btnDeleteSelectedAliases.text = getString(R.string.alias_studio_delete_selected, count)
            binding.btnDeleteSelectedAliases.isEnabled = !isBusySaving
        } else {
            binding.layoutDeleteBatchActions.visibility = View.GONE
        }
    }

    private fun resetSpeechPromptArea() {
        binding.tvSpeechFeedback.text = getString(R.string.alias_studio_candidates_empty)
        binding.tvSpeechFeedback.setTextColor(0xD0FFFFFF.toInt())
        binding.tvCandidatesHeader.visibility = View.GONE
        binding.chipGroupCandidates.visibility = View.GONE
        binding.chipGroupCandidates.removeAllViews()
        binding.layoutCandidateBatchActions.visibility = View.GONE
        selectedCandidateNorms.clear()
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
                binding.btnSpeakAlias.text = getString(R.string.alias_studio_mic_idle)
                binding.btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_blue))
            }
            SpeechRecognitionManager.ListeningState.READY -> {
                binding.btnSpeakAlias.text = getString(R.string.alias_studio_mic_ready)
                binding.btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_orange))
            }
            SpeechRecognitionManager.ListeningState.SPEAKING -> {
                binding.btnSpeakAlias.text = getString(R.string.alias_studio_mic_speaking)
                binding.btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_orange))
            }
            SpeechRecognitionManager.ListeningState.PROCESSING -> {
                binding.btnSpeakAlias.text = getString(R.string.alias_studio_mic_processing)
                binding.btnSpeakAlias.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vt5_light_gray))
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
                binding.tvSpeechFeedback.text = if (rawTop.isNotBlank()) {
                    getString(R.string.alias_studio_last_raw_format, rawTop) + " — geen geldige alias herkend."
                } else {
                    getString(R.string.alias_studio_speech_error, "Geen spraak herkend")
                }
                binding.tvSpeechFeedback.setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_orange))
                binding.tvCandidatesHeader.visibility = View.GONE
                binding.chipGroupCandidates.visibility = View.GONE
                binding.chipGroupCandidates.removeAllViews()
                binding.layoutCandidateBatchActions.visibility = View.GONE
                selectedCandidateNorms.clear()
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
            selectedCandidateNorms.clear()

            // Pre-selecteer de eerste schone nieuwe of fonetische kandidaat zodat 1-tik opslaan direct blijft werken
            val defaultPick = evaluated.firstOrNull {
                it.status == AliasTrainingParser.CandidateStatus.NEW_CANDIDATE ||
                    it.status == AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_TARGET
            }
            if (defaultPick != null) {
                selectedCandidateNorms.add(defaultPick.norm)
            }

            binding.tvSpeechFeedback.text = getString(
                R.string.alias_studio_last_raw_format,
                rawTop.ifBlank { rawCandidates.first() }
            )
            binding.tvSpeechFeedback.setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_white))
            renderEvaluatedCandidateChips(evaluated)
        }
    }

    private fun isSelectableCandidate(item: AliasTrainingParser.EvaluatedCandidate): Boolean {
        if (selectedSpeciesId == SPECIES_ID_DIR_LOCAL && isForbiddenLocalAlias(item.text)) {
            return false
        }
        return when (item.status) {
            AliasTrainingParser.CandidateStatus.NEW_CANDIDATE,
            AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_TARGET,
            AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_OTHER -> true
            AliasTrainingParser.CandidateStatus.CONFLICT_OTHER_SPECIES -> !item.ownerIsSeed
            AliasTrainingParser.CandidateStatus.ALREADY_ON_TARGET -> false
        }
    }

    private fun isSafeAutoSelectCandidate(item: AliasTrainingParser.EvaluatedCandidate): Boolean {
        return item.status == AliasTrainingParser.CandidateStatus.NEW_CANDIDATE ||
            item.status == AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_TARGET ||
            item.status == AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_OTHER
    }

    private fun renderEvaluatedCandidateChips(candidates: List<AliasTrainingParser.EvaluatedCandidate>) {
        binding.chipGroupCandidates.removeAllViews()
        if (candidates.isEmpty()) {
            binding.tvCandidatesHeader.visibility = View.GONE
            binding.chipGroupCandidates.visibility = View.GONE
            binding.layoutCandidateBatchActions.visibility = View.GONE
            return
        }

        binding.tvCandidatesHeader.visibility = View.VISIBLE
        binding.chipGroupCandidates.visibility = View.VISIBLE

        val whiteColor = ContextCompat.getColor(this, R.color.vt5_white)
        val blueColor = ContextCompat.getColor(this, R.color.vt5_light_blue)
        val greenColor = ContextCompat.getColor(this, R.color.vt5_green)
        val orangeColor = ContextCompat.getColor(this, R.color.vt5_orange)
        val redColor = ContextCompat.getColor(this, R.color.vt5_red)

        for (item in candidates) {
            val selectable = isSelectableCandidate(item)
            val isMoveConflict = item.status == AliasTrainingParser.CandidateStatus.CONFLICT_OTHER_SPECIES && !item.ownerIsSeed
            val isCheckedNow = selectable && (item.norm in selectedCandidateNorms)

            val label = when (item.status) {
                AliasTrainingParser.CandidateStatus.NEW_CANDIDATE -> item.text
                AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_TARGET -> {
                    val pct = ((item.fuzzyScore ?: 0.0) * 100.0).roundToInt()
                    "${item.text} ($pct%)"
                }
                AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_OTHER -> {
                    val otherName = item.matchedSpeciesName ?: "?"
                    "${item.text} (~$otherName)"
                }
                AliasTrainingParser.CandidateStatus.ALREADY_ON_TARGET -> "${item.text} ✓"
                AliasTrainingParser.CandidateStatus.CONFLICT_OTHER_SPECIES -> {
                    val ownerName = item.matchedSpeciesName ?: "?"
                    if (item.ownerIsSeed) "${item.text} (🔒 $ownerName)" else "${item.text} (↔ $ownerName)"
                }
            }

            val chip = Chip(this).apply {
                text = label
                setTextColor(whiteColor)
                isCheckable = selectable
                isEnabled = selectable
                isCheckedIconVisible = selectable
                checkedIconTint = ColorStateList.valueOf(whiteColor)
                alpha = if (selectable) 1.0f else 0.65f
                isChecked = isCheckedNow

                applyCandidateChipStyle(
                    chip = this,
                    item = item,
                    checked = isCheckedNow,
                    isMoveConflict = isMoveConflict,
                    blueColor = blueColor,
                    greenColor = greenColor,
                    orangeColor = orangeColor,
                    redColor = redColor
                )

                if (selectable) {
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) {
                            selectedCandidateNorms.add(item.norm)
                        } else {
                            selectedCandidateNorms.remove(item.norm)
                        }
                        applyCandidateChipStyle(
                            chip = this,
                            item = item,
                            checked = checked,
                            isMoveConflict = isMoveConflict,
                            blueColor = blueColor,
                            greenColor = greenColor,
                            orangeColor = orangeColor,
                            redColor = redColor
                        )
                        updateCandidateBatchActionsUi()
                    }
                }
            }

            binding.chipGroupCandidates.addView(chip)
        }

        updateCandidateBatchActionsUi()
    }

    private fun applyCandidateChipStyle(
        chip: Chip,
        item: AliasTrainingParser.EvaluatedCandidate,
        checked: Boolean,
        isMoveConflict: Boolean,
        blueColor: Int,
        greenColor: Int,
        orangeColor: Int,
        redColor: Int
    ) {
        if (checked) {
            chip.chipBackgroundColor = ColorStateList.valueOf(
                if (isMoveConflict) 0xFF4D3214.toInt() else 0xFF264E38.toInt()
            )
            chip.chipStrokeColor = ColorStateList.valueOf(
                if (isMoveConflict) orangeColor else greenColor
            )
            chip.chipStrokeWidth = 3.5f
            return
        }

        chip.chipBackgroundColor = ColorStateList.valueOf(0xFF1E2B38.toInt())
        val stroke = when (item.status) {
            AliasTrainingParser.CandidateStatus.NEW_CANDIDATE -> blueColor
            AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_TARGET,
            AliasTrainingParser.CandidateStatus.ALREADY_ON_TARGET -> greenColor
            AliasTrainingParser.CandidateStatus.PHONETIC_MATCH_OTHER -> orangeColor
            AliasTrainingParser.CandidateStatus.CONFLICT_OTHER_SPECIES -> if (item.ownerIsSeed) redColor else orangeColor
        }
        chip.chipStrokeColor = ColorStateList.valueOf(stroke)
        chip.chipStrokeWidth = 2f
    }

    private fun updateCandidateBatchActionsUi() {
        val selectableItems = lastCandidates.filter { isSelectableCandidate(it) }
        if (selectableItems.isEmpty()) {
            binding.layoutCandidateBatchActions.visibility = View.GONE
            return
        }

        binding.layoutCandidateBatchActions.visibility = View.VISIBLE
        val selectedCount = selectableItems.count { it.norm in selectedCandidateNorms }
        binding.btnSaveSelectedCandidates.isEnabled = selectedCount > 0 && !isBusySaving
        binding.btnSaveSelectedCandidates.text = if (selectedCount > 0) {
            getString(R.string.alias_studio_save_selected, selectedCount)
        } else {
            getString(R.string.alias_studio_btn_save)
        }

        val safeSelectable = selectableItems.filter { isSafeAutoSelectCandidate(it) }.ifEmpty { selectableItems }
        val allSafeSelected = safeSelectable.all { it.norm in selectedCandidateNorms }
        binding.btnToggleAllCandidates.visibility = if (selectableItems.size > 1) View.VISIBLE else View.GONE
        binding.btnToggleAllCandidates.text = getString(
            if (allSafeSelected) R.string.alias_studio_select_none else R.string.alias_studio_select_all
        )
    }

    private fun toggleSelectAllCandidates() {
        val selectableItems = lastCandidates.filter { isSelectableCandidate(it) }
        if (selectableItems.isEmpty()) return

        val toggleTargets = selectableItems.filter { isSafeAutoSelectCandidate(it) }.ifEmpty { selectableItems }
        val allSelected = toggleTargets.all { it.norm in selectedCandidateNorms }
        if (allSelected) {
            selectedCandidateNorms.clear()
        } else {
            toggleTargets.forEach { selectedCandidateNorms.add(it.norm) }
        }
        renderEvaluatedCandidateChips(lastCandidates)
    }

    private fun saveSelectedCandidates() {
        if (isBusySaving) return
        val entry = getSelectedSpeciesEntry() ?: return
        val rawChosen = lastCandidates.filter { isSelectableCandidate(it) && it.norm in selectedCandidateNorms }
        val chosen = if (entry.speciesId == SPECIES_ID_DIR_LOCAL) {
            val forbidden = rawChosen.filter { isForbiddenLocalAlias(it.text) }
            if (forbidden.isNotEmpty()) {
                Toast.makeText(this, getString(R.string.alias_local_forbidden_short_error), Toast.LENGTH_LONG).show()
            }
            rawChosen.filterNot { isForbiddenLocalAlias(it.text) }
        } else {
            rawChosen
        }
        if (chosen.isEmpty()) return

        val conflicts = chosen.filter {
            it.status == AliasTrainingParser.CandidateStatus.CONFLICT_OTHER_SPECIES && !it.ownerIsSeed
        }
        val texts = chosen.map { it.text }

        if (conflicts.isNotEmpty()) {
            val summary = conflicts.joinToString(separator = "\n") {
                "• '${it.text}' (nu bij ${it.matchedSpeciesName ?: "?"})"
            }
            val dlg = AlertDialog.Builder(this)
                .setTitle(R.string.alias_studio_conflict_dialog_title)
                .setMessage(
                    getString(
                        R.string.alias_studio_conflict_batch_move_message,
                        summary,
                        entry.canonical
                    )
                )
                .setNegativeButton(R.string.annuleer, null)
                .setPositiveButton(R.string.alias_studio_conflict_confirm_move) { _, _ ->
                    performBatchAddAliases(entry, texts, replaceConflict = true)
                }
                .create()
            dlg.show()
            DialogStyler.apply(dlg)
            return
        }

        performBatchAddAliases(entry, texts, replaceConflict = false)
    }

    private fun performBatchAddAliases(
        targetEntry: SpeciesEntry,
        aliasTexts: List<String>,
        replaceConflict: Boolean
    ) {
        if (isBusySaving) return
        isBusySaving = true
        binding.progressBar.visibility = View.VISIBLE
        updateCandidateBatchActionsUi()

        lifecycleScope.launch {
            val result = AliasManager.addMultipleUserAliases(
                context = this@AliasBeheerScherm,
                saf = saf,
                speciesId = targetEntry.speciesId,
                aliasTexts = aliasTexts,
                canonical = targetEntry.canonical,
                tilename = targetEntry.tilename,
                replaceConflictIfUserOwned = replaceConflict
            )

            binding.progressBar.visibility = View.GONE
            isBusySaving = false

            when (result) {
                is AliasManager.BatchAddAliasesResult.Completed -> {
                    applyLoadedMaster(result.updatedMaster)
                    applyFilter()
                    renderSelectedSpeciesWorkspace()
                    refreshMissedUtterances()

                    lastCandidates = emptyList()
                    selectedCandidateNorms.clear()
                    binding.tvCandidatesHeader.visibility = View.GONE
                    binding.chipGroupCandidates.visibility = View.GONE
                    binding.chipGroupCandidates.removeAllViews()
                    binding.layoutCandidateBatchActions.visibility = View.GONE

                    val msg = if (result.addedTexts.size == 1) {
                        val singleText = result.addedTexts.first()
                        val movedFrom = result.movedFromSpecies[singleText]
                        if (movedFrom != null) {
                            getString(R.string.alias_studio_moved_single, singleText, movedFrom, targetEntry.canonical)
                        } else {
                            getString(R.string.alias_studio_saved_single, singleText, targetEntry.canonical)
                        }
                    } else {
                        getString(R.string.alias_studio_saved_batch, result.addedTexts.size, targetEntry.canonical)
                    }

                    binding.tvSpeechFeedback.text = msg
                    binding.tvSpeechFeedback.setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_green))
                }

                is AliasManager.BatchAddAliasesResult.NothingToAdd -> {
                    updateCandidateBatchActionsUi()
                    Toast.makeText(this@AliasBeheerScherm, result.reason, Toast.LENGTH_SHORT).show()
                }

                is AliasManager.BatchAddAliasesResult.Error -> {
                    updateCandidateBatchActionsUi()
                    Toast.makeText(
                        this@AliasBeheerScherm,
                        getString(R.string.alias_beheer_save_failed) + " (${result.message})",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun submitManualAlias() {
        val entry = getSelectedSpeciesEntry() ?: return
        val raw = binding.etManualAlias.text?.toString().orEmpty().trim()
        if (raw.isBlank()) return
        val cleaned = AliasTrainingParser.cleanUtteranceToAliasPhrase(raw).ifBlank { raw.lowercase() }
        if (entry.speciesId == SPECIES_ID_DIR_LOCAL && isForbiddenLocalAlias(cleaned)) {
            Toast.makeText(this, getString(R.string.alias_local_forbidden_short_error), Toast.LENGTH_LONG).show()
            return
        }
        saveSingleAlias(entry, cleaned, replaceConflict = false, fromMissedTab = false, clearManualInput = true)
    }

    // ---------- Enkelvoudige opslag (handmatige invoer & tab "Gemist in veld") ----------

    private fun saveSingleAlias(
        targetEntry: SpeciesEntry,
        aliasText: String,
        replaceConflict: Boolean,
        fromMissedTab: Boolean,
        clearManualInput: Boolean = false
    ) {
        if (targetEntry.speciesId == SPECIES_ID_DIR_LOCAL && isForbiddenLocalAlias(aliasText)) {
            Toast.makeText(this, getString(R.string.alias_local_forbidden_short_error), Toast.LENGTH_LONG).show()
            return
        }
        if (isBusySaving) return
        isBusySaving = true
        binding.progressBar.visibility = View.VISIBLE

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

            binding.progressBar.visibility = View.GONE
            isBusySaving = false

            when (result) {
                is AliasManager.SingleAliasResult.Added -> {
                    applyLoadedMaster(result.updatedMaster)
                    applyFilter()
                    renderSelectedSpeciesWorkspace()
                    refreshMissedUtterances()
                    if (clearManualInput) binding.etManualAlias.setText("")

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
                        binding.tvSpeechFeedback.text = msg
                        binding.tvSpeechFeedback.setTextColor(ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_green))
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

    // ---------- Oude verhaspelingen wissen (1 chip of meerdere chips in 1 batch) ----------

    private fun confirmDeleteUserAliases(entry: SpeciesEntry, aliases: List<String>) {
        if (isBusySaving || aliases.isEmpty()) return

        val titleRes = if (aliases.size == 1) {
            R.string.alias_studio_delete_dialog_title
        } else {
            R.string.alias_studio_delete_batch_dialog_title
        }

        val message = if (aliases.size == 1) {
            getString(R.string.alias_studio_delete_dialog_message, aliases.first(), entry.canonical)
        } else {
            val bulletList = aliases.joinToString(separator = "\n") { "• $it" }
            getString(R.string.alias_studio_delete_batch_dialog_message, aliases.size, entry.canonical, bulletList)
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setNegativeButton(R.string.annuleer, null)
            .setPositiveButton(R.string.alias_studio_delete_confirm) { _, _ ->
                performBatchDeleteUserAliases(entry, aliases)
            }
            .create()
        dlg.show()
        DialogStyler.apply(dlg)
    }

    private fun performBatchDeleteUserAliases(entry: SpeciesEntry, aliases: List<String>) {
        if (isBusySaving) return
        isBusySaving = true
        binding.progressBar.visibility = View.VISIBLE
        updateDeleteBatchActionsUi()

        lifecycleScope.launch {
            val result = AliasManager.removeMultipleUserAliases(
                context = this@AliasBeheerScherm,
                saf = saf,
                speciesId = entry.speciesId,
                aliasTextsOrNorms = aliases
            )

            binding.progressBar.visibility = View.GONE
            isBusySaving = false

            when (result) {
                is AliasManager.BatchRemoveAliasesResult.Removed -> {
                    selectedUserAliasesForDelete.removeAll(result.removedTexts.toSet())
                    selectedUserAliasesForDelete.removeAll(aliases.toSet())
                    applyLoadedMaster(result.updatedMaster)
                    applyFilter()
                    renderSelectedSpeciesWorkspace()
                    refreshMissedUtterances()

                    val msg = if (result.removedTexts.size == 1) {
                        getString(R.string.alias_studio_removed_single, result.removedTexts.first(), entry.canonical)
                    } else {
                        getString(R.string.alias_studio_removed_batch, result.removedTexts.size, entry.canonical)
                    }
                    binding.tvSpeechFeedback.text = msg
                    binding.tvSpeechFeedback.setTextColor(0xFFB8E2FF.toInt())
                    Toast.makeText(this@AliasBeheerScherm, msg, Toast.LENGTH_SHORT).show()
                }

                is AliasManager.BatchRemoveAliasesResult.NothingRemoved -> {
                    updateDeleteBatchActionsUi()
                    Toast.makeText(this@AliasBeheerScherm, getString(R.string.alias_beheer_no_changes), Toast.LENGTH_SHORT).show()
                }

                is AliasManager.BatchRemoveAliasesResult.Error -> {
                    updateDeleteBatchActionsUi()
                    Toast.makeText(
                        this@AliasBeheerScherm,
                        getString(R.string.alias_beheer_save_failed) + " (${result.message})",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    // ---------- Soortkiezer-dialoog voor "Gemist in veld" ----------

    private fun openSpeciesPickerForMissed(item: MissedUtteranceAnalyzer.MissedUtterance) {
        val pickerBinding = DialogAliasSpeciesPickerBinding.inflate(layoutInflater)

        val prioritized = allSpecies.sortedWith(
            compareBy(
                { if (it.speciesId == selectedSpeciesId) 0 else 1 },
                { recentSpeciesOrder[it.speciesId] ?: Int.MAX_VALUE },
                { it.canonical.lowercase() }
            )
        )

        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.alias_studio_pick_species_for_alias, item.phrase))
            .setView(pickerBinding.root)
            .setNegativeButton(R.string.annuleer, null)
            .create()

        val pickerAdapter = PickerSpeciesAdapter { sp ->
            dlg.dismiss()
            saveSingleAlias(
                targetEntry = sp,
                aliasText = item.phrase,
                replaceConflict = false,
                fromMissedTab = true
            )
        }
        pickerAdapter.submitList(prioritized)

        pickerBinding.rvPickerSpecies.layoutManager = LinearLayoutManager(this)
        pickerBinding.rvPickerSpecies.adapter = pickerAdapter

        pickerBinding.etPickerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty().trim().lowercase()
                val filtered = if (q.isBlank()) {
                    prioritized
                } else {
                    prioritized.filter { sp ->
                        sp.canonical.lowercase().contains(q) ||
                            (sp.tilename?.lowercase()?.contains(q) == true) ||
                            sp.speciesId.lowercase().contains(q)
                    }
                }
                pickerAdapter.submitList(filtered)
            }
        })

        dlg.show()
        DialogStyler.apply(dlg)
    }

    // ---------- ListAdapters (DiffUtil + ViewBinding) ----------

    private data class SpeciesListItem(
        val entry: SpeciesEntry,
        val userCount: Int,
        val totalCount: Int,
        val isSelected: Boolean
    )

    private inner class PickerSpeciesAdapter(
        private val onPick: (SpeciesEntry) -> Unit
    ) : ListAdapter<SpeciesEntry, PickerSpeciesAdapter.Holder>(PickerDiff) {

        inner class Holder(val vb: ItemAliasSpeciesBinding) : RecyclerView.ViewHolder(vb.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val vb = ItemAliasSpeciesBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val holder = Holder(vb)
            vb.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onPick(getItem(pos))
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val sp = getItem(position)
            val userCount = sp.aliases.count { it.source == AliasManager.SOURCE_USER_TRAINING }
            holder.vb.tvSpeciesName.text = sp.canonical
            holder.vb.tvSpeciesMeta.text = getString(R.string.alias_beheer_species_meta, sp.speciesId, userCount, sp.aliases.size)
            holder.vb.tvUserBadge.visibility = View.GONE
        }
    }

    private object PickerDiff : DiffUtil.ItemCallback<SpeciesEntry>() {
        override fun areItemsTheSame(oldItem: SpeciesEntry, newItem: SpeciesEntry): Boolean =
            oldItem.speciesId == newItem.speciesId

        override fun areContentsTheSame(oldItem: SpeciesEntry, newItem: SpeciesEntry): Boolean =
            oldItem == newItem
    }

    private inner class SpeciesAliasAdapter :
        ListAdapter<SpeciesListItem, SpeciesAliasAdapter.Holder>(SpeciesDiff) {

        inner class Holder(val vb: ItemAliasSpeciesBinding) : RecyclerView.ViewHolder(vb.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val vb = ItemAliasSpeciesBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val holder = Holder(vb)
            vb.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    selectSpecies(getItem(pos).entry)
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            holder.vb.tvSpeciesName.text = item.entry.canonical
            holder.vb.tvSpeciesMeta.text = getString(
                R.string.alias_beheer_species_meta,
                item.entry.speciesId,
                item.userCount,
                item.totalCount
            )

            if (item.userCount > 0) {
                holder.vb.tvUserBadge.visibility = View.VISIBLE
                holder.vb.tvUserBadge.text = "+${item.userCount}"
            } else {
                holder.vb.tvUserBadge.visibility = View.GONE
            }

            holder.vb.cardSpecies.strokeColor = if (item.isSelected) {
                ContextCompat.getColor(this@AliasBeheerScherm, R.color.vt5_green)
            } else {
                0x335D748C
            }
            holder.vb.cardSpecies.strokeWidth = if (item.isSelected) 4 else 2
        }
    }

    private object SpeciesDiff : DiffUtil.ItemCallback<SpeciesListItem>() {
        override fun areItemsTheSame(oldItem: SpeciesListItem, newItem: SpeciesListItem): Boolean =
            oldItem.entry.speciesId == newItem.entry.speciesId

        override fun areContentsTheSame(oldItem: SpeciesListItem, newItem: SpeciesListItem): Boolean =
            oldItem == newItem
    }

    private inner class MissedUtteranceAdapter :
        ListAdapter<MissedUtteranceAnalyzer.MissedUtterance, MissedUtteranceAdapter.Holder>(MissedDiff) {

        inner class Holder(val vb: ItemAliasMissedBinding) : RecyclerView.ViewHolder(vb.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val vb = ItemAliasMissedBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val holder = Holder(vb)
            vb.btnMissedAssign.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    openSpeciesPickerForMissed(getItem(pos))
                }
            }
            vb.btnMissedDismiss.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    val item = getItem(pos)
                    MissedUtteranceAnalyzer.dismissUtterance(this@AliasBeheerScherm, item.norm)
                    refreshMissedUtterances()
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            holder.vb.tvMissedPhrase.text = item.phrase
            holder.vb.tvMissedMeta.text = getString(R.string.alias_studio_missed_meta, item.count, item.rawExample)
        }
    }

    private object MissedDiff : DiffUtil.ItemCallback<MissedUtteranceAnalyzer.MissedUtterance>() {
        override fun areItemsTheSame(
            oldItem: MissedUtteranceAnalyzer.MissedUtterance,
            newItem: MissedUtteranceAnalyzer.MissedUtterance
        ): Boolean = oldItem.norm == newItem.norm

        override fun areContentsTheSame(
            oldItem: MissedUtteranceAnalyzer.MissedUtterance,
            newItem: MissedUtteranceAnalyzer.MissedUtterance
        ): Boolean = oldItem == newItem
    }
}
