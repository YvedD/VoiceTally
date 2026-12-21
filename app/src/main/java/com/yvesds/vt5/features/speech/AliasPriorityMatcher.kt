package com.yvesds.vt5.features.speech

import android.content.Context
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.DEFAULT_LOCAL_SEED_ALIASES
import com.yvesds.vt5.features.alias.DEFAULT_RETURN_SEED_ALIASES
import com.yvesds.vt5.features.alias.FORBIDDEN_LOCAL_ALIASES
import com.yvesds.vt5.features.alias.RESERVED_DIRECTION_SPECIES_IDS
import com.yvesds.vt5.features.alias.SPECIES_ID_DIR_LOCAL
import com.yvesds.vt5.features.alias.SPECIES_ID_DIR_RETURN
import com.yvesds.vt5.features.alias.isReservedDirectionSpecies
import com.yvesds.vt5.utils.TextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * AliasPriorityMatcher (optimized)
 *
 * - Preserves original priority cascade.
 * - Reduces allocations and avoids building/sorting full scored lists in tryFuzzyMatch.
 * - Computes query phonemes once per fuzzy match call and avoids redundant context switches.
 * - Minor housekeeping to reduce overhead inside hot loops.
 *
 * Change: integrates computePrior() into fuzzy scoring as a small contextual prior boost
 * and filters out number-like alias candidates early using NumberPatterns.isNumberCandidate.
 */
object AliasPriorityMatcher {
    private const val SUGGEST_THRESHOLD = 0.55
    private const val FUZZY_BASE_MIN_SCORE = 0.55
    private const val FUZZY_AUTO_ACCEPT_THRESHOLD = 0.72
    private const val POPUP_MAX_CANDIDATES = 6
    private const val FUZZY_AMBIGUITY_GAP = 0.10
    private const val DIRECTION_FUZZY_THRESHOLD = 0.85
    private const val STRICT_SINGLE_TOKEN_FUZZY_MIN_SCORE = 0.92
    private const val TILES_SINGLE_TOKEN_FUZZY_MIN_SCORE = 0.84
    private const val TILES_SINGLE_TOKEN_FUZZY_MIN_GAP = 0.18

    // Contextual priors used by computePrior()
    private const val PRIOR_RECENT = 0.25
    private const val PRIOR_TILES = 0.25
    private const val PRIOR_SITE = 0.15
    private const val PRIOR_MAX = 0.6

    // Weight of prior in final hybrid score (tunable)
    private const val PRIOR_WEIGHT = 0.20

    private val CONJUNCTION_WORDS = setOf("en", "plus")
    private val RE_WHITESPACE = Regex("\\s+")

    private val DEFAULT_RETURN_SEEDS_NORM: Set<String> =
        DEFAULT_RETURN_SEED_ALIASES
            .map { TextUtils.normalizeLowerNoDiacritics(it) }
            .filter { it.isNotBlank() }
            .toSet()

    private val DEFAULT_LOCAL_SEEDS_NORM: Set<String> =
        DEFAULT_LOCAL_SEED_ALIASES
            .map { TextUtils.normalizeLowerNoDiacritics(it) }
            .filter { it.isNotBlank() }
            .toSet()

    private fun isNumberToken(token: String): Boolean {
        return token.toIntOrNull() != null || NumberPatterns.parseNumberWord(token) != null
    }

    private fun isConjunctionToken(token: String): Boolean {
        return token in CONJUNCTION_WORDS
    }

    suspend fun match(
        hypothesis: String,
        matchContext: MatchContext,
        context: Context,
        saf: SaFStorageHelper
    ): MatchResult = withContext(Dispatchers.Default) {
        val hyp = hypothesis.trim()
        if (hyp.isBlank()) return@withContext MatchResult.NoMatch(hyp, "empty")

        AliasMatcher.ensureLoaded(context, saf)

        val normalized = TextUtils.normalizeLowerNoDiacritics(hyp)
        val tokens = RE_WHITESPACE.split(normalized).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return@withContext MatchResult.NoMatch(hyp, "empty-after-norm")

        tryResolveWholePhraseMatch(tokens, hyp, matchContext, context, saf)?.let { resolved ->
            return@withContext resolved
        }

        trySegmentedMultiSpeciesMatch(tokens, hyp, matchContext, context, saf)?.let { segmented ->
            return@withContext segmented
        }

        val matches = mutableListOf<MatchResult.MatchWithAmount>()
        val consumed = BooleanArray(tokens.size)
        var i = 0
        while (i < tokens.size) {
            // Skip neutral conjunctions ("en", "plus") on segment boundaries
            if (isConjunctionToken(tokens[i])) {
                markConsumed(consumed, i, i + 1)
                i++
                continue
            }

            // Treat direction/control aliases as non-species control tokens.
            // This prevents words trained as direction/local from being parsed as birds.
            val directionAtCursor = tryMatchDirection(tokens, i, context, saf)
            if (directionAtCursor != null) {
                markConsumed(consumed, i, i + directionAtCursor.consumedTokens)
                i += directionAtCursor.consumedTokens
                continue
            }
            if (i >= tokens.size) break

            // Support leading amount ("3 vinken", "3 vinken lokaal") in greedy fallback
            if (isNumberToken(tokens[i])) {
                val leadingParse = NumberPatterns.parseNumberTokens(tokens, i)
                if (leadingParse != null) {
                    val phraseStart = i + leadingParse.consumedTokenCount
                    if (phraseStart < tokens.size && !isNumberToken(tokens[phraseStart]) && !isConjunctionToken(tokens[phraseStart])) {
                        val maxWindow = minOf(6, tokens.size - phraseStart)
                        var leadingMatched = false
                        for (pass in 0..1) {
                            if (leadingMatched) break
                            for (w in maxWindow downTo 1) {
                                val window = tokens.subList(phraseStart, phraseStart + w)
                                if (window.any { isNumberToken(it) || isConjunctionToken(it) }) continue
                                val phrase = window.joinToString(" ")
                                val resolved = if (pass == 0) {
                                    tryExactMatch(phrase, matchContext, context, saf)
                                } else {
                                    tryFuzzyMatch(phrase, matchContext, context, saf)
                                        ?.takeIf { w > 1 || isSafeSingleTokenFuzzyWithoutAmount(it) }
                                        ?.let { it.candidate to it.candidate.source }
                                }
                                if (resolved != null) {
                                    var consumedEndExclusive = phraseStart + w
                                    var mode = ObservationMode.MAIN
                                    tryMatchDirection(tokens, consumedEndExclusive, context, saf)?.let { dirMatch ->
                                        mode = dirMatch.mode
                                        consumedEndExclusive += dirMatch.consumedTokens
                                    }
                                    if (leadingParse.value > 0) {
                                        markConsumed(consumed, i, consumedEndExclusive)
                                        matches += MatchResult.MatchWithAmount(resolved.first, leadingParse.value, resolved.second, mode)
                                    }
                                    i = consumedEndExclusive
                                    leadingMatched = true
                                    break
                                }
                            }
                        }
                        if (leadingMatched) continue
                    }
                    i += leadingParse.consumedTokenCount
                    continue
                }
            }

            val maxWindow = minOf(6, tokens.size - i)
            var matched = false

            // exact matching first (canonical/alias in tiles/site)
            for (w in maxWindow downTo 1) {
                val window = tokens.subList(i, i + w)
                if (window.all { isNumberToken(it) }) { i++; matched = true; break }
                if (window.any { NumberPatterns.isNumberWord(it) || isConjunctionToken(it) }) continue
                val phrase = window.joinToString(" ")
                val exact = tryExactMatch(phrase, matchContext, context, saf)
                if (exact != null) {
                    val matchStart = i
                    val nextIndex = i + w
                    var consumedEndExclusive = nextIndex
                    var amount = 1
                    var mode = ObservationMode.MAIN
                    var invalidZeroOrNegative = false

                    if (nextIndex < tokens.size) {
                        NumberPatterns.parseNumberTokens(tokens, nextIndex)?.let { parsed ->
                            amount = parsed.value
                            consumedEndExclusive = nextIndex + parsed.consumedTokenCount
                            if (amount <= 0) invalidZeroOrNegative = true

                            // Check for direction/local after amount
                            tryMatchDirection(tokens, consumedEndExclusive, context, saf)?.let { dirMatch ->
                                mode = dirMatch.mode
                                consumedEndExclusive += dirMatch.consumedTokens
                            }
                        } ?: run {
                            // Check for direction/local directly after species, then optional amount ("buizerd terug 5", "buizerd lokaal 3")
                            tryMatchDirection(tokens, nextIndex, context, saf)?.let { dirMatch ->
                                mode = dirMatch.mode
                                consumedEndExclusive = nextIndex + dirMatch.consumedTokens
                                if (consumedEndExclusive < tokens.size) {
                                    NumberPatterns.parseNumberTokens(tokens, consumedEndExclusive)?.let { parsedAfterDir ->
                                        amount = parsedAfterDir.value
                                        consumedEndExclusive += parsedAfterDir.consumedTokenCount
                                        if (amount <= 0) invalidZeroOrNegative = true
                                    }
                                }
                            }
                        }
                    }

                    i = consumedEndExclusive
                    if (!invalidZeroOrNegative) {
                        markConsumed(consumed, matchStart, consumedEndExclusive)
                        matches += MatchResult.MatchWithAmount(exact.first, amount, exact.second, mode)
                    }
                    matched = true; break
                }
            }

            if (!matched) {
                // fuzzy matching
                for (w in maxWindow downTo 1) {
                    val window = tokens.subList(i, i + w)
                    if (window.all { isNumberToken(it) }) { i++; matched = true; break }
                    if (window.any { NumberPatterns.isNumberWord(it) || isConjunctionToken(it) }) continue
                    val phrase = window.joinToString(" ")

                    val fuzzyPick = tryFuzzyMatch(phrase, matchContext, context, saf)
                    val fuzzy = fuzzyPick?.candidate
                    if (fuzzy != null) {
                        val matchStart = i
                        val nextIndex = i + w
                        var consumedEndExclusive = nextIndex
                        var amount = 1
                        var mode = ObservationMode.MAIN
                        var invalidZeroOrNegative = false
                        val amountParse = if (nextIndex < tokens.size) {
                            NumberPatterns.parseNumberTokens(tokens, nextIndex)
                        } else {
                            null
                        }

                        if (w == 1 && amountParse == null && !isSafeSingleTokenFuzzyWithoutAmount(fuzzyPick)) {
                            continue
                        }

                        if (nextIndex < tokens.size) {
                            amountParse?.let { parsed ->
                                amount = parsed.value
                                consumedEndExclusive = nextIndex + parsed.consumedTokenCount
                                if (amount <= 0) invalidZeroOrNegative = true

                                // Check for direction/local after amount
                                tryMatchDirection(tokens, consumedEndExclusive, context, saf)?.let { dirMatch ->
                                    mode = dirMatch.mode
                                    consumedEndExclusive += dirMatch.consumedTokens
                                }
                            } ?: run {
                                // Check for direction/local directly after species, then optional amount ("buizerd terug 5", "buizerd lokaal 3")
                                tryMatchDirection(tokens, nextIndex, context, saf)?.let { dirMatch ->
                                    mode = dirMatch.mode
                                    consumedEndExclusive = nextIndex + dirMatch.consumedTokens
                                    if (consumedEndExclusive < tokens.size) {
                                        NumberPatterns.parseNumberTokens(tokens, consumedEndExclusive)?.let { parsedAfterDir ->
                                            amount = parsedAfterDir.value
                                            consumedEndExclusive += parsedAfterDir.consumedTokenCount
                                            if (amount <= 0) invalidZeroOrNegative = true
                                        }
                                    }
                                }
                            }
                        }

                        i = consumedEndExclusive
                        if (!invalidZeroOrNegative) {
                            markConsumed(consumed, matchStart, consumedEndExclusive)
                            matches += MatchResult.MatchWithAmount(fuzzy, amount, fuzzy.source, mode)
                        }
                        matched = true; break
                    }
                }
            }

            if (!matched) i++
        }

        val unmatchedFragments = buildUnmatchedFragments(tokens, consumed)

        if (matches.isEmpty()) return@withContext MatchResult.NoMatch(hyp, "no-candidates")
        if (matches.size > 1 || unmatchedFragments.isNotEmpty()) {
            return@withContext MatchResult.MultiMatch(matches, unmatchedFragments, hyp, "multi-species")
        }

        val match = matches.first()
        return@withContext toDirectMatchResult(match.candidate, hyp, match.amount, match.mode)
    }

    /**
     * Multi-species segmented matcher supporting:
     * - [species] [amount] (optional direction before or after amount)
     * - [amount] [species] (optional direction after species)
     * - Neutral conjunctions ("en", "plus") on segment boundaries
     * - A trailing species without an explicit number (counted as +1)
     */
    private suspend fun trySegmentedMultiSpeciesMatch(
        tokens: List<String>,
        rawHypothesis: String,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): MatchResult? {
        val numberCount = tokens.count { isNumberToken(it) }
        val hasConjunction = tokens.any { isConjunctionToken(it) }
        if (numberCount < 2 && !(hasConjunction && numberCount >= 1)) return null

        val matches = mutableListOf<MatchResult.MatchWithAmount>()
        val consumed = BooleanArray(tokens.size)

        var i = 0
        while (i < tokens.size) {
            if (isConjunctionToken(tokens[i])) {
                markConsumed(consumed, i, i + 1)
                i++
                continue
            }

            if (isNumberToken(tokens[i])) {
                val amountParse = NumberPatterns.parseNumberTokens(tokens, i) ?: run {
                    i++
                    continue
                }
                val phraseStart = i + amountParse.consumedTokenCount
                if (phraseStart >= tokens.size) {
                    i = phraseStart
                    continue
                }

                val segmentEnd = findNextSegmentBoundary(tokens, phraseStart)
                if (segmentEnd <= phraseStart) {
                    i = phraseStart
                    continue
                }

                val rawSegTokens = tokens.subList(phraseStart, segmentEnd)
                val (speciesTokens, mode) = stripTrailingDirection(rawSegTokens, appContext, saf)
                if (speciesTokens.isEmpty()) {
                    i = segmentEnd
                    continue
                }

                val phrase = speciesTokens.joinToString(" ").trim()
                val resolved = tryExactMatch(phrase, ctx, appContext, saf)
                    ?: tryFuzzyMatch(phrase, ctx, appContext, saf)
                        ?.takeIf { speciesTokens.size > 1 || isSafeSingleTokenFuzzyWithoutAmount(it) }
                        ?.let { it.candidate to it.candidate.source }

                if (resolved != null && amountParse.value > 0) {
                    markConsumed(consumed, i, segmentEnd)
                    matches += MatchResult.MatchWithAmount(resolved.first, amountParse.value, resolved.second, mode)
                }
                i = segmentEnd
                continue
            }

            val nextBoundary = findNextSegmentBoundary(tokens, i)
            if (nextBoundary < tokens.size && isNumberToken(tokens[nextBoundary])) {
                val rawPhraseTokens = tokens.subList(i, nextBoundary)
                val (speciesTokens, modeBeforeNum) = stripTrailingDirection(rawPhraseTokens, appContext, saf)
                val amountParse = NumberPatterns.parseNumberTokens(tokens, nextBoundary) ?: run {
                    i = nextBoundary + 1
                    continue
                }

                if (speciesTokens.isEmpty()) {
                    i = nextBoundary + amountParse.consumedTokenCount
                    continue
                }

                val phrase = speciesTokens.joinToString(" ").trim()
                val resolved = tryExactMatch(phrase, ctx, appContext, saf)
                    ?: tryFuzzyMatch(phrase, ctx, appContext, saf)
                        ?.let { it.candidate to it.candidate.source }

                if (resolved == null) {
                    i = nextBoundary + amountParse.consumedTokenCount
                    continue
                }

                var consumedEndExclusive = nextBoundary + amountParse.consumedTokenCount
                var mode = modeBeforeNum
                if (mode == ObservationMode.MAIN) {
                    tryMatchDirection(tokens, consumedEndExclusive, appContext, saf)?.let { dirMatch ->
                        mode = dirMatch.mode
                        consumedEndExclusive += dirMatch.consumedTokens
                    }
                }

                if (amountParse.value > 0) {
                    markConsumed(consumed, i, consumedEndExclusive)
                    matches += MatchResult.MatchWithAmount(resolved.first, amountParse.value, resolved.second, mode)
                }
                i = consumedEndExclusive
            } else {
                // Slot-soort zonder getal (bijv. "... sperwer 2 torenvalk", "... buizerd lokaal") telt mee als +1
                val rawPhraseTokens = tokens.subList(i, nextBoundary)
                val (speciesTokens, mode) = stripTrailingDirection(rawPhraseTokens, appContext, saf)
                if (speciesTokens.isNotEmpty()) {
                    val phrase = speciesTokens.joinToString(" ").trim()
                    val resolved = tryExactMatch(phrase, ctx, appContext, saf)
                        ?: tryFuzzyMatch(phrase, ctx, appContext, saf)
                            ?.takeIf { speciesTokens.size > 1 || isSafeSingleTokenFuzzyWithoutAmount(it) }
                            ?.let { it.candidate to it.candidate.source }
                    if (resolved != null) {
                        markConsumed(consumed, i, nextBoundary)
                        matches += MatchResult.MatchWithAmount(resolved.first, 1, resolved.second, mode)
                    }
                }
                i = nextBoundary
            }
        }

        if (matches.isEmpty()) return null

        val unmatchedFragments = buildUnmatchedFragments(tokens, consumed)
        return if (matches.size > 1 || unmatchedFragments.isNotEmpty()) {
            MatchResult.MultiMatch(matches, unmatchedFragments, rawHypothesis, "segmented-multi-species")
        } else {
            val only = matches.first()
            toDirectMatchResult(only.candidate, rawHypothesis, only.amount, only.mode)
        }
    }

    private fun findNextSegmentBoundary(tokens: List<String>, startIndex: Int): Int {
        for (idx in startIndex until tokens.size) {
            if (isNumberToken(tokens[idx]) || isConjunctionToken(tokens[idx])) return idx
        }
        return tokens.size
    }

    private suspend fun tryExactMatch(
        phrase: String,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): Pair<Candidate, String>? {
        val candidates = findExactCandidates(phrase, ctx, appContext, saf)
        val best = rankCandidates(candidates, ctx).firstOrNull() ?: return null
        return best to best.source
    }

    private data class DirectionMatch(
        val mode: ObservationMode,
        val consumedTokens: Int
    )

    private suspend fun matchDirectionPhrase(
        phrase: String,
        appContext: Context,
        saf: SaFStorageHelper
    ): ObservationMode? {
        val normalized = TextUtils.normalizeLowerNoDiacritics(phrase)
        if (normalized.isBlank()) return null
        val isForbiddenLocal = normalized in FORBIDDEN_LOCAL_ALIASES

        // 1. Exact match with reserved direction/local aliases from AliasMatcher
        val records = AliasMatcher.findExact(normalized, appContext, saf)
        if (records.any { it.speciesid == SPECIES_ID_DIR_RETURN }) {
            return ObservationMode.RETURN
        }
        if (!isForbiddenLocal && records.any { it.speciesid == SPECIES_ID_DIR_LOCAL }) {
            return ObservationMode.LOCAL
        }

        // 2. Built-in O(1) in-memory seed fallback (works even before CBOR finishes loading)
        if (normalized in DEFAULT_RETURN_SEEDS_NORM) {
            return ObservationMode.RETURN
        }
        if (!isForbiddenLocal && normalized in DEFAULT_LOCAL_SEEDS_NORM) {
            return ObservationMode.LOCAL
        }

        // 3. Fuzzy fallback only for sufficiently long tokens (>= 4 chars) and never forbidden short forms
        if (normalized.length >= 4 && !isForbiddenLocal) {
            val fuzzy = AliasMatcher.findFuzzyCandidates(normalized, appContext, saf, topN = 3, threshold = DIRECTION_FUZZY_THRESHOLD)
            val bestDir = fuzzy.firstOrNull { it.first.speciesid in RESERVED_DIRECTION_SPECIES_IDS }
            if (bestDir != null) {
                return when (bestDir.first.speciesid) {
                    SPECIES_ID_DIR_RETURN -> ObservationMode.RETURN
                    SPECIES_ID_DIR_LOCAL -> ObservationMode.LOCAL
                    else -> null
                }
            }
        }
        return null
    }

    private suspend fun tryMatchDirection(
        tokens: List<String>,
        startIndex: Int,
        appContext: Context,
        saf: SaFStorageHelper
    ): DirectionMatch? {
        if (startIndex < 0 || startIndex >= tokens.size) return null

        val maxWindow = minOf(3, tokens.size - startIndex)
        for (w in maxWindow downTo 1) {
            val window = tokens.subList(startIndex, startIndex + w)
            if (window.any { isNumberToken(it) }) continue
            val mode = matchDirectionPhrase(window.joinToString(" "), appContext, saf)
            if (mode != null) return DirectionMatch(mode, w)
        }
        return null
    }

    private suspend fun stripTrailingDirection(
        tokens: List<String>,
        appContext: Context,
        saf: SaFStorageHelper
    ): Pair<List<String>, ObservationMode> {
        // Always test the longest trailing suffix first so "ter plaatse" wins over a 1-token alias like "plaatse".
        val maxWindow = minOf(3, tokens.size)
        for (w in maxWindow downTo 1) {
            val window = tokens.subList(tokens.size - w, tokens.size)
            if (window.any { isNumberToken(it) }) continue
            val mode = matchDirectionPhrase(window.joinToString(" "), appContext, saf)
            if (mode != null) {
                return tokens.dropLast(w) to mode
            }
        }
        return tokens to ObservationMode.MAIN
    }

    private suspend fun tryResolveWholePhraseMatch(
        tokens: List<String>,
        rawHypothesis: String,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): MatchResult? {
        // 1. Strip optional trailing direction/local (up to 3 tokens window)
        val (currentTokens, initialMode) = stripTrailingDirection(tokens, appContext, saf)

        if (initialMode != ObservationMode.MAIN && currentTokens.isEmpty()) {
            return MatchResult.NoMatch(rawHypothesis, "direction-only")
        }

        // 2. Try trailing number ("buizerd 5", "buizerd terug 5", "buizerd lokaal 3")
        val trailingAmount = NumberPatterns.parseTrailingNumberTokens(currentTokens)
            ?.takeIf { it.consumedTokenCount < currentTokens.size }
        if (trailingAmount != null) {
            if (trailingAmount.value <= 0) {
                return MatchResult.NoMatch(rawHypothesis, "zero-or-negative-amount")
            }
            var phraseTokens = currentTokens.dropLast(trailingAmount.consumedTokenCount)
            var mode = initialMode
            if (mode == ObservationMode.MAIN && phraseTokens.size >= 2) {
                val (stripped, foundMode) = stripTrailingDirection(phraseTokens, appContext, saf)
                if (foundMode != ObservationMode.MAIN && stripped.isNotEmpty()) {
                    phraseTokens = stripped
                    mode = foundMode
                }
            }
            if (phraseTokens.any { isNumberToken(it) || isConjunctionToken(it) }) return null
            val phrase = phraseTokens.joinToString(" ").trim()
            if (phrase.isBlank()) return null
            return resolveSinglePhrase(phrase, rawHypothesis, trailingAmount.value, mode, ctx, appContext, saf)
        }

        // 3. Try leading number ("3 vinken", "twaalfhonderd spreeuwen", "3 vinken terug", "3 buizerds lokaal")
        val leadingAmount = NumberPatterns.parseLeadingNumberTokens(currentTokens)
        if (leadingAmount != null) {
            val phraseTokens = currentTokens.drop(leadingAmount.consumedTokenCount)
            if (phraseTokens.any { isNumberToken(it) || isConjunctionToken(it) }) return null
            val phrase = phraseTokens.joinToString(" ").trim()
            if (phrase.isBlank()) return null
            if (leadingAmount.value <= 0) {
                return MatchResult.NoMatch(rawHypothesis, "zero-or-negative-amount")
            }
            // Veiligheid voor lidwoord "een": alleen matchen als het restant daadwerkelijk een soort oplevert.
            return resolveSinglePhrase(phrase, rawHypothesis, leadingAmount.value, initialMode, ctx, appContext, saf)
        }

        // 4. Plain species phrase (optional trailing direction/local, default amount 1)
        if (currentTokens.any { isNumberToken(it) || isConjunctionToken(it) }) return null
        val phrase = currentTokens.joinToString(" ").trim()
        if (phrase.isBlank()) return null
        return resolveSinglePhrase(phrase, rawHypothesis, 1, initialMode, ctx, appContext, saf)
    }

    private suspend fun resolveSinglePhrase(
        phrase: String,
        rawHypothesis: String,
        amount: Int,
        mode: ObservationMode,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): MatchResult? {
        val exactCandidates = rankCandidates(findExactCandidates(phrase, ctx, appContext, saf), ctx)
        if (exactCandidates.isNotEmpty()) {
            return when {
                shouldShowExactSuggestions(exactCandidates) -> MatchResult.SuggestionList(
                    candidates = exactCandidates.take(POPUP_MAX_CANDIDATES),
                    hypothesis = rawHypothesis,
                    source = "exact_ambiguous",
                    amount = amount,
                    mode = mode
                )
                else -> toDirectMatchResult(exactCandidates.first(), rawHypothesis, amount, mode)
            }
        }

        val fuzzyCandidates = buildFuzzyCandidates(phrase, ctx, appContext, saf)
        if (fuzzyCandidates.isEmpty()) return null

        val top = fuzzyCandidates.first()
        if (top.score < SUGGEST_THRESHOLD) return null

        return if (top.score < FUZZY_AUTO_ACCEPT_THRESHOLD || shouldShowFuzzySuggestions(fuzzyCandidates)) {
            MatchResult.SuggestionList(
                candidates = fuzzyCandidates.take(POPUP_MAX_CANDIDATES),
                hypothesis = rawHypothesis,
                source = if (top.score < FUZZY_AUTO_ACCEPT_THRESHOLD) "fuzzy_low_confidence" else "fuzzy_ambiguous",
                amount = amount,
                mode = mode
            )
        } else {
            toDirectMatchResult(top, rawHypothesis, amount, mode)
        }
    }

    private fun toDirectMatchResult(
        candidate: Candidate,
        hypothesis: String,
        amount: Int,
        mode: ObservationMode = ObservationMode.MAIN
    ): MatchResult {
        return if (candidate.isInTiles) {
            MatchResult.AutoAccept(candidate, hypothesis, candidate.source, amount, mode)
        } else {
            MatchResult.AutoAcceptAddPopup(candidate, hypothesis, candidate.source, amount, mode)
        }
    }

    private suspend fun findExactCandidates(
        phrase: String,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): List<Candidate> {
        val normalized = TextUtils.normalizeLowerNoDiacritics(phrase)
        if (normalized.isBlank()) return emptyList()

        val collected = ArrayList<Candidate>(8)
        val siteAllowed = ctx.getEffectiveSiteAllowedIds()
        val allSpeciesIds = ctx.speciesById.keys
        collected += findExactCanonicalCandidatesInSet(normalized, ctx.tilesSpeciesIds, "exact_canonical_tiles", ctx)
        collected += findExactCanonicalCandidatesInSet(normalized, siteAllowed, "exact_canonical_site", ctx)
            .filterNot { it.speciesId in ctx.tilesSpeciesIds }
        collected += findExactCanonicalCandidatesInSet(normalized, allSpeciesIds, "exact_canonical_global", ctx)
            .filterNot { it.speciesId in ctx.tilesSpeciesIds || it.speciesId in siteAllowed }
        collected += findExactAliasCandidatesInSet(normalized, ctx.tilesSpeciesIds, "exact_alias_tiles", ctx, appContext, saf)
        collected += findExactAliasCandidatesInSet(normalized, siteAllowed, "exact_alias_site", ctx, appContext, saf)
            .filterNot { it.speciesId in ctx.tilesSpeciesIds }
        collected += findExactAliasCandidatesInSet(normalized, allSpeciesIds, "exact_alias_global", ctx, appContext, saf)
            .filterNot { it.speciesId in ctx.tilesSpeciesIds || it.speciesId in siteAllowed }

        return deduplicateCandidates(collected, ctx)
    }

    // Return Candidate? if phrase exactly matches canonical name in the allowed set
    // Non-suspending: O(1) lookup via MatchContext.canonicalByNorm
    private fun findExactCanonicalCandidatesInSet(
        normalized: String,
        allowed: Set<String>,
        sourceTag: String,
        ctx: MatchContext
    ): List<Candidate> {
        val matchingIds = ctx.canonicalByNorm[normalized] ?: return emptyList()
        val results = ArrayList<Candidate>(matchingIds.size)
        for (sid in matchingIds) {
            if (sid !in allowed) continue
            val canon = ctx.speciesById[sid]?.first ?: continue
            results += Candidate(
                speciesId = sid,
                displayName = canon,
                score = 1.0,
                isInTiles = sid in ctx.tilesSpeciesIds,
                source = sourceTag,
                autoAddToTiles = sourceTag == "exact_canonical_site" && sid !in ctx.tilesSpeciesIds
            )
        }
        return results
    }

    // Return Candidate? if phrase exactly matches any alias in allowed set (consult AliasMatcher)
    // Suspend because AliasMatcher.findExact is suspend.
    private suspend fun findExactAliasCandidatesInSet(
        normalized: String,
        allowed: Set<String>,
        sourceTag: String,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): List<Candidate> {
        val records = AliasMatcher.findExact(normalized, appContext, saf)
        if (records.isEmpty()) return emptyList()
        val results = ArrayList<Candidate>()
        for (r in records) {
            if (r.speciesid in allowed) {
                val display = r.canonical
                results += Candidate(
                    speciesId = r.speciesid,
                    displayName = display,
                    score = 1.0,
                    isInTiles = r.speciesid in ctx.tilesSpeciesIds,
                    source = sourceTag
                )
            }
        }
        return results
    }

    private data class FuzzyPick(
        val candidate: Candidate,
        val candidates: List<Candidate>
    )

    private suspend fun tryFuzzyMatch(
        phrase: String,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): FuzzyPick? {
        val candidates = buildFuzzyCandidates(phrase, ctx, appContext, saf)
        val candidate = candidates.firstOrNull() ?: return null
        return if (candidate.score >= FUZZY_AUTO_ACCEPT_THRESHOLD) {
            FuzzyPick(candidate = candidate, candidates = candidates)
        } else {
            null
        }
    }

    private fun isSafeSingleTokenFuzzyWithoutAmount(pick: FuzzyPick): Boolean {
        val top = pick.candidate
        if (top.score >= STRICT_SINGLE_TOKEN_FUZZY_MIN_SCORE) return true
        if (!top.isInTiles || top.score < TILES_SINGLE_TOKEN_FUZZY_MIN_SCORE) return false

        val second = pick.candidates.getOrNull(1) ?: return true
        return (top.score - second.score) >= TILES_SINGLE_TOKEN_FUZZY_MIN_GAP
    }

    private suspend fun buildFuzzyCandidates(
        phrase: String,
        ctx: MatchContext,
        appContext: Context,
        saf: SaFStorageHelper
    ): List<Candidate> {
        val normalized = TextUtils.normalizeLowerNoDiacritics(phrase)

        val shortlist = AliasMatcher.findFuzzyCandidates(normalized, appContext, saf, topN = 50, threshold = FUZZY_BASE_MIN_SCORE)
        if (shortlist.isEmpty()) return emptyList()

        val filteredShortlist = shortlist.filter { pair ->
            !isReservedDirectionSpecies(pair.first.speciesid) &&
                !NumberPatterns.isNumberCandidate(pair.first, ctx.canonicalByNorm.keys)
        }
        if (filteredShortlist.isEmpty()) return emptyList()

        val siteAllowed = ctx.getEffectiveSiteAllowedIds()
        val bestBySpecies = LinkedHashMap<String, Candidate>()

        for (pair in filteredShortlist) {
            val rec = pair.first
            val baseScore = pair.second.coerceIn(0.0, 1.0)
            val prior = computePrior(rec.speciesid, ctx)
            val priorScaled = (prior / PRIOR_MAX).coerceIn(0.0, 1.0)
            val score = ((1.0 - PRIOR_WEIGHT) * baseScore + PRIOR_WEIGHT * priorScaled).coerceIn(0.0, 1.0)

            val isInTiles = rec.speciesid in ctx.tilesSpeciesIds
            val source = when {
                isInTiles -> "fuzzy_tiles"
                rec.speciesid in siteAllowed -> "fuzzy_site"
                else -> "fuzzy_global"
            }

            val candidate = Candidate(
                speciesId = rec.speciesid,
                displayName = ctx.speciesById[rec.speciesid]?.first ?: rec.canonical,
                score = score,
                isInTiles = isInTiles,
                source = source
            )

            val existing = bestBySpecies[rec.speciesid]
            if (existing == null || candidate.score > existing.score) {
                bestBySpecies[rec.speciesid] = candidate
            }
        }

        return bestBySpecies.values.sortedWith(
            compareByDescending<Candidate> { it.score }
                .thenByDescending { it.isInTiles }
                .thenByDescending { it.speciesId in ctx.recentIds }
                .thenBy { it.displayName.lowercase() }
        )
    }

    private fun deduplicateCandidates(candidates: List<Candidate>, ctx: MatchContext): List<Candidate> {
        val bestBySpecies = LinkedHashMap<String, Candidate>()
        for (candidate in candidates) {
            val existing = bestBySpecies[candidate.speciesId]
            if (existing == null || isCandidateBetter(candidate, existing, ctx)) {
                bestBySpecies[candidate.speciesId] = candidate
            }
        }
        return rankCandidates(bestBySpecies.values.toList(), ctx)
    }

    private fun isCandidateBetter(candidate: Candidate, existing: Candidate, ctx: MatchContext): Boolean {
        val candidateRank = candidatePriority(candidate, ctx)
        val existingRank = candidatePriority(existing, ctx)
        return when {
            candidateRank != existingRank -> candidateRank < existingRank
            candidate.score != existing.score -> candidate.score > existing.score
            else -> candidate.displayName.length < existing.displayName.length
        }
    }

    private fun rankCandidates(candidates: List<Candidate>, ctx: MatchContext): List<Candidate> {
        return candidates.sortedWith(
            compareBy<Candidate> { candidatePriority(it, ctx) }
                .thenByDescending { it.score }
                .thenByDescending { it.speciesId in ctx.recentIds }
                .thenBy { it.displayName.lowercase() }
        )
    }

    private fun candidatePriority(candidate: Candidate, ctx: MatchContext): Int {
        val siteAllowed = ctx.getEffectiveSiteAllowedIds()
        return when {
            candidate.isInTiles -> 0
            candidate.source == "exact_canonical_site" -> 1
            candidate.source == "exact_canonical_global" -> 2
            candidate.source == "exact_alias_site" -> 3
            candidate.source == "exact_alias_global" -> 4
            candidate.speciesId in siteAllowed -> 5
            else -> 6
        }
    }

    private fun shouldShowExactSuggestions(candidates: List<Candidate>): Boolean {
        if (candidates.size <= 1) return false
        val tileMatches = candidates.count { it.isInTiles }
        return tileMatches != 1
    }

    private fun shouldShowFuzzySuggestions(candidates: List<Candidate>): Boolean {
        if (candidates.size <= 1) return false
        val top = candidates[0]
        val second = candidates[1]
        return (top.score - second.score) < FUZZY_AMBIGUITY_GAP
    }

    private fun markConsumed(consumed: BooleanArray, startInclusive: Int, endExclusive: Int) {
        val start = startInclusive.coerceAtLeast(0)
        for (idx in start until endExclusive.coerceAtMost(consumed.size)) {
            consumed[idx] = true
        }
    }

    private fun buildUnmatchedFragments(tokens: List<String>, consumed: BooleanArray): List<String> {
        val fragments = mutableListOf<String>()
        var idx = 0
        while (idx < tokens.size) {
            if (consumed[idx]) {
                idx++
                continue
            }

            val buffer = mutableListOf<String>()
            var sawWord = false
            while (idx < tokens.size && !consumed[idx]) {
                val token = tokens[idx]
                buffer += token
                if (!isNumberToken(token)) {
                    sawWord = true
                } else if (sawWord) {
                    idx++
                    break
                }
                idx++
            }

            val fragment = buffer.joinToString(" ").trim()
            if (fragment.isNotBlank()) {
                fragments += fragment
            }
        }
        return fragments
    }

    private fun computePrior(speciesId: String, ctx: MatchContext): Double {
        var prior = 0.0
        val siteAllowed = ctx.getEffectiveSiteAllowedIds()
        if (speciesId in ctx.recentIds) prior += PRIOR_RECENT
        if (speciesId in ctx.tilesSpeciesIds) prior += PRIOR_TILES
        if (speciesId in siteAllowed) prior += PRIOR_SITE
        return prior.coerceAtMost(PRIOR_MAX)
    }
}