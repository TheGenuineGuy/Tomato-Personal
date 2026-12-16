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

object SyncConstants {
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

    fun isZero(): Boolean =
        q1 == 0L && q2 == 0L && q3 == 0L && q4 == 0L && breakTime == 0L
}

object SyncMergeLogic {
    /**
     * Produces a deterministic, Firestore-safe document/map key for a [Topic].
     * The built-in default topic always uses `"default"`.
     */
    fun topicKey(topicId: Long, topicName: String): String {
        if (topicId == Topic.DEFAULT_TOPIC_ID) return "default"
        val normalized = topicName.trim().lowercase()
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        val hex = digest.take(10).joinToString("") { "%02x".format(it) }
        return "t_$hex"
    }

    /**
     * Sums all devices' slices for a given `(date, topicKey)`.
     */
    fun mergeDeviceSlices(devices: Map<String, StatSlice>): StatSlice {
        var total = StatSlice()
        for (slice in devices.values) {
            total += slice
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
                otherDevicesTotal += slice
            }
        }
        return localTotal - otherDevicesTotal
    }
}
