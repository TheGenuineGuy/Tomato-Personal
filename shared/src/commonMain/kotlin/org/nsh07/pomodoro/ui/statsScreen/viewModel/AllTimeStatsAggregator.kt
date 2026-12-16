/*
 * Copyright (c) 2026 Nishant Mishra
 *
 * This file is part of Tomato - a minimalist pomodoro timer for Android.
 *
 * Tomato is free software: you can redistribute it and/or modify it under the terms of the GNU
 * General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * Tomato is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even
 * the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Tomato.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package org.nsh07.pomodoro.ui.statsScreen.viewModel

import org.nsh07.pomodoro.data.Stat
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

enum class AllTimeGranularity {
    MONTHLY,
    YEARLY,
    BY_YEAR
}

data class AggregatedStatBucket(
    val label: String,
    val focusMs: Long
)

object AllTimeStatsAggregator {
    private fun monthFormatterFor(locale: Locale): DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM ''yy", locale)

    /**
     * Aggregates daily [stats] (sorted ascending by date) into chronological monthly buckets,
     * filling any gap months with 0 so the time axis stays continuous across years.
     */
    fun aggregateMonthly(
        stats: List<Stat>,
        locale: Locale = Locale.getDefault()
    ): List<AggregatedStatBucket> {
        if (stats.isEmpty()) return emptyList()
        val monthFormatter = monthFormatterFor(locale)
        val totalsByMonth = stats.groupBy { YearMonth.from(it.date) }
            .mapValues { (_, list) -> list.sumOf { it.totalFocusTime() } }

        val firstMonth = totalsByMonth.keys.min()
        val lastMonth = totalsByMonth.keys.max()
        return buildList {
            var cursor = firstMonth
            while (!cursor.isAfter(lastMonth)) {
                add(
                    AggregatedStatBucket(
                        label = cursor.format(monthFormatter),
                        focusMs = totalsByMonth[cursor] ?: 0L
                    )
                )
                cursor = cursor.plusMonths(1)
            }
        }
    }

    /**
     * Aggregates daily [stats] into continuous calendar-year buckets.
     */
    fun aggregateYearly(stats: List<Stat>): List<AggregatedStatBucket> {
        if (stats.isEmpty()) return emptyList()
        val totalsByYear = stats.groupBy { it.date.year }
            .mapValues { (_, list) -> list.sumOf { it.totalFocusTime() } }

        val firstYear = totalsByYear.keys.min()
        val lastYear = totalsByYear.keys.max()
        return (firstYear..lastYear).map { year ->
            AggregatedStatBucket(
                label = year.toString(),
                focusMs = totalsByYear[year] ?: 0L
            )
        }
    }

    fun availableYearsDescending(stats: List<Stat>): List<Int> =
        stats.map { it.date.year }.distinct().sortedDescending()

    /**
     * Returns continuous daily stats for [year] (from the first active day in [year] or Jan 1 if
     * earlier years exist, through Dec 31 or [today] for the current year).
     */
    fun continuousYearStats(
        stats: List<Stat>,
        year: Int,
        today: LocalDate = LocalDate.now()
    ): List<Stat> {
        val yearStats = stats.filter { it.date.year == year }
        if (yearStats.isEmpty()) return emptyList()

        val byDate = yearStats.associateBy { it.date }
        val start = if (stats.any { it.date.year < year }) {
            LocalDate.of(year, 1, 1)
        } else {
            yearStats.minOf { it.date }
        }
        val yearEnd = LocalDate.of(year, 12, 31)
        val maxYearDate = yearStats.maxOf { it.date }
        val end = minOf(yearEnd, maxOf(today, maxYearDate))

        return buildList {
            var cursor = start
            while (!cursor.isAfter(end)) {
                add(byDate[cursor] ?: Stat(cursor, Stat.MERGED_TOPIC_ID, 0, 0, 0, 0, 0))
                cursor = cursor.plusDays(1)
            }
        }
    }

    /**
     * Formats [dailyStats] (ordered ascending by date) into heatmap cells with Monday-aligned
     * leading nulls and 7-cell gaps between calendar months.
     */
    fun buildHeatmapData(dailyStats: List<Stat>): List<Stat?> {
        if (dailyStats.isEmpty()) return emptyList()
        return buildList {
            repeat(dailyStats.first().date.dayOfWeek.value - DayOfWeek.MONDAY.value) {
                add(null)
            }
            dailyStats.indices.forEach { i ->
                if (i > 0 && dailyStats[i].date.month != dailyStats[i - 1].date.month) {
                    repeat(7) { add(null) }
                }
                add(dailyStats[i])
            }
        }
    }

    /**
     * Computes daily average `(listOf(q1, q2, q3, q4), breakTime)` over the full calendar span
     * covered by [stats].
     */
    fun computeDailyBreakdown(
        stats: List<Stat>,
        endDate: LocalDate = LocalDate.now()
    ): Pair<List<Long>, Long> {
        if (stats.isEmpty()) return listOf(0L, 0L, 0L, 0L) to 0L
        val firstDate = stats.minOf { it.date }
        val effectiveEnd = maxOf(endDate, stats.maxOf { it.date })
        val spanDays = (ChronoUnit.DAYS.between(firstDate, effectiveEnd) + 1L).coerceAtLeast(1L)

        var q1 = 0L
        var q2 = 0L
        var q3 = 0L
        var q4 = 0L
        var brk = 0L
        for (s in stats) {
            q1 += s.focusTimeQ1
            q2 += s.focusTimeQ2
            q3 += s.focusTimeQ3
            q4 += s.focusTimeQ4
            brk += s.breakTime
        }
        return listOf(
            q1 / spanDays,
            q2 / spanDays,
            q3 / spanDays,
            q4 / spanDays
        ) to (brk / spanDays)
    }
}
