package com.yvesds.vt5.features.alias.helpers

import android.content.Context
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.AliasManager
import com.yvesds.vt5.features.alias.AliasMaster
import com.yvesds.vt5.features.alias.SpeciesEntry
import com.yvesds.vt5.features.speech.AliasMatcher
import com.yvesds.vt5.features.speech.NumberPatterns
import com.yvesds.vt5.utils.TextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * AliasTrainingParser:
 * - Zet ruwe ASR-hypotheses en partials om in schone, unieke alias-kandidaten
 *   (stript 'asr:' prefixen, aantallen, telwoorden en filterwoorden).
 * - Evalueert elke kandidaat direct tegen de actuele AliasMaster én AliasMatcher
 *   voor live herkennings- en conflictfeedback.
 */
object AliasTrainingParser {

    enum class CandidateStatus {
        /** Nog niet exact gekoppeld en geen conflict met een andere soort. */
        NEW_CANDIDATE,
        /** Staat al exact als seed- of user-alias op de doelsoort. */
        ALREADY_ON_TARGET,
        /** Exact gekoppeld aan een andere soort (seed of user). */
        CONFLICT_OTHER_SPECIES,
        /** Niet exact op doelsoort, maar wordt fonetisch al herkend als doelsoort. */
        PHONETIC_MATCH_TARGET,
        /** Niet exact op andere soort, maar klinkt fonetisch nu als een andere soort. */
        PHONETIC_MATCH_OTHER
    }

    data class EvaluatedCandidate(
        val text: String,
        val norm: String,
        val status: CandidateStatus,
        val matchedSpeciesId: String? = null,
        val matchedSpeciesName: String? = null,
        val ownerIsSeed: Boolean = false,
        val fuzzyScore: Double? = null
    )

    /**
     * Extraheer schone, unieke alias-kandidaten uit ASR-hypotheses en partials.
     * De meest waarschijnlijke volledige frase komt altijd eerst, gevolgd door
     * alternatieve hypotheses en relevante losse woorden.
     */
    fun extractCandidates(
        hypotheses: List<Pair<String, Float>>,
        partials: List<String> = emptyList(),
        rawFallback: String? = null,
        maxCandidates: Int = 8
    ): List<String> {
        val seenNorms = LinkedHashMap<String, String>() // norm -> display text

        fun addCandidate(raw: String) {
            val cleaned = cleanUtteranceToAliasPhrase(raw)
            val norm = TextUtils.normalizeLowerNoDiacritics(cleaned)
            if (cleaned.isBlank() || norm.isBlank()) return
            if (TextUtils.isFilterWord(norm)) return
            if (NumberPatterns.isNumberWord(norm)) return
            if (cleaned.length < 2) return
            seenNorms.putIfAbsent(norm, cleaned)
        }

        // 1) Volledige opgeschoonde phrases uit de top-hypotheses
        hypotheses.forEach { (text, _) -> addCandidate(text) }

        // 2) Fallback als hypotheses leeg waren
        if (!rawFallback.isNullOrBlank()) {
            addCandidate(rawFallback)
        }

        // 3) Laatste partials (van nieuw naar oud)
        partials.asReversed().take(6).forEach { addCandidate(it) }

        // 4) Relevante losse tokens (nuttig wanneer gebruiker bijv. "grote kiek 3" zei en enkel "kiek" wil)
        val phraseSnapshot = seenNorms.values.toList()
        for (phrase in phraseSnapshot) {
            val tokens = phrase.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (tokens.size >= 2) {
                for (tok in tokens) {
                    val tokNorm = TextUtils.normalizeLowerNoDiacritics(tok)
                    if (tokNorm.length >= 2 &&
                        !TextUtils.isFilterWord(tokNorm) &&
                        !NumberPatterns.isNumberWord(tokNorm) &&
                        tokNorm.toIntOrNull() == null
                    ) {
                        seenNorms.putIfAbsent(tokNorm, tok)
                    }
                }
            }
        }

        return seenNorms.values.take(maxCandidates)
    }

    /**
     * Schoont een ruwe ASR-uitspraak op naar een bruikbare alias-tekst:
     * - verwijdert eventuele "asr:" prefix
     * - stript aantallen/telwoorden aan begin of eind (bijv. "vink 5", "5 vinken", "kiek drie")
     * - normaliseert witruimte en kleine letters
     */
    fun cleanUtteranceToAliasPhrase(raw: String): String {
        var s = raw.trim()
            .replace(Regex("(?i)^\\s*asr:\\s*"), "")
            .replace("/", " ")
            .replace(";", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase(Locale.getDefault())

        if (s.isBlank()) return ""

        // Strip trailing number/amount (cijfers of Nederlandse telwoorden)
        val extracted = NumberPatterns.extractAmountAndPhrase(s)
        if (extracted.phrase.isNotBlank()) {
            s = extracted.phrase
        }

        // Strip eventuele leidende cijfers/telwoorden (bijv. "3 buizerds" -> "buizerds")
        val tokens = s.split(Regex("\\s+")).filter { it.isNotBlank() }
        val filteredTokens = tokens.filterNot { tok ->
            val norm = TextUtils.normalizeLowerNoDiacritics(tok)
            norm.isBlank() ||
                tok.all { it.isDigit() } ||
                NumberPatterns.isNumberWord(norm) ||
                TextUtils.isFilterWord(norm)
        }

        return filteredTokens.joinToString(" ").trim()
    }

    /**
     * Evalueer een lijst kandidaten tegen de actuele [master] en [AliasMatcher].
     */
    suspend fun evaluateCandidates(
        candidates: List<String>,
        targetSpeciesId: String,
        master: AliasMaster,
        context: Context,
        saf: SaFStorageHelper
    ): List<EvaluatedCandidate> = withContext(Dispatchers.Default) {
        // Bouw snelle lookup: norm -> (SpeciesEntry, isSeed)
        val exactOwners = HashMap<String, Pair<SpeciesEntry, Boolean>>(master.species.size * 3)
        val targetNorms = HashSet<String>()

        for (sp in master.species) {
            for (alias in sp.aliases) {
                val n = alias.norm
                if (n.isBlank()) continue
                if (sp.speciesId == targetSpeciesId) {
                    targetNorms.add(n)
                } else {
                    val isSeed = alias.source != AliasManager.SOURCE_USER_TRAINING
                    val existing = exactOwners[n]
                    // Seed-eigenaar krijgt voorrang boven user-eigenaar bij conflictweergave
                    if (existing == null || (isSeed && !existing.second)) {
                        exactOwners[n] = sp to isSeed
                    }
                }
            }
        }

        candidates.map { candidate ->
            val norm = TextUtils.normalizeLowerNoDiacritics(candidate)
            when {
                norm in targetNorms -> {
                    val targetName = master.species.firstOrNull { it.speciesId == targetSpeciesId }?.canonical
                    EvaluatedCandidate(
                        text = candidate,
                        norm = norm,
                        status = CandidateStatus.ALREADY_ON_TARGET,
                        matchedSpeciesId = targetSpeciesId,
                        matchedSpeciesName = targetName
                    )
                }

                exactOwners.containsKey(norm) -> {
                    val (owner, isSeed) = exactOwners.getValue(norm)
                    EvaluatedCandidate(
                        text = candidate,
                        norm = norm,
                        status = CandidateStatus.CONFLICT_OTHER_SPECIES,
                        matchedSpeciesId = owner.speciesId,
                        matchedSpeciesName = owner.canonical,
                        ownerIsSeed = isSeed
                    )
                }

                else -> {
                    val fuzzy = runCatching {
                        AliasMatcher.findFuzzyCandidates(
                            phrase = norm,
                            context = context,
                            saf = saf,
                            topN = 1,
                            threshold = 0.65
                        ).firstOrNull()
                    }.getOrNull()

                    if (fuzzy != null) {
                        val (rec, score) = fuzzy
                        if (rec.speciesid == targetSpeciesId) {
                            EvaluatedCandidate(
                                text = candidate,
                                norm = norm,
                                status = CandidateStatus.PHONETIC_MATCH_TARGET,
                                matchedSpeciesId = rec.speciesid,
                                matchedSpeciesName = rec.canonical,
                                fuzzyScore = score
                            )
                        } else {
                            EvaluatedCandidate(
                                text = candidate,
                                norm = norm,
                                status = CandidateStatus.PHONETIC_MATCH_OTHER,
                                matchedSpeciesId = rec.speciesid,
                                matchedSpeciesName = rec.canonical,
                                fuzzyScore = score
                            )
                        }
                    } else {
                        EvaluatedCandidate(
                            text = candidate,
                            norm = norm,
                            status = CandidateStatus.NEW_CANDIDATE
                        )
                    }
                }
            }
        }
    }
}
