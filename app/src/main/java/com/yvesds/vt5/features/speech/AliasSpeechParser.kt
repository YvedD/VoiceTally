@file:OptIn(kotlinx.serialization.InternalSerializationApi::class)
package com.yvesds.vt5.features.speech

import android.content.Context
import android.util.Log
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.speech.helpers.FastPathMatcher
import com.yvesds.vt5.features.speech.helpers.HeavyPathMatcher
import com.yvesds.vt5.features.speech.helpers.PendingMatchBuffer
import com.yvesds.vt5.features.speech.helpers.SpeechMatchLogger
import com.yvesds.vt5.utils.TextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * AliasSpeechParser (refactored with helpers)
 *
 * Orchestrates speech recognition result parsing with delegation to specialized helpers:
 * - SpeechMatchLogger: Centralized logging to SAF
 * - PendingMatchBuffer: Background queue for heavy matches
 * - FastPathMatcher: Fast exact matching for high-confidence results
 * - HeavyPathMatcher: Fuzzy phonetic matching with timeout handling
 *
 * Features preserved:
 * - Fast-path for exact matches (< 5ms)
 * - Heavy-path with phonetic algorithms (300ms-1200ms)
 * - Pending buffer for timeout cases
 * - Multi-hypothesis ASR support with scoring
 * - All canonical names, tile names, and aliases recognized
 */
class AliasSpeechParser(
    context: Context,
    private val saf: SaFStorageHelper
) {
    companion object {
        private const val TAG = "AliasSpeechParser"
        private const val FAST_N_HYPOTHESES = 3
        private const val HEAVY_HYP_COUNT = 3
    }

    private val appContext = context.applicationContext

    // Helpers
    private val logger = SpeechMatchLogger(appContext, saf)
    private val pendingBuffer = PendingMatchBuffer(appContext, saf, logger)
    private val fastPathMatcher = FastPathMatcher(appContext, saf)
    private val heavyPathMatcher = HeavyPathMatcher(appContext, saf)

    init {
        // Ensure MatchLogWriter background writer started (idempotent)
        try {
            MatchLogWriter.start(appContext)
        } catch (ex: Exception) {
            Log.w(TAG, "Failed starting MatchLogWriter: ${ex.message}", ex)
        }
    }

    /**
     * Register a listener to receive results for pending items
     */
    fun setPendingResultListener(listener: (utteranceId: String, result: MatchResult) -> Unit) {
        pendingBuffer.setResultListener(listener)
    }

    suspend fun flushLogs() {
        logger.flushPendingWrites()
    }

    fun close() {
        pendingBuffer.close()
        logger.close()
    }

    /**
     * Parse spoken text with context (single hypothesis)
     */
    suspend fun parseSpokenWithContext(
        rawAsr: String,
        matchContext: MatchContext,
        partials: List<String> = emptyList()
    ): MatchResult = withContext(Dispatchers.Default) {
        ensureActive()
        val t0 = System.currentTimeMillis()

        // Filter system prompts and normalize
        val rawTrim = rawAsr.trim()
        val rawLowerNoPunct = TextUtils.normalizeLowerNoDiacritics(rawTrim)

        if (rawLowerNoPunct.isBlank() || TextUtils.isFilterWord(rawLowerNoPunct)) {
            return@withContext MatchResult.NoMatch(rawAsr, "filtered-prompt")
        }

        // Filter partials
        val filteredPartials = filterPartials(partials)

        try {
            // Direct priority match (no fast-path needed for single hypothesis)
            val result = AliasPriorityMatcher.match(rawLowerNoPunct, matchContext, appContext, saf)
            val t1 = System.currentTimeMillis()

            Log.i(TAG, "parseSpokenWithContext: input='${rawAsr}' result=${result::class.simpleName} timeMs=${t1 - t0}")

            logger.logMatchResult(rawAsr, result, filteredPartials, asrHypotheses = null)
            return@withContext result
        } catch (ex: Exception) {
            Log.w(TAG, "parseSpokenWithContext failed: ${ex.message}", ex)
            val result = MatchResult.NoMatch(rawAsr, "exception")
            logger.logMatchResult(rawAsr, result, filteredPartials, asrHypotheses = null)
            return@withContext result
        }
    }

    /**
     * Parse spoken text with multiple ASR hypotheses
     * Combines ASR confidence with matcher scores for optimal results
     */
    suspend fun parseSpokenWithHypotheses(
        utteranceId: String,
        hypotheses: List<Pair<String, Float>>,
        matchContext: MatchContext,
        partials: List<String> = emptyList(),
        asrWeight: Double = HeavyPathMatcher.DEFAULT_ASR_WEIGHT
    ): MatchResult = withContext(Dispatchers.Default) {
        ensureActive()
        val t0 = System.currentTimeMillis()

        if (hypotheses.isEmpty()) {
            return@withContext MatchResult.NoMatch("", "empty-hypotheses")
        }

        // Normalize hypotheses
        val normalizedHyps = hypotheses.map { (text, conf) ->
            text.trim().lowercase(Locale.getDefault()) to conf
        }

        val filteredPartials = filterPartials(partials)

        // === FAST-PATH: Try exact match for top hypotheses ===
        // Voorkom dat hypothese #2/#3 een rijkere hypothese #1 (met richting of meerdere soorten) kaapt.
        val topHyp = normalizedHyps.firstOrNull()?.first.orEmpty()
        for ((idx, pair) in normalizedHyps.take(FAST_N_HYPOTHESES).withIndex()) {
            ensureActive()
            val (hyp, asrConf) = pair
            if (hyp.isEmpty()) continue
            if (idx > 0 && shouldSkipFastPathForSecondaryHyp(topHyp, hyp)) continue

            val fastResult = fastPathMatcher.tryFastMatch(hyp, asrConf, matchContext)
            if (fastResult != null) {
                logger.logMatchResult(hyp, fastResult, filteredPartials, asrHypotheses = hypotheses)
                return@withContext fastResult
            }
        }

        // === HEAVY-PATH: Try fuzzy match with timeout ===
        var bestCombined = Double.NEGATIVE_INFINITY
        var bestResult: MatchResult = MatchResult.NoMatch(hypotheses.first().first, "none")
        var hasMatchedResult = false
        var enqueuedAny = false

        for ((idx, pair) in normalizedHyps.take(HEAVY_HYP_COUNT).withIndex()) {
            ensureActive()
            val (hyp, asrConf) = pair
            if (hyp.isEmpty()) continue
            if (idx > 0 && shouldSkipFastPathForSecondaryHyp(topHyp, hyp)) continue

            val heavyResult = heavyPathMatcher.tryHeavyMatchInline(hyp, asrConf, matchContext, asrWeight)

            when (heavyResult) {
                is HeavyPathMatcher.HeavyMatchResult.Completed -> {
                    val mr = heavyResult.matchResult

                    // Immediate return for high-quality matches (never let shorter secondary hyps steal idx=0 exact/auto-add)
                    if (
                        mr is MatchResult.AutoAccept ||
                        mr is MatchResult.MultiMatch ||
                        (idx == 0 && mr is MatchResult.AutoAcceptAddPopup && (mr.candidate.autoAddToTiles || mr.candidate.source.startsWith("exact_")))
                    ) {
                        if (enqueuedAny) {
                            pendingBuffer.cancelPendingForUtterance(utteranceId)
                        }
                        logger.logMatchResult(hyp, mr, filteredPartials, asrHypotheses = hypotheses)
                        return@withContext mr
                    }

                    // Track best matched result (never let a NoMatch shadow a queued pending item)
                    if (mr !is MatchResult.NoMatch && heavyResult.combinedScore > bestCombined) {
                        bestCombined = heavyResult.combinedScore
                        bestResult = mr
                        hasMatchedResult = true
                    }
                }
                is HeavyPathMatcher.HeavyMatchResult.TimedOut -> {
                    if (!enqueuedAny) {
                        // Enqueue at most one pending item per utteranceId
                        val pendingId = pendingBuffer.enqueuePending(utteranceId, hyp, asrConf, matchContext, filteredPartials)
                        if (pendingId != null) {
                            enqueuedAny = true
                            logger.logMatchResult(hyp, MatchResult.NoMatch(hyp, "queued"), filteredPartials, asrHypotheses = hypotheses)
                        } else {
                            // Buffer full - try inline fallback
                            val fallback = heavyPathMatcher.tryInlineFallback(hyp, matchContext)
                            if (fallback != null) {
                                logger.logMatchResult(hyp, fallback, filteredPartials, asrHypotheses = hypotheses)
                                return@withContext fallback
                            }
                            Log.w(TAG, "Pending buffer full and fallback failed for: '$hyp'")
                        }
                    }
                }
                null -> continue
            }
        }

        // === QUICK EXACT MATCH: Check remaining hypotheses ===
        if (!hasMatchedResult) {
            for ((hyp, _) in normalizedHyps.drop(HEAVY_HYP_COUNT)) {
                ensureActive()
                if (hyp.isEmpty() || shouldSkipFastPathForSecondaryHyp(topHyp, hyp)) continue
                val quickResult = heavyPathMatcher.tryQuickExactMatch(hyp, matchContext)
                if (quickResult != null) {
                    if (enqueuedAny) {
                        pendingBuffer.cancelPendingForUtterance(utteranceId)
                    }
                    logger.logMatchResult(hyp, quickResult, filteredPartials, asrHypotheses = hypotheses)
                    return@withContext quickResult
                }
            }
        }

        // === RETURN BEST RESULT ===
        val t1 = System.currentTimeMillis()
        Log.i(TAG, "parseSpokenWithHypotheses: bestHyp='${bestResult.hypothesis}' type=${bestResult::class.simpleName} timeMs=${t1 - t0}")

        val firstHypText = hypotheses.firstOrNull()?.first ?: ""
        if (hasMatchedResult) {
            if (enqueuedAny) {
                pendingBuffer.cancelPendingForUtterance(utteranceId)
            }
            logger.logMatchResult(firstHypText, bestResult, filteredPartials, asrHypotheses = hypotheses)
            return@withContext bestResult
        }

        if (enqueuedAny) {
            val result = MatchResult.NoMatch(firstHypText, "queued")
            logger.logMatchResult(firstHypText, result, filteredPartials, asrHypotheses = hypotheses)
            return@withContext result
        }

        logger.logMatchResult(firstHypText, bestResult, filteredPartials, asrHypotheses = hypotheses)
        return@withContext bestResult
    }

    private fun shouldSkipFastPathForSecondaryHyp(topHyp: String, candidateHyp: String): Boolean {
        val topNorm = TextUtils.normalizeLowerNoDiacritics(topHyp)
        if (topNorm.isBlank()) return false
        val candNorm = TextUtils.normalizeLowerNoDiacritics(candidateHyp)
        if (candNorm.isBlank()) return false

        val topTokens = topNorm.split(' ').filter { it.isNotBlank() }
        val candTokens = candNorm.split(' ').filter { it.isNotBlank() }

        var topNonNumCount = 0
        var topNumberGroupCount = 0
        var inNumberGroup = false
        for (token in topTokens) {
            val isNum = token.toIntOrNull() != null || NumberPatterns.isNumberWord(token)
            if (isNum) {
                if (!inNumberGroup) {
                    topNumberGroupCount++
                    inNumberGroup = true
                }
            } else {
                inNumberGroup = false
                topNonNumCount++
            }
        }
        val candNonNumCount = candTokens.count { it.toIntOrNull() == null && !NumberPatterns.isNumberWord(it) }

        return topNonNumCount > candNonNumCount || topNumberGroupCount >= 2
    }

    /**
     * Filter out system prompts from partials list
     */
    private fun filterPartials(partials: List<String>): List<String> {
        return partials.filter { p ->
            val normalized = TextUtils.normalizeLowerNoDiacritics(p)
            !TextUtils.FILTER_WORDS.contains(normalized)
        }
    }
}
