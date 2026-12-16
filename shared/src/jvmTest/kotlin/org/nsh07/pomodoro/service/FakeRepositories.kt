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

package org.nsh07.pomodoro.service

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.nsh07.pomodoro.data.PreferenceRepository
import org.nsh07.pomodoro.data.Stat
import org.nsh07.pomodoro.data.StatRepository
import org.nsh07.pomodoro.data.StatTime
import org.nsh07.pomodoro.data.Topic
import org.nsh07.pomodoro.data.TopicRepository
import java.time.LocalDate

/** In-memory [StatRepository] that records totals and emits reactive stat updates */
class FakeStatRepository(vararg initialStats: Stat) : StatRepository {
    private val statsFlow = MutableStateFlow(initialStats.toList())

    var focusTime = 0L
        private set
    var breakTime = 0L
        private set

    fun setStats(stats: List<Stat>) {
        statsFlow.value = stats
    }

    override suspend fun insertStat(stat: Stat) {
        statsFlow.update { current ->
            if (current.any { it.date == stat.date && it.topicId == stat.topicId }) current
            else current + stat
        }
    }

    override suspend fun replaceStat(stat: Stat) {
        statsFlow.update { current ->
            current.filterNot { it.date == stat.date && it.topicId == stat.topicId } + stat
        }
    }

    override suspend fun addFocusTime(topicId: Long, focusTime: Long) {
        this.focusTime += focusTime
    }

    override suspend fun addBreakTime(topicId: Long, breakTime: Long) {
        this.breakTime += breakTime
    }

    private fun groupedByDate(list: List<Stat>): List<Stat> =
        list.groupBy { it.date }
            .map { (date, rows) ->
                Stat(
                    date = date,
                    topicId = Stat.MERGED_TOPIC_ID,
                    focusTimeQ1 = rows.sumOf { it.focusTimeQ1 },
                    focusTimeQ2 = rows.sumOf { it.focusTimeQ2 },
                    focusTimeQ3 = rows.sumOf { it.focusTimeQ3 },
                    focusTimeQ4 = rows.sumOf { it.focusTimeQ4 },
                    breakTime = rows.sumOf { it.breakTime }
                )
            }

    override fun getTodayStat(): Flow<Stat?> {
        val today = LocalDate.now()
        return statsFlow.map { list -> groupedByDate(list).find { it.date == today } }
    }

    override fun getLastNDaysStats(n: Int): Flow<List<Stat>> {
        val today = LocalDate.now()
        val startDate = today.minusDays(n.toLong() - 1L)
        return statsFlow.map { list ->
            groupedByDate(list)
                .filter { !it.date.isBefore(startDate) && !it.date.isAfter(today) }
                .sortedByDescending { it.date }
        }
    }

    override fun getLastNDaysAverageFocusTimes(n: Int): Flow<StatTime?> {
        val startDate = LocalDate.now().minusDays(n.toLong() - 1L)
        return statsFlow.map { list ->
            val rows = list.filter { !it.date.isBefore(startDate) }
            if (rows.isEmpty()) null
            else StatTime(
                focusTimeQ1 = rows.sumOf { it.focusTimeQ1 } / n,
                focusTimeQ2 = rows.sumOf { it.focusTimeQ2 } / n,
                focusTimeQ3 = rows.sumOf { it.focusTimeQ3 } / n,
                focusTimeQ4 = rows.sumOf { it.focusTimeQ4 } / n,
                breakTime = rows.sumOf { it.breakTime } / n
            )
        }
    }

    override fun getAllStatsGroupedByDate(): Flow<List<Stat>> =
        statsFlow.map { list -> groupedByDate(list).sortedBy { it.date } }

    override fun getAllTimeTotalFocusTime(): Flow<Long?> =
        statsFlow.map { list ->
            if (list.isEmpty()) {
                if (focusTime > 0L) focusTime else null
            } else {
                list.sumOf { it.totalFocusTime() }
            }
        }

    override suspend fun getLastDate(): LocalDate? =
        statsFlow.value.maxOfOrNull { it.date }

    override suspend fun deleteAllStats() {
        focusTime = 0L
        breakTime = 0L
        statsFlow.value = emptyList()
    }
}

/** [PreferenceRepository] backed by a map, pre-filled to avoid platform-specific defaults */
class FakePreferenceRepository(currentTopicId: Long) : PreferenceRepository {
    private val values = mutableMapOf<String, Any>(
        "alarm_sound" to "fake://alarm",
        "current_topic_id" to currentTopicId
    )

    override suspend fun saveIntPreference(key: String, value: Int): Int =
        value.also { values[key] = it }

    override suspend fun saveLongPreference(key: String, value: Long): Long =
        value.also { values[key] = it }

    override suspend fun saveBooleanPreference(key: String, value: Boolean): Boolean =
        value.also { values[key] = it }

    override suspend fun saveStringPreference(key: String, value: String): String =
        value.also { values[key] = it }

    override suspend fun saveColorPreference(key: String, value: Color): Color =
        value.also { values[key] = it }

    override suspend fun getIntPreference(key: String): Int? = values[key] as? Int

    override suspend fun getLongPreference(key: String): Long? = values[key] as? Long

    override suspend fun getBooleanPreference(key: String): Boolean? = values[key] as? Boolean

    override fun getBooleanPreferenceFlow(key: String): Flow<Boolean> =
        flowOf(values[key] as? Boolean ?: false)

    override suspend fun getStringPreference(key: String): String? = values[key] as? String

    override suspend fun getColorPreference(key: String): Color? = values[key] as? Color

    override fun getStringPreferenceFlow(key: String): Flow<String> =
        flowOf(values[key] as? String ?: "")

    override suspend fun resetSettings() {
        values.clear()
    }
}

/** [TimerStateStore] kept in memory, so that a session can outlive its [TimerManager] */
class FakeTimerStateStore : TimerStateStore {
    private var stored: PersistedTimerState? = null

    override fun load(): PersistedTimerState? = stored

    override fun save(state: PersistedTimerState) {
        stored = state
    }
}

/** In-memory [TopicRepository], whose contents may change while a test runs */
class FakeTopicRepository(vararg topics: Topic) : TopicRepository {
    private val topics = MutableStateFlow(topics.associateBy { it.id })
    private var nextId = (topics.maxOfOrNull { it.id } ?: 0L) + 1L

    /** The number of topics written with [updateTopic] */
    var updates = 0
        private set

    override suspend fun insertTopic(topic: Topic): Long = synchronized(this) {
        val current = this.topics.value
        val candidateId = if (topic.id == 0L) nextId else topic.id
        val duplicateId = current.containsKey(candidateId)
        val duplicateName = current.values.any { it.name.equals(topic.name, ignoreCase = true) }
        if (duplicateId || duplicateName) return@synchronized -1L

        nextId = maxOf(nextId, candidateId + 1L)
        this.topics.value = current + (candidateId to topic.copy(id = candidateId))
        candidateId
    }

    override suspend fun updateTopic(topic: Topic): Boolean = synchronized(this) {
        val current = topics.value
        val duplicateName = current.values.any {
            it.id != topic.id && it.name.equals(topic.name, ignoreCase = true)
        }
        if (duplicateName) return@synchronized false

        updates++
        topics.value = current + (topic.id to topic)
        true
    }

    override suspend fun deleteTopic(topic: Topic) {
        topics.update { it - topic.id }
    }

    override suspend fun deleteTopicMergingStats(topic: Topic, targetTopicId: Long) =
        deleteTopic(topic)

    override fun getAllTopics(): Flow<List<Topic>> = topics.map { it.values.toList() }

    override suspend fun getTopicById(id: Long): Topic? = topics.value[id]

    override fun observeTopicById(id: Long): Flow<Topic?> =
        topics.map { it[id] }.distinctUntilChanged()

    override suspend fun getTopicIds(): List<Long> = topics.value.keys.toList()
}
