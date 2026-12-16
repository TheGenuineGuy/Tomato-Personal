/*
 * Copyright (c) 2025-2026 Nishant Mishra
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

package org.nsh07.pomodoro.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.nsh07.pomodoro.sync.CloudSyncManager
import org.nsh07.pomodoro.sync.NoOpCloudSyncManager
import org.nsh07.pomodoro.utils.androidSdkVersionAtLeast
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Interface for reading/writing statistics to the app's database. Ideally, writing should be done
 * through the timer screen's ViewModel and reading should be done through the stats screen's
 * ViewModel
 */
interface StatRepository {
    suspend fun insertStat(stat: Stat)

    suspend fun replaceStat(stat: Stat)

    suspend fun addFocusTime(topicId: Long, focusTime: Long)

    suspend fun addBreakTime(topicId: Long, breakTime: Long)

    fun getTodayStat(): Flow<Stat?>

    fun getLastNDaysStats(n: Int): Flow<List<Stat>>

    fun getLastNDaysAverageFocusTimes(n: Int): Flow<StatTime?>

    fun getAllStatsGroupedByDate(): Flow<List<Stat>>

    fun getAllTimeTotalFocusTime(): Flow<Long?>

    suspend fun getLastDate(): LocalDate?

    suspend fun deleteAllStats()
}

/**
 * See [StatRepository] for more details
 */
class AppStatRepository(
    private val statDao: StatDao,
    private val ioDispatcher: CoroutineDispatcher,
    private val cloudSyncManager: CloudSyncManager = NoOpCloudSyncManager
) : StatRepository {
    override suspend fun insertStat(stat: Stat) {
        statDao.insertStat(stat)
        cloudSyncManager.notifyLocalStatChanged(stat.date, stat.topicId)
    }

    override suspend fun replaceStat(stat: Stat) {
        statDao.replaceStat(stat)
        cloudSyncManager.notifyLocalStatChanged(stat.date, stat.topicId)
    }

    override suspend fun addFocusTime(topicId: Long, focusTime: Long) =
        withContext(ioDispatcher) {
            val currentTime = LocalTime.now().toSecondOfDay()
            val secondsInDay = 24 * 60 * 60

            val quarter = when (currentTime) {
                in 0..(secondsInDay / 4) -> 1
                in (secondsInDay / 4)..(secondsInDay / 2) -> 2
                in (secondsInDay / 2)..(3 * secondsInDay / 4) -> 3
                else -> 4
            }

            addStatTimes(
                date = LocalDate.now(),
                topicId = topicId,
                focusTimeQ1 = if (quarter == 1) focusTime else 0,
                focusTimeQ2 = if (quarter == 2) focusTime else 0,
                focusTimeQ3 = if (quarter == 3) focusTime else 0,
                focusTimeQ4 = if (quarter == 4) focusTime else 0,
                breakTime = 0
            )
        }

    override suspend fun addBreakTime(topicId: Long, breakTime: Long) =
        withContext(ioDispatcher) {
            addStatTimes(
                date = LocalDate.now(),
                topicId = topicId,
                focusTimeQ1 = 0,
                focusTimeQ2 = 0,
                focusTimeQ3 = 0,
                focusTimeQ4 = 0,
                breakTime = breakTime
            )
        }

    private suspend fun addStatTimes(
        date: LocalDate,
        topicId: Long,
        focusTimeQ1: Long,
        focusTimeQ2: Long,
        focusTimeQ3: Long,
        focusTimeQ4: Long,
        breakTime: Long
    ) {
        if (androidSdkVersionAtLeast(30)) {
            statDao.addStatTimes(
                date = date,
                topicId = topicId,
                focusTimeQ1 = focusTimeQ1,
                focusTimeQ2 = focusTimeQ2,
                focusTimeQ3 = focusTimeQ3,
                focusTimeQ4 = focusTimeQ4,
                breakTime = breakTime
            )
        } else {
            statDao.addStatTimesLegacy(
                date = date,
                topicId = topicId,
                focusTimeQ1 = focusTimeQ1,
                focusTimeQ2 = focusTimeQ2,
                focusTimeQ3 = focusTimeQ3,
                focusTimeQ4 = focusTimeQ4,
                breakTime = breakTime
            )
        }
        cloudSyncManager.notifyLocalStatChanged(date, topicId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getTodayStat(): Flow<Stat?> =
        currentDateFlow().flatMapLatest { today ->
            statDao.getStat(today)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getLastNDaysStats(n: Int): Flow<List<Stat>> {
        if (n <= 0) return flowOf(emptyList())
        return currentDateFlow().flatMapLatest { today ->
            getLastNDaysStatsForEndDate(n, today)
        }
    }

    internal fun getLastNDaysStatsForEndDate(n: Int, endDate: LocalDate): Flow<List<Stat>> {
        if (n <= 0) return flowOf(emptyList())
        val startDate = endDate.minusDays(n.toLong() - 1)
        return statDao.getStatsBetween(startDate, endDate).map { rows ->
            if (rows.isEmpty()) {
                emptyList()
            } else {
                val byDate = rows.associateBy { it.date }
                buildList(n) {
                    var cursor = endDate
                    while (!cursor.isBefore(startDate)) {
                        add(byDate[cursor] ?: Stat(cursor, Stat.MERGED_TOPIC_ID, 0, 0, 0, 0, 0))
                        cursor = cursor.minusDays(1)
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getLastNDaysAverageFocusTimes(n: Int): Flow<StatTime?> {
        if (n <= 0) return flowOf(null)
        return currentDateFlow().flatMapLatest { today ->
            getLastNDaysAverageFocusTimesForEndDate(n, today)
        }
    }

    internal fun getLastNDaysAverageFocusTimesForEndDate(n: Int, endDate: LocalDate): Flow<StatTime?> {
        if (n <= 0) return flowOf(null)
        val startDate = endDate.minusDays(n.toLong() - 1)
        return statDao.getAvgStatsBetween(n, startDate, endDate)
    }

    override fun getAllStatsGroupedByDate(): Flow<List<Stat>> =
        statDao.getAllStatsGroupedByDate()

    override fun getAllTimeTotalFocusTime(): Flow<Long?> =
        statDao.getAllTimeTotalFocusTime()

    override suspend fun getLastDate(): LocalDate? = statDao.getLastDate()

    override suspend fun deleteAllStats() {
        statDao.clearAll()
        cloudSyncManager.notifyStatsCleared()
    }

    private fun currentDateFlow(): Flow<LocalDate> = flow {
        while (true) {
            val today = LocalDate.now()
            emit(today)
            val nextMidnight = today.plusDays(1).atStartOfDay(ZoneId.systemDefault())
            val millisUntilCheck = Duration.between(ZonedDateTime.now(), nextMidnight)
                .toMillis()
                .coerceIn(1_000L, 60_000L)
            delay(millisUntilCheck)
        }
    }.distinctUntilChanged()
}
