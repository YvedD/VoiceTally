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
 * Keeps day totals per telpost across multiple sessions within the same calendar day.
 *
 * Performance & safety:
 * - Warm-up reads the 8-day JSON blob once on Dispatchers.IO.
 * - Runtime upserts and reads are O(1) in-memory operations with zero JSON/disk I/O on Main.
 * - Persists back to SharedPreferences in the exact same JSON format with a 4s debounce on Dispatchers.IO
 *   and supports an immediate NonCancellable flush via [flushPendingWrites].
 */
object DailyDirectionTotalsStore {
    private const val PREFS = "vt5_prefs"
    private const val KEY_STATE = "pref_daily_direction_totals_state_json"
    private const val RETENTION_DAYS = 8L
    private const val SAVE_DEBOUNCE_MS = 4_000L

    data class Totals(
        val mainTotal: Int,
        val returnTotal: Int
    )

    private data class RecordCounts(
        val main: Int,
        val ret: Int
    )

    private class BucketState(
        val dateKey: String,
        val telpostId: String,
        val records: MutableMap<String, RecordCounts> = HashMap(),
        var mainTotal: Int = 0,
        var returnTotal: Int = 0
    )

    private val stateLock = Any()
    private val loadMutex = Mutex()
    private val flushMutex = Mutex()
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val bucketsByKey = HashMap<String, BucketState>()
    private val pendingPreInitUpserts = mutableListOf<Pair<String?, ServerTellingDataItem>>()

    @Volatile
    private var initialized = false
    @Volatile
    private var dirty = false
    @Volatile
    private var dirtyAppContext: Context? = null
    @Volatile
    private var debounceSaveJob: Job? = null

    private val _todayTotalsFlow = MutableStateFlow(Totals(0, 0))
    val todayTotalsFlow: StateFlow<Totals> = _todayTotalsFlow.asStateFlow()

    /**
     * Laadt de bestaande 8-dagen JSON-data eenmalig op Dispatchers.IO en speelt eventuele
     * vroege upserts idempotent af zodat eerdere sessies van vandaag nooit verloren gaan.
     */
    suspend fun warmUp(context: Context, telpostId: String? = null) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!initialized) {
            loadMutex.withLock {
                if (!initialized) {
                    val loadedBuckets = loadBucketsFromDisk(appContext)
                    synchronized(stateLock) {
                        bucketsByKey.clear()
                        bucketsByKey.putAll(loadedBuckets)
                        cleanupBucketsLocked()

                        val hadPending = pendingPreInitUpserts.isNotEmpty()
                        for ((pendingTelpostId, pendingRecord) in pendingPreInitUpserts) {
                            applyUpsertLocked(pendingTelpostId, pendingRecord)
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
        refreshTotalsFlow(telpostId ?: TellingSessionManager.preselectState.value.telpostId)
    }

    /**
     * O(1) incrementele geheugen-update zonder JSON-parses of disk-I/O op de caller thread.
     */
    fun upsertRecord(context: Context, telpostId: String?, record: ServerTellingDataItem) {
        val appContext = context.applicationContext
        var needsWarmUp = false
        val updatedTodayTotals: Totals?

        synchronized(stateLock) {
            if (!initialized) {
                pendingPreInitUpserts.add(telpostId to record)
                needsWarmUp = true
            }
            val updatedBucketKey = applyUpsertLocked(telpostId, record)
            val currentSessionBucketKey = bucketKey(
                LocalDate.now(ZoneId.systemDefault()).toString(),
                TellingSessionManager.preselectState.value.telpostId
            )
            updatedTodayTotals = if (updatedBucketKey == currentSessionBucketKey) {
                val b = bucketsByKey[currentSessionBucketKey]
                Totals(b?.mainTotal ?: 0, b?.returnTotal ?: 0)
            } else {
                null
            }

            if (initialized) {
                dirty = true
                dirtyAppContext = appContext
                scheduleDebouncedSaveLocked(appContext)
            }
        }

        if (updatedTodayTotals != null) {
            _todayTotalsFlow.value = updatedTodayTotals
        }

        if (needsWarmUp) {
            storeScope.launch { warmUp(appContext, telpostId) }
        }
    }

    /**
     * Leest O(1) de actuele dagtotalen uit het geheugen (geen disk-I/O op Main).
     */
    fun getTodayTotalsForCurrentSession(context: Context): Totals {
        val telpostId = TellingSessionManager.preselectState.value.telpostId
        if (!initialized) {
            val appContext = context.applicationContext
            storeScope.launch { warmUp(appContext, telpostId) }
        }
        return getTotalsInMemory(LocalDate.now(ZoneId.systemDefault()).toString(), telpostId)
    }

    /**
     * Synchroniseert [todayTotalsFlow] direct O(1) vanuit de in-memory cache.
     */
    fun refreshTotalsFlow(telpostId: String? = TellingSessionManager.preselectState.value.telpostId) {
        val totals = getTotalsInMemory(LocalDate.now(ZoneId.systemDefault()).toString(), telpostId)
        _todayTotalsFlow.value = totals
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

    private fun getTotalsInMemory(dateKey: String, telpostId: String?): Totals {
        synchronized(stateLock) {
            val bucket = bucketsByKey[bucketKey(dateKey, telpostId)]
            return Totals(
                mainTotal = bucket?.mainTotal ?: 0,
                returnTotal = bucket?.returnTotal ?: 0
            )
        }
    }

    private fun applyUpsertLocked(telpostId: String?, record: ServerTellingDataItem): String {
        val dateKey = dayKeyForRecord(record)
        val bKey = bucketKey(dateKey, telpostId)
        val bucket = bucketsByKey.getOrPut(bKey) {
            BucketState(dateKey = dateKey, telpostId = telpostId.orEmpty())
        }

        val recKey = recordKey(record)
        val newMain = record.aantal.toIntOrNull() ?: 0
        val newRet = record.aantalterug.toIntOrNull() ?: 0
        val prev = bucket.records.put(recKey, RecordCounts(newMain, newRet))

        bucket.mainTotal += newMain - (prev?.main ?: 0)
        bucket.returnTotal += newRet - (prev?.ret ?: 0)
        return bKey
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
                Log.w("DailyDirectionTotals", "Failed saving daily totals state: ${ex.message}", ex)
            }
        }
    }

    private fun cleanupBucketsLocked() {
        val cutoff = LocalDate.now(ZoneId.systemDefault()).minusDays(RETENTION_DAYS)
        val iterator = bucketsByKey.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val date = runCatching { LocalDate.parse(entry.value.dateKey) }.getOrNull() ?: continue
            if (date.isBefore(cutoff)) {
                iterator.remove()
            }
        }
    }

    private fun encodeBucketsLocked(): String {
        val state = JSONObject()
        for ((bKey, bucket) in bucketsByKey) {
            val recordsObj = JSONObject()
            for ((recKey, counts) in bucket.records) {
                recordsObj.put(
                    recKey,
                    JSONObject().apply {
                        put("main", counts.main)
                        put("return", counts.ret)
                    }
                )
            }
            val bucketObj = JSONObject().apply {
                put("dateKey", bucket.dateKey)
                put("telpostId", bucket.telpostId)
                put("records", recordsObj)
                put("mainTotal", bucket.mainTotal)
                put("returnTotal", bucket.returnTotal)
            }
            state.put(bKey, bucketObj)
        }
        return state.toString()
    }

    private fun loadBucketsFromDisk(appContext: Context): Map<String, BucketState> {
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_STATE, null)
        if (raw.isNullOrBlank()) return emptyMap()

        return try {
            val state = JSONObject(raw)
            val result = HashMap<String, BucketState>()
            val keys = state.keys()
            while (keys.hasNext()) {
                val bKey = keys.next()
                val bucketObj = state.optJSONObject(bKey) ?: continue
                val dateKey = bucketObj.optString("dateKey", "")
                val telpostId = bucketObj.optString("telpostId", "")
                val recordsObj = bucketObj.optJSONObject("records")
                val recordsMap = HashMap<String, RecordCounts>()
                var mainTotal = 0
                var returnTotal = 0

                if (recordsObj != null) {
                    val recKeys = recordsObj.keys()
                    while (recKeys.hasNext()) {
                        val recKey = recKeys.next()
                        val item = recordsObj.optJSONObject(recKey) ?: continue
                        val m = item.optInt("main", 0)
                        val r = item.optInt("return", 0)
                        recordsMap[recKey] = RecordCounts(m, r)
                        mainTotal += m
                        returnTotal += r
                    }
                } else {
                    mainTotal = bucketObj.optInt("mainTotal", 0)
                    returnTotal = bucketObj.optInt("returnTotal", 0)
                }

                result[bKey] = BucketState(
                    dateKey = dateKey,
                    telpostId = telpostId,
                    records = recordsMap,
                    mainTotal = mainTotal,
                    returnTotal = returnTotal
                )
            }
            result
        } catch (_: Exception) {
            emptyMap()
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
            else -> listOf(record.soortid, record.tijdstip, record.aantal, record.aantalterug).joinToString(":")
        }
    }

    private fun bucketKey(dateKey: String, telpostId: String?): String = "$dateKey|${telpostId.orEmpty()}"

    private fun saveStateJson(appContext: Context, json: String, commit: Boolean = false) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = commit) {
            putString(KEY_STATE, json)
        }
    }
}

