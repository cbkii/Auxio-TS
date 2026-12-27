/*
 * Copyright (c) 2026 Auxio Project
 * BootStartupMode.kt is part of Auxio.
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

package org.oxycblt.auxio.headunit

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.oxycblt.auxio.R

enum class BootStartupMode(val persistedValue: String) {
    DISABLED("none"),
    BACKGROUND_READY("background_ready"),
    BACKGROUND_PLAYBACK("background_playback"),
    FULL_PLAYER("open_auxio"),
    FLOATING_CONTROLS_ONLY("floating_only");

    companion object {
        private const val MIGRATED_PLAYBACK = "auxio_boot_playback_resolved"

        fun fromPersisted(value: String?): BootStartupMode? =
            entries.firstOrNull { it.persistedValue == value }

        fun resolve(context: Context): BootStartupMode =
            resolve(
                PreferenceManager.getDefaultSharedPreferences(context.applicationContext),
                context,
            )

        fun resolve(preferences: SharedPreferences, context: Context): BootStartupMode {
            val explicit =
                fromPersisted(
                    preferences.getString(
                        context.getString(R.string.set_key_head_unit_startup_mode),
                        null,
                    )
                )
            if (explicit != null) {
                // Older versions had no playback-only boot option. Resolve the paired opt-in
                // once. A subsequent choice of Do nothing must always win.
                if (explicit != DISABLED || preferences.contains(MIGRATED_PLAYBACK)) return explicit
                val immediate =
                    preferences.getBoolean(
                        context.getString(R.string.set_key_autoplay_on_launch),
                        false,
                    ) &&
                        preferences.getBoolean(
                            context.getString(R.string.set_key_always_play_immediately),
                            false,
                        )
                val migrated = if (immediate) BACKGROUND_PLAYBACK else DISABLED
                persist(preferences, context, migrated)
                return migrated
            }

            val legacy =
                when {
                    !preferences.getBoolean(
                        context.getString(R.string.set_key_autostart_on_boot),
                        false,
                    ) -> DISABLED
                    preferences.getBoolean(
                        context.getString(R.string.set_key_autostart_floating_only),
                        false,
                    ) -> FLOATING_CONTROLS_ONLY
                    else -> FULL_PLAYER
                }
            persist(preferences, context, legacy)
            return legacy
        }

        fun persist(preferences: SharedPreferences, context: Context, mode: BootStartupMode) {
            preferences.edit {
                putBoolean(MIGRATED_PLAYBACK, true)
                putString(
                    context.getString(R.string.set_key_head_unit_startup_mode),
                    mode.persistedValue,
                )
                putBoolean(
                    context.getString(R.string.set_key_autostart_on_boot),
                    mode != DISABLED && mode != BACKGROUND_PLAYBACK,
                )
                putBoolean(
                    context.getString(R.string.set_key_autostart_floating_only),
                    mode == FLOATING_CONTROLS_ONLY,
                )
            }
        }
    }
}
