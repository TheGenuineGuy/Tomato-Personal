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
import android.util.Log
import androidx.compose.ui.graphics.Color
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.firestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlin.concurrent.Volatile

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

    @Volatile
    private var isApplyingRemote = false

    private val pendingStatKeys = mutableSetOf<Pair<LocalDate, Long>>()
    private var statPushJob: Job? = null
    private var topicPushJob: Job? = null
    private var prefPushJob: Job? = null

    private var topicsListener: ListenerRegistration? = null
    private var statsListener: ListenerRegistration? = null
    private var prefsListener: ListenerRegistration? = null

    /** Latest known cloud device slices per `(dateStr, topicKey)` to preserve other devices' contributions. */
    private val cloudStatsCache = mutableMapOf<String, MutableMap<String, Map<String, StatSlice>>>()
    private val knownTopicKeys = mutableMapOf<Long, String>()

    init {
        val currentUser = auth.currentUser
        val lastSync = prefs.getLong(KEY_LAST_SYNC_MS, 0L).takeIf { it > 0L }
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
        } catch (t: Throwable) {
            Log.e(tag, "Google Sign-In failed", t)
            _uiState.update {
                it.copy(status = SyncStatus.Error(t.localizedMessage ?: "Sign-in failed"))
            }
            Result.failure(t)
        }
    }

    override suspend fun signOut() {
        stopListeners()
        statPushJob?.cancel()
        topicPushJob?.cancel()
        prefPushJob?.cancel()
        synchronized(pendingLock) { pendingStatKeys.clear() }
        cloudStatsCache.clear()
        knownTopicKeys.clear()

        try {
            CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
        } catch (t: Throwable) {
            Log.w(tag, "ClearCredentialState warning", t)
        }
        auth.signOut()
        prefs.edit().remove(KEY_LAST_SYNC_MS).remove(KEY_PREFS_UPDATED_MS).apply()
        _uiState.value = CloudSyncUiState(
            isSupported = true,
            isSignedIn = false,
            email = null,
            status = SyncStatus.SignedOut
        )
    }

    override suspend fun syncNow(): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.failure(IllegalStateException("Not signed in"))
        _uiState.update { it.copy(status = SyncStatus.Syncing) }
        return try {
            syncMutex.withLock {
                performFullSyncLocked(uid)
            }
            val now = System.currentTimeMillis()
            prefs.edit().putLong(KEY_LAST_SYNC_MS, now).apply()
            _uiState.update { it.copy(status = SyncStatus.Synced(now)) }
            Result.success(Unit)
        } catch (t: Throwable) {
            Log.e(tag, "Sync failed", t)
            _uiState.update { it.copy(status = SyncStatus.Error(t.localizedMessage ?: "Sync failed")) }
            Result.failure(t)
        }
    }

    override fun notifyLocalStatChanged(date: LocalDate, topicId: Long) {
        if (isApplyingRemote || auth.currentUser == null) return
        synchronized(pendingLock) {
            pendingStatKeys.add(date to topicId)
        }
        statPushJob?.cancel()
        statPushJob = scope.launch {
            delay(2_000L)
            val uid = auth.currentUser?.uid ?: return@launch
            val batch = synchronized(pendingLock) {
                pendingStatKeys.toList().also { pendingStatKeys.clear() }
            }
            if (batch.isEmpty()) return@launch
            runSafeSyncOp {
                pushStatKeysLocked(uid, batch)
            }
        }
    }

    override fun notifyLocalTopicsChanged() {
        if (isApplyingRemote || auth.currentUser == null) return
        topicPushJob?.cancel()
        topicPushJob = scope.launch {
            delay(500L)
            val uid = auth.currentUser?.uid ?: return@launch
            runSafeSyncOp {
                pushAllTopicsLocked(uid)
            }
        }
    }

    override fun notifyLocalPrefChanged(key: String) {
        if (isApplyingRemote || auth.currentUser == null) return
        if (key !in SyncConstants.ALL_PORTABLE_PREF_KEYS) return
        prefPushJob?.cancel()
        prefPushJob = scope.launch {
            delay(500L)
            val uid = auth.currentUser?.uid ?: return@launch
            runSafeSyncOp {
                pushPortablePrefsLocked(uid)
            }
        }
    }

    private fun startSession(uid: String, email: String?) {
        stopListeners()
        attachListeners(uid)
        scope.launch {
            syncNow()
        }
        _uiState.update { it.copy(isSignedIn = true, email = email) }
    }

    private fun stopListeners() {
        topicsListener?.remove()
        topicsListener = null
        statsListener?.remove()
        statsListener = null
        prefsListener?.remove()
        prefsListener = null
    }

    private fun attachListeners(uid: String) {
        val userDoc = firestore.collection("users").document(uid)

        topicsListener = userDoc.collection("topics")
            .addSnapshotListener(MetadataChanges.EXCLUDE) { snapshot, error ->
                if (error != null) {
                    Log.w(tag, "Topics listener error", error)
                    return@addSnapshotListener
                }
                if (snapshot == null || snapshot.metadata.hasPendingWrites()) return@addSnapshotListener
                scope.launch {
                    runSafeSyncOp {
                        applyRemoteTopicsLocked(snapshot.documents.mapNotNull { doc ->
                            doc.data?.let { doc.id to it }
                        })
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
                scope.launch {
                    runSafeSyncOp {
                        applyRemoteStatsLocked(snapshot.documents.mapNotNull { doc ->
                            doc.data?.let { doc.id to it }
                        })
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
                scope.launch {
                    runSafeSyncOp {
                        applyRemotePrefsLocked(data)
                    }
                }
            }
    }

    private suspend fun runSafeSyncOp(block: suspend () -> Unit) {
        try {
            syncMutex.withLock {
                block()
            }
            val now = System.currentTimeMillis()
            prefs.edit().putLong(KEY_LAST_SYNC_MS, now).apply()
            if (auth.currentUser != null) {
                _uiState.update { it.copy(status = SyncStatus.Synced(now)) }
            }
        } catch (t: Throwable) {
            Log.e(tag, "Sync operation failed", t)
            if (auth.currentUser != null) {
                _uiState.update {
                    it.copy(status = SyncStatus.Error(t.localizedMessage ?: "Sync error"))
                }
            }
        }
    }

    private suspend fun performFullSyncLocked(uid: String) {
        val userDoc = firestore.collection("users").document(uid)

        // 1. Pull remote topics first, merge, and push any local-only topics
        val remoteTopicsSnap = userDoc.collection("topics").get().await()
        val remoteTopics = remoteTopicsSnap.documents.mapNotNull { doc ->
            doc.data?.let { doc.id to it }
        }
        applyRemoteTopicsLocked(remoteTopics)
        pushAllTopicsLocked(uid, existingRemoteKeys = remoteTopics.map { it.first }.toSet())

        // 2. Pull remote stats first to populate cloudStatsCache, push local contributions, then merge all
        val remoteStatsSnap = userDoc.collection("stats").get().await()
        val remoteStats = remoteStatsSnap.documents.mapNotNull { doc ->
            doc.data?.let { doc.id to it }
        }
        cacheRemoteStats(remoteStats)

        val allLocalStats = statDao.getAllStatsRaw()
        if (allLocalStats.isNotEmpty()) {
            pushStatKeysLocked(
                uid = uid,
                keys = allLocalStats.map { it.date to it.topicId }
            )
        }
        applyRemoteStatsLocked(remoteStats)

        // 3. Portable prefs
        val remotePrefsSnap = userDoc.collection("prefs").document("portable").get().await()
        val remotePrefsData = remotePrefsSnap.data
        if (remotePrefsData != null) {
            applyRemotePrefsLocked(remotePrefsData)
        }
        val localPrefsMs = prefs.getLong(KEY_PREFS_UPDATED_MS, 0L)
        val remotePrefsMs = (remotePrefsData?.get("updatedAtMs") as? Number)?.toLong() ?: 0L
        if (remotePrefsData == null || localPrefsMs > remotePrefsMs) {
            pushPortablePrefsLocked(uid)
        }
    }

    private suspend fun applyRemoteTopicsLocked(remoteDocs: List<Pair<String, Map<String, Any>>>) {
        if (remoteDocs.isEmpty()) return
        isApplyingRemote = true
        try {
            val localTopics = topicDao.getAllTopicsList()
            val localByKey = localTopics.associateBy { SyncMergeLogic.topicKey(it.id, it.name) }

            for ((key, data) in remoteDocs) {
                val deleted = data["deleted"] as? Boolean ?: false
                val name = (data["name"] as? String)?.takeIf { it.isNotBlank() } ?: continue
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

                val existing = if (key == "default") {
                    topicDao.getTopicById(Topic.DEFAULT_TOPIC_ID)
                } else {
                    localByKey[key] ?: topicDao.getTopicByName(name)
                }

                if (deleted) {
                    if (existing != null && existing.id != Topic.DEFAULT_TOPIC_ID) {
                        topicDao.deleteTopic(existing)
                    }
                    continue
                }

                if (existing == null) {
                    val insertedId = topicDao.insertTopic(
                        Topic(
                            id = 0,
                            name = name,
                            color = ComposeColorConverter.toColor(colorValue),
                            shape = shape,
                            focusTime = focusTime,
                            shortBreakTime = shortBreakTime,
                            longBreakTime = longBreakTime,
                            sessionLength = sessionLength,
                            autostartNextSession = autostart,
                            dndEnabled = dnd
                        )
                    )
                    if (insertedId > 0L) knownTopicKeys[insertedId] = key
                } else {
                    knownTopicKeys[existing.id] = key
                    val remoteUpdatedMs = (data["updatedAtMs"] as? Number)?.toLong() ?: 0L
                    val localUpdatedMs = prefs.getLong("topic_updated_${existing.id}", 0L)
                    if (remoteUpdatedMs > localUpdatedMs) {
                        topicDao.updateTopic(
                            existing.copy(
                                name = name,
                                color = ComposeColorConverter.toColor(colorValue),
                                shape = shape,
                                focusTime = focusTime,
                                shortBreakTime = shortBreakTime,
                                longBreakTime = longBreakTime,
                                sessionLength = sessionLength,
                                autostartNextSession = autostart,
                                dndEnabled = dnd
                            )
                        )
                        prefs.edit().putLong("topic_updated_${existing.id}", remoteUpdatedMs).apply()
                    }
                }
            }
        } finally {
            isApplyingRemote = false
        }
    }

    private suspend fun pushAllTopicsLocked(uid: String, existingRemoteKeys: Set<String>? = null) {
        val topicsCol = firestore.collection("users").document(uid).collection("topics")
        val localTopics = topicDao.getAllTopicsList()
        val now = System.currentTimeMillis()
        val activeKeys = mutableSetOf<String>()

        for (topic in localTopics) {
            val key = SyncMergeLogic.topicKey(topic.id, topic.name)
            activeKeys.add(key)
            knownTopicKeys[topic.id] = key
            val payload = mapOf(
                "name" to topic.name,
                "colorArgb" to ComposeColorConverter.fromColor(topic.color),
                "shape" to topic.shape.name,
                "focusTime" to topic.focusTime,
                "shortBreakTime" to topic.shortBreakTime,
                "longBreakTime" to topic.longBreakTime,
                "sessionLength" to topic.sessionLength,
                "autostartNextSession" to topic.autostartNextSession,
                "dndEnabled" to topic.dndEnabled,
                "updatedAtMs" to now,
                "deleted" to false
            )
            topicsCol.document(key).set(payload).await()
            prefs.edit().putLong("topic_updated_${topic.id}", now).apply()
        }

        // Tombstone any previously known non-default topic that was deleted locally
        val knownToCheck = existingRemoteKeys ?: knownTopicKeys.values.toSet()
        for (remoteKey in knownToCheck) {
            if (remoteKey != "default" && remoteKey !in activeKeys) {
                topicsCol.document(remoteKey).set(
                    mapOf("deleted" to true, "updatedAtMs" to now),
                    SetOptions.merge()
                ).await()
            }
        }
    }

    private fun cacheRemoteStats(remoteDocs: List<Pair<String, Map<String, Any>>>) {
        for ((dateStr, data) in remoteDocs) {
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
                    )
                }
                topicMap[topicKey] = parsedDevices
            }
        }
    }

    private suspend fun applyRemoteStatsLocked(remoteDocs: List<Pair<String, Map<String, Any>>>) {
        if (remoteDocs.isEmpty()) return
        cacheRemoteStats(remoteDocs)

        isApplyingRemote = true
        try {
            val topicsByKey = topicDao.getAllTopicsList()
                .associateBy { SyncMergeLogic.topicKey(it.id, it.name) }

            for ((dateStr, _) in remoteDocs) {
                val date = runCatching { LocalDate.parse(dateStr) }.getOrNull() ?: continue
                val topicEntries = cloudStatsCache[dateStr] ?: continue

                for ((topicKey, devices) in topicEntries) {
                    val merged = SyncMergeLogic.mergeDeviceSlices(devices)
                    if (merged.isZero()) continue

                    val localTopic = if (topicKey == "default") {
                        topicsByKey["default"] ?: topicDao.getTopicById(Topic.DEFAULT_TOPIC_ID)
                    } else {
                        topicsByKey[topicKey]
                    } ?: continue

                    val currentLocal = statDao.getStatForTopic(date, localTopic.id)
                    val target = Stat(
                        date = date,
                        topicId = localTopic.id,
                        focusTimeQ1 = merged.q1,
                        focusTimeQ2 = merged.q2,
                        focusTimeQ3 = merged.q3,
                        focusTimeQ4 = merged.q4,
                        breakTime = merged.breakTime
                    )
                    if (currentLocal != target) {
                        statDao.replaceStat(target)
                    }
                }
            }
        } finally {
            isApplyingRemote = false
        }
    }

    private suspend fun pushStatKeysLocked(uid: String, keys: List<Pair<LocalDate, Long>>) {
        val topicsById = topicDao.getAllTopicsList().associateBy { it.id }
        val statsCol = firestore.collection("users").document(uid).collection("stats")
        val now = System.currentTimeMillis()

        val groupedByDate = keys.distinct().groupBy { it.first }
        for ((date, dateKeys) in groupedByDate) {
            val dateStr = date.toString()
            val topicsPayload = mutableMapOf<String, Any>()

            for ((_, topicId) in dateKeys) {
                val topic = topicsById[topicId] ?: continue
                val topicKey = SyncMergeLogic.topicKey(topic.id, topic.name)
                val localStat = statDao.getStatForTopic(date, topicId) ?: continue

                val localTotal = StatSlice(
                    q1 = localStat.focusTimeQ1,
                    q2 = localStat.focusTimeQ2,
                    q3 = localStat.focusTimeQ3,
                    q4 = localStat.focusTimeQ4,
                    breakTime = localStat.breakTime
                )
                val devicesMap = cloudStatsCache[dateStr]?.get(topicKey) ?: emptyMap()
                val contribution = SyncMergeLogic.computeLocalDeviceContribution(
                    localTotal = localTotal,
                    devicesFromCloud = devicesMap,
                    selfDeviceId = selfDeviceId
                )
                if (contribution == devicesMap[selfDeviceId] ||
                    (devicesMap[selfDeviceId] == null && contribution.isZero())
                ) {
                    continue
                }

                val sliceMap = mapOf(
                    "q1" to contribution.q1,
                    "q2" to contribution.q2,
                    "q3" to contribution.q3,
                    "q4" to contribution.q4,
                    "breakTime" to contribution.breakTime
                )
                topicsPayload[topicKey] = mapOf(
                    "devices" to mapOf(selfDeviceId to sliceMap)
                )

                val updatedDevices = devicesMap.toMutableMap().apply {
                    put(selfDeviceId, contribution)
                }
                cloudStatsCache.getOrPut(dateStr) { mutableMapOf() }[topicKey] = updatedDevices
            }

            if (topicsPayload.isNotEmpty()) {
                statsCol.document(dateStr).set(
                    mapOf(
                        "topics" to topicsPayload,
                        "updatedAtMs" to now
                    ),
                    SetOptions.merge()
                ).await()
            }
        }
    }

    private suspend fun applyRemotePrefsLocked(data: Map<String, Any>) {
        val remoteUpdatedMs = (data["updatedAtMs"] as? Number)?.toLong() ?: return
        val localUpdatedMs = prefs.getLong(KEY_PREFS_UPDATED_MS, 0L)
        if (remoteUpdatedMs <= localUpdatedMs) return

        isApplyingRemote = true
        try {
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
        } finally {
            isApplyingRemote = false
        }
    }

    private suspend fun pushPortablePrefsLocked(uid: String) {
        val now = System.currentTimeMillis()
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

        firestore.collection("users").document(uid)
            .collection("prefs").document("portable")
            .set(payload, SetOptions.merge())
            .await()
        prefs.edit().putLong(KEY_PREFS_UPDATED_MS, now).apply()
    }

    private fun lastSyncOrNull(): Long? =
        prefs.getLong(KEY_LAST_SYNC_MS, 0L).takeIf { it > 0L }

    private companion object {
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_LAST_SYNC_MS = "last_sync_ms"
        const val KEY_PREFS_UPDATED_MS = "prefs_updated_ms"
    }
}
