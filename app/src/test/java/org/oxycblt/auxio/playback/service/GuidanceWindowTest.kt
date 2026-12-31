/*
 * Copyright (c) 2026 Auxio Project
 * GuidanceWindowTest.kt is part of Auxio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.oxycblt.auxio.playback.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidanceWindowTest {
    private val window = GuidanceWindow()

    private fun signal(t: Long, slot: Int = 0, active: Boolean = true) =
        window.signal(slot, t * 1000000, active, t * 1000000)

    private fun gain(t: Long) = window.gain(t, 0.12f)

    @Test
    fun duckAndGuidanceNeverMultiplyOrRestoreBeforeLastEnd() {
        window.focus(0.2f, 50)
        assertTrue(signal(100))
        assertTrue(signal(200, 1))
        window.focus(1f, 250)
        assertTrue(signal(300, 0, false))
        assertEquals(0.12f, gain(400), 0f)
        assertTrue(signal(500, 1, false))
        assertEquals(1f, gain(500), 0f)
    }

    @Test
    fun staleFutureInvalidAndDuplicateSignalsCannotExtendOrEndPlayback() {
        assertTrue(signal(1000))
        assertFalse(signal(900, 0, false))
        assertFalse(signal(1000, 0, false))
        assertFalse(signal(1200, 2))
        assertFalse(window.signal(0, 3000000000L, false, 2000000000L))
        assertFalse(window.signal(0, 1200000000L, true, 3900000000L))
        assertEquals(0.12f, gain(2000), 0f)
        assertEquals(1f, gain(3400), 0f)
    }

    @Test
    fun missingGainAndSenderDeathAreBoundedAndNewPlayerDoesNotInheritState() {
        assertTrue(signal(500))
        window.focus(0.2f, 510)
        assertTrue(signal(1800))
        assertEquals(0.12f, gain(4100), 0f)
        assertEquals(1f, gain(4200), 0f)
        window.focus(0.2f, 5000)
        assertEquals(0.2f, gain(5010), 0f)
        assertEquals(1f, gain(25000), 0f)
        assertEquals(1f, GuidanceWindow().gain(1, 0.12f), 0f)
    }

    @Test
    fun cancellationEndsPairedDuckEvenWithoutGainAndHonoursSurvivingChannel() {
        window.focus(0.2f, 50)
        signal(100)
        signal(200, 1)
        signal(250, 1, false)
        assertEquals(0.12f, gain(260), 0f)
        signal(300, 0, false)
        assertEquals(1f, gain(301), 0f)
        window.focus(0.2f, 350)
        assertTrue(signal(400, 1, false))
        assertEquals(0.2f, gain(410), 0f)
    }

    @Test
    fun unrelatedDuckSurvivesHeartbeatAndCancellation() {
        signal(100)
        window.focus(0.2f, 950)
        signal(1100)
        assertEquals(0.2f, window.gain(1150, 0.4f), 0f)
        signal(1200, 0, false)
        assertEquals(0.2f, gain(1300), 0f)
        window.focus(1f, 1400)
        assertEquals(1f, gain(1400), 0f)
    }

    @Test
    fun missingGainReleasesOnObservedSpeechEndWithRoomForNextPart() {
        window.focus(0.2f, 0)
        assertFalse(window.playback(500, false))
        assertTrue(window.playback(1287, true))
        assertTrue(window.playback(2500, false))
        assertFalse(window.playback(3100, false))
        assertEquals(4000L, window.nextBoundary(3100))
        assertTrue(window.playback(3928, true))
        assertEquals(0.2f, gain(4300), 0f)
        assertTrue(window.playback(5000, false))
        assertEquals(1f, gain(6500), 0f)
        assertFalse(window.playback(7000, true))
    }

    @Test
    fun lateOrUnobservedSpeechCannotShortenAnotherSourceOrOverrideSignedLease() {
        window.focus(0.2f, 0)
        assertFalse(window.playback(4500, true))
        assertFalse(window.playback(5200, false))
        assertEquals(0.2f, gain(18000), 0f)
        window.focus(1f, 19000)
        assertFalse(window.observeFallback(19001))
        window.focus(0.2f, 20000)
        signal(20100)
        assertFalse(window.playback(20300, true))
        assertFalse(window.playback(20400, false))
        signal(20500, 0, false)
        assertEquals(1f, gain(20500), 0f)
    }

    @Test
    fun speechAlreadyActiveAtRegistrationCanRecoverWithoutGain() {
        window.focus(0.2f, 300)
        assertTrue(window.playback(300, true))
        assertFalse(window.playback(450, true))
        assertTrue(window.playback(710, false))
        assertEquals(0.2f, gain(2209), 0f)
        assertEquals(1f, gain(2210), 0f)
    }

    @Test
    fun gainBreaksEarlierOnsetPairing() {
        signal(100)
        window.focus(0.2f, 110)
        window.focus(1f, 150)
        window.focus(0.2f, 180)
        signal(200, 0, false)
        assertEquals(0.2f, gain(201), 0f)
    }
}
