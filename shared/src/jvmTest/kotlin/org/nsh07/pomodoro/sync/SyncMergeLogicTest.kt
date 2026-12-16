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
import kotlin.test.assertNull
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

    @Test
    fun `reconcileStatSlices preserves pre-sign-in local work regardless of pull-vs-push order`() {
        val localOffline = StatSlice(q1 = 1_500_000L, breakTime = 300_000L)
        val cloudFromOther = mapOf(
            "tablet" to StatSlice(q1 = 600_000L, q2 = 900_000L, breakTime = 120_000L)
        )

        // Pull runs first on sign-in (zero baselines)
        val afterPull = SyncMergeLogic.reconcileStatSlices(
            localTotal = localOffline,
            baselineSelf = StatSlice(),
            lastAppliedOther = StatSlice(),
            remoteDevices = cloudFromOther,
            selfDeviceId = "phone"
        )
        assertEquals(localOffline, afterPull.targetSelf)
        assertEquals(StatSlice(q1 = 600_000L, q2 = 900_000L, breakTime = 120_000L), afterPull.remoteOther)
        assertEquals(
            StatSlice(q1 = 2_100_000L, q2 = 900_000L, breakTime = 420_000L),
            afterPull.targetRoom
        )

        // Subsequent push sees updated Room total + persisted baselines -> zero extra delta, keeps phone slice
        val afterPush = SyncMergeLogic.reconcileStatSlices(
            localTotal = afterPull.targetRoom,
            baselineSelf = afterPull.targetSelf,
            lastAppliedOther = afterPull.remoteOther,
            remoteDevices = cloudFromOther,
            selfDeviceId = "phone"
        )
        assertEquals(localOffline, afterPush.targetSelf)
        assertEquals(afterPull.targetRoom, afterPush.targetRoom)
    }

    @Test
    fun `reconcileStatSlices preserves unpushed live timer delta when remote snapshot arrives`() {
        val prevSelf = StatSlice(q1 = 1_000L)
        val prevOther = StatSlice(q2 = 2_000L)
        val unpushedDelta = StatSlice(q3 = 500L)
        val currentRoom = prevSelf + prevOther + unpushedDelta

        val remoteWithNewOther = mapOf(
            "phone" to prevSelf,
            "laptop" to StatSlice(q2 = 2_500L, breakTime = 100L)
        )

        val reconciled = SyncMergeLogic.reconcileStatSlices(
            localTotal = currentRoom,
            baselineSelf = prevSelf,
            lastAppliedOther = prevOther,
            remoteDevices = remoteWithNewOther,
            selfDeviceId = "phone"
        )

        assertEquals(StatSlice(q1 = 1_000L, q3 = 500L), reconciled.targetSelf)
        assertEquals(StatSlice(q2 = 2_500L, breakTime = 100L), reconciled.remoteOther)
        assertEquals(StatSlice(q1 = 1_000L, q2 = 2_500L, q3 = 500L, breakTime = 100L), reconciled.targetRoom)
    }

    @Test
    fun `reconcileStatSlices keeps restored local db stats additive with cloud slices`() {
        val restoredLocal = StatSlice(q1 = 3_000L, breakTime = 600L)
        val cloudDevices = mapOf(
            "phone" to StatSlice(q1 = 1_000L),
            "tablet" to StatSlice(q4 = 4_000L)
        )

        val reconciled = SyncMergeLogic.reconcileStatSlices(
            localTotal = restoredLocal,
            baselineSelf = StatSlice(),
            lastAppliedOther = StatSlice(),
            remoteDevices = cloudDevices,
            selfDeviceId = "phone"
        )

        assertEquals(StatSlice(q1 = 4_000L, breakTime = 600L), reconciled.targetSelf)
        assertEquals(StatSlice(q1 = 4_000L, q4 = 4_000L, breakTime = 600L), reconciled.targetRoom)
    }

    @Test
    fun `sanitizeTopicName trims blanks and caps at 100 characters`() {
        assertNull(SyncMergeLogic.sanitizeTopicName("   "))
        assertEquals("Study", SyncMergeLogic.sanitizeTopicName("  Study  "))

        val longName = "A".repeat(150)
        val sanitized = SyncMergeLogic.sanitizeTopicName(longName)
        assertEquals(SyncConstants.MAX_TOPIC_NAME_LENGTH, sanitized?.length)
    }

    @Test
    fun `nextDisambiguatedTopicName resolves case-insensitive collisions within max length`() {
        assertEquals(
            "Work (2)",
            SyncMergeLogic.nextDisambiguatedTopicName("Work", listOf("work", "Reading"))
        )
        assertEquals(
            "Work (3)",
            SyncMergeLogic.nextDisambiguatedTopicName("Work", listOf("work", "WORK (2)"))
        )

        val maxLenName = "X".repeat(SyncConstants.MAX_TOPIC_NAME_LENGTH)
        val disambiguated = SyncMergeLogic.nextDisambiguatedTopicName(maxLenName, listOf(maxLenName))
        assertTrue(disambiguated.length <= SyncConstants.MAX_TOPIC_NAME_LENGTH)
        assertTrue(disambiguated.endsWith(" (2)"))
    }

    @Test
    fun `uniqueTopicKey produces distinct Firestore-safe keys for recreated names`() {
        val legacyKey = SyncMergeLogic.topicKey(2L, "Work")
        val unique1 = SyncMergeLogic.uniqueTopicKey("Work")
        val unique2 = SyncMergeLogic.uniqueTopicKey("Work")

        assertNotEquals(legacyKey, unique1)
        assertNotEquals(unique1, unique2)
        assertTrue(unique1.startsWith(legacyKey))
        assertTrue(unique1.length <= 128)
    }
}
