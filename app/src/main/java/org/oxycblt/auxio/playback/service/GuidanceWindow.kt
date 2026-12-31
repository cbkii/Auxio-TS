/*
 * Copyright (c) 2026 Auxio Project
 * GuidanceWindow.kt is part of Auxio.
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

/**
 * Two independent Maps sources, on the same boot clock. No persistent state or playback commands.
 */
internal class GuidanceWindow {
    private val latest = LongArray(2)
    private val until = LongArray(2)
    private var nativeUntil = 0L
    private var lastStart = -1000L
    private var nativeStart = -1000L
    private var correlated = false
    private var nativeGain = 1f

    fun focus(gain: Float, now: Long) {
        nativeGain = gain
        // Android does not identify a duck requester. Pair only near the onset, never
        // just because a one-second heartbeat happened to arrive during another duck.
        nativeStart = now
        correlated = gain < 1f && guidanceEnd() > now && now - lastStart <= 500
        nativeUntil = if (gain >= 1f) 0L else if (correlated) guidanceEnd() else now + 20000
    }

    fun signal(slot: Int, stamp: Long, active: Boolean, nowNanos: Long): Boolean {
        if (
            slot !in latest.indices ||
                stamp <= latest[slot] ||
                stamp > nowNanos ||
                nowNanos - stamp >= 2400000000L
        )
            return false
        val now = nowNanos / 1000000
        val issued = stamp / 1000000
        if (active && until[slot] <= now) {
            lastStart = issued
            if (nativeUntil > now && kotlin.math.abs(issued - nativeStart) <= 500) correlated = true
        }
        latest[slot] = stamp
        until[slot] = if (active) stamp / 1000000 + 2400 else 0L
        // A correlated focus event must not hold attenuation indefinitely after a crash.
        // Also shorten it on cancellation without GAIN. An unpaired end cannot clear
        // a newer independent duck from another source.
        if (correlated && nativeUntil > now) nativeUntil = guidanceEnd()
        return true
    }

    private fun guidanceEnd() = maxOf(until[0], until[1])

    fun gain(now: Long, guidance: Float): Float =
        when {
            guidanceEnd() > now && !correlated && nativeUntil > now -> minOf(guidance, nativeGain)
            guidanceEnd() > now -> guidance
            nativeUntil > now -> nativeGain
            else -> 1f
        }

    fun nextBoundary(now: Long): Long {
        val end = guidanceEnd()
        return if (end > now) end else nativeUntil
    }
}
