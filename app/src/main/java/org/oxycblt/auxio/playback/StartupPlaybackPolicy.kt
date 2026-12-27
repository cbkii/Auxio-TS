/*
 * Copyright (c) 2026 Auxio Project
 * StartupPlaybackPolicy.kt is part of Auxio.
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

package org.oxycblt.auxio.playback

import org.oxycblt.auxio.playback.state.DeferredPlayback
import org.oxycblt.musikr.Library

/**
 * Pure policy functions for determining startup playback behavior based on user settings.
 *
 * @author Auxio-TS contributors
 */
object StartupPlaybackPolicy {

    /**
     * Determine the [DeferredPlayback] action for a generic app launch (no explicit intent action).
     *
     * @param autoplayOnLaunch Whether the autoplay-on-launch setting is enabled.
     * @return The appropriate [DeferredPlayback.RestoreState] action.
     */
    fun restoreActionForLaunch(autoplayOnLaunch: Boolean): DeferredPlayback.RestoreState =
        DeferredPlayback.RestoreState(
            startup = true,
            play = autoplayOnLaunch,
            fallback = DeferredPlayback.ShuffleAll(play = autoplayOnLaunch),
        )

    /**
     * Determine the [DeferredPlayback] action for a boot-triggered service start (when Activity
     * launch was blocked by background-start restrictions).
     *
     * @param autoplayOnLaunch Whether the autoplay-on-launch setting is enabled.
     * @return The appropriate [DeferredPlayback.RestoreState] action.
     */
    fun restoreActionForBoot(autoplayOnLaunch: Boolean): DeferredPlayback.RestoreState =
        DeferredPlayback.RestoreState(
            startup = true,
            play = autoplayOnLaunch,
            fallback = DeferredPlayback.ShuffleAll(play = autoplayOnLaunch),
        )

    /** Only a new launcher intent can opt a warm, paused session back into playback. */
    fun restoreActionForReentry(
        autoplayOnLaunch: Boolean,
        immediate: Boolean,
        fromHistory: Boolean,
    ): DeferredPlayback.RestoreState? =
        if (autoplayOnLaunch && immediate && !fromHistory) restoreActionForLaunch(true) else null

    /** An empty service restores paused without choosing arbitrary fallback music. */
    fun restoreActionForBackgroundReady(): DeferredPlayback.RestoreState =
        DeferredPlayback.RestoreState(play = false)

    /** Passive reconnects preserve live playback instead of reloading the persisted queue. */
    fun restoreActionForBackgroundReady(hasCurrentMedia: Boolean): DeferredPlayback.RestoreState? =
        if (hasCurrentMedia) null else restoreActionForBackgroundReady()

    /**
     * Determine whether the Now Playing panel should be opened on cold launch. We don't want to
     * open the panel if this is a first/setup launch where the library is missing/empty, as the
     * setup screen or library loader is more appropriate.
     */
    fun shouldOpenPanelOnLaunch(library: Library?): Boolean {
        return library != null && !library.empty()
    }
}
