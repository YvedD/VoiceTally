package com.yvesds.vt5.features.speech

import android.content.Context
import android.util.Log
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.AliasIndex as RepoAliasIndex
import com.yvesds.vt5.features.alias.AliasRecord
import com.yvesds.vt5.features.alias.AliasManager
import com.yvesds.vt5.utils.LevenshteinUtils
import com.yvesds.vt5.utils.TextUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.math.max

/**
 * AliasMatcher (optimized)
 *
 * - Loads/parses CBOR on Dispatchers.IO and builds heavy indexes on Dispatchers.Default.
 * - Uses a single Deferred loader to avoid duplicate concurrent loads and to let callers await completion.
 * - Builds maps off-main and atomically swaps them in when ready to avoid partially-populated state.
 * - Hotpatch incremental updates avoid full-map copies when possible.
 * - Defensive/gentle fallbacks and clearer logging.
 *
 * Runtime behavior (non-blocking lookups):
 * - findExact(...) and findFuzzyCandidates(...) are non-blocking read paths:
 *   they return quickly with empty results if the in-memory index isn't loaded.
 *   ensureLoaded(...) is the explicit suspending loader to call at app startup.
 */
internal object AliasMatcher {
    private const val TAG = "AliasMatcher"

    // In-memory structures (volatile for quick visibility)
    @Volatile private var loadedIndex: RepoAliasIndex? = null
    @Volatile private var aliasMap: Map<String, List<AliasRecord>>? = null
    @Volatile private var phoneticCache: Map<String, String>? = null
    @Volatile private var firstCharBuckets: Map<Char, List<String>>? = null
    @Volatile private var firstCodeBuckets: Map<Char, List<String>>? = null

    // Synchronization and loader state
    private val cborMissingWarned = AtomicBoolean(false)
    private val loaderScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private const val SHORTLIST_CAP = 400

    init {
        // Observe AliasManager's indexFlow to keep matcher maps in sync
        loaderScope.launch {
            AliasManager.indexFlow.collectLatest { index ->
                if (index != null) {
                    if (loadedIndex === index && aliasMap != null) return@collectLatest
                    applyIndex(index)
                    Log.i(TAG, "Matcher structures updated from AliasManager flow")
                }
            }
        }
    }

    /**
     * Bouwt de zoektabellen op de achtergrond en wisselt ze in één atomaire stap om.
     * Zo zijn aliasMap/phoneticCache/buckets/codeBuckets NOOIT tijdelijk null tijdens live gebruik.
     */
    suspend fun applyIndex(index: RepoAliasIndex) {
        val maps = withContext(Dispatchers.Default) { buildIndexMaps(index) }
        synchronized(this) {
            aliasMap = maps.map
            phoneticCache = maps.phonCache
            firstCharBuckets = maps.buckets
            firstCodeBuckets = maps.codeBuckets
            loadedIndex = index
        }
    }

    /**
     * Ensure internal in-memory alias index is loaded.
     * Now primarily ensures AliasManager has loaded the index.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun ensureLoaded(context: Context, saf: SaFStorageHelper) {
        // Fast path
        if (aliasMap != null && phoneticCache != null) return
        AliasManager.ensureIndexLoadedSuspend(context, saf)
        AliasManager.indexFlow.value?.let { idx ->
            if (aliasMap == null || loadedIndex !== idx) {
                applyIndex(idx)
            }
        }
    }

    /**
     * Force reload zonder ooit de lopende in-memory tabellen eerst op null te zetten.
     * Herlaadt de index vanaf schijf/cache en vervangt de zoektabellen atomair zodra klaar.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun reloadIndex(context: Context, saf: SaFStorageHelper) {
        cborMissingWarned.set(false)
        AliasManager.ensureIndexLoadedSuspend(context, saf, forceReload = true)
        AliasManager.indexFlow.value?.let { idx ->
            applyIndex(idx)
            Log.i(TAG, "Matcher structures atomically reloaded (${idx.json.size} records)")
        }
    }

    /**
     * Non-blocking quick exact match lookup by normalized phrase (real-time safe).
     *
     * NOTE: This function intentionally does NOT call ensureLoaded(...). If the index is not yet loaded,
     * it will return an empty list immediately (fast). If you need a blocking guarantee, call ensureLoaded(...)
     * before invoking this function (e.g. at app startup).
     */
    suspend fun findExact(aliasPhrase: String, context: Context, saf: SaFStorageHelper): List<AliasRecord> = withContext(Dispatchers.Default) {
        val mapSnapshot = aliasMap
        if (mapSnapshot == null) {
            AliasManager.ensureIndexLoadedSuspend(context, saf)
            return@withContext emptyList()
        }

        val normKey = TextUtils.normalizeLowerNoDiacritics(aliasPhrase.trim())
        mapSnapshot[normKey]?.let { return@withContext it }
        val lowerKey = aliasPhrase.trim().lowercase()
        mapSnapshot[lowerKey] ?: emptyList()
    }

    /**
     * Non-blocking fuzzy candidate search using combined scoring.
     *
     * Returns quickly with empty list when index not yet loaded.
     */
    suspend fun findFuzzyCandidates(
        phrase: String,
        context: Context,
        saf: SaFStorageHelper,
        topN: Int = 6,
        threshold: Double = 0.40
    ): List<Pair<AliasRecord, Double>> = withContext(Dispatchers.Default) {
        val map = aliasMap
        val phonCache = phoneticCache
        val buckets = firstCharBuckets
        val codeBuckets = firstCodeBuckets
        if (map == null || phonCache == null || buckets == null || codeBuckets == null) {
            AliasManager.ensureIndexLoadedSuspend(context, saf)
            return@withContext emptyList()
        }

        val q = TextUtils.normalizeLowerNoDiacritics(phrase)
        if (q.isEmpty()) return@withContext emptyList()

        val qLen = q.length
        val maxLenDiff = max(2, qLen / 3)
        val qCol = runCatching { ColognePhonetic.encode(q) }.getOrDefault("")

        // Dedupliceerde shortlist via equivalente beginletters en eerste Cologne-code
        val shortlistKeys = LinkedHashSet<String>(64)
        for (ch in equivalentFirstChars(q[0])) {
            val bucket = buckets[ch] ?: continue
            for (key in bucket) {
                if (kotlin.math.abs(key.length - qLen) <= maxLenDiff) {
                    shortlistKeys.add(key)
                    if (shortlistKeys.size >= SHORTLIST_CAP) break
                }
            }
            if (shortlistKeys.size >= SHORTLIST_CAP) break
        }

        if (qCol.isNotEmpty() && shortlistKeys.size < SHORTLIST_CAP) {
            val codeBucket = codeBuckets[qCol[0]]
            if (codeBucket != null) {
                for (key in codeBucket) {
                    if (kotlin.math.abs(key.length - qLen) <= maxLenDiff) {
                        shortlistKeys.add(key)
                        if (shortlistKeys.size >= SHORTLIST_CAP) break
                    }
                }
            }
        }

        if (shortlistKeys.isEmpty()) return@withContext emptyList()

        val bestByRecord = HashMap<String, Pair<AliasRecord, Double>>(minOf(shortlistKeys.size, 128))

        // phonemize query once if needed
        var qPh: String? = null
        var qPhComputed = false

        for (k in shortlistKeys) {
            val lev = LevenshteinUtils.normalizedRatio(q, k)
            val kCol = phonCache[k] ?: runCatching { ColognePhonetic.encode(k) }.getOrDefault("")
            val colSim = ColognePhonetic.similarityEncoded(qCol, kCol)
            val recs = map[k] ?: continue
            for (r in recs) {
                val phonSim = if (!r.phonemes.isNullOrBlank()) {
                    if (!qPhComputed) {
                        qPh = runCatching { DutchPhonemizer.phonemize(q) }.getOrDefault("")
                        qPhComputed = true
                    }
                    runCatching { DutchPhonemizer.phonemeSimilarity(qPh ?: "", r.phonemes) }.getOrDefault(0.0)
                } else 0.0

                val score = (0.45 * lev + 0.35 * colSim + 0.20 * phonSim).coerceIn(0.0, 1.0)
                if (score >= threshold) {
                    val recKey = r.aliasid.ifBlank { "${r.speciesid}|${r.norm.ifBlank { r.alias }}" }
                    val existing = bestByRecord[recKey]
                    if (existing == null || score > existing.second) {
                        bestByRecord[recKey] = Pair(r, score)
                    }
                }
            }
        }

        if (bestByRecord.isEmpty()) return@withContext emptyList()
        return@withContext bestByRecord.values
            .sortedByDescending { it.second }
            .take(topN)
    }

    /**
     * Hot-patch: add a minimal AliasRecord in-memory so new alias is immediately visible.
     *
     * Keeps first-char and first-code buckets deduplicated and updates phoneticCache.
     */
    fun addAliasHotpatch(speciesId: String, aliasRaw: String, canonical: String? = null, tilename: String? = null) {
        try {
            val norm = TextUtils.normalizeLowerNoDiacritics(aliasRaw)
            if (norm.isBlank()) return

            val aliasLower = aliasRaw.trim().lowercase()
            val col = runCatching { ColognePhonetic.encode(norm) }.getOrDefault("")
            val phon = runCatching { DutchPhonemizer.phonemize(norm) }.getOrDefault("")

            val record = AliasRecord(
                aliasid = "hotpatch_${System.nanoTime()}",
                speciesid = speciesId,
                canonical = canonical ?: aliasLower,
                tilename = tilename,
                alias = aliasLower,
                norm = norm,
                cologne = if (col.isNotBlank()) col else null,
                phonemes = if (phon.isNotBlank()) phon else null,
                weight = 1.0,
                source = "user_field_training"
            )

            synchronized(this) {
                // Working copies
                val currentMap = aliasMap?.mapValues { it.value.toMutableList() }?.toMutableMap() ?: mutableMapOf()
                val currentPhon = phoneticCache?.toMutableMap() ?: mutableMapOf()
                val currentBuckets = firstCharBuckets?.mapValues { it.value.toCollection(LinkedHashSet()) }?.toMutableMap() ?: mutableMapOf()
                val currentCodeBuckets = firstCodeBuckets?.mapValues { it.value.toCollection(LinkedHashSet()) }?.toMutableMap() ?: mutableMapOf()

                val keys = listOf(aliasLower, record.canonical.trim().lowercase(), norm)
                for (k in keys) {
                    if (k.isBlank()) continue
                    val list = currentMap.getOrPut(k) { mutableListOf() }
                    list.add(record)
                    val colForKey = currentPhon.getOrPut(k) {
                        runCatching { ColognePhonetic.encode(k) }.getOrDefault("")
                    }
                    currentBuckets.getOrPut(k[0]) { LinkedHashSet() }.add(k)
                    if (colForKey.isNotEmpty()) {
                        currentCodeBuckets.getOrPut(colForKey[0]) { LinkedHashSet() }.add(k)
                    }
                }

                // Atomic-ish swap: assign immutable views
                aliasMap = currentMap.mapValues { it.value.toList() }
                phoneticCache = currentPhon.toMap()
                firstCharBuckets = currentBuckets.mapValues { it.value.toList() }
                firstCodeBuckets = currentCodeBuckets.mapValues { it.value.toList() }
            }

        } catch (ex: Exception) {
            Log.w(TAG, "addAliasHotpatch failed: ${ex.message}", ex)
        }
    }

    // ----------------------
    // Internal helpers
    // ----------------------

    private fun equivalentFirstChars(c: Char): CharArray {
        return when (c) {
            'f', 'v', 'w' -> charArrayOf('f', 'v', 'w')
            's', 'z' -> charArrayOf('s', 'z')
            'c', 'k', 'g' -> charArrayOf('c', 'k', 'g')
            else -> charArrayOf(c)
        }
    }

    private data class IndexMaps(
        val map: Map<String, List<AliasRecord>>,
        val phonCache: Map<String, String>,
        val buckets: Map<Char, List<String>>,
        val codeBuckets: Map<Char, List<String>>
    )

    private fun buildIndexMaps(idx: RepoAliasIndex): IndexMaps {
        val map = mutableMapOf<String, MutableList<AliasRecord>>()
        val phonCache = mutableMapOf<String, String>()
        val buckets = mutableMapOf<Char, LinkedHashSet<String>>()
        val codeBuckets = mutableMapOf<Char, LinkedHashSet<String>>()

        for (r in idx.json) {
            val keys = mutableSetOf<String>()
            r.alias.trim().takeIf { it.isNotEmpty() }?.let { keys += it.lowercase() }
            r.canonical.trim().takeIf { it.isNotEmpty() }?.let { keys += it.lowercase() }
            r.norm.trim().takeIf { it.isNotEmpty() }?.let { keys += r.norm }

            for (k in keys) {
                map.getOrPut(k) { mutableListOf() }.add(r)
                if (k.isNotEmpty()) {
                    buckets.getOrPut(k[0]) { LinkedHashSet() }.add(k)
                    val col = phonCache.getOrPut(k) {
                        runCatching { ColognePhonetic.encode(k) }.getOrDefault("")
                    }
                    if (col.isNotEmpty()) {
                        codeBuckets.getOrPut(col[0]) { LinkedHashSet() }.add(k)
                    }
                }
            }
        }

        return IndexMaps(
            map = map.mapValues { it.value.toList() },
            phonCache = phonCache.toMap(),
            buckets = buckets.mapValues { it.value.toList() },
            codeBuckets = codeBuckets.mapValues { it.value.toList() }
        )
    }
}