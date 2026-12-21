package com.yvesds.vt5.features.telling

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.R
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.helpers.WorldSpeciesAdder
import com.yvesds.vt5.features.recent.RecentSpeciesStore
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.soort.ui.SoortSelectieScherm
import com.yvesds.vt5.net.ServerTellingDataItem
import com.yvesds.vt5.features.network.DataUploader
import com.yvesds.vt5.features.speech.ObservationMode
import com.yvesds.vt5.hoofd.InstellingenScherm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TellingSpeciesManager: Manages species operations for TellingScherm.
 * 
 * Responsibilities:
 * - Add species to tiles (manually or via speech)
 * - Update species counts
 * - Launch species selection screen
 * - Collect observations as records
 * - Manage available species list
 */
class TellingSpeciesManager(
    private val activity: AppCompatActivity,
    private val lifecycleOwner: LifecycleOwner,
    private val safHelper: SaFStorageHelper,
    private val backupManager: TellingBackupManager,
    private val tegelBeheer: TegelBeheer,
    private val prefsName: String
) {
    companion object {
        private const val TAG = "TellingSpeciesManager"
        private const val PREF_TELLING_ID = "pref_telling_id"
    }

    // Available species (flat list for dialogs)
    private var availableSpeciesFlat: List<String> = emptyList()

    // Cached active krenten species IDs (warmed up once on Dispatchers.IO)
    @Volatile
    private var cachedActiveKrentenIds: Set<String>? = null

    // Cached max recents preference (refreshed on onResume, zero SharedPreferences I/O per tap)
    @Volatile
    private var cachedMaxRecents: Int = resolveMaxRecents(activity)

    private fun resolveMaxRecents(context: Context): Int {
        return InstellingenScherm.getMaxFavorieten(context).let {
            if (it == InstellingenScherm.MAX_FAVORIETEN_ALL) {
                com.yvesds.vt5.features.recent.SpeciesUsageScoreStore.MAX_ALL_CAP
            } else {
                it
            }
        }
    }

    fun refreshMaxRecentsFromSettings() {
        cachedMaxRecents = resolveMaxRecents(activity)
    }

    fun getCachedMaxRecents(): Int = cachedMaxRecents

    suspend fun warmUpKrentenCache(forceRefresh: Boolean = false) = withContext(Dispatchers.IO) {
        if (!forceRefresh && cachedActiveKrentenIds != null) return@withContext
        cachedActiveKrentenIds = runCatching {
            com.yvesds.vt5.ai.ModelStore(activity).getActiveKrentenSpeciesIds()
        }.getOrDefault(emptySet())
    }

    // Activity result launcher
    private lateinit var addSoortenLauncher: ActivityResultLauncher<Intent>

    // Callbacks
    data class AddedTileInfo(
        val soortId: String,
        val naam: String,
        val initialCount: Int
    )

    var onSpeciesAdded: ((Int) -> Unit)? = null
    var onSpeciesTilesAdded: ((List<AddedTileInfo>) -> Unit)? = null
    var onLogMessage: ((String, String) -> Unit)? = null
    var onTilesUpdated: (() -> Unit)? = null
    var onRecordCollected: ((ServerTellingDataItem) -> Unit)? = null

    /**
     * Register activity result launchers.
     */
    fun registerLaunchers() {
        addSoortenLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            handleSpeciesSelectionResult(result.resultCode, result.data)
        }
    }

    /**
     * Handle species selection result.
     */
    private fun handleSpeciesSelectionResult(resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK) {
            val newIds = data?.getStringArrayListExtra(SoortSelectieScherm.EXTRA_SELECTED_SOORT_IDS).orEmpty()
            if (newIds.isNotEmpty()) {
                lifecycleOwner.lifecycleScope.launch {
                    try {
                        val snapshot = ServerDataCache.getOrLoad(activity)
                        val speciesById = snapshot.speciesById

                        val existing = tegelBeheer.getTiles()
                        val existingIds = existing.map { it.soortId }.toSet()

                        // Huidige telpost-soorten uit site_species.json (zodat nieuwe soorten écht doorgroeien)
                        val telpostId = TellingSessionManager.preselectState.value.telpostId
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        val telpostSiteIds = telpostId
                            ?.let { snapshot.siteSpeciesBySite[it] }
                            ?.mapTo(HashSet()) { it.soortid }
                            .orEmpty()

                        val additions = newIds
                            .filterNot { it in existingIds }
                            .mapNotNull { sid ->
                                val naam = speciesById[sid]?.soortnaam ?: return@mapNotNull null
                                SoortTile(sid, naam, 0)
                            }

                        if (additions.isNotEmpty()) {
                            // Voeg soorten buiten site_species van deze telpost toe aan lokale lijsten
                            // (alias_master + zelf-groeiende site_species.json)
                            var worldSpeciesAdded = 0

                            for (tile in additions) {
                                if (telpostId != null && tile.soortId !in telpostSiteIds) {
                                    val speciesItem = speciesById[tile.soortId]
                                    if (speciesItem != null) {
                                        val added = withContext(Dispatchers.IO) {
                                            WorldSpeciesAdder.addWorldSpeciesToLocalLists(
                                                context = activity,
                                                saf = safHelper,
                                                speciesId = tile.soortId,
                                                speciesItem = speciesItem,
                                                telpostId = telpostId
                                            )
                                        }
                                        if (added) {
                                            worldSpeciesAdded++
                                            Log.i(TAG, "Added species to local telpost list: ${tile.naam}")
                                        }
                                    }
                                }
                            }

                            // Add new tiles
                            additions.forEach { tile ->
                                tegelBeheer.voegSoortToe(tile.soortId, tile.naam, 0, mergeIfExists = false)
                            }
                            onSpeciesTilesAdded?.invoke(
                                additions.map { AddedTileInfo(it.soortId, it.naam, 0) }
                            )

                            // Log message with world species info
                            val msg = if (worldSpeciesAdded > 0) {
                                "Soorten toegevoegd: ${additions.size} (waarvan $worldSpeciesAdded naar lokale lijst)"
                            } else {
                                "Soorten toegevoegd: ${additions.size}"
                            }
                            onLogMessage?.invoke(msg, "manueel")

                            Toast.makeText(
                                activity,
                                activity.getString(R.string.telling_added_count, additions.size),
                                Toast.LENGTH_SHORT
                            ).show()

                            onTilesUpdated?.invoke()
                            onSpeciesAdded?.invoke(additions.size)
                        }
                    } catch (ex: Exception) {
                        Log.w(TAG, "handleSpeciesSelectionResult failed: ${ex.message}", ex)
                    }
                }
            }
        }
    }

    /**
     * Launch species selection screen.
     */
    fun launchSpeciesSelection() {
        val telpostId = TellingSessionManager.preselectState.value.telpostId
        val activeIds = ArrayList(tegelBeheer.getTiles().map { it.soortId })
        val intent = Intent(activity, SoortSelectieScherm::class.java)
            .putExtra(SoortSelectieScherm.EXTRA_TELPOST_ID, telpostId)
            .putStringArrayListExtra(SoortSelectieScherm.EXTRA_ALREADY_ACTIVE_IDS, activeIds)
            .putExtra(SoortSelectieScherm.EXTRA_FROM_TELLING, true)
        addSoortenLauncher.launch(intent)
    }

    /**
     * Add species to tiles if needed.
     */
    suspend fun addSpeciesToTilesIfNeeded(speciesId: String, canonical: String, extractedCount: Int, isReturn: Boolean = false) {
        withContext(Dispatchers.Main) {
            val added = if (isReturn) {
                tegelBeheer.voegSoortToeIndienNodigReturn(speciesId, canonical, extractedCount)
            } else {
                tegelBeheer.voegSoortToeIndienNodig(speciesId, canonical, extractedCount)
            }
            if (!added) {
                // Species already exists, just increase count
                if (isReturn) {
                    tegelBeheer.verhoogSoortAantalReturn(speciesId, extractedCount)
                } else {
                    tegelBeheer.verhoogSoortAantal(speciesId, extractedCount)
                }
            }
            if (added) {
                onTilesUpdated?.invoke()
            }
            RecentSpeciesStore.recordUse(activity, speciesId, maxEntries = cachedMaxRecents)
            onLogMessage?.invoke(
                "Soort ${if (added) "toegevoegd" else "bijgewerkt"}: $canonical ($extractedCount${if (isReturn) " terug" else ""})",
                "systeem"
            )
        }
    }

    /**
     * Add species to tiles with specified count and observation mode.
     * For LOCAL, a missing tile is created with 0 migration counts so local birds never show on tile counters.
     */
    suspend fun addSpeciesToTiles(
        soortId: String,
        naam: String,
        initialCount: Int,
        mode: ObservationMode = ObservationMode.MAIN
    ) {
        try {
            val snapshot = withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(activity) }
            val canonical = snapshot.speciesById[soortId]?.soortnaam ?: naam

            when (mode) {
                ObservationMode.MAIN -> {
                    tegelBeheer.voegSoortToe(soortId, canonical, initialCount, mergeIfExists = true)
                    onSpeciesTilesAdded?.invoke(listOf(AddedTileInfo(soortId, canonical, initialCount)))
                    onTilesUpdated?.invoke()
                }
                ObservationMode.RETURN -> {
                    tegelBeheer.voegSoortToeReturn(soortId, canonical, initialCount, mergeIfExists = true)
                    onSpeciesTilesAdded?.invoke(listOf(AddedTileInfo(soortId, canonical, initialCount)))
                    onTilesUpdated?.invoke()
                }
                ObservationMode.LOCAL -> {
                    val created = tegelBeheer.voegSoortToeIndienNodig(soortId, canonical, 0)
                    if (created) {
                        onSpeciesTilesAdded?.invoke(listOf(AddedTileInfo(soortId, canonical, 0)))
                        onTilesUpdated?.invoke()
                    }
                }
            }
            RecentSpeciesStore.recordUse(activity, soortId, maxEntries = cachedMaxRecents)
            val suffix = when (mode) {
                ObservationMode.MAIN -> ""
                ObservationMode.RETURN -> " terug"
                ObservationMode.LOCAL -> " lokaal"
            }
            onLogMessage?.invoke("Soort toegevoegd: $canonical ($initialCount$suffix)", "systeem")
        } catch (ex: Exception) {
            Log.w(TAG, "addSpeciesToTiles failed: ${ex.message}", ex)
            onLogMessage?.invoke("Fout bij toevoegen soort $naam", "systeem")
        }
    }

    /**
     * Record recent usage for a locally observed species without touching tile migration counters.
     */
    fun registerLocalSpeciesUse(soortId: String) {
        RecentSpeciesStore.recordUse(activity, soortId, maxEntries = cachedMaxRecents)
    }

    /**
     * Update species count internally (no log message).
     */
    fun updateSoortCountInternal(soortId: String, count: Int) {
        tegelBeheer.verhoogSoortAantal(soortId, count)
        RecentSpeciesStore.recordUse(activity, soortId, maxEntries = cachedMaxRecents)
    }

    /**
     * Update species return count internally (no log message).
     */
    fun updateSoortCountReturnInternal(soortId: String, count: Int) {
        tegelBeheer.verhoogSoortAantalReturn(soortId, count)
        RecentSpeciesStore.recordUse(activity, soortId, maxEntries = cachedMaxRecents)
    }

    /**
     * Collect observation as record and create backup.
     * Supports main, return, and local counts and sets Krentenmonitor flags per category.
     */
    suspend fun buildObservationRecord(
        soortId: String,
        amountMain: Int,
        amountReturn: Int = 0,
        existingRecord: ServerTellingDataItem? = null,
        explicitTimestampSeconds: Long? = null,
        amountLocal: Int = 0
    ): ServerTellingDataItem? {
        return withContext(Dispatchers.IO) {
            try {
                val prefs = activity.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                val tellingId = existingRecord?.tellingid?.takeIf { it.isNotBlank() }
                    ?: prefs.getString(PREF_TELLING_ID, null)

                if (tellingId.isNullOrBlank()) {
                    Log.w(TAG, "No PREF_TELLING_ID available - cannot build observation record")
                    return@withContext null
                }

                val nowEpoch = (explicitTimestampSeconds ?: (System.currentTimeMillis() / 1000L)).toString()
                val currentTimestamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", activity.resources.configuration.locales[0])
                    .format(java.util.Date())

                if (existingRecord != null) {
                    val effectiveLocal = if (amountLocal > 0) amountLocal else (existingRecord.lokaal.toIntOrNull() ?: 0)
                    val total = amountMain + amountReturn + effectiveLocal
                    return@withContext existingRecord.copy(
                        tellingid = tellingId,
                        soortid = soortId,
                        aantal = amountMain.toString(),
                        aantalterug = amountReturn.toString(),
                        lokaal = effectiveLocal.toString(),
                        tijdstip = existingRecord.tijdstip.ifBlank { nowEpoch },
                        uploadtijdstip = currentTimestamp,
                        totaalaantal = total.toString()
                    )
                }

                val krentenIds = cachedActiveKrentenIds ?: runCatching {
                    com.yvesds.vt5.ai.ModelStore(activity).getActiveKrentenSpeciesIds()
                }.getOrDefault(emptySet()).also { cachedActiveKrentenIds = it }
                val isKrent = krentenIds.contains(soortId)
                val hasMigration = amountMain > 0 || amountReturn > 0
                val hasLocal = amountLocal > 0
                val total = amountMain + amountReturn + amountLocal

                val idLocal = DataUploader.getAndIncrementRecordId(activity, tellingId)
                return@withContext ServerTellingDataItem(
                    idLocal = idLocal,
                    tellingid = tellingId,
                    soortid = soortId,
                    aantal = amountMain.toString(),
                    richting = "",
                    aantalterug = amountReturn.toString(),
                    richtingterug = "",
                    sightingdirection = "",
                    lokaal = amountLocal.toString(),
                    aantal_plus = "0",
                    aantalterug_plus = "0",
                    lokaal_plus = "0",
                    markeren = if (isKrent && hasMigration) "1" else "0",
                    markerenlokaal = if (isKrent && hasLocal) "1" else "0",
                    geslacht = "",
                    leeftijd = "",
                    kleed = "",
                    opmerkingen = "",
                    trektype = "",
                    teltype = "",
                    location = "",
                    height = "",
                    tijdstip = nowEpoch,
                    groupid = idLocal,
                    uploadtijdstip = currentTimestamp,
                    totaalaantal = total.toString()
                )
            } catch (e: Exception) {
                Log.w(TAG, "buildObservationRecord failed: ${e.message}", e)
                null
            }
        }
    }

    suspend fun collectFinalAsRecord(
        soortId: String,
        amountMain: Int,
        amountReturn: Int = 0,
        amountLocal: Int = 0
    ) {
        withContext(Dispatchers.IO) {
            try {
                val item = buildObservationRecord(
                    soortId = soortId,
                    amountMain = amountMain,
                    amountReturn = amountReturn,
                    amountLocal = amountLocal
                )
                if (item == null) {
                    return@withContext
                }

                // Notify callback
                withContext(Dispatchers.Main) {
                    onRecordCollected?.invoke(item)
                }

                // Write backup
                try {
                    backupManager.writeRecordBackupSaf(item.tellingid, item)
                } catch (ex: Exception) {
                    Log.w(TAG, "Record backup failed: ${ex.message}", ex)
                }
            } catch (e: Exception) {
                Log.w(TAG, "collectFinalAsRecord failed: ${e.message}", e)
            }
        }
    }

    /**
     * Ensure available species flat list is loaded.
     */
    fun ensureAvailableSpeciesFlat(onReady: (List<String>) -> Unit) {
        if (availableSpeciesFlat.isNotEmpty()) {
            onReady(availableSpeciesFlat)
            return
        }
        lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val snapshot = ServerDataCache.getOrLoad(activity)
                val flat = snapshot.speciesById.map { (id, s) -> "$id||${s.soortnaam}" }.toMutableList()
                
                // Add direction/local pseudo-species at the top
                flat.add(0, "${com.yvesds.vt5.features.alias.SPECIES_ID_DIR_RETURN}||${com.yvesds.vt5.features.alias.SPECIES_NAME_DIR_RETURN}")
                flat.add(1, "${com.yvesds.vt5.features.alias.SPECIES_ID_DIR_LOCAL}||${com.yvesds.vt5.features.alias.SPECIES_NAME_DIR_LOCAL}")

                withContext(Dispatchers.Main) {
                    availableSpeciesFlat = flat
                    onReady(flat)
                }
            } catch (ex: Exception) {
                withContext(Dispatchers.Main) {
                    Log.w(TAG, "ensureAvailableSpeciesFlat failed: ${ex.message}", ex)
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.soort_list_not_available),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    /**
     * Refresh aliases runtime asynchronously after user adds alias.
     */
    fun refreshAliasesRuntimeAsync(
        speechHandler: TellingSpeechHandler,
        onContextRebuilt: ((com.yvesds.vt5.features.speech.MatchContext) -> Unit)?
    ) {
        lifecycleOwner.lifecycleScope.launch {
            try {
                // Reload AliasMatcher index
                withContext(Dispatchers.IO) {
                    try {
                        com.yvesds.vt5.features.speech.AliasMatcher.reloadIndex(activity, safHelper)
                    } catch (ex: Exception) {
                        Log.w(TAG, "AliasMatcher.reloadIndex failed (post addAlias): ${ex.message}", ex)
                    }
                }

                // Reload speech recognition aliases
                speechHandler.loadAliases(forceReload = true)

                // Rebuild match context
                withContext(Dispatchers.Default) {
                    try {
                        val tiles = tegelBeheer.getTiles().map { it.soortId }.toSet()
                        val snapshot = ServerDataCache.getOrLoad(activity)
                        val telpostId = TellingSessionManager.preselectState.value.telpostId
                        val telpostSiteSpecies = telpostId?.takeIf { it.isNotBlank() }
                            ?.let { snapshot.siteSpeciesBySite[it] }
                            ?.mapNotNull { item -> item.soortid.takeIf { id -> id.isNotBlank() && id in snapshot.speciesById } }
                            ?.toSet()
                            .orEmpty()
                        val allSiteSpecies = if (telpostSiteSpecies.isNotEmpty()) {
                            telpostSiteSpecies
                        } else {
                            snapshot.siteSpeciesBySite.values
                                .asSequence()
                                .flatten()
                                .mapNotNull { item -> item.soortid.takeIf { id -> id.isNotBlank() && id in snapshot.speciesById } }
                                .toSet()
                        }
                        val siteAllowed = allSiteSpecies.ifEmpty { snapshot.speciesById.keys }
                        val recents = RecentSpeciesStore.getRecents(activity).map { it.first }.toSet()
                        val speciesById = snapshot.speciesById.mapValues { (_, sp) ->
                            sp.soortnaam to sp.soortkey
                        }

                        val mc = com.yvesds.vt5.features.speech.MatchContext(
                            tilesSpeciesIds = tiles,
                            siteAllowedIds = siteAllowed,
                            recentIds = recents,
                            speciesById = speciesById
                        )
                        onContextRebuilt?.invoke(mc)
                    } catch (ex: Exception) {
                        Log.w(TAG, "buildMatchContext failed (post addAlias): ${ex.message}", ex)
                    }
                }
            } catch (ex: Exception) {
                Log.w(TAG, "refreshAliasesRuntimeAsync overall failed: ${ex.message}", ex)
            }
        }
    }
}
