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
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AllTimeStatsAggregatorTest {

    private fun stat(date: String, q1: Long, q2: Long = 0, brk: Long = 0) = Stat(
        date = LocalDate.parse(date),
        topicId = Stat.MERGED_TOPIC_ID,
        focusTimeQ1 = q1,
        focusTimeQ2 = q2,
        focusTimeQ3 = 0,
        focusTimeQ4 = 0,
        breakTime = brk
    )

    @Test
    fun `aggregateMonthly fills gap months across multi-year spans`() {
        val stats = listOf(
            stat("2026-11-10", 1_000L),
            stat("2026-11-15", 2_000L),
            stat("2027-02-01", 5_000L)
        )

        val monthly = AllTimeStatsAggregator.aggregateMonthly(stats)

        // Nov 26, Dec 26, Jan 27, Feb 27 = 4 continuous months
        assertEquals(4, monthly.size)
        assertEquals(3_000L, monthly[0].focusMs)
        assertEquals(0L, monthly[1].focusMs)
        assertEquals(0L, monthly[2].focusMs)
        assertEquals(5_000L, monthly[3].focusMs)
    }

    @Test
    fun `aggregateYearly covers five plus years continuously`() {
        val stats = listOf(
            stat("2026-09-04", 10_000L),
            stat("2031-05-01", 25_000L)
        )

        val yearly = AllTimeStatsAggregator.aggregateYearly(stats)

        assertEquals(listOf("2026", "2027", "2028", "2029", "2030", "2031"), yearly.map { it.label })
        assertEquals(10_000L, yearly.first().focusMs)
        assertEquals(0L, yearly[1].focusMs)
        assertEquals(25_000L, yearly.last().focusMs)
    }

    @Test
    fun `continuousYearStats pads empty days in selected past year`() {
        val stats = listOf(
            stat("2025-12-30", 1_000L),
            stat("2026-03-01", 4_000L)
        )

        val year2026 = AllTimeStatsAggregator.continuousYearStats(
            stats = stats,
            year = 2026,
            today = LocalDate.parse("2026-03-05")
        )

        // Jan 1 .. Mar 5 in non-leap year 2026 = 31 + 28 + 5 = 64 days
        assertEquals(64, year2026.size)
        assertEquals(LocalDate.parse("2026-01-01"), year2026.first().date)
        assertEquals(LocalDate.parse("2026-03-05"), year2026.last().date)
        assertEquals(4_000L, year2026.first { it.date == LocalDate.parse("2026-03-01") }.totalFocusTime())
    }

    @Test
    fun `computeDailyBreakdown averages over full calendar span`() {
        val stats = listOf(
            stat("2026-03-01", q1 = 100L, q2 = 200L, brk = 50L),
            stat("2026-03-10", q1 = 100L, q2 = 200L, brk = 50L)
        )

        val (quarters, brkAvg) = AllTimeStatsAggregator.computeDailyBreakdown(
            stats = stats,
            endDate = LocalDate.parse("2026-03-10")
        )

        // 10-day inclusive span: 200/10 = 20, 400/10 = 40, brk 100/10 = 10
        assertEquals(listOf(20L, 40L, 0L, 0L), quarters)
        assertEquals(10L, brkAvg)
        assertTrue(AllTimeStatsAggregator.buildHeatmapData(stats).isNotEmpty())
    }
}
