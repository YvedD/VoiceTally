package com.yvesds.vt5.features.speech

import com.yvesds.vt5.features.alias.AliasRecord
import com.yvesds.vt5.utils.TextUtils

/**
 * NumberPatterns.kt
 *
 * Hard-coded Dutch number words (0-999999 incl. "duizend" en "twaalfhonderd") and exact
 * phonetic/Cologne filters synced with ColognePhonetic and DutchPhonemizer outputs.
 */
object NumberPatterns {

    data class ExtractedAmountPhrase(
        val phrase: String,
        val amount: Int?
    )

    data class NumberTokenParse(
        val value: Int,
        val consumedTokenCount: Int
    )

    private val RE_NON_DIGITS = Regex("[^0-9]")
    private val RE_WHITESPACE = Regex("\\s+")

    // -------------------------
    // Layer 1: text -> integer
    // -------------------------
    private val numberWords: Map<String, Int> = mapOf(
        // 0-20
        "nul" to 0, "zero" to 0,
        "een" to 1, "één" to 1, "eén" to 1, "ene" to 1,
        "twee" to 2,
        "drie" to 3,
        "vier" to 4,
        "vijf" to 5,
        "zes" to 6,
        "zeven" to 7,
        "acht" to 8,
        "negen" to 9,
        "tien" to 10,
        "elf" to 11,
        "twaalf" to 12,
        "dertien" to 13,
        "veertien" to 14,
        "vijftien" to 15,
        "zestien" to 16,
        "zeventien" to 17,
        "achttien" to 18,
        "negentien" to 19,
        "twintig" to 20,
        // tens, hundreds and thousands
        "dertig" to 30, "veertig" to 40, "vijftig" to 50, "zestig" to 60,
        "zeventig" to 70, "tachtig" to 80, "negentig" to 90,
        "honderd" to 100, "duizend" to 1000
    ) + (21..99).associate { i ->
        i.toString() to i
    }

    private val unitWords: Map<String, Int> = linkedMapOf(
        "een" to 1,
        "twee" to 2,
        "drie" to 3,
        "vier" to 4,
        "vijf" to 5,
        "zes" to 6,
        "zeven" to 7,
        "acht" to 8,
        "negen" to 9
    )

    private val hundredMultiplierWords: Map<String, Int> = linkedMapOf(
        "een" to 1,
        "twee" to 2,
        "drie" to 3,
        "vier" to 4,
        "vijf" to 5,
        "zes" to 6,
        "zeven" to 7,
        "acht" to 8,
        "negen" to 9,
        "tien" to 10,
        "elf" to 11,
        "twaalf" to 12,
        "dertien" to 13,
        "veertien" to 14,
        "vijftien" to 15,
        "zestien" to 16,
        "zeventien" to 17,
        "achttien" to 18,
        "negentien" to 19
    )

    private val tensWords: Map<String, Int> = linkedMapOf(
        "twintig" to 20,
        "dertig" to 30,
        "veertig" to 40,
        "vijftig" to 50,
        "zestig" to 60,
        "zeventig" to 70,
        "tachtig" to 80,
        "negentig" to 90
    )

    private const val MAX_NUMBER_TOKENS = 6
    private const val MIN_COLOGNE_FILTER_LENGTH = 3

    private val canonicalNumberWords: Set<String> by lazy {
        numberWords.keys
            .filter { key -> key.any { !it.isDigit() } }
            .map { TextUtils.normalizeLowerNoDiacritics(it) }
            .filter { it.isNotBlank() }
            .toSet()
    }

    // -------------------------------------------------
    // Layer 2: Cologne code exact-match patterns (derived from real ColognePhonetic.encode)
    // Only codes of length >= 3 are kept so short codes (e.g. "42", "6", "3", "8")
    // never collide with short bird names like "koet" or "eend".
    // -------------------------------------------------
    private val numberCologneCodes: Set<String> by lazy {
        canonicalNumberWords
            .mapNotNull { word ->
                runCatching { ColognePhonetic.encode(word) }.getOrNull()
                    ?.takeIf { it.length >= MIN_COLOGNE_FILTER_LENGTH }
            }
            .toSet()
    }

    // -------------------------------------------------
    // Layer 3: IPA phoneme exact-match patterns (derived from real DutchPhonemizer.phonemize)
    // -------------------------------------------------
    private val numberPhonemePatterns: Set<String> by lazy {
        canonicalNumberWords
            .mapNotNull { word ->
                runCatching { DutchPhonemizer.phonemize(word) }.getOrNull()
                    ?.let { RE_WHITESPACE.replace(it.trim(), "") }
                    ?.takeIf { it.isNotBlank() }
            }
            .toSet()
    }

    // PUBLIC API ----------------------------------------------------------------

    fun parseNumberWord(word: String): Int? {
        return parseNumberPhrase(word)
    }

    fun parseNumberPhrase(text: String): Int? {
        val normalized = TextUtils.normalizeLowerNoDiacritics(text)
        if (normalized.isBlank()) return null

        numberWords[normalized]?.let { return it }

        val noSpaces = RE_WHITESPACE.replace(normalized, "")
        val digitsOnly = RE_NON_DIGITS.replace(normalized, "")
        if (digitsOnly.isNotBlank() && digitsOnly.length == noSpaces.length) {
            digitsOnly.toIntOrNull()?.let { return it }
        }

        return parseCompactNumber(noSpaces)
    }

    fun isNumberWord(text: String): Boolean {
        return parseNumberPhrase(text) != null
    }

    fun parseNumberTokens(tokens: List<String>, startIndex: Int = 0): NumberTokenParse? {
        if (startIndex !in 0..tokens.size) return null
        val available = tokens.size - startIndex
        if (available <= 0) return null

        val maxLen = minOf(MAX_NUMBER_TOKENS, available)
        for (len in maxLen downTo 1) {
            val phrase = tokens.subList(startIndex, startIndex + len).joinToString(" ")
            val parsed = parseNumberPhrase(phrase) ?: continue
            return NumberTokenParse(parsed, len)
        }
        return null
    }

    fun parseLeadingNumberTokens(tokens: List<String>): NumberTokenParse? {
        if (tokens.size < 2) return null
        val parsed = parseNumberTokens(tokens, 0) ?: return null
        return parsed.takeIf { it.consumedTokenCount < tokens.size }
    }

    fun parseLeadingNumberPhrase(text: String): Pair<String, Int?> {
        val normalized = TextUtils.normalizeLowerNoDiacritics(text)
        if (normalized.isBlank()) return "" to null

        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        if (tokens.size < 2) return normalized to null

        val leading = parseLeadingNumberTokens(tokens) ?: return normalized to null
        val nameTokens = tokens.drop(leading.consumedTokenCount)
        if (nameTokens.isEmpty()) return normalized to null
        return nameTokens.joinToString(" ") to leading.value
    }

    fun parseTrailingNumberPhrase(text: String): Pair<String, Int?> {
        val normalized = TextUtils.normalizeLowerNoDiacritics(text)
        if (normalized.isBlank()) return "" to null

        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return normalized to null

        val trailing = parseTrailingNumberTokens(tokens) ?: return normalized to null
        val nameTokens = tokens.dropLast(trailing.consumedTokenCount)
        if (nameTokens.isEmpty()) return normalized to null
        return nameTokens.joinToString(" ") to trailing.value
    }

    fun extractAmountAndPhrase(text: String): ExtractedAmountPhrase {
        val normalized = TextUtils.normalizeLowerNoDiacritics(text)
        if (normalized.isBlank()) return ExtractedAmountPhrase("", null)

        val (trailingPhrase, trailingAmount) = parseTrailingNumberPhrase(normalized)
        if (trailingAmount != null && trailingPhrase.isNotBlank()) {
            return ExtractedAmountPhrase(trailingPhrase, trailingAmount)
        }

        val (leadingPhrase, leadingAmount) = parseLeadingNumberPhrase(normalized)
        if (leadingAmount != null && leadingPhrase.isNotBlank()) {
            return ExtractedAmountPhrase(leadingPhrase, leadingAmount)
        }

        return ExtractedAmountPhrase(normalized, null)
    }

    fun parseTrailingNumberTokens(tokens: List<String>): NumberTokenParse? {
        if (tokens.isEmpty()) return null
        val maxLen = minOf(MAX_NUMBER_TOKENS, tokens.size - 1)
        if (maxLen <= 0) return null

        for (len in maxLen downTo 1) {
            val phrase = tokens.takeLast(len).joinToString(" ")
            val parsed = parseNumberPhrase(phrase) ?: continue
            return NumberTokenParse(parsed, len)
        }
        return null
    }

    fun isNumberCologne(cologne: String?): Boolean {
        if (cologne.isNullOrBlank() || cologne.length < MIN_COLOGNE_FILTER_LENGTH) return false
        return numberCologneCodes.contains(cologne)
    }

    fun isNumberPhoneme(phonemes: String?): Boolean {
        if (phonemes.isNullOrBlank()) return false
        val norm = RE_WHITESPACE.replace(phonemes.trim(), "")
        return norm in numberPhonemePatterns
    }

    /**
     * Predicate: is this AliasRecord likely a number (so we should ignore it for species matching)?
     * Canonical species names (and any names in [protectedCanonicals]) are never filtered out.
     */
    fun isNumberCandidate(rec: AliasRecord, protectedCanonicals: Set<String> = emptySet()): Boolean {
        val recNorm = if (rec.norm.isNotBlank()) rec.norm else TextUtils.normalizeLowerNoDiacritics(rec.alias)
        val canonNorm = TextUtils.normalizeLowerNoDiacritics(rec.canonical)
        if ((canonNorm.isNotBlank() && recNorm == canonNorm) || recNorm in protectedCanonicals) {
            return false
        }
        if (isNumberWord(rec.alias)) return true
        if (!rec.cologne.isNullOrBlank() && isNumberCologne(rec.cologne)) return true
        if (!rec.phonemes.isNullOrBlank() && isNumberPhoneme(rec.phonemes)) return true
        return false
    }

    /**
     * Filter out candidate alias records that appear to be number words.
     * Kept for compatibility; internally uses isNumberCandidate.
     */
    fun filterNumberCandidates(candidates: List<AliasRecord>): List<AliasRecord> {
        return candidates.filter { rec -> !isNumberCandidate(rec) }
    }

    private fun parseCompactNumber(compactInput: String): Int? {
        val compact = compactInput.trim()
        if (compact.isBlank()) return null

        numberWords[compact]?.let { return it }
        if (compact.all { it.isDigit() }) return compact.toIntOrNull()

        parseThousandsCompact(compact)?.let { return it }
        parseHundredsCompact(compact)?.let { return it }
        parseTensCompact(compact)?.let { return it }
        return null
    }

    private fun parseThousandsCompact(compact: String): Int? {
        val idx = compact.indexOf("duizend")
        if (idx < 0 || idx != compact.lastIndexOf("duizend")) return null

        val prefix = compact.substring(0, idx)
        val suffix = compact.substring(idx + "duizend".length)

        val multiplier = if (prefix.isBlank()) {
            1
        } else {
            parseCompactNumber(prefix)?.takeIf { it in 1..999 } ?: return null
        }

        val remainder = if (suffix.isBlank()) {
            0
        } else {
            // Voorkom dat een los verbindingswoord ("duizend en ...") als getal wordt opgeslokt.
            if (suffix == "en") return null
            val rest = suffix.removePrefix("en")
            if (rest.isBlank()) return null
            parseCompactNumber(rest)?.takeIf { it in 1..999 } ?: return null
        }

        return multiplier * 1000 + remainder
    }

    private fun parseHundredsCompact(compact: String): Int? {
        val idx = compact.indexOf("honderd")
        if (idx < 0 || idx != compact.lastIndexOf("honderd")) return null

        val prefix = compact.substring(0, idx)
        val suffix = compact.substring(idx + "honderd".length)

        val multiplier = if (prefix.isBlank()) {
            1
        } else {
            hundredMultiplierWords[prefix] ?: return null
        }

        val remainder = if (suffix.isBlank()) {
            0
        } else {
            // Voorkom dat een los verbindingswoord ("honderd en ...") als getal wordt opgeslokt.
            if (suffix == "en") return null
            val rest = suffix.removePrefix("en")
            if (rest.isBlank()) return null
            parseCompactNumber(rest)?.takeIf { it in 1..99 } ?: return null
        }

        return multiplier * 100 + remainder
    }

    private fun parseTensCompact(compact: String): Int? {
        tensWords[compact]?.let { return it }

        for ((unitWord, unitValue) in unitWords) {
            for ((tensWord, tensValue) in tensWords) {
                if (compact == unitWord + "en" + tensWord) {
                    return unitValue + tensValue
                }
            }
        }
        return null
    }
}
