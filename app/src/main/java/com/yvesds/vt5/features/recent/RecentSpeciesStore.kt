package com.yvesds.vt5.features.recent

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verbeterde 'recent gebruikt' opslag met in-memory caching.
 * - Bewaart max [DEFAULT_MAX_RECENTS] soortIDs met laatste gebruikstijd, meest recent eerst.
 * - recordUse() werkt direct in-memory (O(1)) en schrijft gedebounced op Dispatchers.IO.
 * - flushPendingWrites() garandeert dat openstaande wijzigingen bij onPause() worden opgeslagen.
 *
 * Let op:
 * - Deze store is globaal (app-breed), niet telpost-specifiek.
 * - Filter recents zelf tegen de actuele lijst voor de gekozen telpost.
 */
object RecentSpeciesStore {
    private const val TAG = "RecentSpeciesStore"
    private const val PREFS = "recent_species_prefs"
    private const val KEY = "recent_species_list"
    private const val DEFAULT_MAX_RECENTS = 30 // maximum aantal recente soorten
    private const val SAVE_DEBOUNCE_MS = 2_000L

    private val stateLock = Any()
    private val loadMutex = Mutex()
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushMutex = Mutex()
    @Volatile
    private var debounceSaveJob: Job? = null
    @Volatile
    private var legacyDirty = false
    private var legacyRecentsCache: MutableList<Pair<String, Long>>? = null
    private val pendingLegacyUses = mutableListOf<Triple<String, Long, Int>>()

    // In-memory cache van recente soorten
    @Volatile
    private var cachedRecents: List<Pair<String, Long>>? = null
    // Memory-efficient lookup voor membership checks (atomair vervangen voor lock-vrije reads)
    @Volatile
    private var cachedRecentIdsSet = ConcurrentHashMap<String, Boolean>()

    suspend fun warmUp(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        SpeciesUsageScoreStore.warmUp(appContext)
        ensureLegacyLoaded(appContext)
    }

    private suspend fun ensureLegacyLoaded(appContext: Context) {
        loadMutex.withLock {
            val loaded = if (legacyRecentsCache == null) {
                load(appContext).toMutableList()
            } else {
                null
            }
            synchronized(stateLock) {
                val list = legacyRecentsCache ?: loaded!!.also {
                    legacyRecentsCache = it
                }
                if (pendingLegacyUses.isNotEmpty()) {
                    for ((soortId, ts, maxEntries) in pendingLegacyUses) {
                        applyLegacyUseLocked(list, soortId, ts, maxEntries)
                    }
                    pendingLegacyUses.clear()
                    legacyDirty = true
                    scheduleDebouncedLegacySaveLocked(appContext)
                }
            }
        }
    }

    /**
     * Registreer het gebruik van een soort-id (non-blocking op Main).
     * Markeert dirty synchroon in-memory en schrijft gedebounced op Dispatchers.IO.
     */
    fun recordUse(context: Context, soortId: String, maxEntries: Int = DEFAULT_MAX_RECENTS) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        var needsWarmUp = false

        // Directe O(1) in-memory markering zonder disk-I/O
        cachedRecentIdsSet[soortId] = true

        // Score-based favorites model (synchrone dirty-markering + gedebounced IO)
        SpeciesUsageScoreStore.recordUse(appContext, soortId)

        synchronized(stateLock) {
            legacyDirty = true
            val list = legacyRecentsCache
            if (list != null) {
                applyLegacyUseLocked(list, soortId, now, maxEntries)
                scheduleDebouncedLegacySaveLocked(appContext)
            } else {
                pendingLegacyUses.add(Triple(soortId, now, maxEntries))
                needsWarmUp = true
            }
        }

        if (needsWarmUp) {
            storeScope.launch { ensureLegacyLoaded(appContext) }
        }
    }

    private fun applyLegacyUseLocked(
        list: MutableList<Pair<String, Long>>,
        soortId: String,
        ts: Long,
        maxEntries: Int
    ) {
        list.removeAll { it.first == soortId }
        list.add(0, soortId to ts)
        if (list.size > maxEntries) {
            list.subList(maxEntries, list.size).clear()
        }
        val snapshot = list.toList()
        cachedRecents = snapshot
        val newSet = ConcurrentHashMap<String, Boolean>(snapshot.size)
        snapshot.forEach { (id, _) -> newSet[id] = true }
        cachedRecentIdsSet = newSet
    }

    /**
     * Flusht openstaande (gedebounced) writes van zowel SpeciesUsageScoreStore als legacy recents.
     * Veilig aan te roepen vanuit onPause().
     */
    suspend fun flushPendingWrites(context: Context) = withContext(Dispatchers.IO + NonCancellable) {
        val appContext = context.applicationContext
        SpeciesUsageScoreStore.flushPendingWrites(appContext)

        val needsLoad = synchronized(stateLock) {
            debounceSaveJob?.cancel()
            debounceSaveJob = null
            legacyRecentsCache == null && (legacyDirty || pendingLegacyUses.isNotEmpty())
        }
        if (needsLoad) {
            ensureLegacyLoaded(appContext)
        }
        flushLegacy(appContext, commit = true)
    }

    private fun scheduleDebouncedLegacySaveLocked(appContext: Context) {
        debounceSaveJob?.cancel()
        debounceSaveJob = storeScope.launch {
            delay(SAVE_DEBOUNCE_MS.milliseconds)
            flushLegacy(appContext, commit = false)
        }
    }

    private suspend fun flushLegacy(appContext: Context, commit: Boolean) {
        flushMutex.withLock {
            val snapshot = synchronized(stateLock) {
                val list = legacyRecentsCache
                if (list != null && pendingLegacyUses.isNotEmpty()) {
                    for ((soortId, ts, maxEntries) in pendingLegacyUses) {
                        applyLegacyUseLocked(list, soortId, ts, maxEntries)
                    }
                    pendingLegacyUses.clear()
                    legacyDirty = true
                }
                if (!legacyDirty) return
                val current = legacyRecentsCache ?: return
                legacyDirty = false
                current.toList()
            }
            if (!save(appContext, snapshot, commit = commit)) {
                synchronized(stateLock) {
                    legacyDirty = true
                }
            }
        }
    }

    /**
     * Retourneert lijst van (soortId, lastUsedMillis), meest recent eerst.
     * De score-store bepaalt de 30-dagenwindow; deze façade geeft de volledige set terug.
     */
    fun getRecents(context: Context): List<Pair<String, Long>> {
        val loaded = SpeciesUsageScoreStore.getRecents(context, limit = 0)
        cachedRecents = loaded
        val newSet = ConcurrentHashMap<String, Boolean>(loaded.size)
        loaded.forEach { (id, _) -> newSet[id] = true }
        cachedRecentIdsSet = newSet
        return loaded
    }

    /**
     * Retourneert de unieke soortIDs van alle soorten die in de afgelopen 30 dagen zijn gebruikt.
     */
    fun getRecentSpeciesIds30Days(context: Context): List<String> {
        val thirtyDaysAgo = System.currentTimeMillis() - (30L * 24L * 60L * 60L * 1000L)
        val recents = getRecents(context)
        val ids = recents.filter { it.second >= thirtyDaysAgo }.map { it.first }
        return if (ids.isNotEmpty()) ids else recents.map { it.first }
    }

    /**
     * Snel controleren of een soortId recent is gebruikt
     */
    @Suppress("unused")
    fun isRecent(context: Context, soortId: String): Boolean {
        if (cachedRecentIdsSet.containsKey(soortId)) {
            return cachedRecentIdsSet[soortId] == true
        }

        // Cache vullen als die nog niet bestaat
        if (cachedRecents == null) {
            getRecents(context)
        }

        return cachedRecentIdsSet[soortId] == true
    }

    private fun load(context: Context): List<Pair<String, Long>> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id", "")
                val ts = o.optLong("ts", 0L)
                if (id.isNotBlank() && ts > 0L) id to ts else null
            }
        }.getOrElse { e ->
            Log.e(TAG, "Error loading recents: ${e.message}", e)
            emptyList()
        }
    }

    private fun save(context: Context, items: List<Pair<String, Long>>, commit: Boolean = false): Boolean {
        return try {
            val arr = JSONArray()
            items.forEach { (id, ts) ->
                arr.put(JSONObject().put("id", id).put("ts", ts))
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit(commit = commit) {
                    putString(KEY, arr.toString())
                }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error saving recents: ${e.message}", e)
            false
        }
    }

    /**
     * Handmatig de cache leegmaken (gebruikt in testsituaties)
     */
    @Suppress("unused")
    fun invalidateCache() {
        synchronized(stateLock) {
            debounceSaveJob?.cancel()
            debounceSaveJob = null
            legacyDirty = false
            legacyRecentsCache = null
            pendingLegacyUses.clear()
            cachedRecents = null
            cachedRecentIdsSet = ConcurrentHashMap()
        }
    }
}