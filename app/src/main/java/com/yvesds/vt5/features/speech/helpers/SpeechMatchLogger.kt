package com.yvesds.vt5.features.speech.helpers

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.speech.MatchLogWriter
import com.yvesds.vt5.features.speech.MatchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds

/**
 * SpeechMatchLogger
 *
 * Centralized logging for speech recognition match results.
 * - Uses applicationContext so it never retains an Activity reference.
 * - Serializes and batches SAF writes through a single Channel.BUFFERED writer
 *   (flush every 10 lines, every 15s, or explicitly via [flushPendingWrites] / [close]).
 */
class SpeechMatchLogger(
    context: Context,
    private val saf: SaFStorageHelper
) {
    companion object {
        private const val TAG = "SpeechMatchLogger"
        private const val BATCH_SIZE = 10
        private const val FLUSH_INTERVAL_MS = 15_000L
        private const val FLUSH_TIMEOUT_MS = 3_000L
        private val json = Json { prettyPrint = true }
    }

    private sealed interface LogCommand {
        data class Append(val line: String) : LogCommand
        data class Flush(val ack: CompletableDeferred<Unit>) : LogCommand
    }

    private val appContext = context.applicationContext
    private val bgScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val commandChannel = Channel<LogCommand>(Channel.BUFFERED)

    private var cachedExportsDir: DocumentFile? = null
    private var cachedDateKey: String? = null
    private var cachedLogFile: DocumentFile? = null

    init {
        startWriterLoop()
    }

    /**
     * Log a match result with all associated data.
     */
    fun logMatchResult(
        rawInput: String,
        result: MatchResult,
        filteredPartials: List<String>,
        asrHypotheses: List<Pair<String, Float>>? = null
    ) {
        try {
            val entry = buildLogEntry(rawInput, result, filteredPartials, asrHypotheses)
            val logLine = json.encodeToString(entry)

            // Enqueue to in-memory buffer (fast)
            MatchLogWriter.enqueueFireAndForget(appContext, logLine)

            // Serialized & batched background SAF write
            val sent = commandChannel.trySend(LogCommand.Append(logLine))
            if (!sent.isSuccess) {
                Log.w(TAG, "SAF log command channel full or closed — dropping SAF append")
            }
        } catch (ex: Exception) {
            Log.e(TAG, "logMatchResult failed: ${ex.message}", ex)
        }
    }

    /**
     * Flushes all queued match log entries to SAF without cancelling on Activity pause.
     */
    suspend fun flushPendingWrites() = withContext(Dispatchers.IO + NonCancellable) {
        val ack = CompletableDeferred<Unit>()
        val sent = commandChannel.trySend(LogCommand.Flush(ack))
        if (!sent.isSuccess) return@withContext
        withTimeoutOrNull(FLUSH_TIMEOUT_MS.milliseconds) {
            ack.await()
        }
    }

    /**
     * Closes the command channel so the writer flushes any remaining lines and exits cleanly.
     */
    fun close() {
        commandChannel.close()
    }

    private fun startWriterLoop() {
        bgScope.launch {
            val pendingLines = ArrayList<String>(BATCH_SIZE)
            var batchStartMs = 0L

            try {
                while (true) {
                    val cmd = if (pendingLines.isEmpty()) {
                        commandChannel.receive()
                    } else {
                        val elapsedMs = System.currentTimeMillis() - batchStartMs
                        val remainingMs = (FLUSH_INTERVAL_MS - elapsedMs).coerceAtLeast(1L)
                        withTimeoutOrNull(remainingMs.milliseconds) {
                            commandChannel.receive()
                        }
                    }

                    when (cmd) {
                        is LogCommand.Append -> {
                            if (pendingLines.isEmpty()) {
                                batchStartMs = System.currentTimeMillis()
                            }
                            pendingLines.add(cmd.line)
                            if (pendingLines.size >= BATCH_SIZE) {
                                flushBatchToSaf(pendingLines)
                                pendingLines.clear()
                            }
                        }
                        is LogCommand.Flush -> {
                            try {
                                if (pendingLines.isNotEmpty()) {
                                    flushBatchToSaf(pendingLines)
                                    pendingLines.clear()
                                }
                            } finally {
                                cmd.ack.complete(Unit)
                            }
                        }
                        null -> {
                            if (pendingLines.isNotEmpty()) {
                                flushBatchToSaf(pendingLines)
                                pendingLines.clear()
                            }
                        }
                    }
                }
            } catch (_: ClosedReceiveChannelException) {
                if (pendingLines.isNotEmpty()) {
                    flushBatchToSaf(pendingLines)
                    pendingLines.clear()
                }
            } catch (ex: Exception) {
                Log.w(TAG, "SAF writer loop terminated unexpectedly: ${ex.message}", ex)
                if (pendingLines.isNotEmpty()) {
                    flushBatchToSaf(pendingLines)
                    pendingLines.clear()
                }
            }
        }
    }

    private fun buildLogEntry(
        rawInput: String,
        result: MatchResult,
        filteredPartials: List<String>,
        asrHypotheses: List<Pair<String, Float>>?
    ): MatchLogEntry {
        val candidateLog = buildCandidateLog(result)
        val multiMatchesLog = buildMultiMatchLog(result)
        val asrHyps = asrHypotheses?.map { (text, conf) -> AsrHypothesis(text, conf) }

        return MatchLogEntry(
            timestampIso = Instant.now().toString(),
            rawInput = rawInput,
            resultType = result::class.simpleName ?: "Unknown",
            hypothesis = result.hypothesis,
            candidate = candidateLog,
            multiMatches = multiMatchesLog,
            partials = filteredPartials,
            asr_hypotheses = asrHyps
        )
    }

    private fun buildCandidateLog(result: MatchResult): CandidateLog? {
        return when (result) {
            is MatchResult.AutoAccept -> CandidateLog(
                speciesId = result.candidate.speciesId,
                displayName = result.candidate.displayName,
                score = result.candidate.score,
                source = result.source,
                amount = result.amount
            )
            is MatchResult.AutoAcceptAddPopup -> CandidateLog(
                speciesId = result.candidate.speciesId,
                displayName = result.candidate.displayName,
                score = result.candidate.score,
                source = result.source,
                amount = result.amount
            )
            is MatchResult.SuggestionList -> CandidateLog(
                candidatesCount = result.candidates.size,
                topScore = result.candidates.firstOrNull()?.score,
                source = result.source
            )
            else -> null
        }
    }

    private fun buildMultiMatchLog(result: MatchResult): List<MultiMatchLog>? {
        return if (result is MatchResult.MultiMatch) {
            result.matches.map { match ->
                MultiMatchLog(
                    speciesId = match.candidate.speciesId,
                    displayName = match.candidate.displayName,
                    amount = match.amount,
                    score = match.candidate.score,
                    source = match.source
                )
            }
        } else null
    }

    private fun flushBatchToSaf(lines: List<String>) {
        if (lines.isEmpty()) return
        val batchText = lines.joinToString(separator = "\n", postfix = "\n")
        val bytes = batchText.toByteArray(Charsets.UTF_8)
        val dateKey = Instant.now().toString().substring(0, 10).replace("-", "")
        val filename = "match_log_$dateKey.ndjson"

        repeat(2) { attempt ->
            try {
                val exports = resolveExportsDir() ?: return
                val file = resolveDailyLogFile(exports, dateKey, filename)
                if (file == null) {
                    createNewLogFile(exports, dateKey, filename, bytes)
                    return
                }
                appendToLogFile(file, exports, dateKey, filename, batchText, bytes)
                return
            } catch (ex: Exception) {
                invalidateSafCaches()
                if (attempt == 1) {
                    Log.w(TAG, "Batched SAF write failed after retry: ${ex.message}", ex)
                }
            }
        }
    }

    private fun resolveExportsDir(): DocumentFile? {
        cachedExportsDir
            ?.takeIf { it.isDirectory && runCatching { it.exists() }.getOrDefault(false) }
            ?.let { return it }

        val vt5 = saf.getVt5DirIfExists() ?: return null
        val exports = vt5.findFile("exports")?.takeIf { it.isDirectory }
            ?: vt5.createDirectory("exports")
            ?: return null
        cachedExportsDir = exports
        return exports
    }

    private fun resolveDailyLogFile(
        exports: DocumentFile,
        dateKey: String,
        filename: String
    ): DocumentFile? {
        if (cachedDateKey == dateKey) {
            cachedLogFile
                ?.takeIf { it.isFile && runCatching { it.exists() }.getOrDefault(false) }
                ?.let { return it }
        } else {
            cachedLogFile = null
            cachedDateKey = dateKey
        }

        val existing = exports.findFile(filename)?.takeIf { it.exists() && it.isFile }
        cachedLogFile = existing
        cachedDateKey = dateKey
        return existing
    }

    private fun invalidateSafCaches() {
        cachedLogFile = null
        cachedExportsDir = null
    }

    private fun createNewLogFile(
        exports: DocumentFile,
        dateKey: String,
        filename: String,
        bytes: ByteArray
    ) {
        val newFile = exports.createFile("application/x-ndjson", filename) ?: return
        appContext.contentResolver.openOutputStream(newFile.uri, "w")?.use { os ->
            os.write(bytes)
            os.flush()
        } ?: error("openOutputStream returned null for ${newFile.uri}")
        cachedLogFile = newFile
        cachedDateKey = dateKey
    }

    private fun appendToLogFile(
        file: DocumentFile,
        exports: DocumentFile,
        dateKey: String,
        filename: String,
        batchText: String,
        bytes: ByteArray
    ) {
        var appended = false
        try {
            appContext.contentResolver.openOutputStream(file.uri, "wa")?.use { os ->
                os.write(bytes)
                os.flush()
                appended = true
            }
        } catch (ex: Exception) {
            Log.w(TAG, "SAF append mode failed: ${ex.message}")
        }

        if (!appended) {
            fallbackRewriteLogFile(exports, dateKey, filename, batchText)
        }
    }

    private fun fallbackRewriteLogFile(
        exports: DocumentFile,
        dateKey: String,
        filename: String,
        batchText: String
    ) {
        val tailLines = MatchLogWriter.getTailSnapshot()
        val prefix = if (tailLines.isNotEmpty()) tailLines.joinToString("\n") + "\n" else ""
        val newContent = prefix + batchText

        exports.findFile(filename)?.delete()
        val recreated = exports.createFile("application/x-ndjson", filename) ?: return
        appContext.contentResolver.openOutputStream(recreated.uri, "w")?.use { os ->
            os.write(newContent.toByteArray(Charsets.UTF_8))
            os.flush()
        }
        cachedLogFile = recreated
        cachedDateKey = dateKey
    }

    // Serializable data classes
    @Serializable
    data class MatchLogEntry(
        val timestampIso: String,
        val rawInput: String,
        val resultType: String,
        val hypothesis: String,
        val candidate: CandidateLog? = null,
        val multiMatches: List<MultiMatchLog>? = null,
        val partials: List<String> = emptyList(),
        val asr_hypotheses: List<AsrHypothesis>? = null
    )

    @Serializable
    data class CandidateLog(
        val speciesId: String? = null,
        val displayName: String? = null,
        val score: Double? = null,
        val source: String? = null,
        val amount: Int? = null,
        val candidatesCount: Int? = null,
        val topScore: Double? = null
    )

    @Serializable
    data class MultiMatchLog(
        val speciesId: String,
        val displayName: String,
        val amount: Int,
        val score: Double,
        val source: String
    )

    @Serializable
    data class AsrHypothesis(
        val text: String,
        val confidence: Float
    )
}
