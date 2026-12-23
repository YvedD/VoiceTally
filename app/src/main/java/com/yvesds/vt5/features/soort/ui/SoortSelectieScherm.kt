package com.yvesds.vt5.features.soort.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.R
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.databinding.SchermSoortSelectieBinding
import com.yvesds.vt5.features.recent.SpeciesUsageScoreStore
import com.yvesds.vt5.features.serverdata.helpers.LocalSiteSpeciesStore
import com.yvesds.vt5.features.serverdata.model.DataSnapshot
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.telling.TellingSessionManager
import com.yvesds.vt5.hoofd.InstellingenScherm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/**
 * VT5 Glassmorfisch soortselectiescherm met 3-laags soortenbron:
 * 1. Standaard (snel): soorten van de huidige telpost (`site_species.json` + lokaal gegroeide lijst).
 * 2. Alle telposten: unie van alle toegewezen telposten + historisch getelde soorten uit Room DB.
 * 3. Wereldlijst: volledige `species.json` via de gedebouncete zoekbalk (met "Wereldlijst"-badge).
 *
 * Alle zware data-voorbereiding, Room-queries en zoeknormalisatie draaien strikt off-Main
 * (`Dispatchers.IO` / `Dispatchers.Default`).
 */
class SoortSelectieScherm : AppCompatActivity() {

    private lateinit var binding: SchermSoortSelectieBinding
    private lateinit var saf: SaFStorageHelper

    private var telpostId: String? = null
    private var fromTelling: Boolean = false
    private var alreadyActiveIds: Set<String> = emptySet()

    private var snapshot: DataSnapshot = DataSnapshot()
    private var initialLoadCompleted: Boolean = false

    data class Row(val soortId: String, val naam: String) {
        val normalizedName: String by lazy { normalizeString(naam) }
    }

    private enum class SpeciesScope {
        TELPOST,
        ALL_SITES,
        SELECTED
    }

    private data class LoadedSpeciesData(
        val snapshot: DataSnapshot,
        val telpostName: String?,
        val telpostIds: Set<String>,
        val telpostRows: List<Row>,
        val allSitesIds: Set<String>,
        val allSitesRows: List<Row>,
        val worldRows: List<Row>,
        val rowsById: Map<String, Row>,
        val recentOrderedIds: List<String>
    )

    private data class SuggestionResult(
        val query: String,
        val items: List<SoortSelectieAdapter.SuggestionRow>
    )

    // 3-laags soortenlijsten (immutable snapshots na loadData)
    @Volatile private var telpostSpeciesIds: Set<String> = emptySet()
    @Volatile private var telpostRows: List<Row> = emptyList()
    @Volatile private var allSitesSpeciesIds: Set<String> = emptySet()
    @Volatile private var allSitesRows: List<Row> = emptyList()
    @Volatile private var worldSpeciesRows: List<Row> = emptyList()
    @Volatile private var rowsByIdCache: Map<String, Row> = emptyMap()

    // Recente soort-IDs in voorkeursvolgorde
    private var recentOrderedIds: List<String> = emptyList()
    // Recente rijen & O(1) lookup set voor de huidige scope
    private var activeRecentRows: List<Row> = emptyList()
    private var activeRecentIdsSet: Set<String> = emptySet()

    // UI state
    private var currentScope: SpeciesScope = SpeciesScope.TELPOST
    private val selectedIds = LinkedHashSet<String>()
    private var lastSearchQuery: String = ""
    private val searchQueryFlow = MutableStateFlow("")

    // Gecachede chip-kleuren
    private var activeChipTextColor: Int = 0
    private var inactiveChipTextColor: Int = 0

    // Adapters
    private lateinit var gridAdapter: SoortSelectieSectionedAdapter
    private lateinit var suggestAdapter: SoortSelectieAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermSoortSelectieBinding.inflate(layoutInflater)
        setContentView(binding.root)

        saf = SaFStorageHelper(this)
        activeChipTextColor = ContextCompat.getColor(this, R.color.vt5_glass_title_text)
        inactiveChipTextColor = ContextCompat.getColor(this, R.color.vt5_glass_subtitle_text)

        telpostId = intent.getStringExtra(EXTRA_TELPOST_ID)?.trim()?.takeIf { it.isNotEmpty() }
        fromTelling = intent.getBooleanExtra(EXTRA_FROM_TELLING, false)
        alreadyActiveIds = intent.getStringArrayListExtra(EXTRA_ALREADY_ACTIVE_IDS)
            ?.toHashSet()
            ?: emptySet()

        // Start met een schone selectie zodat de gebruiker enkel gewenste soorten aanklikt
        selectedIds.clear()

        setupAdapters()
        setupListeners()
        setupSearchPipeline()
        updateHeaderAndActionControls()
        loadData()
    }

    private fun setupAdapters() {
        gridAdapter = SoortSelectieSectionedAdapter(
            isSelected = { id -> id in selectedIds },
            isAlreadyActive = { id -> id in alreadyActiveIds },
            onToggleSpecies = { id, checked, position ->
                if (checked) selectedIds.add(id) else selectedIds.remove(id)
                if (currentScope == SpeciesScope.SELECTED) {
                    rebuildGrid()
                } else {
                    gridAdapter.notifyItemChanged(position, SoortSelectieSectionedAdapter.PAYLOAD_SELECTION)
                    updateHeaderState()
                }
                updateSuggestionsSelection()
                updateHeaderAndActionControls()
            },
            onToggleAllRecents = { checked ->
                if (checked) {
                    selectedIds.addAll(activeRecentIdsSet)
                } else {
                    selectedIds.removeAll(activeRecentIdsSet)
                }
                gridAdapter.notifySelectionChangedForIds(activeRecentIdsSet)
                updateHeaderState()
                updateSuggestionsSelection()
                updateHeaderAndActionControls()
            }
        )

        val spanCount = if (resources.configuration.smallestScreenWidthDp >= 600) 3 else 2
        val glm = GridLayoutManager(this, spanCount, RecyclerView.VERTICAL, false).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return if (gridAdapter.isHeader(position) || gridAdapter.isFooter(position)) {
                        spanCount
                    } else {
                        1
                    }
                }
            }
        }

        binding.rvSoorten.apply {
            setItemViewCacheSize(30)
            layoutManager = glm
            setHasFixedSize(true)
            adapter = gridAdapter
        }

        suggestAdapter = SoortSelectieAdapter(
            isSelected = { id -> id in selectedIds },
            isAlreadyActive = { id -> id in alreadyActiveIds },
            onToggle = { id, checked, position ->
                if (checked) selectedIds.add(id) else selectedIds.remove(id)
                suggestAdapter.notifyItemChanged(position, SoortSelectieAdapter.PAYLOAD_SELECTION)

                if (currentScope == SpeciesScope.SELECTED) {
                    rebuildGrid()
                } else {
                    gridAdapter.notifySelectionChangedForIds(setOf(id))
                    updateHeaderState()
                }
                updateHeaderAndActionControls()
            }
        )

        binding.rvSuggesties.apply {
            layoutManager = LinearLayoutManager(this@SoortSelectieScherm)
            setHasFixedSize(false)
            adapter = suggestAdapter
        }
        binding.cardSuggesties.isVisible = false
    }

    private fun setupListeners() {
        val cancelAction = {
            setResult(RESULT_CANCELED)
            finish()
        }
        binding.btnTerug.setOnClickListener { cancelAction() }
        binding.btnAnnuleer.setOnClickListener { cancelAction() }

        binding.btnOk.setOnClickListener {
            confirmSelection()
        }

        binding.chipScopeTelpost.setOnClickListener {
            selectScope(SpeciesScope.TELPOST)
        }
        binding.chipScopeAllSites.setOnClickListener {
            selectScope(SpeciesScope.ALL_SITES)
        }
        binding.chipScopeSelected.setOnClickListener {
            selectScope(SpeciesScope.SELECTED)
        }

        binding.btnClearSelection.setOnClickListener { view ->
            if (selectedIds.isEmpty()) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val cleared = selectedIds.toSet()
            selectedIds.clear()
            if (currentScope == SpeciesScope.SELECTED) {
                rebuildGrid()
            } else {
                gridAdapter.notifySelectionChangedForIds(cleared)
                updateHeaderState()
            }
            updateSuggestionsSelection()
            updateHeaderAndActionControls()
        }

        binding.etZoek.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                lastSearchQuery = query
                searchQueryFlow.value = query
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        binding.etZoek.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard(v)
                true
            } else {
                false
            }
        }
    }

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private fun setupSearchPipeline() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                searchQueryFlow
                    .debounce(120.milliseconds)
                    .distinctUntilChanged()
                    .mapLatest { rawQuery ->
                        val trimmed = rawQuery.trim()
                        if (trimmed.isEmpty()) {
                            SuggestionResult("", emptyList())
                        } else {
                            SuggestionResult(trimmed, computeSuggestionsOffMain(trimmed))
                        }
                    }
                    .flowOn(Dispatchers.Default)
                    .collectLatest { result ->
                        applySuggestionResult(result)
                    }
            }
        }
    }

    private fun confirmSelection() {
        val chosen = ArrayList(selectedIds)

        // Zelf-groeiende site_species.json wanneer gestart vanuit MetadataScherm (of niet-Telling).
        // Vanuit TellingScherm regelt TellingSpeciesManager dit via WorldSpeciesAdder (incl. alias_master + logging).
        val tid = telpostId
        if (!fromTelling && !tid.isNullOrBlank() && chosen.isNotEmpty()) {
            val newForTelpost = chosen.filter { it !in telpostSpeciesIds }
            if (newForTelpost.isNotEmpty()) {
                val appContext = applicationContext
                val safHelper = saf
                VT5App.appScope.launch(Dispatchers.IO) {
                    withContext(NonCancellable) {
                        for (sid in newForTelpost) {
                            runCatching {
                                LocalSiteSpeciesStore.addSpeciesForTelpost(appContext, safHelper, tid, sid)
                            }.onFailure { ex ->
                                Log.w(TAG, "LocalSiteSpeciesStore update mislukt voor $tid/$sid: ${ex.message}")
                            }
                        }
                    }
                }
            }
        }

        if (!fromTelling) {
            TellingSessionManager.setPreselectedSoorten(chosen)
        }

        val data = Intent().apply {
            putStringArrayListExtra(EXTRA_SELECTED_SOORT_IDS, chosen)
        }
        setResult(RESULT_OK, data)
        finish()
    }

    private fun selectScope(scope: SpeciesScope) {
        if (currentScope == scope) return
        currentScope = scope
        hideKeyboard(binding.etZoek)
        updateScopeChipStyles()
        rebuildGrid()
        updateEmptyState()
    }

    private fun loadData() {
        lifecycleScope.launch {
            val cached = ServerDataCache.getCachedOrNull()?.takeIf { it.hasSpeciesData() }
            val dialog = if (cached == null) {
                ProgressDialogHelper.show(this@SoortSelectieScherm, getString(R.string.telling_loading_species))
            } else {
                null
            }

            try {
                val loaded = withContext(Dispatchers.IO) {
                    val snap = cached ?: ServerDataCache.getOrLoad(this@SoortSelectieScherm)
                    val roomSpeciesIds = runCatching {
                        VoiceTallyDatabase.getDatabase(this@SoortSelectieScherm)
                            .tellingDao()
                            .getAllUniqueSpeciesIds()
                    }.getOrDefault(emptyList())

                    val prefLimit = InstellingenScherm.getMaxFavorieten(this@SoortSelectieScherm)
                    val recentIds = SpeciesUsageScoreStore.getTopSpeciesIds(
                        this@SoortSelectieScherm,
                        limit = if (prefLimit == InstellingenScherm.MAX_FAVORIETEN_ALL) 0 else prefLimit
                    )

                    withContext(Dispatchers.Default) {
                        prepareSpeciesLayers(snap, telpostId, roomSpeciesIds, recentIds)
                    }
                }

                snapshot = loaded.snapshot
                telpostSpeciesIds = loaded.telpostIds
                telpostRows = loaded.telpostRows
                allSitesSpeciesIds = loaded.allSitesIds
                allSitesRows = loaded.allSitesRows
                worldSpeciesRows = loaded.worldRows
                rowsByIdCache = loaded.rowsById
                recentOrderedIds = loaded.recentOrderedIds

                binding.tvSubtitle.text = loaded.telpostName
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.soort_subtitel_default)

                // Als de huidige telpost geen eigen site_species heeft, schakel automatisch naar Alle telposten
                currentScope = if (telpostRows.isNotEmpty()) {
                    SpeciesScope.TELPOST
                } else {
                    SpeciesScope.ALL_SITES
                }

                initialLoadCompleted = true
                updateHeaderAndActionControls()
                rebuildGrid()

                if (lastSearchQuery.isNotBlank()) {
                    val refreshed = withContext(Dispatchers.Default) {
                        SuggestionResult(lastSearchQuery.trim(), computeSuggestionsOffMain(lastSearchQuery.trim()))
                    }
                    applySuggestionResult(refreshed)
                }

                if (allSitesRows.isEmpty() && worldSpeciesRows.isEmpty()) {
                    Toast.makeText(
                        this@SoortSelectieScherm,
                        getString(R.string.soort_no_species_download),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "loadData failed: ${e.message}", e)
                Toast.makeText(
                    this@SoortSelectieScherm,
                    getString(R.string.soort_error_loading, e.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                ProgressDialogHelper.dismissSafely(dialog)
            }
        }
    }

    /**
     * Bouwt de 3 soortenlagen volledig off-Main op:
     * 1. Huidige telpost (`siteSpeciesBySite[telpostId]`)
     * 2. Alle telposten (unie van `siteSpeciesBySite.values` + historische Room-soorten)
     * 3. Wereldlijst (resterende soorten uit `species.json`)
     */
    private fun prepareSpeciesLayers(
        snap: DataSnapshot,
        currentTelpostId: String?,
        roomSpeciesIds: List<String>,
        recentIds: List<String>
    ): LoadedSpeciesData {
        val speciesById = snap.speciesById
        val allRowsById = HashMap<String, Row>(speciesById.size)
        speciesById.forEach { (id, sp) ->
            allRowsById[id] = Row(id, sp.soortnaam)
        }

        // Laag 1: huidige telpost
        val telpostIds = LinkedHashSet<String>()
        if (!currentTelpostId.isNullOrBlank()) {
            snap.siteSpeciesBySite[currentTelpostId]?.forEach { item ->
                if (item.soortid in allRowsById) {
                    telpostIds.add(item.soortid)
                }
            }
        }
        val telpostList = telpostIds
            .mapNotNull { allRowsById[it] }
            .sortedBy { it.naam.lowercase(Locale.ROOT) }

        // Laag 2: unie van alle telposten + historisch getelde Room-soorten
        val allSiteIds = LinkedHashSet<String>(telpostIds.size + roomSpeciesIds.size + 64)
        allSiteIds.addAll(telpostIds)
        snap.siteSpeciesBySite.values.forEach { list ->
            list.forEach { item ->
                if (item.soortid in allRowsById) {
                    allSiteIds.add(item.soortid)
                }
            }
        }
        roomSpeciesIds.forEach { sid ->
            if (sid in allRowsById) {
                allSiteIds.add(sid)
            }
        }

        val allSitesList: List<Row>
        val worldList: List<Row>
        if (allSiteIds.isNotEmpty()) {
            allSitesList = allSiteIds
                .mapNotNull { allRowsById[it] }
                .sortedBy { it.naam.lowercase(Locale.ROOT) }
            worldList = allRowsById.values
                .filter { it.soortId !in allSiteIds }
                .sortedBy { it.naam.lowercase(Locale.ROOT) }
        } else {
            // Veilige fallback wanneer er helemaal geen site_species of Room-historiek aanwezig is
            allSitesList = allRowsById.values.sortedBy { it.naam.lowercase(Locale.ROOT) }
            worldList = emptyList()
        }

        val telpostName = currentTelpostId?.let { snap.sitesById[it]?.telpostnaam }

        return LoadedSpeciesData(
            snapshot = snap,
            telpostName = telpostName,
            telpostIds = telpostIds,
            telpostRows = telpostList,
            allSitesIds = allSiteIds,
            allSitesRows = allSitesList,
            worldRows = worldList,
            rowsById = allRowsById,
            recentOrderedIds = recentIds
        )
    }

    private fun computeSuggestionsOffMain(query: String): List<SoortSelectieAdapter.SuggestionRow> {
        val normalizedQuery = normalizeString(query)
        if (normalizedQuery.isEmpty()) return emptyList()

        val maxResults = 16
        val results = ArrayList<SoortSelectieAdapter.SuggestionRow>(maxResults)
        val seenIds = HashSet<String>(maxResults * 2)

        // 1. Eerst huidige telpost (hoogste relevantie)
        for (row in telpostRows) {
            if (matchesQuery(row, normalizedQuery) && seenIds.add(row.soortId)) {
                results.add(SoortSelectieAdapter.SuggestionRow(row, isWorldSpecies = false))
                if (results.size >= maxResults) return results
            }
        }

        // 2. Daarna overige telposten + Room-historiek
        for (row in allSitesRows) {
            if (row.soortId !in seenIds && matchesQuery(row, normalizedQuery) && seenIds.add(row.soortId)) {
                results.add(SoortSelectieAdapter.SuggestionRow(row, isWorldSpecies = false))
                if (results.size >= maxResults) return results
            }
        }

        // 3. Tot slot volledige wereldlijst (species.json) met Wereldlijst-badge
        for (row in worldSpeciesRows) {
            if (row.soortId !in seenIds && matchesQuery(row, normalizedQuery) && seenIds.add(row.soortId)) {
                results.add(SoortSelectieAdapter.SuggestionRow(row, isWorldSpecies = true))
                if (results.size >= maxResults) return results
            }
        }

        return results
    }

    private fun applySuggestionResult(result: SuggestionResult) {
        if (result.query.isEmpty()) {
            suggestAdapter.submitList(emptyList())
            binding.cardSuggesties.isVisible = false
            updateEmptyState()
            return
        }

        suggestAdapter.submitList(result.items)
        binding.cardSuggesties.isVisible = result.items.isNotEmpty()
        updateEmptyState(hasSearchQuery = true, searchHasResults = result.items.isNotEmpty())
    }

    private fun rebuildGrid() {
        when (currentScope) {
            SpeciesScope.SELECTED -> {
                activeRecentRows = emptyList()
                activeRecentIdsSet = emptySet()

                val chosenRows = selectedIds
                    .mapNotNull { rowsByIdCache[it] }
                    .sortedBy { it.naam.lowercase(Locale.ROOT) }
                val items = chosenRows.map { SoortSelectieSectionedAdapter.RowUi.Species(it) }
                gridAdapter.submitList(items)
            }

            SpeciesScope.TELPOST, SpeciesScope.ALL_SITES -> {
                val baseRows = if (currentScope == SpeciesScope.TELPOST) telpostRows else allSitesRows
                val scopeIds = if (currentScope == SpeciesScope.TELPOST) {
                    telpostSpeciesIds
                } else {
                    if (allSitesSpeciesIds.isNotEmpty()) allSitesSpeciesIds else rowsByIdCache.keys
                }

                val recents = ArrayList<Row>(recentOrderedIds.size.coerceAtMost(baseRows.size))
                val recentsSet = HashSet<String>()
                for (id in recentOrderedIds) {
                    if (id in scopeIds) {
                        val row = rowsByIdCache[id]
                        if (row != null && recentsSet.add(id)) {
                            recents.add(row)
                        }
                    }
                }

                activeRecentRows = recents
                activeRecentIdsSet = recentsSet

                val restAlpha = if (recentsSet.isEmpty()) {
                    baseRows
                } else {
                    baseRows.filterNot { it.soortId in recentsSet }
                }

                submitSectionedGrid(recents, restAlpha)
            }
        }
        updateEmptyState()
    }

    private fun submitSectionedGrid(recents: List<Row>, restAlpha: List<Row>) {
        val estimatedSize = if (recents.isNotEmpty()) {
            recents.size + restAlpha.size + 2
        } else {
            restAlpha.size
        }
        val items = ArrayList<SoortSelectieSectionedAdapter.RowUi>(estimatedSize)

        if (recents.isNotEmpty()) {
            val allSel = recents.all { it.soortId in selectedIds }
            items.add(
                SoortSelectieSectionedAdapter.RowUi.RecentsHeader(
                    recentsCount = recents.size,
                    allSelected = allSel
                )
            )
            recents.forEach { items.add(SoortSelectieSectionedAdapter.RowUi.RecenteSpecies(it)) }
            items.add(SoortSelectieSectionedAdapter.RowUi.RecentsFooter(remainingCount = restAlpha.size))
        }

        restAlpha.forEach { items.add(SoortSelectieSectionedAdapter.RowUi.Species(it)) }
        gridAdapter.submitList(items)
    }

    private fun updateHeaderState() {
        val idx = gridAdapter.currentList.indexOfFirst {
            it is SoortSelectieSectionedAdapter.RowUi.RecentsHeader
        }
        if (idx < 0) return

        val current = gridAdapter.currentList[idx] as? SoortSelectieSectionedAdapter.RowUi.RecentsHeader
            ?: return
        val allRecentsSelected = activeRecentIdsSet.isNotEmpty() && activeRecentIdsSet.all { it in selectedIds }

        if (current.allSelected != allRecentsSelected) {
            val updatedList = gridAdapter.currentList.toMutableList().apply {
                set(idx, current.copy(allSelected = allRecentsSelected))
            }
            gridAdapter.submitList(updatedList)
        }
    }

    private fun updateSuggestionsSelection() {
        if (binding.cardSuggesties.isVisible) {
            for (i in 0 until suggestAdapter.itemCount) {
                suggestAdapter.notifyItemChanged(i, SoortSelectieAdapter.PAYLOAD_SELECTION)
            }
        }
    }

    private fun updateHeaderAndActionControls() {
        val selCount = selectedIds.size
        binding.tvTeller.text = getString(R.string.soort_teller_badge, selCount)

        binding.chipScopeTelpost.isVisible = telpostRows.isNotEmpty()
        binding.chipScopeTelpost.text = getString(R.string.soort_scope_telpost, telpostRows.size)
        binding.chipScopeAllSites.text = getString(R.string.soort_scope_all_sites, allSitesRows.size)
        binding.chipScopeSelected.text = getString(R.string.soort_scope_selected, selCount)
        binding.btnClearSelection.isVisible = selCount > 0

        updateScopeChipStyles()

        binding.btnOk.text = when {
            fromTelling && selCount > 0 -> getString(R.string.soort_btn_add_count, selCount)
            fromTelling -> getString(R.string.soort_btn_add)
            selCount > 0 -> getString(R.string.soort_btn_start_count, selCount)
            else -> getString(R.string.verder)
        }
    }

    private fun updateScopeChipStyles() {
        applyChipStyle(binding.chipScopeTelpost, currentScope == SpeciesScope.TELPOST)
        applyChipStyle(binding.chipScopeAllSites, currentScope == SpeciesScope.ALL_SITES)
        applyChipStyle(binding.chipScopeSelected, currentScope == SpeciesScope.SELECTED)
    }

    private fun applyChipStyle(chip: TextView, active: Boolean) {
        chip.setBackgroundResource(
            if (active) R.drawable.bg_vt5_glass_chip_active else R.drawable.bg_vt5_glass_chip_inactive
        )
        chip.setTextColor(if (active) activeChipTextColor else inactiveChipTextColor)
    }

    private fun updateEmptyState(
        hasSearchQuery: Boolean = lastSearchQuery.isNotBlank(),
        searchHasResults: Boolean = suggestAdapter.itemCount > 0
    ) {
        when {
            hasSearchQuery && !searchHasResults -> {
                binding.tvEmptyState.setText(R.string.soort_empty_search)
                binding.tvEmptyState.isVisible = true
            }
            !hasSearchQuery && currentScope == SpeciesScope.SELECTED && selectedIds.isEmpty() -> {
                binding.tvEmptyState.setText(R.string.soort_empty_selected)
                binding.tvEmptyState.isVisible = true
            }
            else -> {
                binding.tvEmptyState.isVisible = false
            }
        }
    }

    private fun matchesQuery(row: Row, normalizedQuery: String): Boolean {
        return row.normalizedName.contains(normalizedQuery) ||
            row.soortId.lowercase(Locale.ROOT).contains(normalizedQuery)
    }

    private fun hideKeyboard(view: android.view.View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    override fun onResume() {
        super.onResume()
        if (!initialLoadCompleted || lastSearchQuery.isNotBlank()) return

        lifecycleScope.launch {
            val refreshedRecents = withContext(Dispatchers.IO) {
                val prefLimit = InstellingenScherm.getMaxFavorieten(this@SoortSelectieScherm)
                SpeciesUsageScoreStore.getTopSpeciesIds(
                    this@SoortSelectieScherm,
                    limit = if (prefLimit == InstellingenScherm.MAX_FAVORIETEN_ALL) 0 else prefLimit
                )
            }
            if (refreshedRecents != recentOrderedIds) {
                recentOrderedIds = refreshedRecents
                rebuildGrid()
            }
        }
    }

    companion object {
        private const val TAG = "SoortSelectieScherm"
        const val EXTRA_TELPOST_ID = "extra_telpost_id"
        const val EXTRA_SELECTED_SOORT_IDS = "extra_selected_soort_ids"
        const val EXTRA_ALREADY_ACTIVE_IDS = "extra_already_active_ids"
        const val EXTRA_FROM_TELLING = "extra_from_telling"

        private val COMBINING_DIACRITICS_REGEX = "\\p{InCombiningDiacriticalMarks}+".toRegex()
        private val WHITESPACE_REGEX = "\\s+".toRegex()

        fun normalizeString(text: String): String {
            return Normalizer.normalize(text, Normalizer.Form.NFD)
                .replace(COMBINING_DIACRITICS_REGEX, "")
                .lowercase(Locale.getDefault())
                .trim()
                .replace(WHITESPACE_REGEX, " ")
        }
    }
}
