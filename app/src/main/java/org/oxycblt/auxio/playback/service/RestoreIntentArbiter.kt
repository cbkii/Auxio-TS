/*
 * Copyright (c) 2026 Auxio Project
 * RestoreIntentArbiter.kt is part of Auxio.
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

import org.oxycblt.auxio.playback.state.DeferredPlayback

/**
 * Bounded command accumulator for the short interval while a persisted queue is restored.
 *
 * Only the compact user intent is retained: latest play/pause and seek win, skips are folded into a
 * bounded logical delta, and a newer fallback replaces an older one. The restore worker can use
 * [version] to re-check that it is not attaching a stale queue window.
 */
internal class RestoreIntentArbiter(
    private val maxAbsoluteSkip: Int = DEFAULT_MAX_ABSOLUTE_SKIP,
    private val startupAudioAvailable: () -> Boolean = { true },
    private val elapsedMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    data class Snapshot(
        val active: Boolean,
        val play: Boolean,
        val skipDelta: Int,
        val seekPositionMs: Long?,
        val fallback: DeferredPlayback?,
        val version: Long,
        val deadlineElapsedMs: Long? = null,
        val startup: Boolean = false,
    )

    private var active = false
    private var startup = false
    private var play = false
    private var skipDelta = 0
    private var seekPositionMs: Long? = null
    private var fallback: DeferredPlayback? = null
    private var version = 0L
    private var deadlineElapsedMs: Long? = null

    @Synchronized
    fun begin(action: DeferredPlayback.RestoreState): Boolean {
        val started = !active
        if (started) {
            active = true
            skipDelta = 0
            seekPositionMs = null
            fallback = null
            play = false
            deadlineElapsedMs = null
        }
        if (action.play) {
            // A bounded Play joins an unbounded Play that is already owed (boot autoplay, a
            // media key, the app's own button). Its deadline may drop only its own request.
            val unboundedPlayOwed = !started && play && deadlineElapsedMs == null
            startup = action.startup && (!play || startup)
            play = true
            if (!unboundedPlayOwed || action.deadlineElapsedMs == null) {
                deadlineElapsedMs = action.deadlineElapsedMs
                if (deadlineElapsedMs != null) fallback = action.fallback
            }
        }
        if (action.skipDelta != 0) {
            skipDelta =
                (skipDelta.toLong() + action.skipDelta)
                    .coerceIn(-maxAbsoluteSkip.toLong(), maxAbsoluteSkip.toLong())
                    .toInt()
            seekPositionMs = null
        }
        if (action.fallback != null) fallback = action.fallback
        version += 1
        return started
    }

    @Synchronized
    fun updatePlay(playing: Boolean): Boolean {
        if (!active) return false
        startup = false
        play = playing
        deadlineElapsedMs = null // A newer explicit source Play/Pause supersedes the old deadline.
        version += 1
        return true
    }

    @Synchronized
    fun updateSeek(positionMs: Long): Boolean {
        if (!active) return false
        seekPositionMs = positionMs.coerceAtLeast(0L)
        // Seeking is a newer user intent, not permission to upgrade bounded HOME Play to
        // unlimited autoplay. Keep an independently owed unbounded Play unchanged.
        if (deadlineElapsedMs != null) {
            play = false
            deadlineElapsedMs = null
            fallback = null
        }
        version += 1
        return true
    }

    @Synchronized
    fun addSkip(delta: Int): Boolean {
        if (!active) return false
        skipDelta =
            (skipDelta.toLong() + delta)
                .coerceIn(-maxAbsoluteSkip.toLong(), maxAbsoluteSkip.toLong())
                .toInt()
        seekPositionMs = null
        version += 1
        return true
    }

    @Synchronized fun snapshot(): Snapshot = snapshotLocked(play)

    private fun snapshotLocked(allowPlay: Boolean): Snapshot {
        val expired = deadlineElapsedMs?.let { elapsedMs() >= it } == true
        val effectivePlay = allowPlay && !expired
        // Fallback is executed as its own command. It must carry the latest Pause too,
        // including when Pause supersedes a bounded HOME Play during a slow restore.
        val effectiveFallback =
            // The fallback has its own direct playback path and does not carry a decoder
            // deadline. A bounded HOME request must never escape into that unbounded path.
            if (expired || deadlineElapsedMs != null) null
            else
                when (val action = fallback) {
                    is DeferredPlayback.ShuffleAll -> action.copy(play = effectivePlay)
                    is DeferredPlayback.RestoreState -> action.copy(play = effectivePlay)
                    is DeferredPlayback.Open -> if (effectivePlay) action else null
                    null -> null
                }
        return Snapshot(
            active,
            effectivePlay,
            skipDelta,
            seekPositionMs,
            effectiveFallback,
            version,
            deadlineElapsedMs,
            startup,
        )
    }

    @Synchronized
    fun finish(): Snapshot {
        // A call or another player may have started during storage I/O.
        val result = snapshotLocked(play && (!startup || startupAudioAvailable()))
        clearLocked()
        return result
    }

    @Synchronized
    fun cancel(): Boolean {
        if (!active) return false
        clearLocked()
        return true
    }

    private fun clearLocked() {
        active = false
        startup = false
        play = false
        skipDelta = 0
        seekPositionMs = null
        fallback = null
        deadlineElapsedMs = null
        version += 1
    }

    companion object {
        const val DEFAULT_MAX_ABSOLUTE_SKIP = 10_000
    }
}
