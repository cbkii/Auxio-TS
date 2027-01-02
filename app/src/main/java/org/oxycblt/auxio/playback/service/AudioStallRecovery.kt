/*
 * Copyright (c) 2027 Auxio Project
 * AudioStallRecovery.kt is part of Auxio.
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

import kotlin.math.abs

/**
 * Media3 times continuous playing and buffering separately. Rapid switches can keep clearing both
 * timers even when the output has stopped. Count entries into buffering across READY. Called
 * synchronously on the player looper. No timer or deferred transport command.
 */
internal class AudioStallRecovery {
    enum class Action {
        NONE,
        REPREPARE,
        PAUSE,
    }

    private var firstMs = 0L
    private var lastMs = 0L
    private var anchorMs = 0L
    private var entries = 0
    private var retriedAtMs: Long? = null

    fun interrupt() {
        entries = 0
    }

    fun reset() {
        interrupt()
        retriedAtMs = null
    }

    fun buffering(timeMs: Long, positionMs: Long, eligible: Boolean): Action {
        if (!eligible || positionMs < 0) {
            interrupt()
            return Action.NONE
        }
        if (entries == 0 || timeMs - lastMs !in 0L..500L || abs(positionMs - anchorMs) > 40L) {
            firstMs = timeMs
            anchorMs = positionMs
            entries = 0
        }
        lastMs = timeMs
        entries++
        // The observed cycle was ~120 ms. Require a sustained burst, not isolated underruns.
        if (entries < 8 || timeMs - firstMs < 1_500L) return Action.NONE
        entries = 0
        // Allow another attempt only after ten seconds of media progress or a new user intent.
        retriedAtMs?.let { if (positionMs - it < 10_000L) return Action.PAUSE }
        retriedAtMs = positionMs
        return Action.REPREPARE
    }
}
