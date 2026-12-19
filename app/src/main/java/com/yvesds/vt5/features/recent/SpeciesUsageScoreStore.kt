@file:Suppress("unused")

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
 * Score-based "favorites" for species, based on usage across the last 7 days.
 *
 * Requirements / design:
 * - No pinned list; purely score-based.
 * - Keep only species used within the last [RECENT_WINDOW_DAYS] days.
 * - Sessions are still retained as a safety/history window, but the 7-day rule takes precedence.
 * - Additional time-based decay is applied (week-scale) so older usage slowly fades.
 * - Numeric limits use the top scored species within the 7-day window.
 * - "ALLE" in settings means: use the full 7-day set without an additional cap.
 */
@Suppress("unused")
object SpeciesUsageScoreStore {
    private const val TAG = "SpeciesUsageScoreStore"

    private const val PREFS = "species_usage_score_prefs"
    private const val KEY_STATE = "state_json"

    /** Keep a rolling safety window of recent sessions. */
    private const val MAX_SESSIONS = 75

    /** Safety cap for explicit numeric limits. */
    const val MAX_ALL_CAP = 200

    /** Hard retention window for recent/favorite species (30 dagen). */
    private const val RECENT_WINDOW_DAYS = 30L
    private const val RECENT_WINDOW_MS = RECENT_WINDOW_DAYS * 24L * 60L * 60L * 1000L

    /**
     * Decay half-life around 30 days.
     * score(t) = score0 * exp(-lambda * dtDays)
     * where lambda = ln(2)/halfLifeDays
     */
    private const val HALF_LIFE_DAYS = 30.0
    private const val SAVE_DEBOUNCE_MS = 2_000L

    private val stateLock = Any()
    private val loadMutex = Mutex()
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushMutex = Mutex()
    @Volatile
    private var debounceSaveJob: Job? = null
    private val dirtyContexts = ConcurrentHashMap<String, Context>()
    private val pendingUsesByContext = HashMap<String, MutableList<Pair<String, Long>>>()

    private val memCacheByContext = ConcurrentHashMap<String, State>()

    data class Entry(
        val soortId: String,
        var score: Double,
        var lastUsedMs: Long,
        var lastSessionId: Long
    )

    data class Session(
        val id: Long,
        val startedMs: Long,
        val speciesIds: MutableSet<String>
    )

    data class State(
        var nextSessionId: Long,
        val sessions: MutableList<Session>,
        val entries: MutableMap<String, Entry>
    )

    suspend fun warmUp(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val ck = cacheKey(appContext)
        loadMutex.withLock {
            val loadedState = if (memCacheByContext[ck] == null) {
                loadFromDisk(appContext)
            } else {
                null
            }
            val shouldScheduleSave = synchronized(stateLock) {
                val st = memCacheByContext[ck] ?: loadedState!!.also {
                    memCacheByContext[ck] = it
                }
                val pending = pendingUsesByContext.remove(ck)
                if (!pending.isNullOrEmpty()) {
                    for ((soortId, ts) in pending) {
                        applyUseLocked(st, soortId, ts)
                    }
                    dirtyContexts[ck] = appContext
                    true
                } else {
                    false
                }
            }
            if (shouldScheduleSave) {
                synchronized(stateLock) {
                    scheduleDebouncedSaveLocked(appContext)
                }
            }
        }
    }

    @Suppress("unused")
    fun startNewSession(context: Context) {
        val appContext = context.applicationContext
        val ck = cacheKey(appContext)
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            val st = load(appContext)
            val sid = st.nextSessionId++

            st.sessions.add(0, Session(id = sid, startedMs = now, speciesIds = LinkedHashSet()))
            trimSessions(st)
            pruneState(st, now)
            dirtyContexts[ck] = appContext
            scheduleDebouncedSaveLocked(appContext)
        }
    }

    @Suppress("unused")
    fun recordUse(context: Context, soortId: String) {
        val appContext = context.applicationContext
        val ck = cacheKey(appContext)
        val now = System.currentTimeMillis()
        var needsWarmUp = false

        synchronized(stateLock) {
            dirtyContexts[ck] = appContext
            val st = memCacheByContext[ck]
            if (st != null) {
                applyUseLocked(st, soortId, now)
                scheduleDebouncedSaveLocked(appContext)
            } else {
                pendingUsesByContext.getOrPut(ck) { mutableListOf() }.add(soortId to now)
                needsWarmUp = true
            }
        }

        if (needsWarmUp) {
            storeScope.launch { warmUp(appContext) }
        }
    }

    private fun applyUseLocked(st: State, soortId: String, now: Long) {
        pruneState(st, now)

        val session = st.sessions.firstOrNull() ?: run {
            val sid = st.nextSessionId++
            val s = Session(id = sid, startedMs = now, speciesIds = LinkedHashSet())
            st.sessions.add(0, s)
            trimSessions(st)
            s
        }

        session.speciesIds.add(soortId)

        val entry = st.entries[soortId]
        val decayedScore = entry?.let { decayScore(it.score, it.lastUsedMs, now) } ?: 0.0
        val newScore = decayedScore + 1.0

        if (entry == null) {
            st.entries[soortId] = Entry(
                soortId = soortId,
                score = newScore,
                lastUsedMs = now,
                lastSessionId = session.id
            )
        } else {
            entry.score = newScore
            entry.lastUsedMs = now
            entry.lastSessionId = session.id
        }

        pruneState(st, now)
    }

    /**
     * Schrijft eventuele openstaande (gedebounced) wijzigingen direct weg naar SharedPreferences.
     * Veilig om aan te roepen vanuit onPause().
     */
    suspend fun flushPendingWrites(context: Context) = withContext(Dispatchers.IO + NonCancellable) {
        val appContext = context.applicationContext
        val ck = cacheKey(appContext)
        val needsWarmUp = synchronized(stateLock) {
            debounceSaveJob?.cancel()
            debounceSaveJob = null
            memCacheByContext[ck] == null &&
                (!pendingUsesByContext[ck].isNullOrEmpty() || dirtyContexts.containsKey(ck))
        }
        if (needsWarmUp) {
            warmUp(appContext)
        }
        flushContext(appContext, commit = true)
    }

    private fun scheduleDebouncedSaveLocked(appContext: Context) {
        dirtyContexts[cacheKey(appContext)] = appContext
        debounceSaveJob?.cancel()
        debounceSaveJob = storeScope.launch {
            delay(SAVE_DEBOUNCE_MS.milliseconds)
            flushAllDirty(commit = false)
        }
    }

    private suspend fun flushAllDirty(commit: Boolean) {
        val contexts = dirtyContexts.values.toList()
        for (ctx in contexts) {
            flushContext(ctx, commit = commit)
        }
    }

    private suspend fun flushContext(appContext: Context, commit: Boolean) {
        val ck = cacheKey(appContext)
        flushMutex.withLock {
            val encoded = synchronized(stateLock) {
                val st = memCacheByContext[ck]
                val pending = pendingUsesByContext.remove(ck)
                if (st != null && !pending.isNullOrEmpty()) {
                    for ((soortId, ts) in pending) {
                        applyUseLocked(st, soortId, ts)
                    }
                    dirtyContexts[ck] = appContext
                }
                if (!dirtyContexts.containsKey(ck)) return
                val state = memCacheByContext[ck] ?: return
                dirtyContexts.remove(ck)
                encodeState(state)
            }
            try {
                saveEncoded(appContext, encoded, commit = commit)
            } catch (ex: Exception) {
                synchronized(stateLock) {
                    dirtyContexts[ck] = appContext
                }
                Log.w(TAG, "Failed saving species usage score state: ${ex.message}", ex)
            }
        }
    }

    /**
     * Return scored species IDs (best first), restricted to the last 7 days.
     *
     * @param limit requested limit; if <=0 treated as "ALL" (uncapped).
     */
    @Suppress("unused")
    fun getTopSpeciesIds(context: Context, limit: Int): List<String> {
        val now = System.currentTimeMillis()
        val sorted = synchronized(stateLock) {
            val st = load(context.applicationContext)
            pruneState(st, now)

            st.entries.values
                .asSequence()
                .filter { isWithinRecentWindow(it.lastUsedMs, now) }
                .map { e ->
                    val scoreNow = decayScore(e.score, e.lastUsedMs, now)
                    e.soortId to scoreNow
                }
                .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
                .toList()
        }

        return if (limit <= 0) {
            sorted.map { it.first }
        } else {
            sorted.take(limit.coerceAtMost(MAX_ALL_CAP)).map { it.first }
        }
    }

    /**
     * Similar to recents: returns pairs (soortId, lastUsedMs) for the last 7 days.
     */
    @Suppress("unused")
    fun getRecents(context: Context, limit: Int): List<Pair<String, Long>> {
        val now = System.currentTimeMillis()
        val sorted = synchronized(stateLock) {
            val st = load(context.applicationContext)
            pruneState(st, now)

            st.entries.values
                .asSequence()
                .filter { isWithinRecentWindow(it.lastUsedMs, now) }
                .sortedByDescending { it.lastUsedMs }
                .map { it.soortId to it.lastUsedMs }
                .toList()
        }

        return if (limit <= 0) sorted else sorted.take(limit.coerceAtMost(MAX_ALL_CAP))
    }

    private fun decayScore(score: Double, lastUsedMs: Long, nowMs: Long): Double {
        if (score <= 0.0) return 0.0
        val dtDays = (nowMs - lastUsedMs).coerceAtLeast(0L).toDouble() / (1000.0 * 60.0 * 60.0 * 24.0)
        val lambda = kotlin.math.ln(2.0) / HALF_LIFE_DAYS
        return score * kotlin.math.exp(-lambda * dtDays)
    }

    private fun trimSessions(st: State) {
        if (st.sessions.size > MAX_SESSIONS) {
            st.sessions.subList(MAX_SESSIONS, st.sessions.size).clear()
        }
    }

    private fun isWithinRecentWindow(lastUsedMs: Long, nowMs: Long): Boolean {
        return (nowMs - lastUsedMs).coerceAtLeast(0L) <= RECENT_WINDOW_MS
    }

    private fun pruneState(st: State, nowMs: Long) {
        trimSessions(st)

        val entryIterator = st.entries.entries.iterator()
        while (entryIterator.hasNext()) {
            val (_, entry) = entryIterator.next()
            if (!isWithinRecentWindow(entry.lastUsedMs, nowMs)) {
                entryIterator.remove()
            }
        }

        st.sessions.removeAll { session ->
            session.speciesIds.removeAll { sid -> sid !in st.entries }
            !isWithinRecentWindow(session.startedMs, nowMs) && session.speciesIds.isEmpty()
        }
    }

    private fun cacheKey(context: Context): String = context.applicationContext.packageName

    private fun load(context: Context): State {
        val ck = cacheKey(context)
        memCacheByContext[ck]?.let { return it }
        val state = loadFromDisk(context)
        memCacheByContext[ck] = state
        return state
    }

    private fun loadFromDisk(context: Context): State {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_STATE, null)
        val state = try {
            if (raw.isNullOrBlank()) {
                State(nextSessionId = 1L, sessions = mutableListOf(), entries = mutableMapOf())
            } else {
                decodeState(raw)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode state; resetting. ${e.message}", e)
            State(nextSessionId = 1L, sessions = mutableListOf(), entries = mutableMapOf())
        }

        pruneState(state, System.currentTimeMillis())
        return state
    }

    private fun saveEncoded(context: Context, encoded: String, commit: Boolean = false) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit(commit = commit) {
            putString(KEY_STATE, encoded)
        }
    }

    private fun encodeState(st: State): String {
        val root = JSONObject()
        root.put("nextSessionId", st.nextSessionId)

        val sessArr = JSONArray()
        st.sessions.forEach { s ->
            val so = JSONObject()
            so.put("id", s.id)
            so.put("startedMs", s.startedMs)
            val ids = JSONArray()
            s.speciesIds.forEach { ids.put(it) }
            so.put("speciesIds", ids)
            sessArr.put(so)
        }
        root.put("sessions", sessArr)

        val entArr = JSONArray()
        st.entries.values.forEach { e ->
            val eo = JSONObject()
            eo.put("soortId", e.soortId)
            eo.put("score", e.score)
            eo.put("lastUsedMs", e.lastUsedMs)
            eo.put("lastSessionId", e.lastSessionId)
            entArr.put(eo)
        }
        root.put("entries", entArr)

        return root.toString()
    }

    private fun decodeState(raw: String): State {
        val root = JSONObject(raw)
        val nextSessionId = root.optLong("nextSessionId", 1L).coerceAtLeast(1L)

        val sessions = mutableListOf<Session>()
        val sessArr = root.optJSONArray("sessions") ?: JSONArray()
        for (i in 0 until sessArr.length()) {
            val so = sessArr.optJSONObject(i) ?: continue
            val id = so.optLong("id", 0L)
            val startedMs = so.optLong("startedMs", 0L)
            if (id <= 0L || startedMs <= 0L) continue

            val ids = LinkedHashSet<String>()
            val idsArr = so.optJSONArray("speciesIds") ?: JSONArray()
            for (j in 0 until idsArr.length()) {
                val sid = idsArr.optString(j, "")
                if (sid.isNotBlank()) ids.add(sid)
            }
            sessions.add(Session(id = id, startedMs = startedMs, speciesIds = ids))
        }

        val entries = mutableMapOf<String, Entry>()
        val entArr = root.optJSONArray("entries") ?: JSONArray()
        for (i in 0 until entArr.length()) {
            val eo = entArr.optJSONObject(i) ?: continue
            val soortId = eo.optString("soortId", "")
            if (soortId.isBlank()) continue
            val score = eo.optDouble("score", 0.0)
            val lastUsedMs = eo.optLong("lastUsedMs", 0L)
            val lastSessionId = eo.optLong("lastSessionId", 0L)
            if (lastUsedMs <= 0L) continue
            entries[soortId] = Entry(soortId, score, lastUsedMs, lastSessionId)
        }

        // Ensure in-memory invariants: keep only the most recent safety window of sessions.
        sessions.sortByDescending { it.startedMs }
        if (sessions.size > MAX_SESSIONS) sessions.subList(MAX_SESSIONS, sessions.size).clear()

        val st = State(nextSessionId = nextSessionId, sessions = sessions, entries = entries)
        pruneState(st, System.currentTimeMillis())
        return st
    }

    @Suppress("unused")
    fun invalidateCache() {
        synchronized(stateLock) {
            debounceSaveJob?.cancel()
            debounceSaveJob = null
            dirtyContexts.clear()
            pendingUsesByContext.clear()
            memCacheByContext.clear()
        }
    }
}
