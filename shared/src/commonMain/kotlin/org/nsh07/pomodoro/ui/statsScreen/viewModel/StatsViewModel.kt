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

import androidx.compose.animation.core.spring
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.util.fastMaxBy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.patrykandpatrick.vico.compose.cartesian.AutoScrollCondition
import com.patrykandpatrick.vico.compose.cartesian.Scroll
import com.patrykandpatrick.vico.compose.cartesian.VicoScrollState
import com.patrykandpatrick.vico.compose.cartesian.VicoZoomState
import com.patrykandpatrick.vico.compose.cartesian.Zoom
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.compose.cartesian.data.columnModel
import com.patrykandpatrick.vico.compose.cartesian.data.lineModel
import com.patrykandpatrick.vico.compose.common.data.ExtraStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.nsh07.pomodoro.data.Stat
import org.nsh07.pomodoro.data.StatRepository
import org.nsh07.pomodoro.data.TopicRepository
import org.nsh07.pomodoro.di.AppInfo
import org.nsh07.pomodoro.ui.Screen
import org.nsh07.pomodoro.ui.settingsScreen.screens.sampleTopics
import org.nsh07.pomodoro.utils.OS
import org.nsh07.pomodoro.utils.currentOS
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/** A chart's scroll offset, as a fraction of its maximum, and its zoom factor. */
data class ChartViewport(val scrollFraction: Float = 1f, val zoom: Float = 0f)

/** Atomic heatmap UI state pairing [data] with its corresponding [maxFocus] value. */
data class HeatmapUiState(
    val data: List<Stat?> = emptyList(),
    val maxFocus: Long = 0L
)

class StatsViewModel(
    private val statRepository: StatRepository,
    private val topicRepository: TopicRepository,
    private val appInfo: AppInfo,
) : ViewModel() {
    val backStack = mutableStateListOf<Screen.Stats>(Screen.Stats.Main)

    /**
     * For the main screen only, the detail screens build their own. Two `CartesianChartHost`s
     * sharing one state object invalidate each other every frame for as long as both are composed,
     * as each writes width-derived values into it from its draw phase and reads them back there.
     */
    val summaryChartScrollStates = List(4) {
        VicoScrollState(
            scrollEnabled = true,
            initialScroll = Scroll.Absolute.End,
            autoScroll = Scroll.Absolute.End,
            autoScrollCondition = AutoScrollCondition.OnModelGrowth,
            autoScrollAnimationSpec = spring(0.8f, 380f)
        )
    }

    val summaryChartZoomStates = List(4) {
        VicoZoomState(
            zoomEnabled = currentOS == OS.ANDROID,
            initialZoom = Zoom.fixed(),
            minZoom = Zoom.min(Zoom.Content, Zoom.fixed()),
            maxZoom = Zoom.max(Zoom.fixed(10f), Zoom.Content)
        )
    }

    var summaryChartViewport = ChartViewport()
        private set

    fun captureSummaryChartViewport(screen: Screen.Stats) {
        val index = when (screen) {
            Screen.Stats.LastWeek -> 0
            Screen.Stats.LastMonth -> 1
            Screen.Stats.LastYear -> 2
            Screen.Stats.AllTime -> 3
            Screen.Stats.Main -> return
        }
        val scrollState = summaryChartScrollStates[index]
        val maxValue = scrollState.maxValue
        summaryChartViewport = ChartViewport(
            // A fraction because the detail chart is a different width
            scrollFraction = if (maxValue > 0f) (scrollState.value / maxValue).coerceIn(0f, 1f)
            else 1f,
            zoom = summaryChartZoomStates[index].value
        )
    }

    val lastWeekChartProducer = CartesianChartModelProducer()
    val lastWeekXLabelKey = ExtraStore.Key<List<String>>()

    val lastMonthChartProducer = CartesianChartModelProducer()
    val lastMonthXLabelKey = ExtraStore.Key<List<String>>()

    val lastYearChartProducer = CartesianChartModelProducer()
    val lastYearXLabelKey = ExtraStore.Key<List<String>>()

    val allTimeMonthlyChartProducer = CartesianChartModelProducer()
    val allTimeMonthlyXLabelKey = ExtraStore.Key<List<String>>()

    val allTimeYearlyChartProducer = CartesianChartModelProducer()
    val allTimeYearlyXLabelKey = ExtraStore.Key<List<String>>()

    val allTimeYearDailyChartProducer = CartesianChartModelProducer()
    val allTimeYearDailyXLabelKey = ExtraStore.Key<List<String>>()

    private val _allTimeGranularity = MutableStateFlow(AllTimeGranularity.MONTHLY)
    val allTimeGranularity: StateFlow<AllTimeGranularity> = _allTimeGranularity.asStateFlow()

    private val _selectedAllTimeYear = MutableStateFlow<Int?>(null)

    private fun yearDayFormatter(): DateTimeFormatter =
        DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())

    val todayStat = statRepository
        .getTodayStat()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    val allTimeTotalFocus = statRepository
        .getAllTimeTotalFocusTime()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    private val lastWeekStatsFlow = statRepository.getLastNDaysStats(7)
        .map { fillContinuousDays(it, 7) }
        .flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5000), replay = 1)
    private val lastMonthStatsFlow = statRepository.getLastNDaysStats(31)
        .map { fillContinuousDays(it, 31) }
        .flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5000), replay = 1)
    private val lastYearStatsFlow = statRepository.getLastNDaysStats(365)
        .map { fillContinuousDays(it, 365) }
        .flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5000), replay = 1)
    private val allStatsFlow = statRepository.getAllStatsGroupedByDate()
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5000), replay = 1)

    val hasLastWeekStats: StateFlow<Boolean> = lastWeekStatsFlow
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val hasLastMonthStats: StateFlow<Boolean> = lastMonthStatsFlow
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val hasLastYearStats: StateFlow<Boolean> = lastYearStatsFlow
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val hasAllTimeStats: StateFlow<Boolean> = allStatsFlow
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val allTimeAvailableYears: StateFlow<List<Int>> = allStatsFlow
        .map { AllTimeStatsAggregator.availableYearsDescending(it) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeAllTimeYear: StateFlow<Int?> = combine(
        allTimeAvailableYears,
        _selectedAllTimeYear
    ) { years, selected ->
        when {
            years.isEmpty() -> null
            selected != null && selected in years -> selected
            else -> years.first()
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun setAllTimeGranularity(granularity: AllTimeGranularity) {
        _allTimeGranularity.value = granularity
    }

    fun selectAllTimeYear(year: Int) {
        _selectedAllTimeYear.value = year
    }

    init {
        viewModelScope.launch(Dispatchers.Default) {
            lastWeekStatsFlow.collect { list ->
                if (list.isEmpty()) return@collect
                val locale = Locale.getDefault()
                val keys = list.map {
                    it.date.dayOfWeek.getDisplayName(TextStyle.NARROW, locale)
                }
                val values = list.map { it.totalFocusTime() }

                lastWeekChartProducer.runTransaction {
                    columnModel { series(values) }
                    extras { it[lastWeekXLabelKey] = keys }
                }
            }
        }

        viewModelScope.launch(Dispatchers.Default) {
            lastMonthStatsFlow.collect { list ->
                if (list.isEmpty()) return@collect
                val keys = list.map { it.date.dayOfMonth.toString() }
                val values = list.map { it.totalFocusTime() }

                lastMonthChartProducer.runTransaction {
                    columnModel { series(values) }
                    extras { it[lastMonthXLabelKey] = keys }
                }
            }
        }

        viewModelScope.launch(Dispatchers.Default) {
            lastYearStatsFlow.collect { list ->
                if (list.isEmpty()) return@collect
                val formatter = yearDayFormatter()
                val keys = list.map { it.date.format(formatter) }
                val values = list.map { it.totalFocusTime() }

                lastYearChartProducer.runTransaction {
                    lineModel { series(values) }
                    extras { it[lastYearXLabelKey] = keys }
                }
            }
        }

        viewModelScope.launch(Dispatchers.Default) {
            allStatsFlow.collect { list ->
                if (list.isEmpty()) return@collect
                val monthly = AllTimeStatsAggregator.aggregateMonthly(list)
                if (monthly.isNotEmpty()) {
                    allTimeMonthlyChartProducer.runTransaction {
                        columnModel { series(monthly.map { it.focusMs }) }
                        extras { it[allTimeMonthlyXLabelKey] = monthly.map { it.label } }
                    }
                }

                val yearly = AllTimeStatsAggregator.aggregateYearly(list)
                if (yearly.isNotEmpty()) {
                    allTimeYearlyChartProducer.runTransaction {
                        columnModel { series(yearly.map { it.focusMs }) }
                        extras { it[allTimeYearlyXLabelKey] = yearly.map { it.label } }
                    }
                }
            }
        }

        viewModelScope.launch(Dispatchers.Default) {
            combine(allStatsFlow, activeAllTimeYear) { list, year ->
                if (list.isEmpty() || year == null) emptyList()
                else AllTimeStatsAggregator.continuousYearStats(list, year)
            }.collect { dailyStats ->
                if (dailyStats.isEmpty()) return@collect
                val formatter = yearDayFormatter()
                val keys = dailyStats.map { it.date.format(formatter) }
                val values = dailyStats.map { it.totalFocusTime() }
                allTimeYearDailyChartProducer.runTransaction {
                    lineModel { series(values) }
                    extras { it[allTimeYearDailyXLabelKey] = keys }
                }
            }
        }
    }

    val selectedYearHeatmapState: StateFlow<HeatmapUiState> =
        combine(allStatsFlow, activeAllTimeYear) { list, year ->
            if (list.isEmpty() || year == null) HeatmapUiState()
            else {
                val dailyStats = AllTimeStatsAggregator.continuousYearStats(list, year)
                HeatmapUiState(
                    data = AllTimeStatsAggregator.buildHeatmapData(dailyStats),
                    maxFocus = dailyStats.fastMaxBy { it.totalFocusTime() }?.totalFocusTime() ?: 0L
                )
            }
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HeatmapUiState())

    val allTimeFocusBreakdownValues: StateFlow<Pair<List<Long>, Long>> =
        combine(allStatsFlow, _allTimeGranularity, activeAllTimeYear) { list, granularity, year ->
            when {
                list.isEmpty() -> listOf(0L, 0L, 0L, 0L) to 0L
                granularity == AllTimeGranularity.BY_YEAR && year != null -> {
                    val yearDaily = AllTimeStatsAggregator.continuousYearStats(list, year)
                    AllTimeStatsAggregator.computeDailyBreakdown(
                        stats = yearDaily,
                        endDate = yearDaily.maxOfOrNull { it.date } ?: LocalDate.now()
                    )
                }
                else -> AllTimeStatsAggregator.computeDailyBreakdown(list)
            }
        }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = Pair(listOf(0L, 0L, 0L, 0L), 0L)
            )

    val lastYearHeatmapState: StateFlow<HeatmapUiState> = lastYearStatsFlow
        .map { list ->
            if (list.isEmpty()) HeatmapUiState()
            else HeatmapUiState(
                data = AllTimeStatsAggregator.buildHeatmapData(list),
                maxFocus = list.fastMaxBy { it.totalFocusTime() }?.totalFocusTime() ?: 0L
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = HeatmapUiState()
        )

    val lastWeekFocusHistoryValues: StateFlow<List<Pair<String, List<Long>>>> =
        lastWeekStatsFlow
            .map { value ->
                val locale = Locale.getDefault()
                value.map {
                    Pair(
                        it.date.dayOfWeek.getDisplayName(
                            TextStyle.NARROW,
                            locale
                        ),
                        listOf(it.focusTimeQ1, it.focusTimeQ2, it.focusTimeQ3, it.focusTimeQ4)
                    )
                }
            }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )

    val lastWeekFocusBreakdownValues: StateFlow<Pair<List<Long>, Long>> =
        statRepository.getLastNDaysAverageFocusTimes(7)
            .map {
                Pair(
                    listOf(
                        it?.focusTimeQ1 ?: 0L,
                        it?.focusTimeQ2 ?: 0L,
                        it?.focusTimeQ3 ?: 0L,
                        it?.focusTimeQ4 ?: 0L
                    ),
                    it?.breakTime ?: 0L
                )
            }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = Pair(listOf(0L, 0L, 0L, 0L), 0L)
            )

    val lastMonthCalendarData: StateFlow<List<Stat?>> =
        lastMonthStatsFlow
            .map { list ->
                if (list.isEmpty()) emptyList()
                else buildList {
                    repeat(list.first().date.dayOfWeek.value - DayOfWeek.MONDAY.value) {
                        add(null)
                    }
                    addAll(list)
                }
            }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )

    val lastMonthFocusBreakdownValues: StateFlow<Pair<List<Long>, Long>> =
        statRepository.getLastNDaysAverageFocusTimes(30)
            .map {
                Pair(
                    listOf(
                        it?.focusTimeQ1 ?: 0L,
                        it?.focusTimeQ2 ?: 0L,
                        it?.focusTimeQ3 ?: 0L,
                        it?.focusTimeQ4 ?: 0L
                    ),
                    it?.breakTime ?: 0L
                )
            }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = Pair(listOf(0L, 0L, 0L, 0L), 0L)
            )

    val lastYearFocusBreakdownValues: StateFlow<Pair<List<Long>, Long>> =
        statRepository.getLastNDaysAverageFocusTimes(365)
            .map {
                Pair(
                    listOf(
                        it?.focusTimeQ1 ?: 0L,
                        it?.focusTimeQ2 ?: 0L,
                        it?.focusTimeQ3 ?: 0L,
                        it?.focusTimeQ4 ?: 0L
                    ),
                    it?.breakTime ?: 0L
                )
            }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = Pair(listOf(0L, 0L, 0L, 0L), 0L)
            )

    private fun fillContinuousDays(
        stats: List<Stat>,
        days: Int,
        today: LocalDate = LocalDate.now()
    ): List<Stat> {
        if (stats.isEmpty() || days <= 0) return emptyList()
        val byDate = stats.associateBy { it.date }
        val start = today.minusDays(days.toLong() - 1L)
        return buildList(days) {
            var cursor = start
            while (!cursor.isAfter(today)) {
                add(byDate[cursor] ?: Stat(cursor, Stat.MERGED_TOPIC_ID, 0, 0, 0, 0, 0))
                cursor = cursor.plusDays(1)
            }
        }
    }

    fun generateSampleData() {
        if (appInfo.debug) {
            viewModelScope.launch {
                sampleTopics.take(5).forEach { topic ->
                    topicRepository.insertTopic(topic)

                    val today = LocalDate.now().plusDays(1)
                    var it = today.minusDays(365)

                    while (it.isBefore(today)) {
                        if ((0..10).random() > 2) {
                            statRepository.replaceStat(
                                Stat(
                                    it,
                                    topic.id,
                                    (0..30 * 60 * 1000L).random(),
                                    (1 * 60 * 60 * 1000L..3 * 60 * 60 * 1000L).random(),
                                    (0..3 * 60 * 60 * 1000L).random(),
                                    (0..1 * 60 * 60 * 1000L).random(),
                                    (0..100 * 60 * 1000L).random()
                                )
                            )
                        }
                        it = it.plusDays(1)
                    }
                }
            }
        }
    }
}