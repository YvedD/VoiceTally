package com.yvesds.vt5.core.database.ui

import com.yvesds.vt5.core.database.dao.YearBirdCountRow
import com.yvesds.vt5.core.database.dao.YearSessionEffortRow
import java.time.Year
import java.util.Locale

data class MultiYearPoint(
    val year: Int,
    val birdCount: Long,
    val sessionCount: Long,
    val effortHours: Double,
    val birdsPerHour: Float,
)

data class MultiYearSummary(
    val points: List<MultiYearPoint>,
    val minYear: Int,
    val maxYear: Int,
    val spanYears: Int,
    val activeYearsCount: Int,
    val totalBirds: Long,
    val totalSessions: Long,
    val totalEffortHours: Double,
    val avgBirdsPerActiveYear: Double,
    val avgBirdsPerHour: Double,
    val peakBirdsPerHour: Double,
)

/**
 * Pure aggregatie-helper voor het meerjarenoverzicht op jaarbasis.
 * Vult ontbrekende tussenjaren met 0 aan zodat de X-as wetenschappelijk lineair blijft.
 */
object DatabaseMultiYearStatsCalculator {

    fun build(
        sessionRows: List<YearSessionEffortRow>,
        birdRows: List<YearBirdCountRow>,
        currentYear: Int = Year.now().value,
    ): MultiYearSummary? {
        if (sessionRows.isEmpty() && birdRows.isEmpty()) return null

        val sessionByYear = sessionRows.associateBy { it.year }
        val birdsByYear = birdRows.associateBy { it.year }

        val minYear = (sessionByYear.keys + birdsByYear.keys).minOrNull() ?: return null
        val maxYearInData = (sessionByYear.keys + birdsByYear.keys).maxOrNull() ?: return null
        val maxYear = maxOf(maxYearInData, currentYear)

        val points = ArrayList<MultiYearPoint>((maxYear - minYear) + 1)
        var totalValidEffortSeconds = 0L
        var totalBirdsWithValidEffort = 0L
        var totalBirds = 0L
        var totalSessions = 0L
        var activeYears = 0

        for (year in minYear..maxYear) {
            val sRow = sessionByYear[year]
            val bRow = birdsByYear[year]

            val sessionCount = sRow?.sessionCount ?: 0L
            val birdCount = bRow?.totalBirds ?: 0L
            val validEffortSec = sRow?.totalValidEffortSeconds ?: 0L
            val birdsWithEffort = bRow?.totalBirdsWithValidEffort ?: 0L

            val effortHours = validEffortSec / 3600.0
            val birdsPerHour = if (effortHours > 0.0) (birdsWithEffort / effortHours).toFloat() else 0f

            if (sessionCount > 0L || birdCount > 0L) {
                activeYears++
            }
            totalSessions += sessionCount
            totalBirds += birdCount
            totalValidEffortSeconds += validEffortSec
            totalBirdsWithValidEffort += birdsWithEffort

            points.add(
                MultiYearPoint(
                    year = year,
                    birdCount = birdCount,
                    sessionCount = sessionCount,
                    effortHours = effortHours,
                    birdsPerHour = birdsPerHour,
                ),
            )
        }

        val spanYears = (maxYear - minYear) + 1
        val safeActiveYears = activeYears.coerceAtLeast(1)
        val totalEffortHours = totalValidEffortSeconds / 3600.0
        val avgBirdsPerActiveYear = totalBirds.toDouble() / safeActiveYears
        val avgBirdsPerHour = if (totalEffortHours > 0.0) totalBirdsWithValidEffort / totalEffortHours else 0.0
        val peakBirdsPerHour = points.maxOfOrNull { it.birdsPerHour.toDouble() } ?: 0.0

        return MultiYearSummary(
            points = points,
            minYear = minYear,
            maxYear = maxYear,
            spanYears = spanYears,
            activeYearsCount = safeActiveYears,
            totalBirds = totalBirds,
            totalSessions = totalSessions,
            totalEffortHours = totalEffortHours,
            avgBirdsPerActiveYear = avgBirdsPerActiveYear,
            avgBirdsPerHour = avgBirdsPerHour,
            peakBirdsPerHour = peakBirdsPerHour,
        )
    }

    fun formatCompactCount(value: Double): String {
        val locale = Locale.getDefault()
        return when {
            value >= 1_000_000.0 -> String.format(locale, "%.1fM", value / 1_000_000.0)
            value >= 100_000.0 -> String.format(locale, "%.0fk", value / 1_000.0)
            value >= 1_000.0 -> String.format(locale, "%.1fk", value / 1_000.0)
            else -> String.format(locale, "%.0f", value)
        }
    }

    fun formatRatePerHour(value: Double): String {
        val locale = Locale.getDefault()
        return when {
            value >= 1_000.0 -> String.format(locale, "%.1fk", value / 1_000.0)
            value >= 100.0 -> String.format(locale, "%.0f", value)
            value > 0.0 -> String.format(locale, "%.1f", value)
            else -> "0"
        }
    }
}
