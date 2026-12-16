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

import org.nsh07.pomodoro.data.Topic
import java.security.MessageDigest
import java.util.UUID

object SyncConstants {
    const val MAX_TOPIC_NAME_LENGTH = 100

    val PORTABLE_INT_PREF_KEYS = setOf(
        "focus_goal",
        "color_scheme",
        "vibration_on_duration",
        "vibration_off_duration",
        "vibration_amplitude"
    )

    val PORTABLE_BOOLEAN_PREF_KEYS = setOf(
        "alarm_enabled",
        "vibrate_enabled",
        "black_theme",
        "aod_enabled",
        "media_volume_for_alarm",
        "single_progress_bar",
        "secure_aod"
    )

    val PORTABLE_STRING_PREF_KEYS = setOf(
        "theme"
    )

    val ALL_PORTABLE_PREF_KEYS =
        PORTABLE_INT_PREF_KEYS + PORTABLE_BOOLEAN_PREF_KEYS + PORTABLE_STRING_PREF_KEYS
}

data class StatSlice(
    val q1: Long = 0L,
    val q2: Long = 0L,
    val q3: Long = 0L,
    val q4: Long = 0L,
    val breakTime: Long = 0L
) {
    operator fun plus(other: StatSlice): StatSlice = StatSlice(
        q1 = q1 + other.q1,
        q2 = q2 + other.q2,
        q3 = q3 + other.q3,
        q4 = q4 + other.q4,
        breakTime = breakTime + other.breakTime
    )

    operator fun minus(other: StatSlice): StatSlice = StatSlice(
        q1 = (q1 - other.q1).coerceAtLeast(0L),
        q2 = (q2 - other.q2).coerceAtLeast(0L),
        q3 = (q3 - other.q3).coerceAtLeast(0L),
        q4 = (q4 - other.q4).coerceAtLeast(0L),
        breakTime = (breakTime - other.breakTime).coerceAtLeast(0L)
    )

    fun coerceNonNegative(): StatSlice = StatSlice(
        q1 = q1.coerceAtLeast(0L),
        q2 = q2.coerceAtLeast(0L),
        q3 = q3.coerceAtLeast(0L),
        q4 = q4.coerceAtLeast(0L),
        breakTime = breakTime.coerceAtLeast(0L)
    )

    fun isZero(): Boolean =
        q1 == 0L && q2 == 0L && q3 == 0L && q4 == 0L && breakTime == 0L
}

data class ReconciledStatSlices(
    val targetSelf: StatSlice,
    val remoteOther: StatSlice,
    val targetRoom: StatSlice
)

object SyncMergeLogic {
    /**
     * Produces a deterministic, Firestore-safe document/map key for a [Topic] from its name.
     * The built-in default topic always uses `"default"`.
     */
    fun legacyTopicKey(topicId: Long, topicName: String): String {
        if (topicId == Topic.DEFAULT_TOPIC_ID) return "default"
        val normalized = topicName.trim().lowercase()
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        val hex = digest.take(10).joinToString("") { "%02x".format(it) }
        return "t_$hex"
    }

    fun topicKey(topicId: Long, topicName: String): String =
        legacyTopicKey(topicId, topicName)

    /**
     * Generates a collision-free Firestore topic key when another local topic already owns
     * the legacy name-derived key.
     */
    fun uniqueTopicKey(topicName: String): String {
        val base = legacyTopicKey(0L, topicName)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        return "${base}_$suffix"
    }

    /**
     * Trims and caps a topic name to [SyncConstants.MAX_TOPIC_NAME_LENGTH] characters,
     * returning `null` if blank.
     */
    fun sanitizeTopicName(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        return trimmed.take(SyncConstants.MAX_TOPIC_NAME_LENGTH).trim().ifEmpty { null }
    }

    /**
     * Returns [desiredName] if not already present (case-insensitively) in [existingNames],
     * or appends `" (2)"`, `" (3)"`, ... while keeping the result within [maxLength].
     */
    fun nextDisambiguatedTopicName(
        desiredName: String,
        existingNames: Collection<String>,
        maxLength: Int = SyncConstants.MAX_TOPIC_NAME_LENGTH
    ): String {
        val base = desiredName.trim().take(maxLength).trim().ifEmpty { "Topic" }
        val normalizedExisting = existingNames.mapTo(HashSet()) { it.lowercase() }
        if (base.lowercase() !in normalizedExisting) return base

        var suffixIndex = 2
        while (true) {
            val suffix = " ($suffixIndex)"
            val maxBaseLen = (maxLength - suffix.length).coerceAtLeast(1)
            val candidate = base.take(maxBaseLen).trimEnd() + suffix
            if (candidate.lowercase() !in normalizedExisting) return candidate
            suffixIndex++
        }
    }

    fun maxPerField(a: StatSlice, b: StatSlice): StatSlice = StatSlice(
        q1 = maxOf(a.q1, b.q1),
        q2 = maxOf(a.q2, b.q2),
        q3 = maxOf(a.q3, b.q3),
        q4 = maxOf(a.q4, b.q4),
        breakTime = maxOf(a.breakTime, b.breakTime)
    )

    /**
     * Order-independent reconciliation between Room [localTotal], persisted sync baselines
     * ([baselineSelf], [lastAppliedOther]), and current cloud [remoteDevices].
     */
    fun reconcileStatSlices(
        localTotal: StatSlice,
        baselineSelf: StatSlice,
        lastAppliedOther: StatSlice,
        remoteDevices: Map<String, StatSlice>,
        selfDeviceId: String
    ): ReconciledStatSlices {
        val safeSelfBase = baselineSelf.coerceNonNegative()
        val safeOtherBase = lastAppliedOther.coerceNonNegative()
        val remoteSelf = (remoteDevices[selfDeviceId] ?: StatSlice()).coerceNonNegative()
        var remoteOther = StatSlice()
        for ((deviceId, slice) in remoteDevices) {
            if (deviceId != selfDeviceId) {
                remoteOther += slice.coerceNonNegative()
            }
        }
        val localDelta = (localTotal.coerceNonNegative() - (safeSelfBase + safeOtherBase))
            .coerceNonNegative()
        val targetSelf = maxPerField(remoteSelf, safeSelfBase) + localDelta
        val targetRoom = targetSelf + remoteOther
        return ReconciledStatSlices(
            targetSelf = targetSelf,
            remoteOther = remoteOther,
            targetRoom = targetRoom
        )
    }

    /**
     * Sums all devices' slices for a given `(date, topicKey)`.
     */
    fun mergeDeviceSlices(devices: Map<String, StatSlice>): StatSlice {
        var total = StatSlice()
        for (slice in devices.values) {
            total += slice.coerceNonNegative()
        }
        return total
    }

    /**
     * Computes this device's own slice to upload without double-counting contributions
     * previously merged from other devices.
     */
    fun computeLocalDeviceContribution(
        localTotal: StatSlice,
        devicesFromCloud: Map<String, StatSlice>,
        selfDeviceId: String
    ): StatSlice {
        var otherDevicesTotal = StatSlice()
        for ((deviceId, slice) in devicesFromCloud) {
            if (deviceId != selfDeviceId) {
                otherDevicesTotal += slice.coerceNonNegative()
            }
        }
        return localTotal.coerceNonNegative() - otherDevicesTotal
    }
}
