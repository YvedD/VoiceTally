package com.yvesds.vt5.features.telling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ceil

/**
 * Beheert gegroepeerde single/double taps op soorttegels.
 *
 * Belangrijke keuzes:
 * - Elke soort heeft zijn eigen pending state + flush job, dus meerdere soorten kunnen tegelijk pending zijn.
 * - Pending taps bestaan alleen in UI-state; pas bij flush wordt een echte waarneming aangemaakt.
 * - De commit callback krijgt het exacte finalisatiemoment zodat records/upload exact dat tijdstip kunnen gebruiken.
 */
class TileTapAggregationManager(
    private val scope: CoroutineScope,
    private val groupWindowMs: Long = DEFAULT_GROUP_WINDOW_MS,
    private val onPendingCountChanged: (speciesId: String, pendingMainCount: Int) -> Unit,
    private val onPendingRowUpsert: (TellingScherm.SpeechLogRow) -> Unit,
    private val onAggregateFinalized: suspend (PendingAggregate, Long) -> Unit
) {
    companion object {
        const val DEFAULT_GROUP_WINDOW_MS = 5_000L
    }

    data class PendingAggregate(
        val pendingKey: String,
        val speciesId: String,
        val displayName: String,
        var totalMainCount: Int,
        var createdAtMs: Long,
        var lastInputAtMs: Long,
        var flushJob: Job? = null,
        var countdownJob: Job? = null,
        var generation: Long = 0L
    ) {
        fun toPendingRow(remainingSeconds: Int): TellingScherm.SpeechLogRow {
            return TellingScherm.SpeechLogRow(
                ts = createdAtMs / 1000L,
                tekst = "$displayName -> +$totalMainCount (${remainingSeconds}s)",
                bron = "final",
                isPending = true,
                recordLocalId = null,
                rowKey = pendingKey
            )
        }
    }

    private data class TapUpdate(
        val aggregate: PendingAggregate,
        val generation: Long,
        val pendingCount: Int,
        val pendingRow: TellingScherm.SpeechLogRow
    )

    private val stateLock = Any()
    private val pendingBySpecies = linkedMapOf<String, PendingAggregate>()
    private var nextPendingSequence = 1L

    fun registerTap(
        speciesId: String,
        displayName: String,
        delta: Int,
        notifyPendingCountChanged: Boolean = true
    ) {
        if (delta <= 0) return

        val now = System.currentTimeMillis()
        val update = synchronized(stateLock) {
            val existing = pendingBySpecies[speciesId]
            val target = if (existing != null) {
                // Zolang een aggregatie nog in pendingBySpecies staat, verlengen we hem altijd
                // zodat een tik exact op/net voorbij groupWindowMs nooit een niet-geflushte batch overschrijft.
                existing.totalMainCount += delta
                existing.lastInputAtMs = now
                existing.generation += 1L
                existing
            } else {
                PendingAggregate(
                    pendingKey = buildPendingKeyLocked(speciesId),
                    speciesId = speciesId,
                    displayName = displayName,
                    totalMainCount = delta,
                    createdAtMs = now,
                    lastInputAtMs = now,
                    generation = 1L
                ).also { pendingBySpecies[speciesId] = it }
            }
            TapUpdate(
                aggregate = target,
                generation = target.generation,
                pendingCount = target.totalMainCount,
                pendingRow = target.toPendingRow(calculateRemainingSeconds(target, now))
            )
        }

        if (notifyPendingCountChanged) {
            onPendingCountChanged(speciesId, update.pendingCount)
        }
        onPendingRowUpsert(update.pendingRow)
        scheduleCountdown(update.aggregate, update.generation)
        scheduleFlush(update.aggregate, update.generation)
    }

    suspend fun flushSpeciesAndAwait(speciesId: String) {
        finalizeSpecies(speciesId)
    }

    suspend fun flushAllAndAwait() {
        val keys = synchronized(stateLock) { pendingBySpecies.keys.toList() }
        keys.forEach { speciesId ->
            finalizeSpecies(speciesId)
        }
    }

    fun getPendingMainCount(speciesId: String): Int {
        return synchronized(stateLock) { pendingBySpecies[speciesId]?.totalMainCount ?: 0 }
    }

    fun getAllPendingMainCounts(): Map<String, Int> {
        return synchronized(stateLock) {
            if (pendingBySpecies.isEmpty()) {
                emptyMap()
            } else {
                pendingBySpecies.mapValues { it.value.totalMainCount }
            }
        }
    }


    private fun scheduleFlush(aggregate: PendingAggregate, expectedGeneration: Long) {
        val previousJob = synchronized(stateLock) {
            val current = pendingBySpecies[aggregate.speciesId]
            if (current !== aggregate || aggregate.generation != expectedGeneration) return
            val old = aggregate.flushJob
            aggregate.flushJob = null
            old
        }
        previousJob?.cancel()

        val newJob = scope.launch {
            delay(groupWindowMs)
            finalizeSpecies(aggregate.speciesId, aggregate.pendingKey, expectedGeneration)
        }

        val shouldCancel = synchronized(stateLock) {
            val current = pendingBySpecies[aggregate.speciesId]
            if (current === aggregate && aggregate.generation == expectedGeneration) {
                aggregate.flushJob = newJob
                false
            } else {
                true
            }
        }
        if (shouldCancel) {
            newJob.cancel()
        }
    }

    private fun scheduleCountdown(aggregate: PendingAggregate, expectedGeneration: Long) {
        val previousJob = synchronized(stateLock) {
            val current = pendingBySpecies[aggregate.speciesId]
            if (current !== aggregate || aggregate.generation != expectedGeneration) return
            val old = aggregate.countdownJob
            aggregate.countdownJob = null
            old
        }
        previousJob?.cancel()

        val newJob = scope.launch {
            while (true) {
                val (row, remainingMs) = synchronized(stateLock) {
                    val current = pendingBySpecies[aggregate.speciesId]
                    if (current == null || current.pendingKey != aggregate.pendingKey || current.generation != expectedGeneration) {
                        return@launch
                    }

                    val now = System.currentTimeMillis()
                    val remaining = current.lastInputAtMs + groupWindowMs - now
                    val remainingSeconds = calculateRemainingSeconds(current, now)
                    current.toPendingRow(remainingSeconds) to remaining
                }

                onPendingRowUpsert(row)
                if (remainingMs <= 0L) return@launch

                val delayMs = (remainingMs % 1000L).let { remainder ->
                    if (remainder == 0L) 1000L else remainder
                }
                delay(delayMs)
            }
        }

        val shouldCancel = synchronized(stateLock) {
            val current = pendingBySpecies[aggregate.speciesId]
            if (current === aggregate && aggregate.generation == expectedGeneration) {
                aggregate.countdownJob = newJob
                false
            } else {
                true
            }
        }
        if (shouldCancel) {
            newJob.cancel()
        }
    }

    private suspend fun finalizeSpecies(
        speciesId: String,
        expectedPendingKey: String? = null,
        expectedGeneration: Long? = null
    ) {
        val flushJob: Job?
        val countdownJob: Job?
        val aggregate = synchronized(stateLock) {
            val existing = pendingBySpecies[speciesId] ?: return
            if (expectedPendingKey != null && existing.pendingKey != expectedPendingKey) {
                return
            }
            if (expectedGeneration != null && existing.generation != expectedGeneration) {
                return
            }
            pendingBySpecies.remove(speciesId)
            flushJob = existing.flushJob
            countdownJob = existing.countdownJob
            existing.flushJob = null
            existing.countdownJob = null
            existing
        }

        val currentJob = currentCoroutineContext()[Job]
        if (flushJob != null && flushJob !== currentJob) {
            flushJob.cancel()
        }
        if (countdownJob != null && countdownJob !== currentJob) {
            countdownJob.cancel()
        }
        onPendingCountChanged(speciesId, 0)

        val finalizedAtEpochSeconds = System.currentTimeMillis() / 1000L
        onAggregateFinalized(aggregate, finalizedAtEpochSeconds)
    }

    private fun calculateRemainingSeconds(
        aggregate: PendingAggregate,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val remainingMs = aggregate.lastInputAtMs + groupWindowMs - nowMs
        return ceil(remainingMs.coerceAtLeast(1L) / 1000.0).toInt().coerceAtLeast(1)
    }

    private fun buildPendingKeyLocked(speciesId: String): String {
        return "tiletap_${speciesId}_${nextPendingSequence++}"
    }
}

