package com.yvesds.vt5.core.database.ui

import com.yvesds.vt5.core.database.dao.YearSessionEffortRow
import com.yvesds.vt5.core.database.dao.YearSpeciesStatsRow
import java.time.Year
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

enum class SpeciesSeason(val minMonth: Int, val maxMonth: Int) {
    YEAR(1, 12),
    SPRING(1, 6),
    AUTUMN(7, 12),
}

data class SpeciesYearPoint(
    val year: Int,
    val birdCount: Long,
    val sessionCount: Long,
    val presentSessions: Long,
    val trefkansPct: Float,
    val effortHours: Double,
    val birdsPerHour: Float,
    val movingAvg5Yr: Float,
    val includedInEffortTrend: Boolean,
)

data class SpeciesEvolutionSummary(
    val points: List<SpeciesYearPoint>,
    val minYear: Int,
    val maxYear: Int,
    val spanYears: Int,
    val totalBirds: Long,
    val totalSessions: Long,
    val totalPresentSessions: Long,
    val overallTrefkansPct: Double,
    val totalEffortHours: Double,
    val avgBirdsPerHour: Double,
    val peakYear: Int?,
    val peakBirdsPerHour: Double,
    val annualTrendPct: Double?,
)

/**
 * Pure wetenschappelijke rekenklasse voor meerjarige soort-evolutie.
 * Werkt strikt met effectieve vogels per uur (/u) — nooit /100u.
 */
object DatabaseSpeciesEvolutionCalculator {

    const val MIN_EFFORT_FILTER_HOURS = 5.0

    fun build(
        sessionRows: List<YearSessionEffortRow>,
        speciesRows: List<YearSpeciesStatsRow>,
        filterMinEffort: Boolean,
        currentYear: Int = Year.now().value,
    ): SpeciesEvolutionSummary? {
        if (sessionRows.isEmpty() && speciesRows.isEmpty()) return null

        val sessionByYear = sessionRows.associateBy { it.year }
        val speciesByYear = speciesRows.associateBy { it.year }

        val minYear = sessionByYear.keys.minOrNull()
            ?: speciesByYear.keys.minOrNull()
            ?: return null
        val maxYearInData = (sessionByYear.keys + speciesByYear.keys).maxOrNull() ?: minYear
        val maxYear = maxOf(maxYearInData, currentYear)

        val basePoints = ArrayList<SpeciesYearPoint>((maxYear - minYear) + 1)
        var totalBirds = 0L
        var totalSessions = 0L
        var totalPresentSessions = 0L
        var totalIncludedEffortHours = 0.0
        var totalIncludedBirdsWithEffort = 0L
        var peakYear: Int? = null
        var peakRate = 0.0

        for (year in minYear..maxYear) {
            val sRow = sessionByYear[year]
            val spRow = speciesByYear[year]

            val sessionCount = sRow?.sessionCount ?: 0L
            val effortHours = (sRow?.totalValidEffortSeconds ?: 0L) / 3600.0
            val birdCount = spRow?.totalBirds ?: 0L
            val birdsWithEffort = spRow?.totalBirdsWithValidEffort ?: 0L
            val presentSessions = spRow?.presentSessionCount ?: 0L

            val trefkansPct = if (sessionCount > 0L) {
                ((presentSessions.toDouble() / sessionCount) * 100.0).coerceIn(0.0, 100.0).toFloat()
            } else {
                0f
            }

            val includedInTrend = effortHours > 0.0 && (!filterMinEffort || effortHours >= MIN_EFFORT_FILTER_HOURS)
            val birdsPerHour = if (includedInTrend) (birdsWithEffort / effortHours).toFloat() else 0f

            totalBirds += birdCount
            totalSessions += sessionCount
            totalPresentSessions += presentSessions

            if (includedInTrend) {
                totalIncludedEffortHours += effortHours
                totalIncludedBirdsWithEffort += birdsWithEffort
                if (birdsPerHour.toDouble() > peakRate) {
                    peakRate = birdsPerHour.toDouble()
                    peakYear = year
                }
            }

            basePoints.add(
                SpeciesYearPoint(
                    year = year,
                    birdCount = birdCount,
                    sessionCount = sessionCount,
                    presentSessions = presentSessions,
                    trefkansPct = trefkansPct,
                    effortHours = effortHours,
                    birdsPerHour = birdsPerHour,
                    movingAvg5Yr = 0f,
                    includedInEffortTrend = includedInTrend,
                ),
            )
        }

        // Gecentreerd 5-jaars voortschrijdend gemiddelde over geldige inspanningsjaren
        val finalPoints = basePoints.mapIndexed { index, point ->
            val windowStart = (index - 2).coerceAtLeast(0)
            val windowEnd = (index + 2).coerceAtMost(basePoints.lastIndex)
            var sum = 0.0
            var count = 0
            for (i in windowStart..windowEnd) {
                val candidate = basePoints[i]
                if (candidate.includedInEffortTrend) {
                    sum += candidate.birdsPerHour.toDouble()
                    count++
                }
            }
            val movingAvg = if (count > 0) (sum / count).toFloat() else 0f
            point.copy(movingAvg5Yr = movingAvg)
        }

        val overallTrefkansPct = if (totalSessions > 0L) {
            ((totalPresentSessions.toDouble() / totalSessions) * 100.0).coerceIn(0.0, 100.0)
        } else {
            0.0
        }
        val avgBirdsPerHour = if (totalIncludedEffortHours > 0.0) {
            totalIncludedBirdsWithEffort / totalIncludedEffortHours
        } else {
            0.0
        }
        val annualTrendPct = computeLogLinearTrendPct(finalPoints, avgBirdsPerHour, peakRate)

        return SpeciesEvolutionSummary(
            points = finalPoints,
            minYear = minYear,
            maxYear = maxYear,
            spanYears = (maxYear - minYear) + 1,
            totalBirds = totalBirds,
            totalSessions = totalSessions,
            totalPresentSessions = totalPresentSessions,
            overallTrefkansPct = overallTrefkansPct,
            totalEffortHours = totalIncludedEffortHours,
            avgBirdsPerHour = avgBirdsPerHour,
            peakYear = peakYear,
            peakBirdsPerHour = peakRate,
            annualTrendPct = annualTrendPct,
        )
    }

    private fun computeLogLinearTrendPct(
        points: List<SpeciesYearPoint>,
        avgBirdsPerHour: Double,
        peakRate: Double,
    ): Double? {
        if (peakRate <= 0.0) return null
        val valid = points.filter { it.includedInEffortTrend }
        if (valid.size < 3) return null

        val epsilon = maxOf(0.001, avgBirdsPerHour * 0.05)
        val meanYear = valid.map { it.year.toDouble() }.average()
        val ys = valid.map { ln(it.birdsPerHour.toDouble() + epsilon) }
        val meanY = ys.average()

        var num = 0.0
        var den = 0.0
        for (i in valid.indices) {
            val dx = valid[i].year.toDouble() - meanYear
            num += dx * (ys[i] - meanY)
            den += dx * dx
        }
        if (den <= 0.0) return null

        val slope = num / den
        val pct = (exp(slope) - 1.0) * 100.0
        return pct.takeIf { it.isFinite() }
    }

    fun formatSpeciesRatePerHour(value: Double): String {
        val locale = Locale.getDefault()
        return when {
            value >= 1_000.0 -> String.format(locale, "%.1fk", value / 1_000.0)
            value >= 100.0 -> String.format(locale, "%.0f", value)
            value >= 10.0 -> String.format(locale, "%.1f", value)
            value >= 0.01 -> String.format(locale, "%.2f", value)
            value > 0.0 -> String.format(locale, "%.3f", value)
            else -> "0"
        }
    }
}
