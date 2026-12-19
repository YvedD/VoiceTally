package com.yvesds.vt5.features.alias.helpers

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.AliasMaster
import com.yvesds.vt5.features.speech.NumberPatterns
import com.yvesds.vt5.features.speech.helpers.SpeechMatchLogger
import com.yvesds.vt5.utils.TextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/**
 * MissedUtteranceAnalyzer:
 * Leest recente spraaklogs (in filesDir/match_logs en fallback SAF exports),
 * extraheert onherkende of onzekere uitspraken (NoMatch / SuggestionList),
 * groepeert ze op frequentie en filtert alles weg dat inmiddels al in AliasMaster staat
 * of door de gebruiker is weggeklikt.
 */
object MissedUtteranceAnalyzer {

    private const val TAG = "MissedUtteranceAnalyzer"
    private const val PREFS_NAME = "alias_studio_prefs"
    private const val KEY_DISMISSED = "dismissed_missed_norms"
    private const val MAX_FILES_TO_SCAN = 10
    private const val MAX_ITEMS = 40

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    data class MissedUtterance(
        val phrase: String,
        val norm: String,
        val count: Int,
        val lastSeenIso: String,
        val rawExample: String,
        val resultType: String
    )

    private data class MutableStats(
        var phrase: String,
        var count: Int,
        var lastSeenIso: String,
        var rawExample: String,
        var resultType: String
    )

    /**
     * Laadt gegroepeerde gemiste uitspraken, gefilterd tegen [master] en weggeklikte items.
     */
    suspend fun loadMissedUtterances(
        context: Context,
        saf: SaFStorageHelper,
        master: AliasMaster?
    ): List<MissedUtterance> = withContext(Dispatchers.IO) {
        try {
            val knownNorms = buildKnownNormSet(master)
            val dismissedNorms = getDismissedNorms(context)
            val stats = HashMap<String, MutableStats>()
            val seenEvents = HashSet<String>()

            // 1) Primaire bron: interne match_logs map (bevat laatste 7 dagen)
            val internalDir = File(context.filesDir, "match_logs")
            if (internalDir.exists() && internalDir.isDirectory) {
                val files = internalDir.listFiles { f -> f.isFile && f.name.endsWith(".ndjson") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(MAX_FILES_TO_SCAN)
                    .orEmpty()

                for (file in files) {
                    val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                    collectEntriesFromJsonStream(content, knownNorms, dismissedNorms, seenEvents, stats)
                }
            }

            // 2) Aanvullende bron als lokaal nog weinig gevonden is: SAF exports/match_log_*.ndjson
            if (stats.size < 10) {
                val vt5 = saf.getVt5DirIfExists()
                val exportsDir = vt5?.findFile("exports")?.takeIf { it.isDirectory }
                val safFiles = exportsDir?.listFiles()
                    ?.filter { it.isFile && (it.name?.startsWith("match_log_") == true) && (it.name?.endsWith(".ndjson") == true) }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(5)
                    .orEmpty()

                for (doc in safFiles) {
                    val content = runCatching {
                        context.contentResolver.openInputStream(doc.uri)?.use {
                            it.readBytes().toString(Charsets.UTF_8)
                        }
                    }.getOrNull() ?: continue
                    collectEntriesFromJsonStream(content, knownNorms, dismissedNorms, seenEvents, stats)
                }
            }

            stats.entries
                .map { (norm, s) ->
                    MissedUtterance(
                        phrase = s.phrase,
                        norm = norm,
                        count = s.count,
                        lastSeenIso = s.lastSeenIso,
                        rawExample = s.rawExample,
                        resultType = s.resultType
                    )
                }
                .sortedWith(
                    compareByDescending<MissedUtterance> { it.count }
                        .thenByDescending { it.lastSeenIso }
                )
                .take(MAX_ITEMS)
        } catch (ex: Exception) {
            Log.w(TAG, "loadMissedUtterances failed: ${ex.message}", ex)
            emptyList()
        }
    }

    /**
     * Markeer een gemiste uitspraak als genegeerd zodat deze niet meer in de inbox verschijnt.
     */
    fun dismissUtterance(context: Context, norm: String) {
        val cleaned = TextUtils.normalizeLowerNoDiacritics(norm)
        if (cleaned.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_DISMISSED, emptySet()).orEmpty().toMutableSet()
        current.add(cleaned)
        prefs.edit { putStringSet(KEY_DISMISSED, current) }
    }

    /**
     * Herstel alle eerder genegeerde uitspraken.
     */
    fun clearDismissed(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { remove(KEY_DISMISSED) }
    }

    fun getDismissedCount(context: Context): Int {
        return getDismissedNorms(context).size
    }

    private fun getDismissedNorms(context: Context): Set<String> {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_DISMISSED, emptySet())
            .orEmpty()
    }

    private fun buildKnownNormSet(master: AliasMaster?): Set<String> {
        if (master == null) return emptySet()
        val norms = HashSet<String>(master.species.size * 4)
        for (sp in master.species) {
            for (a in sp.aliases) {
                if (a.norm.isNotBlank()) norms.add(a.norm)
            }
        }
        return norms
    }

    private fun collectEntriesFromJsonStream(
        content: String,
        knownNorms: Set<String>,
        dismissedNorms: Set<String>,
        seenEvents: MutableSet<String>,
        stats: MutableMap<String, MutableStats>
    ) {
        for (jsonObject in splitTopLevelJsonObjects(content)) {
            val entry = runCatching {
                lenientJson.decodeFromString(SpeechMatchLogger.MatchLogEntry.serializer(), jsonObject)
            }.getOrNull() ?: continue

            if (entry.resultType != "NoMatch" && entry.resultType != "SuggestionList") continue
            if (entry.resultType == "NoMatch") {
                val hyp = entry.hypothesis.lowercase()
                if (hyp == "filtered-prompt" || hyp == "empty-hypotheses" || hyp == "queued") continue
            }

            // Dedupliceer event tussen interne map en SAF exports op timestamp + rawInput
            val eventKey = "${entry.timestampIso}|${entry.rawInput}"
            if (!seenEvents.add(eventKey)) continue

            val cleaned = AliasTrainingParser.cleanUtteranceToAliasPhrase(entry.rawInput)
            val norm = TextUtils.normalizeLowerNoDiacritics(cleaned)
            if (cleaned.length < 2 || norm.isBlank()) continue
            if (TextUtils.isFilterWord(norm)) continue
            if (NumberPatterns.isNumberWord(norm)) continue
            if (norm in knownNorms) continue
            if (norm in dismissedNorms) continue

            val existing = stats[norm]
            if (existing == null) {
                stats[norm] = MutableStats(
                    phrase = cleaned,
                    count = 1,
                    lastSeenIso = entry.timestampIso,
                    rawExample = entry.rawInput.trim(),
                    resultType = entry.resultType
                )
            } else {
                existing.count += 1
                if (entry.timestampIso > existing.lastSeenIso) {
                    existing.lastSeenIso = entry.timestampIso
                    existing.rawExample = entry.rawInput.trim()
                }
            }
        }
    }

    /**
     * Splitst zowel pretty-printed (multi-line) als single-line NDJSON betrouwbaar
     * op basis van top-level `{ ... }` JSON-objecten.
     */
    internal fun splitTopLevelJsonObjects(text: String): List<String> {
        val objects = ArrayList<String>()
        var depth = 0
        var inString = false
        var escaped = false
        var startIndex = -1

        for (i in text.indices) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }

            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) startIndex = i
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && startIndex >= 0) {
                            objects.add(text.substring(startIndex, i + 1))
                            startIndex = -1
                        }
                    }
                }
            }
        }
        return objects
    }
}
