package com.yvesds.vt5.features.telling

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.yvesds.vt5.net.ServerTellingDataItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.Duration.Companion.milliseconds

/**
 * Keeps per-day observation counts per species across all sessions.
 *
 * Performance & safety:
 * - Warm-up reads the 8-day JSON blob once on Dispatchers.IO.
 * - Uses an O(1) reverse index (recordKey -> dateKey) so moving/updating a record never scans all buckets.
 * - Runtime upserts and reads are O(1) in-memory operations with zero JSON/disk I/O on Main.
 * - Persists back to SharedPreferences in the exact same JSON format with a 4s debounce on Dispatchers.IO
 *   and supports an immediate NonCancellable flush via [flushPendingWrites].
 */
object DailySpeciesObservationRankStore {
    private const val PREFS = "vt5_prefs"
    private const val KEY_STATE = "pref_daily_species_observation_rank_state_json"
    private const val RETENTION_DAYS = 8L
    private const val SAVE_DEBOUNCE_MS = 4_000L

    private class DayBucket(
        val dateKey: String,
        val records: MutableMap<String, String> = HashMap(),
        val counts: MutableMap<String, Int> = HashMap()
    )

    private val stateLock = Any()
    private val loadMutex = Mutex()
    private val flushMutex = Mutex()
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val bucketsByDate = HashMap<String, DayBucket>()
    private val recordKeyToDateKey = HashMap<String, String>()
    private val pendingPreInitUpserts = mutableListOf<ServerTellingDataItem>()

    @Volatile
    private var initialized = false
    @Volatile
    private var dirty = false
    @Volatile
    private var dirtyAppContext: Context? = null
    @Volatile
    private var debounceSaveJob: Job? = null

    private val _todayCountsFlow = MutableStateFlow<Map<String, Int>>(emptyMap())
    val todayCountsFlow: StateFlow<Map<String, Int>> = _todayCountsFlow.asStateFlow()

    /**
     * Laadt de bestaande 8-dagen JSON-data eenmalig op Dispatchers.IO en speelt eventuele
     * vroege upserts idempotent af zodat eerdere sessies van vandaag nooit verloren gaan.
     */
    suspend fun warmUp(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!initialized) {
            loadMutex.withLock {
                if (!initialized) {
                    val (loadedBuckets, loadedReverseIndex) = loadFromDisk(appContext)
                    synchronized(stateLock) {
                        bucketsByDate.clear()
                        bucketsByDate.putAll(loadedBuckets)
                        recordKeyToDateKey.clear()
                        recordKeyToDateKey.putAll(loadedReverseIndex)
                        cleanupBucketsLocked()

                        val hadPending = pendingPreInitUpserts.isNotEmpty()
                        for (pendingRecord in pendingPreInitUpserts) {
                            applyUpsertLocked(pendingRecord)
                        }
                        pendingPreInitUpserts.clear()
                        initialized = true

                        if (hadPending) {
                            dirty = true
                            dirtyAppContext = appContext
                            scheduleDebouncedSaveLocked(appContext)
                        }
                    }
                }
            }
        }
        val todaySnapshot = synchronized(stateLock) { todayCountsSnapshotLocked() }
        _todayCountsFlow.value = todaySnapshot
    }

    /**
     * O(1) incrementele geheugen-update zonder JSON-parses of disk-I/O op de caller thread.
     */
    fun upsertRecord(context: Context, record: ServerTellingDataItem) {
        val appContext = context.applicationContext
        var needsWarmUp = false
        val updatedTodaySnapshot: Map<String, Int>?

        synchronized(stateLock) {
            if (!initialized) {
                pendingPreInitUpserts.add(record)
                needsWarmUp = true
            }
            val touchedToday = applyUpsertLocked(record)
            updatedTodaySnapshot = if (touchedToday) todayCountsSnapshotLocked() else null

            if (initialized) {
                dirty = true
                dirtyAppContext = appContext
                scheduleDebouncedSaveLocked(appContext)
            }
        }

        if (updatedTodaySnapshot != null) {
            _todayCountsFlow.value = updatedTodaySnapshot
        }

        if (needsWarmUp) {
            storeScope.launch { warmUp(appContext) }
        }
    }

    /**
     * Retourneert O(1) een snapshot van vandaag uit het geheugen (geen disk-I/O op Main).
     */
    fun getTodayCounts(context: Context): Map<String, Int> {
        if (!initialized) {
            val appContext = context.applicationContext
            storeScope.launch { warmUp(appContext) }
        }
        return synchronized(stateLock) { todayCountsSnapshotLocked() }
    }

    /**
     * Garandeert directe opslag van openstaande wijzigingen op Dispatchers.IO + NonCancellable.
     * Veilig aan te roepen vanuit TellingScherm.onPause().
     */
    suspend fun flushPendingWrites(context: Context) = withContext(Dispatchers.IO + NonCancellable) {
        val appContext = context.applicationContext
        if (!initialized) {
            val hasPending = synchronized(stateLock) { pendingPreInitUpserts.isNotEmpty() }
            if (!hasPending) return@withContext
            warmUp(appContext)
        }

        synchronized(stateLock) {
            debounceSaveJob?.cancel()
            debounceSaveJob = null
        }
        flushDirtyNow(appContext, commit = true)
    }

    private fun applyUpsertLocked(record: ServerTellingDataItem): Boolean {
        val today = LocalDate.now(ZoneId.systemDefault()).toString()
        val key = recordKey(record)
        val newDateKey = dayKeyForRecord(record)
        val newSpeciesId = record.soortid.trim()
        var touchedToday = (newDateKey == today)

        // O(1) verwijdering van eventuele oude bucket-koppeling via reverse-index
        val oldDateKey = recordKeyToDateKey[key]
        if (oldDateKey != null) {
            if (oldDateKey == today) touchedToday = true
            val oldBucket = bucketsByDate[oldDateKey]
            if (oldBucket != null) {
                val oldSpecies = oldBucket.records.remove(key)
                if (oldSpecies != null) {
                    decrementCount(oldBucket.counts, oldSpecies)
                }
            }
        }

        val targetBucket = bucketsByDate.getOrPut(newDateKey) { DayBucket(dateKey = newDateKey) }
        targetBucket.records[key] = newSpeciesId
        if (newSpeciesId.isNotBlank()) {
            targetBucket.counts[newSpeciesId] = (targetBucket.counts[newSpeciesId] ?: 0) + 1
        }
        recordKeyToDateKey[key] = newDateKey

        return touchedToday
    }

    private fun decrementCount(counts: MutableMap<String, Int>, speciesId: String) {
        val prev = counts[speciesId] ?: return
        if (prev <= 1) {
            counts.remove(speciesId)
        } else {
            counts[speciesId] = prev - 1
        }
    }

    private fun todayCountsSnapshotLocked(): Map<String, Int> {
        val today = LocalDate.now(ZoneId.systemDefault()).toString()
        val bucket = bucketsByDate[today] ?: return emptyMap()
        return if (bucket.counts.isEmpty()) emptyMap() else bucket.counts.toMap()
    }

    private fun scheduleDebouncedSaveLocked(appContext: Context) {
        debounceSaveJob?.cancel()
        debounceSaveJob = storeScope.launch {
            delay(SAVE_DEBOUNCE_MS.milliseconds)
            flushDirtyNow(dirtyAppContext ?: appContext, commit = false)
        }
    }

    private suspend fun flushDirtyNow(appContext: Context, commit: Boolean) {
        flushMutex.withLock {
            val snapshotJson = synchronized(stateLock) {
                if (!dirty) return
                dirty = false
                cleanupBucketsLocked()
                encodeBucketsLocked()
            }
            try {
                saveStateJson(appContext, snapshotJson, commit = commit)
            } catch (ex: Exception) {
                synchronized(stateLock) {
                    dirty = true
                    dirtyAppContext = appContext
                }
                Log.w("DailySpeciesRankStore", "Failed saving daily rank state: ${ex.message}", ex)
            }
        }
    }

    private fun cleanupBucketsLocked() {
        val cutoff = LocalDate.now(ZoneId.systemDefault()).minusDays(RETENTION_DAYS)
        val iterator = bucketsByDate.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val date = runCatching { LocalDate.parse(entry.value.dateKey) }.getOrNull() ?: continue
            if (date.isBefore(cutoff)) {
                for (recKey in entry.value.records.keys) {
                    if (recordKeyToDateKey[recKey] == entry.key) {
                        recordKeyToDateKey.remove(recKey)
                    }
                }
                iterator.remove()
            }
        }
    }

    private fun encodeBucketsLocked(): String {
        val state = JSONObject()
        for ((dateKey, bucket) in bucketsByDate) {
            val recordsObj = JSONObject()
            for ((recKey, speciesId) in bucket.records) {
                recordsObj.put(recKey, JSONObject().put("speciesId", speciesId))
            }
            val countsObj = JSONObject()
            for ((speciesId, count) in bucket.counts) {
                if (speciesId.isNotBlank() && count > 0) {
                    countsObj.put(speciesId, count)
                }
            }
            val bucketObj = JSONObject().apply {
                put("dateKey", bucket.dateKey)
                put("records", recordsObj)
                put("counts", countsObj)
            }
            state.put(dateKey, bucketObj)
        }
        return state.toString()
    }

    private fun loadFromDisk(appContext: Context): Pair<Map<String, DayBucket>, Map<String, String>> {
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_STATE, null)
        if (raw.isNullOrBlank()) return emptyMap<String, DayBucket>() to emptyMap()

        return try {
            val state = JSONObject(raw)
            val buckets = HashMap<String, DayBucket>()
            val reverseIndex = HashMap<String, String>()
            val keys = state.keys()
            while (keys.hasNext()) {
                val bKey = keys.next()
                val bucketObj = state.optJSONObject(bKey) ?: continue
                val dateKey = bucketObj.optString("dateKey", bKey)
                val recordsObj = bucketObj.optJSONObject("records") ?: JSONObject()
                val recordsMap = HashMap<String, String>()
                val countsMap = HashMap<String, Int>()

                val recKeys = recordsObj.keys()
                while (recKeys.hasNext()) {
                    val recKey = recKeys.next()
                    val item = recordsObj.optJSONObject(recKey) ?: continue
                    val speciesId = item.optString("speciesId", "").trim()
                    recordsMap[recKey] = speciesId
                    reverseIndex[recKey] = bKey
                    if (speciesId.isNotBlank()) {
                        countsMap[speciesId] = (countsMap[speciesId] ?: 0) + 1
                    }
                }

                buckets[bKey] = DayBucket(
                    dateKey = dateKey,
                    records = recordsMap,
                    counts = countsMap
                )
            }
            buckets to reverseIndex
        } catch (_: Exception) {
            emptyMap<String, DayBucket>() to emptyMap()
        }
    }

    private fun dayKeyForRecord(record: ServerTellingDataItem): String {
        val epochSeconds = record.tijdstip.toLongOrNull()
        val date = if (epochSeconds != null && epochSeconds > 0L) {
            Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()).toLocalDate()
        } else {
            LocalDate.now(ZoneId.systemDefault())
        }
        return date.toString()
    }

    private fun recordKey(record: ServerTellingDataItem): String {
        return when {
            record.tellingid.isNotBlank() && record.idLocal.isNotBlank() -> "${record.tellingid}:${record.idLocal}"
            record.tellingid.isNotBlank() && record.groupid.isNotBlank() -> "${record.tellingid}:${record.groupid}"
            record.groupid.isNotBlank() -> record.groupid
            else -> listOf(record.soortid, record.tijdstip, record.aantal, record.aantalterug, record.lokaal).joinToString(":")
        }
    }

    private fun saveStateJson(appContext: Context, json: String, commit: Boolean = false) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = commit) {
            putString(KEY_STATE, json)
        }
    }
}

