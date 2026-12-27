/*
 * Copyright (c) 2026 Auxio Project
 * Ts18LauncherIntegrationMode.kt is part of Auxio.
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

package org.oxycblt.auxio.headunit.topway

import android.content.SharedPreferences
import androidx.core.content.edit
import org.oxycblt.auxio.BuildConfig

enum class Ts18LauncherIntegrationMode {
    Disabled,
    AndroidMediaSessionOnly,
    GenericDofunMedia,
    TopwayBroadcastOnly,
    TopwayCommandOnly,
    TopwayBroadcastAndCommand,
    AutoAllSafePaths,
    DiagnosticsOnly;

    /** Publishes only the observed Topway/TW metadata and progress broadcasts. */
    val sendsTopwayBroadcasts: Boolean
        get() =
            this == TopwayBroadcastOnly ||
                this == TopwayBroadcastAndCommand ||
                this == AutoAllSafePaths

    /**
     * Publishes the public legacy Android media broadcasts used by VLC-compatible consumers.
     *
     * These are deliberately independent from [sendsTopwayBroadcasts]: the generic DoFun lane
     * should not acquire `com.tw.*` traffic merely to expose `com.android.music.*` compatibility.
     */
    val publishesLegacyAndroidMediaBroadcasts: Boolean
        get() = this == GenericDofunMedia || this == AutoAllSafePaths

    val handlesTopwayCommands: Boolean
        get() =
            this == TopwayCommandOnly ||
                this == TopwayBroadcastAndCommand ||
                this == AutoAllSafePaths

    val diagnosticsOnly: Boolean
        get() = this == DiagnosticsOnly

    /** Diagnostics still observes suppressed publications. Other inactive paths do no work. */
    internal val observesTopwayPlayback: Boolean
        get() = sendsTopwayBroadcasts || diagnosticsOnly

    /** Whether the standards-first generic DoFun lane is the sole selected integration mode. */
    val usesGenericDofunProfile: Boolean
        get() = this == GenericDofunMedia

    val isStandardMode: Boolean
        get() = this == AndroidMediaSessionOnly || this == GenericDofunMedia

    /**
     * Whether the canonical playback notification should use the three-action DoFun/VLC profile.
     *
     * `AutoAllSafePaths` is additive: it keeps this public Android presentation while also enabling
     * the separately gated Topway transports.
     */
    val usesGenericDofunNotificationProfile: Boolean
        get() = this == GenericDofunMedia || this == AutoAllSafePaths

    val bindsTopwayCommandService: Boolean
        get() = handlesTopwayCommands || diagnosticsOnly

    companion object {
        const val PREF_KEY = "auxio_ts18_launcher_integration_mode"
        const val STANDARD_PREF_KEY = "auxio_launcher_integration"
        const val PREF_GENERIC_DEFAULT_MIGRATED = "auxio_ts18_launcher_generic_default_migrated_v1"

        /** Pure policy helper retained independently from distributable product flavours. */
        fun defaultFor(topwayProduct: Boolean): Ts18LauncherIntegrationMode =
            if (topwayProduct) GenericDofunMedia else AndroidMediaSessionOnly

        fun default(): Ts18LauncherIntegrationMode = defaultFor(BuildConfig.TOPWAY_COMPAT_ENABLED)

        fun fromPreference(value: String?): Ts18LauncherIntegrationMode =
            entries.firstOrNull { it.name == value } ?: default()

        fun resolveStandardMode(
            prefs: SharedPreferences,
            topwayProduct: Boolean,
        ): Ts18LauncherIntegrationMode =
            resolveStandardMode(prefs, topwayProduct, prefs.getString(PREF_KEY, null))

        private fun resolveStandardMode(
            prefs: SharedPreferences,
            topwayProduct: Boolean,
            legacyName: String?,
        ): Ts18LauncherIntegrationMode {
            val standardName = prefs.getString(STANDARD_PREF_KEY, null)
            val persistedStandard =
                entries
                    .firstOrNull { it.name == standardName }
                    ?.takeIf(Ts18LauncherIntegrationMode::isStandardMode)
            if (persistedStandard != null) return persistedStandard

            val legacyStandard =
                entries
                    .firstOrNull { it.name == legacyName }
                    ?.takeIf(Ts18LauncherIntegrationMode::isStandardMode)
                    ?: defaultFor(topwayProduct)
            val migrationComplete = prefs.getBoolean(PREF_GENERIC_DEFAULT_MIGRATED, false)
            prefs.edit {
                putString(STANDARD_PREF_KEY, legacyStandard.name)
                if (topwayProduct && !migrationComplete) {
                    putBoolean(PREF_GENERIC_DEFAULT_MIGRATED, true)
                }
            }
            return legacyStandard
        }

        fun resolveEffectiveMode(
            prefs: SharedPreferences,
            topwayProduct: Boolean,
        ): Ts18LauncherIntegrationMode {
            val legacyName = prefs.getString(PREF_KEY, null)
            val override =
                entries
                    .firstOrNull { it.name == legacyName }
                    ?.takeUnless(Ts18LauncherIntegrationMode::isStandardMode)
            return override ?: resolveStandardMode(prefs, topwayProduct, legacyName)
        }

        fun persistStandardMode(prefs: SharedPreferences, mode: Ts18LauncherIntegrationMode) {
            require(mode.isStandardMode) { "Mode $mode is not a standard launcher selection" }
            val migrationComplete = prefs.getBoolean(PREF_GENERIC_DEFAULT_MIGRATED, false)
            prefs.edit {
                putString(STANDARD_PREF_KEY, mode.name)
                if (!migrationComplete) {
                    putBoolean(PREF_GENERIC_DEFAULT_MIGRATED, true)
                }
            }
        }

        /**
         * Resolves the one-time default migration without overwriting an explicit selection.
         *
         * Preference provenance was not recorded by older releases, so a persisted
         * [AutoAllSafePaths] value may have been deliberately selected. Only an absent preference
         * is therefore migrated to the new standards-first default; every persisted valid mode is
         * preserved.
         */
        fun migrationDecision(
            persistedValue: String?,
            migrationComplete: Boolean,
            topwayProduct: Boolean,
        ): Ts18LauncherModeMigrationDecision {
            val parsed = entries.firstOrNull { it.name == persistedValue }
            if (!topwayProduct || migrationComplete) {
                return Ts18LauncherModeMigrationDecision(
                    mode = parsed ?: defaultFor(topwayProduct),
                    persistMode = null,
                    markComplete = false,
                )
            }

            val shouldAdoptGenericDefault = parsed == null
            return Ts18LauncherModeMigrationDecision(
                mode = parsed ?: GenericDofunMedia,
                persistMode = if (shouldAdoptGenericDefault) GenericDofunMedia else null,
                markComplete = true,
            )
        }

        /**
         * Resolve and atomically persist the shared migration decision for any runtime entry point.
         */
        fun resolveAndPersist(
            prefs: SharedPreferences,
            topwayProduct: Boolean,
        ): Ts18LauncherModeMigrationDecision {
            val decision =
                migrationDecision(
                    persistedValue = prefs.getString(PREF_KEY, null),
                    migrationComplete = prefs.getBoolean(PREF_GENERIC_DEFAULT_MIGRATED, false),
                    topwayProduct = topwayProduct,
                )
            if (decision.persistMode != null || decision.markComplete) {
                prefs.edit {
                    decision.persistMode?.let { putString(PREF_KEY, it.name) }
                    if (decision.markComplete) putBoolean(PREF_GENERIC_DEFAULT_MIGRATED, true)
                }
            }
            return decision
        }
    }
}

data class Ts18LauncherModeMigrationDecision(
    val mode: Ts18LauncherIntegrationMode,
    val persistMode: Ts18LauncherIntegrationMode?,
    val markComplete: Boolean,
)
