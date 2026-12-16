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

package org.nsh07.pomodoro.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import java.time.LocalDate

sealed interface SyncStatus {
    data object SignedOut : SyncStatus
    data object Syncing : SyncStatus
    data class Synced(val lastSyncMs: Long?) : SyncStatus
    data class Error(val message: String) : SyncStatus
}

data class CloudSyncUiState(
    val isSupported: Boolean = false,
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val status: SyncStatus = SyncStatus.SignedOut
)

interface CloudSyncManager {
    val uiState: StateFlow<CloudSyncUiState>
    val remotePrefsVersion: Flow<Long>

    suspend fun signIn(platformContext: Any): Result<Unit>
    suspend fun signOut()
    suspend fun syncNow(): Result<Unit>

    fun notifyLocalStatChanged(date: LocalDate, topicId: Long)
    fun notifyLocalTopicsChanged()
    fun notifyLocalPrefChanged(key: String)
    fun notifyStatsCleared()
    fun notifyLocalDbRestored()
}

object NoOpCloudSyncManager : CloudSyncManager {
    private val _uiState = MutableStateFlow(CloudSyncUiState(isSupported = false))
    override val uiState: StateFlow<CloudSyncUiState> = _uiState.asStateFlow()
    override val remotePrefsVersion: Flow<Long> = emptyFlow()

    override suspend fun signIn(platformContext: Any): Result<Unit> = Result.success(Unit)
    override suspend fun signOut() = Unit
    override suspend fun syncNow(): Result<Unit> = Result.success(Unit)
    override fun notifyLocalStatChanged(date: LocalDate, topicId: Long) = Unit
    override fun notifyLocalTopicsChanged() = Unit
    override fun notifyLocalPrefChanged(key: String) = Unit
    override fun notifyStatsCleared() = Unit
    override fun notifyLocalDbRestored() = Unit
}
