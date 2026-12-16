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

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.util.Log
import androidx.compose.ui.graphics.Color
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.sqlite.SQLiteException
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.WriteBatch
import com.google.firebase.firestore.firestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.nsh07.pomodoro.data.BooleanPreference
import org.nsh07.pomodoro.data.ComposeColorConverter
import org.nsh07.pomodoro.data.IntPreference
import org.nsh07.pomodoro.data.PreferenceDao
import org.nsh07.pomodoro.data.Stat
import org.nsh07.pomodoro.data.StatDao
import org.nsh07.pomodoro.data.StringPreference
import org.nsh07.pomodoro.data.Topic
import org.nsh07.pomodoro.data.TopicDao
import org.nsh07.pomodoro.data.TopicShape
import java.time.LocalDate
import java.util.UUID

data class FirebaseSyncConfig(val webClientId: String)

class FirebaseSyncManager(
    private val context: Context,
    private val config: FirebaseSyncConfig,
    private val statDao: StatDao,
    private val topicDao: TopicDao,
    private val preferenceDao: PreferenceDao
) : CloudSyncManager {

    private val tag = "FirebaseSync"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val pendingLock = Any()

    private val prefs = context.getSharedPreferences("cloud_sync_prefs", Context.MODE_PRIVATE)
    private val selfDeviceId: String by lazy {
        prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }
    }

    private val auth: FirebaseAuth by lazy { Firebase.auth }
    private val firestore by lazy { Firebase.firestore }

    private val _uiState = MutableStateFlow(CloudSyncUiState(isSupported = true))
    override val uiState: StateFlow<CloudSyncUiState> = _uiState.asStateFlow()

    private val _remotePrefsVersion = MutableSharedFlow<Long>(extraBufferCapacity = 1)
    override val remotePrefsVersion: Flow<Long> = _remotePrefsVersion.asSharedFlow()

    private val pendingStatKeys = mutableSetOf<Pair<LocalDate, Long>>()
    private var sessionJob: Job? = null
    private var statDebounceJob: Job? = null
    private var topicDebounceJob: Job? = null
    private var prefDebounceJob: Job? = null

    private var topicsListener: ListenerRegistration? = null
    private var statsListener: ListenerRegistration? = null
    private var prefsListener: ListenerRegistration? = null
    private var syncMetaListener: ListenerRegistration? = null

    /** Latest known cloud device slices per `(dateStr, topicKey)` to preserve other devices' contributions. */
    private val cloudStatsCache = mutableMapOf<String, MutableMap<String, Map<String, StatSlice>>>()
    private val knownTopicKeys = mutableMapOf<Long, String>()
    private val deletedTopicKeysById = mutableMapOf<Long, String>()

    init {
        loadPersistedTopicKeys()
        val currentUser = auth.currentUser
        val lastSync = lastSyncOrNull()
        if (currentUser != null) {
            _uiState.value = CloudSyncUiState(
                isSupported = true,
                isSignedIn = true,
                email = currentUser.email,
                status = SyncStatus.Synced(lastSync)
            )
            startSession(currentUser.uid, currentUser.email)
        } else {
            _uiState.value = CloudSyncUiState(
                isSupported = true,
                isSignedIn = false,
                email = null,
                status = SyncStatus.SignedOut
            )
        }
    }

    override suspend fun signIn(platformContext: Any): Result<Unit> {
        val activityContext = platformContext as? Context ?: context
        _uiState.update { it.copy(status = SyncStatus.Syncing) }
        return try {
            val credentialManager = CredentialManager.create(activityContext)
            val googleIdOption = GetGoogleIdOption.Builder()
                .setServerClientId(config.webClientId)
                .setFilterByAuthorizedAccounts(false)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val result = credentialManager.getCredential(activityContext, request)
            val credential = result.credential
            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                error("Unexpected credential type returned by Google Sign-In")
            }

            val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
            val firebaseCredential = GoogleAuthProvider.getCredential(googleIdTokenCredential.idToken, null)
            val authResult = auth.signInWithCredential(firebaseCredential).await()
            val user = authResult.user ?: error("Firebase sign-in returned no user")

            _uiState.value = CloudSyncUiState(
                isSupported = true,
                isSignedIn = true,
                email = user.email,
                status = SyncStatus.Syncing
            )
            startSession(user.uid, user.email)
            Result.success(Unit)
        } catch (e: GetCredentialCancellationException) {
            _uiState.update {
                it.copy(status = if (it.isSignedIn) SyncStatus.Synced(lastSyncOrNull()) else SyncStatus.SignedOut)
            }
            Result.failure(e)
        } catch (e: NoCredentialException) {
            Log.w(tag, "No Google credential available", e)
            _uiState.update {
                it.copy(status = SyncStatus.Error("No Google account found on this device"))
            }
            Result.failure(e)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.e(tag, "Google Sign-In failed", t)
            _uiState.update {
                it.copy(status = SyncStatus.Error(t.localizedMessage ?: "Sign-in failed"))
            }
            Result.failure(t)
        }
    }

    override suspend fun signOut() {
        withContext(scope.coroutineContext + NonCancellable) {
            stopListeners()
            statDebounceJob?.cancel()
            statDebounceJob = null
            topicDebounceJob?.cancel()
            topicDebounceJob = null
            prefDebounceJob?.cancel()
            prefDebounceJob = null

            val activeSession = sessionJob
            sessionJob = null
            activeSession?.cancelAndJoin()

            syncMutex.withLock {
                synchronized(pendingLock) { pendingStatKeys.clear() }
                cloudStatsCache.clear()
                knownTopicKeys.clear()
                deletedTopicKeysById.clear()

                try {
                    CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.w(tag, "ClearCredentialState warning", t)
                }
                auth.signOut()

                val preservedDeviceId = selfDeviceId
                prefs.edit()
                    .clear()
                    .putString(KEY_DEVICE_ID, preservedDeviceId)
                    .commit()

                _uiState.value = CloudSyncUiState(
                    isSupported = true,
                    isSignedIn = false,
                    email = null,
                    status = SyncStatus.SignedOut
                )
            }
        }
    }

    override suspend fun syncNow(): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.failure(IllegalStateException("Not signed in"))
        _uiState.update { if (it.isSignedIn) it.copy(status = SyncStatus.Syncing) else it }

        val activeSession = sessionJob
        val deferred = scope.async<Result<Unit>>(activeSession ?: NonCancellable) {
            try {
                val tasks = syncMutex.withLock {
                    if (auth.currentUser?.uid != uid) {
                        return@withLock null
                    }
                    performFullSyncLocked(uid)
                } ?: return@async Result.failure<Unit>(IllegalStateException("Not signed in"))

                if (tasks.isEmpty()) {
                    val now = System.currentTimeMillis()
                    if (auth.currentUser?.uid == uid) {
                        prefs.edit().putLong(KEY_LAST_SYNC_MS, now).apply()
                        _uiState.update {
                            if (it.isSignedIn) it.copy(status = SyncStatus.Synced(now)) else it
                        }
                    }
                    Result.success(Unit)
                } else {
                    trackBatchTasks(uid, tasks)
                    val completedInTime = withTimeoutOrNull(NETWORK_AWAIT_TIMEOUT_MS) {
                        Tasks.whenAll(tasks).await()
                        true
                    }
                    if (completedInTime == null && auth.currentUser?.uid == uid) {
                        // Offline or slow network: local persistence has enqueued the writes;
                        // trackBatchTasks will update lastSyncMs once server acknowledges.
                        _uiState.update {
                            if (it.isSignedIn) it.copy(status = SyncStatus.Synced(lastSyncOrNull())) else it
                        }
                    }
                    Result.success(Unit)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(tag, "Sync failed", t)
                if (auth.currentUser?.uid == uid) {
                    _uiState.update {
                        if (it.isSignedIn) it.copy(status = SyncStatus.Error(t.localizedMessage ?: "Sync failed")) else it
                    }
                }
                Result.failure<Unit>(t)
            }
        }
        return deferred.await()
    }

    override fun notifyLocalStatChanged(date: LocalDate, topicId: Long) {
        if (auth.currentUser == null) return
        synchronized(pendingLock) {
            pendingStatKeys.add(date to topicId)
        }
        scheduleStatPush()
    }

    override fun notifyLocalTopicsChanged() {
        val currentUid = auth.currentUser?.uid
        topicDebounceJob?.cancel()
        topicDebounceJob = scope.launch {
            if (currentUid != null) {
                delay(500L)
            }
            // Spawn onto a separate coroutine so subsequent debounce cancels never abort an active syncMutex write.
            val uid = auth.currentUser?.uid
            if (uid == null) {
                scope.launch {
                    syncMutex.withLock {
                        syncLocalTopicMetadataLocked()
                    }
                }
            } else {
                launchSessionOp {
                    runSafeSyncOp(uid) {
                        pushAllTopicsLocked(uid)
                    }
                }
            }
        }
    }

    override fun notifyLocalPrefChanged(key: String) {
        if (key !in SyncConstants.ALL_PORTABLE_PREF_KEYS) return
        prefs.edit().putLong(KEY_PREFS_UPDATED_MS, System.currentTimeMillis()).apply()

        if (auth.currentUser == null) return
        prefDebounceJob?.cancel()
        prefDebounceJob = launchSessionOp {
            delay(500L)
            launchSessionOp {
                val uid = auth.currentUser?.uid ?: return@launchSessionOp
                runSafeSyncOp(uid) {
                    pushPortablePrefsLocked(uid)
                }
            }
        }
    }

    override fun notifyStatsCleared() {
        val now = System.currentTimeMillis()
        statDebounceJob?.cancel()
        statDebounceJob = null
        synchronized(pendingLock) { pendingStatKeys.clear() }
        prefs.edit()
            .putLong(KEY_PENDING_STATS_RESET_AT_MS, now)
            .putLong(KEY_STATS_CLEARED_AT_MS, maxOf(now, prefs.getLong(KEY_STATS_CLEARED_AT_MS, 0L)))
            .commit()

        scope.launch {
            syncMutex.withLock {
                cloudStatsCache.clear()
                clearAllStatBaselines()
            }
            val uid = auth.currentUser?.uid ?: return@launch
            runSafeSyncOp(uid) {
                performPendingStatsResetLocked(uid)
            }
        }
    }

    override fun notifyLocalDbRestored() {
        stopListeners()
        statDebounceJob?.cancel()
        statDebounceJob = null
        topicDebounceJob?.cancel()
        topicDebounceJob = null
        prefDebounceJob?.cancel()
        prefDebounceJob = null
        synchronized(pendingLock) { pendingStatKeys.clear() }

        val preservedDeviceId = selfDeviceId
        val now = System.currentTimeMillis()
        prefs.edit()
            .clear()
            .putString(KEY_DEVICE_ID, preservedDeviceId)
            .putLong(KEY_RESTORED_AT_MS, now)
            .putLong(KEY_PREFS_UPDATED_MS, now)
            .commit()

        scope.launch {
            syncMutex.withLock {
                cloudStatsCache.clear()
                knownTopicKeys.clear()
                deletedTopicKeysById.clear()
            }
        }
    }

    private fun scheduleStatPush() {
        statDebounceJob?.cancel()
        statDebounceJob = launchSessionOp {
            delay(2_000L)
            launchSessionOp {
                val uid = auth.currentUser?.uid ?: return@launchSessionOp
                runSafeSyncOp(uid) {
                    val batch = synchronized(pendingLock) {
                        pendingStatKeys.toList().also { pendingStatKeys.clear() }
                    }
                    if (batch.isEmpty()) emptyList() else pushStatKeysLocked(uid, batch)
                }
            }
        }
    }

    private fun startSession(uid: String, email: String?) {
        stopListeners()
        sessionJob?.cancel()
        sessionJob = SupervisorJob(scope.coroutineContext[Job])
        attachListeners(uid)
        launchSessionOp {
            syncNow()
        }
        _uiState.update { it.copy(isSignedIn = true, email = email) }
    }

    private fun launchSessionOp(block: suspend CoroutineScope.() -> Unit): Job {
        val parent = sessionJob
        return if (parent != null) {
            scope.launch(parent, block = block)
        } else {
            scope.launch(block = block)
        }
    }

    private fun stopListeners() {
        topicsListener?.remove()
        topicsListener = null
        statsListener?.remove()
        statsListener = null
        prefsListener?.remove()
        prefsListener = null
        syncMetaListener?.remove()
        syncMetaListener = null
    }

    private fun attachListeners(uid: String) {
        val userDoc = firestore.collection("users").document(uid)

        syncMetaListener = userDoc.collection("prefs").document("syncMeta")
            .addSnapshotListener(MetadataChanges.EXCLUDE) { snapshot, error ->
                if (error != null) {
                    Log.w(tag, "SyncMeta listener error", error)
                    return@addSnapshotListener
                }
                if (snapshot == null || !snapshot.exists() || snapshot.metadata.hasPendingWrites()) {
                    return@addSnapshotListener
                }
                val data = snapshot.data ?: return@addSnapshotListener
                launchSessionOp {
                    runSafeSyncOp(uid) {
                        applyRemoteSyncMetaLocked(data)
                        emptyList()
                    }
                }
            }

        topicsListener = userDoc.collection("topics")
            .addSnapshotListener(MetadataChanges.EXCLUDE) { snapshot, error ->
                if (error != null) {
                    Log.w(tag, "Topics listener error", error)
                    return@addSnapshotListener
                }
                if (snapshot == null || snapshot.metadata.hasPendingWrites()) return@addSnapshotListener
                val changedDocs = mutableListOf<Pair<String, Map<String, Any>>>()
                for (change in snapshot.documentChanges) {
                    if (change.type == DocumentChange.Type.ADDED ||
                        change.type == DocumentChange.Type.MODIFIED
                    ) {
                        changedDocs.add(change.document.id to change.document.data)
                    }
                }
                if (changedDocs.isEmpty()) return@addSnapshotListener
                launchSessionOp {
                    runSafeSyncOp(uid) {
                        applyRemoteTopicsLocked(changedDocs)
                        emptyList()
                    }
                }
            }

        statsListener = userDoc.collection("stats")
            .addSnapshotListener(MetadataChanges.EXCLUDE) { snapshot, error ->
                if (error != null) {
                    Log.w(tag, "Stats listener error", error)
                    return@addSnapshotListener
                }
                if (snapshot == null || snapshot.metadata.hasPendingWrites()) return@addSnapshotListener
                val changedDocs = mutableListOf<Pair<String, Map<String, Any>>>()
                val removedDocIds = mutableListOf<String>()
                for (change in snapshot.documentChanges) {
                    when (change.type) {
                        DocumentChange.Type.ADDED,
                        DocumentChange.Type.MODIFIED -> {
                            changedDocs.add(change.document.id to change.document.data)
                        }
                        DocumentChange.Type.REMOVED -> {
                            removedDocIds.add(change.document.id)
                        }
                    }
                }
                if (changedDocs.isEmpty() && removedDocIds.isEmpty()) return@addSnapshotListener
                launchSessionOp {
                    runSafeSyncOp(uid) {
                        for (removedId in removedDocIds) {
                            cloudStatsCache.remove(removedId)
                        }
                        applyRemoteStatsLocked(changedDocs, scheduleMissingSelfPush = true)
                        emptyList()
                    }
                }
            }

        prefsListener = userDoc.collection("prefs").document("portable")
            .addSnapshotListener(MetadataChanges.EXCLUDE) { snapshot, error ->
                if (error != null) {
                    Log.w(tag, "Prefs listener error", error)
                    return@addSnapshotListener
                }
                if (snapshot == null || !snapshot.exists() || snapshot.metadata.hasPendingWrites()) {
                    return@addSnapshotListener
                }
                val data = snapshot.data ?: return@addSnapshotListener
                launchSessionOp {
                    runSafeSyncOp(uid) {
                        applyRemotePrefsLocked(data)
                        emptyList()
                    }
                }
            }
    }

    private suspend fun runSafeSyncOp(uid: String, block: suspend () -> List<Task<Void>>) {
        try {
            val tasks = syncMutex.withLock {
                if (auth.currentUser?.uid != uid) {
                    return@withLock null
                }
                block()
            } ?: return
            if (tasks.isEmpty()) {
                val now = System.currentTimeMillis()
                if (auth.currentUser?.uid == uid) {
                    prefs.edit().putLong(KEY_LAST_SYNC_MS, now).apply()
                    _uiState.update {
                        if (it.isSignedIn) it.copy(status = SyncStatus.Synced(now)) else it
                    }
                }
            } else {
                trackBatchTasks(uid, tasks)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.e(tag, "Sync operation failed", t)
            if (auth.currentUser?.uid == uid) {
                _uiState.update {
                    if (it.isSignedIn) {
                        it.copy(status = SyncStatus.Error(t.localizedMessage ?: "Sync error"))
                    } else {
                        it
                    }
                }
            }
        }
    }

    private fun trackBatchTasks(uid: String, tasks: List<Task<Void>>) {
        Tasks.whenAll(tasks)
            .addOnSuccessListener {
                if (auth.currentUser?.uid == uid) {
                    val now = System.currentTimeMillis()
                    prefs.edit().putLong(KEY_LAST_SYNC_MS, now).apply()
                    _uiState.update {
                        if (it.isSignedIn) it.copy(status = SyncStatus.Synced(now)) else it
                    }
                }
            }
            .addOnFailureListener { err ->
                Log.e(tag, "Batch commit failed", err)
                if (auth.currentUser?.uid == uid) {
                    _uiState.update {
                        if (it.isSignedIn) {
                            it.copy(status = SyncStatus.Error(err.localizedMessage ?: "Sync error"))
                        } else {
                            it
                        }
                    }
                }
            }
    }

    private suspend fun performFullSyncLocked(uid: String): List<Task<Void>> {
        val userDoc = firestore.collection("users").document(uid)
        val commitTasks = mutableListOf<Task<Void>>()

        // 0. Execute any pending stats reset before pulling stats
        commitTasks += performPendingStatsResetLocked(uid)

        // 0b. Pull syncMeta (statsClearedAtMs) before reading stats
        val syncMetaSnap = userDoc.collection("prefs").document("syncMeta").get().await()
        applyRemoteSyncMetaLocked(syncMetaSnap.data)

        // 1. Pull remote topics first, merge, and push local-only / newer topics
        val remoteTopicsSnap = userDoc.collection("topics").get().await()
        val remoteTopics = remoteTopicsSnap.documents.mapNotNull { doc ->
            doc.data?.let { doc.id to it }
        }
        val remoteTopicsByKey = remoteTopics.toMap()
        applyRemoteTopicsLocked(remoteTopics)
        commitTasks += pushAllTopicsLocked(uid, remoteTopicsByKey = remoteTopicsByKey)

        // 2. Pull remote stats, reconcile with local baselines, then push any self deltas
        val remoteStatsSnap = userDoc.collection("stats").get().await()
        val remoteStats = remoteStatsSnap.documents.mapNotNull { doc ->
            doc.data?.let { doc.id to it }
        }
        applyRemoteStatsLocked(remoteStats, scheduleMissingSelfPush = false)

        val pendingOrDeletedKeys = synchronized(pendingLock) {
            pendingStatKeys.toList().also { pendingStatKeys.clear() }
        }
        val allLocalStats = statDao.getAllStatsRaw()
        val keysToPush = (allLocalStats.map { it.date to it.topicId } + pendingOrDeletedKeys).distinct()
        if (keysToPush.isNotEmpty()) {
            commitTasks += pushStatKeysLocked(uid, keysToPush)
        }

        // 3. Portable prefs
        val remotePrefsSnap = userDoc.collection("prefs").document("portable").get().await()
        val remotePrefsData = remotePrefsSnap.data
        if (remotePrefsData != null) {
            applyRemotePrefsLocked(remotePrefsData)
        }
        val localPrefsMs = prefs.getLong(KEY_PREFS_UPDATED_MS, 0L)
        val remotePrefsMs = (remotePrefsData?.get("updatedAtMs") as? Number)?.toLong() ?: 0L
        if (remotePrefsData == null || localPrefsMs > remotePrefsMs) {
            commitTasks += pushPortablePrefsLocked(uid)
        }

        // Clear post-restore marker once the first full sync has reconciled topics & prefs
        if (prefs.contains(KEY_RESTORED_AT_MS)) {
            prefs.edit().remove(KEY_RESTORED_AT_MS).apply()
        }

        return commitTasks
    }

    private suspend fun performPendingStatsResetLocked(uid: String): List<Task<Void>> {
        val pendingResetAtMs = prefs.getLong(KEY_PENDING_STATS_RESET_AT_MS, 0L)
        if (pendingResetAtMs <= 0L) return emptyList()

        val userDoc = firestore.collection("users").document(uid)
        val statsCol = userDoc.collection("stats")
        val remoteStatsSnap = withTimeoutOrNull(NETWORK_AWAIT_TIMEOUT_MS) {
            runCatching { statsCol.get().await() }.getOrNull()
        } ?: runCatching { statsCol.get(Source.CACHE).await() }.getOrNull()

        val docIdsToDelete = buildSet {
            remoteStatsSnap?.documents?.forEach { add(it.id) }
            addAll(cloudStatsCache.keys)
        }

        val ops = mutableListOf<(WriteBatch) -> Unit>()
        for (docId in docIdsToDelete) {
            val docRef = statsCol.document(docId)
            ops.add { batch -> batch.delete(docRef) }
        }
        val effectiveResetMs = maxOf(pendingResetAtMs, prefs.getLong(KEY_STATS_CLEARED_AT_MS, 0L))
        val syncMetaRef = userDoc.collection("prefs").document("syncMeta")
        ops.add { batch -> batch.set(syncMetaRef, mapOf("statsClearedAtMs" to effectiveResetMs)) }

        val tasks = enqueueWriteBatches(ops)
        synchronized(pendingLock) { pendingStatKeys.clear() }
        cloudStatsCache.clear()
        clearAllStatBaselines()
        prefs.edit()
            .putLong(KEY_STATS_CLEARED_AT_MS, effectiveResetMs)
            .remove(KEY_PENDING_STATS_RESET_AT_MS)
            .apply()
        return tasks
    }

    private suspend fun applyRemoteSyncMetaLocked(data: Map<String, Any>?) {
        val remoteClearedMs = (data?.get("statsClearedAtMs") as? Number)?.toLong() ?: 0L
        if (remoteClearedMs <= 0L) return

        val localClearedMs = prefs.getLong(KEY_STATS_CLEARED_AT_MS, 0L)
        val restoredAtMs = prefs.getLong(KEY_RESTORED_AT_MS, 0L)

        if (remoteClearedMs > localClearedMs) {
            if (restoredAtMs <= 0L || remoteClearedMs > restoredAtMs) {
                statDao.clearAll()
                synchronized(pendingLock) { pendingStatKeys.clear() }
                cloudStatsCache.clear()
                clearAllStatBaselines()
            }
            prefs.edit().putLong(KEY_STATS_CLEARED_AT_MS, remoteClearedMs).apply()
        }
    }

    private suspend fun applyRemoteTopicsLocked(remoteDocs: List<Pair<String, Map<String, Any>>>) {
        if (remoteDocs.isEmpty()) return

        val localTopics = topicDao.getAllTopicsList()
        val localByKey = mutableMapOf<String, Topic>()
        for (topic in localTopics) {
            localByKey[resolveTopicKey(topic.id, topic.name)] = topic
        }
        val restoredFloorMs = prefs.getLong(KEY_RESTORED_AT_MS, 0L)
        val insertedTopicKeys = mutableSetOf<String>()

        for ((key, data) in remoteDocs) {
            val deleted = data["deleted"] as? Boolean ?: false
            val remoteUpdatedMs = (data["updatedAtMs"] as? Number)?.toLong() ?: 0L
            val rawName = data["name"] as? String
            val sanitizedName = rawName?.let { SyncMergeLogic.sanitizeTopicName(it) }

            val existing = if (key == "default") {
                topicDao.getTopicById(Topic.DEFAULT_TOPIC_ID)
            } else {
                localByKey[key] ?: sanitizedName?.let { candidateName ->
                    val byName = topicDao.getTopicByName(candidateName)
                    if (byName != null &&
                        byName.id != Topic.DEFAULT_TOPIC_ID &&
                        (knownTopicKeys[byName.id] == null || knownTopicKeys[byName.id] == key)
                    ) {
                        byName
                    } else {
                        null
                    }
                }
            }

            if (deleted) {
                prefs.edit().remove("$PREFIX_TOPIC_DELETED$key").apply()
                if (existing != null && existing.id != Topic.DEFAULT_TOPIC_ID) {
                    val localUpdatedMs = getLocalTopicUpdatedMs(existing.id, restoredFloorMs)
                    if (remoteUpdatedMs > localUpdatedMs) {
                        topicDao.deleteTopic(existing)
                        localByKey.remove(key)
                        removePersistedTopicState(existing.id, key)
                        clearCachedStatsForTopic(key)
                    }
                }
                continue
            }

            if (sanitizedName == null) continue

            val colorValue = (data["colorArgb"] as? Number)?.toLong()
                ?: ComposeColorConverter.fromColor(Color.White)
            val shapeName = data["shape"] as? String ?: TopicShape.COOKIE_7_SIDED.name
            val shape = TopicShape.entries.firstOrNull { it.name == shapeName }
                ?: TopicShape.COOKIE_7_SIDED
            val focusTime = (data["focusTime"] as? Number)?.toLong() ?: 25 * 60 * 1000L
            val shortBreakTime = (data["shortBreakTime"] as? Number)?.toLong() ?: 5 * 60 * 1000L
            val longBreakTime = (data["longBreakTime"] as? Number)?.toLong() ?: 15 * 60 * 1000L
            val sessionLength = ((data["sessionLength"] as? Number)?.toInt() ?: 4).coerceIn(1, 50)
            val autostart = data["autostartNextSession"] as? Boolean ?: false
            val dnd = data["dndEnabled"] as? Boolean ?: false

            if (existing == null) {
                val localDeletedAt = prefs.getLong("$PREFIX_TOPIC_DELETED$key", 0L)
                if (localDeletedAt > 0L && localDeletedAt >= remoteUpdatedMs) {
                    continue
                }
                if (localDeletedAt > 0L) {
                    prefs.edit().remove("$PREFIX_TOPIC_DELETED$key").apply()
                }

                var savedTopic: Topic? = null
                for (attempt in 0 until MAX_NAME_COLLISION_RETRIES) {
                    val existingNames = topicDao.getAllTopicsList().map { it.name }
                    val candidateName = SyncMergeLogic.nextDisambiguatedTopicName(sanitizedName, existingNames)
                    val candidate = Topic(
                        id = 0,
                        name = candidateName,
                        color = ComposeColorConverter.toColor(colorValue),
                        shape = shape,
                        focusTime = focusTime,
                        shortBreakTime = shortBreakTime,
                        longBreakTime = longBreakTime,
                        sessionLength = sessionLength,
                        autostartNextSession = autostart,
                        dndEnabled = dnd
                    )
                    val insertedId = try {
                        topicDao.insertTopic(candidate)
                    } catch (_: SQLiteConstraintException) {
                        -1L
                    } catch (_: SQLiteException) {
                        -1L
                    }
                    if (insertedId > 0L) {
                        savedTopic = candidate.copy(id = insertedId)
                        knownTopicKeys[insertedId] = key
                        addKnownTopicKey(key)
                        prefs.edit()
                            .putString("$PREFIX_TOPIC_KEY$insertedId", key)
                            .putLong("$PREFIX_TOPIC_UPDATED$insertedId", remoteUpdatedMs)
                            .putString("$PREFIX_TOPIC_HASH$insertedId", topicFingerprint(savedTopic))
                            .apply()
                        localByKey[key] = savedTopic
                        insertedTopicKeys.add(key)
                        break
                    }
                }
                if (savedTopic == null) {
                    Log.w(tag, "Failed to insert remote topic $key after collision retries")
                }
            } else {
                knownTopicKeys[existing.id] = key
                addKnownTopicKey(key)
                prefs.edit().putString("$PREFIX_TOPIC_KEY${existing.id}", key).apply()

                val localUpdatedMs = getLocalTopicUpdatedMs(existing.id, restoredFloorMs)
                if (remoteUpdatedMs > localUpdatedMs) {
                    for (attempt in 0 until MAX_NAME_COLLISION_RETRIES) {
                        val otherNames = topicDao.getAllTopicsList()
                            .filter { it.id != existing.id }
                            .map { it.name }
                        val candidateName = SyncMergeLogic.nextDisambiguatedTopicName(sanitizedName, otherNames)
                        val updatedTopic = existing.copy(
                            name = candidateName,
                            color = ComposeColorConverter.toColor(colorValue),
                            shape = shape,
                            focusTime = focusTime,
                            shortBreakTime = shortBreakTime,
                            longBreakTime = longBreakTime,
                            sessionLength = sessionLength,
                            autostartNextSession = autostart,
                            dndEnabled = dnd
                        )
                        val updated = try {
                            topicDao.updateTopic(updatedTopic)
                            true
                        } catch (_: SQLiteConstraintException) {
                            false
                        } catch (_: SQLiteException) {
                            false
                        }
                        if (updated) {
                            prefs.edit()
                                .putLong("$PREFIX_TOPIC_UPDATED${existing.id}", remoteUpdatedMs)
                                .putString("$PREFIX_TOPIC_HASH${existing.id}", topicFingerprint(updatedTopic))
                                .apply()
                            localByKey[key] = updatedTopic
                            break
                        }
                    }
                }
            }
        }

        if (insertedTopicKeys.isNotEmpty()) {
            replayCachedStatsForTopicsLocked(insertedTopicKeys)
        }
    }

    private suspend fun pushAllTopicsLocked(
        uid: String,
        remoteTopicsByKey: Map<String, Map<String, Any>>? = null
    ): List<Task<Void>> {
        syncLocalTopicMetadataLocked()

        val topicsCol = firestore.collection("users").document(uid).collection("topics")
        val statsCol = firestore.collection("users").document(uid).collection("stats")
        val localTopics = topicDao.getAllTopicsList()
        val now = System.currentTimeMillis()
        val activeKeys = mutableSetOf<String>()
        val ops = mutableListOf<(WriteBatch) -> Unit>()

        for (topic in localTopics) {
            val key = resolveTopicKey(topic.id, topic.name)
            activeKeys.add(key)

            val sanitizedName = SyncMergeLogic.sanitizeTopicName(topic.name) ?: "Topic"
            val localUpdatedMs = prefs.getLong("$PREFIX_TOPIC_UPDATED${topic.id}", now)
            val remoteData = remoteTopicsByKey?.get(key)
            val remoteDeleted = remoteData?.get("deleted") as? Boolean ?: false
            val remoteUpdatedMs = (remoteData?.get("updatedAtMs") as? Number)?.toLong() ?: 0L

            if (remoteData != null && !remoteDeleted && localUpdatedMs <= remoteUpdatedMs) {
                continue
            }

            val payload = mapOf(
                "name" to sanitizedName,
                "colorArgb" to ComposeColorConverter.fromColor(topic.color),
                "shape" to topic.shape.name,
                "focusTime" to topic.focusTime,
                "shortBreakTime" to topic.shortBreakTime,
                "longBreakTime" to topic.longBreakTime,
                "sessionLength" to topic.sessionLength,
                "autostartNextSession" to topic.autostartNextSession,
                "dndEnabled" to topic.dndEnabled,
                "updatedAtMs" to localUpdatedMs,
                "deleted" to false
            )
            val docRef = topicsCol.document(key)
            ops.add { batch -> batch.set(docRef, payload) }
        }

        // Tombstone any previously known non-default topic that was deleted locally
        val knownToCheck = buildSet {
            remoteTopicsByKey?.keys?.let { addAll(it) }
            addAll(getKnownTopicKeys())
        }
        for (remoteKey in knownToCheck) {
            if (remoteKey == "default" || remoteKey in activeKeys) continue

            val remoteData = remoteTopicsByKey?.get(remoteKey)
            val remoteDeleted = remoteData?.get("deleted") as? Boolean ?: false
            val remoteUpdatedMs = (remoteData?.get("updatedAtMs") as? Number)?.toLong() ?: 0L
            val deletedAtMs = prefs.getLong("$PREFIX_TOPIC_DELETED$remoteKey", now)

            if (remoteData == null || !remoteDeleted || deletedAtMs > remoteUpdatedMs) {
                val docRef = topicsCol.document(remoteKey)
                val tombstone = mapOf("deleted" to true, "updatedAtMs" to deletedAtMs)
                ops.add { batch -> batch.set(docRef, tombstone, SetOptions.merge()) }
            }

            // Clean up selfDeviceId's slice in cached stats for deleted topic to avoid resurrection
            for ((dateStr, topicMap) in cloudStatsCache) {
                val devices = topicMap[remoteKey] ?: continue
                if (selfDeviceId in devices) {
                    val docRef = statsCol.document(dateStr)
                    val cleanupPayload = mapOf(
                        "topics" to mapOf(
                            remoteKey to mapOf(
                                "devices" to mapOf(selfDeviceId to FieldValue.delete())
                            )
                        ),
                        "updatedAtMs" to now
                    )
                    ops.add { batch -> batch.set(docRef, cleanupPayload, SetOptions.merge()) }
                }
            }
            clearCachedStatsForTopic(remoteKey)
        }

        return enqueueWriteBatches(ops)
    }

    private fun cacheRemoteStats(remoteDocs: List<Pair<String, Map<String, Any>>>) {
        val statsClearedAtMs = prefs.getLong(KEY_STATS_CLEARED_AT_MS, 0L)
        for ((dateStr, data) in remoteDocs) {
            val docUpdatedAtMs = (data["updatedAtMs"] as? Number)?.toLong() ?: 0L
            if (statsClearedAtMs > 0L && docUpdatedAtMs <= statsClearedAtMs) {
                cloudStatsCache.remove(dateStr)
                continue
            }
            val topicsRaw = data["topics"] as? Map<*, *> ?: continue
            val topicMap = cloudStatsCache.getOrPut(dateStr) { mutableMapOf() }
            for ((topicKeyAny, topicEntryAny) in topicsRaw) {
                val topicKey = topicKeyAny as? String ?: continue
                val topicEntry = topicEntryAny as? Map<*, *> ?: continue
                val devicesRaw = topicEntry["devices"] as? Map<*, *> ?: continue
                val parsedDevices = mutableMapOf<String, StatSlice>()
                for ((devIdAny, sliceAny) in devicesRaw) {
                    val devId = devIdAny as? String ?: continue
                    val sliceMap = sliceAny as? Map<*, *> ?: continue
                    parsedDevices[devId] = StatSlice(
                        q1 = (sliceMap["q1"] as? Number)?.toLong() ?: 0L,
                        q2 = (sliceMap["q2"] as? Number)?.toLong() ?: 0L,
                        q3 = (sliceMap["q3"] as? Number)?.toLong() ?: 0L,
                        q4 = (sliceMap["q4"] as? Number)?.toLong() ?: 0L,
                        breakTime = (sliceMap["breakTime"] as? Number)?.toLong() ?: 0L
                    ).coerceNonNegative()
                }
                topicMap[topicKey] = parsedDevices
            }
        }
    }

    private suspend fun applyRemoteStatsLocked(
        remoteDocs: List<Pair<String, Map<String, Any>>>,
        scheduleMissingSelfPush: Boolean
    ) {
        if (remoteDocs.isEmpty()) return
        cacheRemoteStats(remoteDocs)
        if (prefs.getLong(KEY_PENDING_STATS_RESET_AT_MS, 0L) > 0L) return

        val statsClearedAtMs = prefs.getLong(KEY_STATS_CLEARED_AT_MS, 0L)
        val validDates = remoteDocs.mapNotNull { (dateStr, data) ->
            val docUpdatedAtMs = (data["updatedAtMs"] as? Number)?.toLong() ?: 0L
            if (statsClearedAtMs > 0L && docUpdatedAtMs <= statsClearedAtMs) null else dateStr
        }.distinct()

        applyCachedStatsForDatesLocked(
            dateStrings = validDates,
            topicFilter = null,
            scheduleMissingSelfPush = scheduleMissingSelfPush
        )
    }

    private suspend fun replayCachedStatsForTopicsLocked(topicKeys: Set<String>) {
        if (topicKeys.isEmpty() || cloudStatsCache.isEmpty()) return
        if (prefs.getLong(KEY_PENDING_STATS_RESET_AT_MS, 0L) > 0L) return
        applyCachedStatsForDatesLocked(
            dateStrings = cloudStatsCache.keys.toList(),
            topicFilter = topicKeys,
            scheduleMissingSelfPush = true
        )
    }

    private suspend fun applyCachedStatsForDatesLocked(
        dateStrings: List<String>,
        topicFilter: Set<String>?,
        scheduleMissingSelfPush: Boolean
    ) {
        if (dateStrings.isEmpty()) return

        val topicsByKey = topicDao.getAllTopicsList()
            .associateBy { resolveTopicKey(it.id, it.name) }
        val prefsEditor = prefs.edit()
        var shouldSchedulePush = false

        for (dateStr in dateStrings) {
            val date = runCatching { LocalDate.parse(dateStr) }.getOrNull() ?: continue
            val topicEntries = cloudStatsCache[dateStr] ?: continue

            for ((topicKey, devices) in topicEntries) {
                if (topicFilter != null && topicKey !in topicFilter) continue

                val localTopic = if (topicKey == "default") {
                    topicsByKey["default"] ?: topicDao.getTopicById(Topic.DEFAULT_TOPIC_ID)
                } else {
                    topicsByKey[topicKey]
                } ?: continue

                val currentLocal = statDao.getStatForTopic(date, localTopic.id)
                val localTotal = currentLocal?.toStatSlice() ?: StatSlice()
                val baselineSelf = getBaselineSelf(dateStr, topicKey)
                val lastAppliedOther = getLastAppliedOther(dateStr, topicKey)

                val (targetSelf, remoteOther, targetRoom) = SyncMergeLogic.reconcileStatSlices(
                    localTotal = localTotal,
                    baselineSelf = baselineSelf,
                    lastAppliedOther = lastAppliedOther,
                    remoteDevices = devices,
                    selfDeviceId = selfDeviceId
                )

                if (!targetRoom.isZero()) {
                    val target = Stat(
                        date = date,
                        topicId = localTopic.id,
                        focusTimeQ1 = targetRoom.q1,
                        focusTimeQ2 = targetRoom.q2,
                        focusTimeQ3 = targetRoom.q3,
                        focusTimeQ4 = targetRoom.q4,
                        breakTime = targetRoom.breakTime
                    )
                    if (currentLocal != target) {
                        statDao.replaceStat(target)
                    }
                }

                writeStatBaselines(prefsEditor, dateStr, topicKey, targetSelf, remoteOther)

                if (scheduleMissingSelfPush &&
                    targetSelf != (devices[selfDeviceId] ?: StatSlice()) &&
                    !targetSelf.isZero()
                ) {
                    synchronized(pendingLock) {
                        pendingStatKeys.add(date to localTopic.id)
                    }
                    shouldSchedulePush = true
                }
            }
        }
        prefsEditor.apply()

        if (shouldSchedulePush && auth.currentUser != null) {
            scheduleStatPush()
        }
    }

    private suspend fun pushStatKeysLocked(
        uid: String,
        keys: List<Pair<LocalDate, Long>>
    ): List<Task<Void>> {
        if (prefs.getLong(KEY_PENDING_STATS_RESET_AT_MS, 0L) > 0L) return emptyList()

        val topicsById = topicDao.getAllTopicsList().associateBy { it.id }
        val statsCol = firestore.collection("users").document(uid).collection("stats")
        val now = System.currentTimeMillis()
        val ops = mutableListOf<(WriteBatch) -> Unit>()
        val prefsEditor = prefs.edit()

        val groupedByDate = keys.distinct().groupBy { it.first }
        for ((date, dateKeys) in groupedByDate) {
            val dateStr = date.toString()
            val topicsPayload = mutableMapOf<String, Any>()

            for ((_, topicId) in dateKeys) {
                val topic = topicsById[topicId]
                if (topic == null) {
                    val deletedKey = deletedTopicKeysById[topicId] ?: continue
                    val devicesMap = cloudStatsCache[dateStr]?.get(deletedKey)
                    if (devicesMap != null && selfDeviceId in devicesMap) {
                        topicsPayload[deletedKey] = mapOf(
                            "devices" to mapOf(selfDeviceId to FieldValue.delete())
                        )
                        val updatedDevices = devicesMap.toMutableMap().apply { remove(selfDeviceId) }
                        cloudStatsCache[dateStr]?.set(deletedKey, updatedDevices)
                    }
                    writeStatBaselines(prefsEditor, dateStr, deletedKey, StatSlice(), StatSlice())
                    continue
                }

                val topicKey = resolveTopicKey(topic.id, topic.name)
                val localStat = statDao.getStatForTopic(date, topicId)
                val localTotal = localStat?.toStatSlice() ?: StatSlice()
                val devicesMap = cloudStatsCache[dateStr]?.get(topicKey) ?: emptyMap()
                val baselineSelf = getBaselineSelf(dateStr, topicKey)
                val lastAppliedOther = getLastAppliedOther(dateStr, topicKey)

                val (targetSelf, remoteOther, targetRoom) = SyncMergeLogic.reconcileStatSlices(
                    localTotal = localTotal,
                    baselineSelf = baselineSelf,
                    lastAppliedOther = lastAppliedOther,
                    remoteDevices = devicesMap,
                    selfDeviceId = selfDeviceId
                )

                if (!targetRoom.isZero() && targetRoom != localTotal) {
                    statDao.replaceStat(
                        Stat(
                            date = date,
                            topicId = topic.id,
                            focusTimeQ1 = targetRoom.q1,
                            focusTimeQ2 = targetRoom.q2,
                            focusTimeQ3 = targetRoom.q3,
                            focusTimeQ4 = targetRoom.q4,
                            breakTime = targetRoom.breakTime
                        )
                    )
                }

                writeStatBaselines(prefsEditor, dateStr, topicKey, targetSelf, remoteOther)

                val remoteSelf = devicesMap[selfDeviceId]
                if (targetSelf == remoteSelf || (remoteSelf == null && targetSelf.isZero())) {
                    continue
                }

                val sliceMap = mapOf(
                    "q1" to targetSelf.q1,
                    "q2" to targetSelf.q2,
                    "q3" to targetSelf.q3,
                    "q4" to targetSelf.q4,
                    "breakTime" to targetSelf.breakTime
                )
                topicsPayload[topicKey] = mapOf(
                    "devices" to mapOf(selfDeviceId to sliceMap)
                )

                val updatedDevices = devicesMap.toMutableMap().apply {
                    put(selfDeviceId, targetSelf)
                }
                cloudStatsCache.getOrPut(dateStr) { mutableMapOf() }[topicKey] = updatedDevices
            }

            if (topicsPayload.isNotEmpty()) {
                val docRef = statsCol.document(dateStr)
                val payload = mapOf(
                    "topics" to topicsPayload,
                    "updatedAtMs" to now
                )
                ops.add { batch -> batch.set(docRef, payload, SetOptions.merge()) }
            }
        }

        prefsEditor.apply()
        return enqueueWriteBatches(ops)
    }

    private suspend fun applyRemotePrefsLocked(data: Map<String, Any>) {
        val remoteUpdatedMs = (data["updatedAtMs"] as? Number)?.toLong() ?: return
        val localUpdatedMs = prefs.getLong(KEY_PREFS_UPDATED_MS, 0L)
        if (remoteUpdatedMs <= localUpdatedMs) return

        for (key in SyncConstants.PORTABLE_INT_PREF_KEYS) {
            val value = (data[key] as? Number)?.toLong() ?: continue
            preferenceDao.insertIntPreference(IntPreference(key, value))
        }
        for (key in SyncConstants.PORTABLE_BOOLEAN_PREF_KEYS) {
            val value = data[key] as? Boolean ?: continue
            preferenceDao.insertBooleanPreference(BooleanPreference(key, value))
        }
        for (key in SyncConstants.PORTABLE_STRING_PREF_KEYS) {
            val value = data[key] as? String ?: continue
            preferenceDao.insertStringPreference(StringPreference(key, value))
        }
        prefs.edit().putLong(KEY_PREFS_UPDATED_MS, remoteUpdatedMs).apply()
        _remotePrefsVersion.tryEmit(remoteUpdatedMs)
    }

    private suspend fun pushPortablePrefsLocked(uid: String): List<Task<Void>> {
        val now = maxOf(System.currentTimeMillis(), prefs.getLong(KEY_PREFS_UPDATED_MS, 0L))
        val payload = mutableMapOf<String, Any>("updatedAtMs" to now)

        for (pref in preferenceDao.getAllIntPreferences()) {
            if (pref.key in SyncConstants.PORTABLE_INT_PREF_KEYS) {
                payload[pref.key] = pref.value
            }
        }
        for (pref in preferenceDao.getAllBooleanPreferences()) {
            if (pref.key in SyncConstants.PORTABLE_BOOLEAN_PREF_KEYS) {
                payload[pref.key] = pref.value
            }
        }
        for (pref in preferenceDao.getAllStringPreferences()) {
            if (pref.key in SyncConstants.PORTABLE_STRING_PREF_KEYS) {
                payload[pref.key] = pref.value
            }
        }

        val docRef = firestore.collection("users").document(uid)
            .collection("prefs").document("portable")
        prefs.edit().putLong(KEY_PREFS_UPDATED_MS, now).apply()
        return enqueueWriteBatches(
            listOf { batch -> batch.set(docRef, payload, SetOptions.merge()) }
        )
    }

    private fun enqueueWriteBatches(ops: List<(WriteBatch) -> Unit>): List<Task<Void>> {
        if (ops.isEmpty()) return emptyList()
        return ops.chunked(MAX_BATCH_OPS).map { chunk ->
            val batch = firestore.batch()
            for (op in chunk) op(batch)
            batch.commit()
        }
    }

    private suspend fun syncLocalTopicMetadataLocked() {
        val localTopics = topicDao.getAllTopicsList()
        val now = System.currentTimeMillis()
        val activeIds = localTopics.mapTo(HashSet()) { it.id }
        val editor = prefs.edit()

        for (topic in localTopics) {
            val key = resolveTopicKey(topic.id, topic.name)
            val fingerprint = topicFingerprint(topic)
            val prevHash = prefs.getString("$PREFIX_TOPIC_HASH${topic.id}", null)
            val prevUpdated = prefs.getLong("$PREFIX_TOPIC_UPDATED${topic.id}", 0L)
            if (prevHash != fingerprint || prevUpdated == 0L) {
                editor.putString("$PREFIX_TOPIC_HASH${topic.id}", fingerprint)
                editor.putLong("$PREFIX_TOPIC_UPDATED${topic.id}", now)
            }
            editor.remove("$PREFIX_TOPIC_DELETED$key")
        }

        // Detect locally deleted topics whose keys were previously tracked
        val staleIds = knownTopicKeys.keys.filter { it !in activeIds && it != Topic.DEFAULT_TOPIC_ID }
        for (staleId in staleIds) {
            val oldKey = knownTopicKeys.remove(staleId)
            if (oldKey != null) {
                deletedTopicKeysById[staleId] = oldKey
                editor.putLong("$PREFIX_TOPIC_DELETED$oldKey", now)
            }
            editor.remove("$PREFIX_TOPIC_KEY$staleId")
            editor.remove("$PREFIX_TOPIC_UPDATED$staleId")
            editor.remove("$PREFIX_TOPIC_HASH$staleId")
        }

        editor.apply()
    }

    private fun loadPersistedTopicKeys() {
        val allEntries = prefs.all
        for ((key, value) in allEntries) {
            if (key.startsWith(PREFIX_TOPIC_KEY) && value is String) {
                val id = key.removePrefix(PREFIX_TOPIC_KEY).toLongOrNull() ?: continue
                knownTopicKeys[id] = value
            }
        }
    }

    private fun resolveTopicKey(topicId: Long, topicName: String): String {
        if (topicId == Topic.DEFAULT_TOPIC_ID) return "default"
        knownTopicKeys[topicId]?.let { return it }
        prefs.getString("$PREFIX_TOPIC_KEY$topicId", null)?.let { saved ->
            knownTopicKeys[topicId] = saved
            addKnownTopicKey(saved)
            return saved
        }
        var candidate = SyncMergeLogic.legacyTopicKey(topicId, topicName)
        val usedByOther = knownTopicKeys.any { (otherId, otherKey) ->
            otherId != topicId && otherKey == candidate
        }
        if (usedByOther) {
            candidate = SyncMergeLogic.uniqueTopicKey(topicName)
        }
        knownTopicKeys[topicId] = candidate
        prefs.edit().putString("$PREFIX_TOPIC_KEY$topicId", candidate).apply()
        addKnownTopicKey(candidate)
        return candidate
    }

    private fun addKnownTopicKey(key: String) {
        if (key == "default") return
        val current = HashSet(prefs.getStringSet(KEY_KNOWN_TOPIC_KEYS, emptySet()) ?: emptySet())
        if (current.add(key)) {
            prefs.edit().putStringSet(KEY_KNOWN_TOPIC_KEYS, current).apply()
        }
    }

    private fun getKnownTopicKeys(): Set<String> =
        (prefs.getStringSet(KEY_KNOWN_TOPIC_KEYS, emptySet()) ?: emptySet()) + knownTopicKeys.values

    private fun removePersistedTopicState(topicId: Long, topicKey: String) {
        knownTopicKeys.remove(topicId)
        val updatedKnown = HashSet(prefs.getStringSet(KEY_KNOWN_TOPIC_KEYS, emptySet()) ?: emptySet())
        updatedKnown.remove(topicKey)
        prefs.edit()
            .remove("$PREFIX_TOPIC_KEY$topicId")
            .remove("$PREFIX_TOPIC_UPDATED$topicId")
            .remove("$PREFIX_TOPIC_HASH$topicId")
            .putStringSet(KEY_KNOWN_TOPIC_KEYS, updatedKnown)
            .apply()
    }

    private fun getLocalTopicUpdatedMs(topicId: Long, restoredFloorMs: Long): Long {
        val specificKey = "$PREFIX_TOPIC_UPDATED$topicId"
        return if (prefs.contains(specificKey)) {
            prefs.getLong(specificKey, 0L)
        } else {
            restoredFloorMs
        }
    }

    private fun topicFingerprint(topic: Topic): String =
        listOf(
            SyncMergeLogic.sanitizeTopicName(topic.name) ?: topic.name,
            ComposeColorConverter.fromColor(topic.color).toString(),
            topic.shape.name,
            topic.focusTime.toString(),
            topic.shortBreakTime.toString(),
            topic.longBreakTime.toString(),
            topic.sessionLength.toString(),
            topic.autostartNextSession.toString(),
            topic.dndEnabled.toString()
        ).joinToString("|")

    private fun getBaselineSelf(dateStr: String, topicKey: String): StatSlice =
        decodeStatSlice(prefs.getString("$PREFIX_BASELINE_SELF${dateStr}_$topicKey", null))

    private fun getLastAppliedOther(dateStr: String, topicKey: String): StatSlice =
        decodeStatSlice(prefs.getString("$PREFIX_BASELINE_OTHER${dateStr}_$topicKey", null))

    private fun writeStatBaselines(
        editor: android.content.SharedPreferences.Editor,
        dateStr: String,
        topicKey: String,
        baselineSelf: StatSlice,
        lastAppliedOther: StatSlice
    ) {
        val selfKey = "$PREFIX_BASELINE_SELF${dateStr}_$topicKey"
        val otherKey = "$PREFIX_BASELINE_OTHER${dateStr}_$topicKey"
        if (baselineSelf.isZero()) editor.remove(selfKey) else editor.putString(selfKey, encodeStatSlice(baselineSelf))
        if (lastAppliedOther.isZero()) editor.remove(otherKey) else editor.putString(otherKey, encodeStatSlice(lastAppliedOther))
    }

    private fun clearAllStatBaselines() {
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith(PREFIX_BASELINE_SELF) || key.startsWith(PREFIX_BASELINE_OTHER)) {
                editor.remove(key)
            }
        }
        editor.apply()
    }

    private fun clearCachedStatsForTopic(topicKey: String) {
        for (topicMap in cloudStatsCache.values) {
            topicMap.remove(topicKey)
        }
        val suffix = "_$topicKey"
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if ((key.startsWith(PREFIX_BASELINE_SELF) || key.startsWith(PREFIX_BASELINE_OTHER)) &&
                key.endsWith(suffix)
            ) {
                editor.remove(key)
            }
        }
        editor.apply()
    }

    private fun encodeStatSlice(slice: StatSlice): String =
        "${slice.q1},${slice.q2},${slice.q3},${slice.q4},${slice.breakTime}"

    private fun decodeStatSlice(raw: String?): StatSlice {
        if (raw.isNullOrBlank()) return StatSlice()
        val parts = raw.split(',')
        if (parts.size != 5) return StatSlice()
        return StatSlice(
            q1 = parts[0].toLongOrNull() ?: 0L,
            q2 = parts[1].toLongOrNull() ?: 0L,
            q3 = parts[2].toLongOrNull() ?: 0L,
            q4 = parts[3].toLongOrNull() ?: 0L,
            breakTime = parts[4].toLongOrNull() ?: 0L
        ).coerceNonNegative()
    }

    private fun Stat.toStatSlice(): StatSlice = StatSlice(
        q1 = focusTimeQ1,
        q2 = focusTimeQ2,
        q3 = focusTimeQ3,
        q4 = focusTimeQ4,
        breakTime = breakTime
    )

    private fun lastSyncOrNull(): Long? =
        prefs.getLong(KEY_LAST_SYNC_MS, 0L).takeIf { it > 0L }

    private companion object {
        const val MAX_BATCH_OPS = 450
        const val MAX_NAME_COLLISION_RETRIES = 5
        const val NETWORK_AWAIT_TIMEOUT_MS = 4_000L

        const val KEY_DEVICE_ID = "device_id"
        const val KEY_LAST_SYNC_MS = "last_sync_ms"
        const val KEY_PREFS_UPDATED_MS = "prefs_updated_ms"
        const val KEY_KNOWN_TOPIC_KEYS = "known_topic_keys"
        const val KEY_PENDING_STATS_RESET_AT_MS = "pending_stats_reset_at_ms"
        const val KEY_STATS_CLEARED_AT_MS = "stats_cleared_at_ms"
        const val KEY_RESTORED_AT_MS = "restored_at_ms"

        const val PREFIX_TOPIC_KEY = "topic_key_"
        const val PREFIX_TOPIC_UPDATED = "topic_updated_"
        const val PREFIX_TOPIC_HASH = "topic_hash_"
        const val PREFIX_TOPIC_DELETED = "topic_deleted_"
        const val PREFIX_BASELINE_SELF = "baseline_self_"
        const val PREFIX_BASELINE_OTHER = "last_applied_other_"
    }
}
