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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SyncMergeLogicTest {

    @Test
    fun `default topic always maps to default key regardless of rename`() {
        assertEquals("default", SyncMergeLogic.topicKey(Topic.DEFAULT_TOPIC_ID, "Default"))
        assertEquals("default", SyncMergeLogic.topicKey(Topic.DEFAULT_TOPIC_ID, "Anything"))
    }

    @Test
    fun `custom topic keys are case-insensitive and deterministic`() {
        val k1 = SyncMergeLogic.topicKey(2L, "Deep Work")
        val k2 = SyncMergeLogic.topicKey(99L, "  deep work ")
        val k3 = SyncMergeLogic.topicKey(3L, "Reading")

        assertEquals(k1, k2)
        assertNotEquals(k1, k3)
        assertTrue(k1.startsWith("t_"))
        assertTrue(k1.length in 3..128)
    }

    @Test
    fun `fresh device contribution does not double count existing cloud stats`() {
        val cloudDevices = mapOf(
            "old_phone" to StatSlice(q1 = 1_500_000L, breakTime = 300_000L)
        )
        // New phone already pulled old_phone's stats into local Room (so localTotal == 1_500_000)
        val initialContribution = SyncMergeLogic.computeLocalDeviceContribution(
            localTotal = StatSlice(q1 = 1_500_000L, breakTime = 300_000L),
            devicesFromCloud = cloudDevices,
            selfDeviceId = "new_phone"
        )
        assertTrue(initialContribution.isZero())

        // After focusing 25m more in Q2 on new_phone, only that 25m is attributed to new_phone
        val afterNewSession = SyncMergeLogic.computeLocalDeviceContribution(
            localTotal = StatSlice(q1 = 1_500_000L, q2 = 1_500_000L, breakTime = 300_000L),
            devicesFromCloud = cloudDevices,
            selfDeviceId = "new_phone"
        )
        assertEquals(StatSlice(q2 = 1_500_000L), afterNewSession)

        val mergedTotal = SyncMergeLogic.mergeDeviceSlices(
            cloudDevices + ("new_phone" to afterNewSession)
        )
        assertEquals(
            StatSlice(q1 = 1_500_000L, q2 = 1_500_000L, breakTime = 300_000L),
            mergedTotal
        )
    }

    @Test
    fun `portable preference allowlist excludes device-local alarm sound`() {
        assertFalse("alarm_sound" in SyncConstants.ALL_PORTABLE_PREF_KEYS)
        assertTrue("focus_goal" in SyncConstants.PORTABLE_INT_PREF_KEYS)
        assertTrue("theme" in SyncConstants.PORTABLE_STRING_PREF_KEYS)
        assertTrue("black_theme" in SyncConstants.PORTABLE_BOOLEAN_PREF_KEYS)
    }
}
