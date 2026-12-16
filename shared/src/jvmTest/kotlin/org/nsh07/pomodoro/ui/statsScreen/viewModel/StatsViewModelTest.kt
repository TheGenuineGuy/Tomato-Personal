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

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.nsh07.pomodoro.data.Stat
import org.nsh07.pomodoro.data.Topic
import org.nsh07.pomodoro.di.AppInfo
import org.nsh07.pomodoro.service.FakeStatRepository
import org.nsh07.pomodoro.service.FakeTopicRepository
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class StatsViewModelTest {

    private fun stat(
        date: LocalDate,
        q1: Long = 0L,
        q2: Long = 0L,
        brk: Long = 0L
    ) = Stat(
        date = date,
        topicId = Topic.DEFAULT_TOPIC_ID,
        focusTimeQ1 = q1,
        focusTimeQ2 = q2,
        focusTimeQ3 = 0L,
        focusTimeQ4 = 0L,
        breakTime = brk
    )

    private fun createViewModel(statRepository: FakeStatRepository) = StatsViewModel(
        statRepository = statRepository,
        topicRepository = FakeTopicRepository(Topic.defaultTopic),
        appInfo = AppInfo(debug = false)
    )

    private fun kotlinx.coroutines.CoroutineScope.subscribeAll(vm: StatsViewModel): Job =
        launch {
            launch { vm.todayStat.collect() }
            launch { vm.allTimeTotalFocus.collect() }
            launch { vm.hasLastWeekStats.collect() }
            launch { vm.hasLastMonthStats.collect() }
            launch { vm.hasLastYearStats.collect() }
            launch { vm.hasAllTimeStats.collect() }
            launch { vm.allTimeAvailableYears.collect() }
            launch { vm.activeAllTimeYear.collect() }
            launch { vm.selectedYearHeatmapState.collect() }
            launch { vm.allTimeFocusBreakdownValues.collect() }
            launch { vm.lastYearHeatmapState.collect() }
            launch { vm.lastWeekFocusHistoryValues.collect() }
            launch { vm.lastMonthCalendarData.collect() }
        }

    private suspend fun awaitUntil(description: String, condition: suspend () -> Boolean) {
        try {
            withTimeout(TIMEOUT.milliseconds) {
                while (!condition()) yield()
            }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $description", e)
        }
    }

    @Test
    fun `deleteAllStats clears all flows and empty state flags`() = runBlocking {
        val today = LocalDate.now()
        val statRepository = FakeStatRepository(
            stat(today, q1 = 5_000L, brk = 1_000L),
            stat(today.minusDays(2), q1 = 3_000L),
            stat(today.minusDays(45), q2 = 7_000L)
        )
        val viewModel = createViewModel(statRepository)
        val subscription = subscribeAll(viewModel)

        try {
            awaitUntil("stats to load") {
                viewModel.hasLastWeekStats.value &&
                    viewModel.hasLastMonthStats.value &&
                    viewModel.hasLastYearStats.value &&
                    viewModel.hasAllTimeStats.value &&
                    viewModel.lastYearHeatmapState.value.maxFocus == 7_000L &&
                    viewModel.selectedYearHeatmapState.value.data.isNotEmpty()
            }

            statRepository.deleteAllStats()

            awaitUntil("all stats flows to clear") {
                !viewModel.hasLastWeekStats.value &&
                    !viewModel.hasLastMonthStats.value &&
                    !viewModel.hasLastYearStats.value &&
                    !viewModel.hasAllTimeStats.value &&
                    viewModel.lastWeekFocusHistoryValues.value.isEmpty() &&
                    viewModel.lastMonthCalendarData.value.isEmpty() &&
                    viewModel.lastYearHeatmapState.value == HeatmapUiState() &&
                    viewModel.selectedYearHeatmapState.value == HeatmapUiState() &&
                    viewModel.allTimeAvailableYears.value.isEmpty() &&
                    viewModel.activeAllTimeYear.value == null &&
                    viewModel.todayStat.value == null &&
                    viewModel.allTimeTotalFocus.value == null
            }

            assertFalse(viewModel.hasLastWeekStats.value)
            assertFalse(viewModel.hasLastMonthStats.value)
            assertFalse(viewModel.hasLastYearStats.value)
            assertFalse(viewModel.hasAllTimeStats.value)
            assertNull(viewModel.activeAllTimeYear.value)
            assertEquals(listOf(0L, 0L, 0L, 0L) to 0L, viewModel.allTimeFocusBreakdownValues.value)
        } finally {
            subscription.cancel()
        }
    }

    @Test
    fun `gap-fills sparse stats across 7, 31, and 365 day windows`() = runBlocking {
        val today = LocalDate.now()
        val statRepository = FakeStatRepository(
            stat(today.minusDays(5), q1 = 1_000L),
            stat(today, q1 = 2_000L)
        )
        val viewModel = createViewModel(statRepository)
        val subscription = subscribeAll(viewModel)

        try {
            awaitUntil("gap-filled flows to emit") {
                viewModel.lastWeekFocusHistoryValues.value.size == 7 &&
                    viewModel.lastMonthCalendarData.value.filterNotNull().size == 31 &&
                    viewModel.lastYearHeatmapState.value.data.filterNotNull().size == 365
            }

            val monthNonNull = viewModel.lastMonthCalendarData.value.filterNotNull()
            val expectedLeadingNulls =
                today.minusDays(30).dayOfWeek.value - DayOfWeek.MONDAY.value
            assertEquals(expectedLeadingNulls, viewModel.lastMonthCalendarData.value.takeWhile { it == null }.size)
            for (i in 1 until monthNonNull.size) {
                assertEquals(monthNonNull[i - 1].date.plusDays(1), monthNonNull[i].date)
            }
            assertEquals(2_000L, viewModel.lastYearHeatmapState.value.maxFocus)
        } finally {
            subscription.cancel()
        }
    }

    @Test
    fun `zero-focus stats keep maxFocus at 0L atomically`() = runBlocking {
        val today = LocalDate.now()
        val statRepository = FakeStatRepository(
            stat(today, q1 = 0L, brk = 5_000L)
        )
        val viewModel = createViewModel(statRepository)
        val subscription = subscribeAll(viewModel)

        try {
            awaitUntil("heatmap states to emit") {
                viewModel.lastYearHeatmapState.value.data.isNotEmpty() &&
                    viewModel.selectedYearHeatmapState.value.data.isNotEmpty()
            }

            assertEquals(0L, viewModel.lastYearHeatmapState.value.maxFocus)
            assertEquals(0L, viewModel.selectedYearHeatmapState.value.maxFocus)
            assertTrue(viewModel.lastYearHeatmapState.value.data.filterNotNull().isNotEmpty())
            assertTrue(viewModel.selectedYearHeatmapState.value.data.filterNotNull().isNotEmpty())
        } finally {
            subscription.cancel()
        }
    }

    @Test
    fun `AllTimeGranularity and selectAllTimeYear switch active year and heatmap`() = runBlocking {
        val statRepository = FakeStatRepository(
            stat(LocalDate.of(2024, 6, 10), q1 = 4_000L),
            stat(LocalDate.of(2025, 2, 1), q1 = 9_000L)
        )
        val viewModel = createViewModel(statRepository)
        val subscription = subscribeAll(viewModel)

        try {
            awaitUntil("initial year selection") {
                viewModel.allTimeAvailableYears.value == listOf(2025, 2024) &&
                    viewModel.activeAllTimeYear.value == 2025 &&
                    viewModel.selectedYearHeatmapState.value.maxFocus == 9_000L
            }

            viewModel.setAllTimeGranularity(AllTimeGranularity.BY_YEAR)
            viewModel.selectAllTimeYear(2024)

            awaitUntil("2024 heatmap and active year to update") {
                viewModel.activeAllTimeYear.value == 2024 &&
                    viewModel.selectedYearHeatmapState.value.maxFocus == 4_000L
            }

            assertEquals(AllTimeGranularity.BY_YEAR, viewModel.allTimeGranularity.value)
            assertTrue(
                viewModel.selectedYearHeatmapState.value.data
                    .filterNotNull()
                    .all { it.date.year == 2024 }
            )

            viewModel.setAllTimeGranularity(AllTimeGranularity.YEARLY)
            assertEquals(AllTimeGranularity.YEARLY, viewModel.allTimeGranularity.value)
        } finally {
            subscription.cancel()
        }
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
