/*
 * Copyright (c) 2027 Auxio Project
 * AudioStallRecoveryTest.kt is part of Auxio.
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
import org.junit.Test
import org.oxycblt.auxio.playback.service.AudioStallRecovery.Action

class AudioStallRecoveryTest {
    private val recovery = AudioStallRecovery()

    private fun burst(start: Long, position: Long = 237840L) =
        (0..13)
            .map { recovery.buffering(start + it * 120L, position, true) }
            .filterNot { it == Action.NONE }

    @Test
    fun stalledOutputReopensCurrentItemOnceAndStopsRetrying() {
        // Relative intervals from a TS18 AudioTrack repeatedly pausing with no frames ready.
        val offsets =
            listOf(0, 114, 237, 358, 471, 592, 712, 834, 956, 1077, 1198, 1318, 1440, 1554)
        val actions = offsets.map { recovery.buffering(it.toLong(), 237840L, true) }
        assertEquals(List(13) { Action.NONE } + Action.REPREPARE, actions)
        assertEquals(listOf(Action.PAUSE), burst(3000, 237810))
    }

    @Test
    fun advancingAudioAndOccasionalRebuffersAreLeftAlone() {
        repeat(100) {
            assertEquals(Action.NONE, recovery.buffering(it * 120L, 10000L + it * 20L, true))
        }
        repeat(12) {
            assertEquals(Action.NONE, recovery.buffering(15000L + it * 1500L, 12000, true))
        }
    }

    @Test
    fun ineligiblePlayerCancelsTheBurstAndCannotInitiateRecovery() {
        repeat(13) { recovery.buffering(it * 120L, 1000, true) }
        repeat(40) { assertEquals(Action.NONE, recovery.buffering(1560L + it * 120L, 1000, false)) }
        assertEquals(Action.NONE, recovery.buffering(6360L, 1000, true))
    }

    @Test
    fun newItemOrExplicitSeekDoesNotInheritStallOrRetry() {
        assertEquals(listOf(Action.REPREPARE), burst(0))
        recovery.reset()
        assertEquals(listOf(Action.REPREPARE), burst(2000))
        recovery.reset()
        repeat(13) { recovery.buffering(4000L + it * 120L, 237840L, true) }
        recovery.reset()
        assertEquals(Action.NONE, recovery.buffering(5560L, 237840L, true))
    }

    @Test
    fun laterIndependentStallAfterSustainedProgressCanRecover() {
        assertEquals(listOf(Action.REPREPARE), burst(0))
        assertEquals(listOf(Action.REPREPARE), burst(20000, 253040))
    }

    @Test
    fun zeroIsAValidPlaybackPositionButNegativeIsNot() {
        assertEquals(emptyList<Action>(), burst(0, -1))
        assertEquals(listOf(Action.REPREPARE), burst(2000, 0))
    }

    @Test
    fun temporaryInterruptionDoesNotRenewTheRetryBudget() {
        assertEquals(listOf(Action.REPREPARE), burst(0))
        assertEquals(Action.NONE, recovery.buffering(1780L, 237840L, false))
        assertEquals(listOf(Action.PAUSE), burst(2000))
    }
}
