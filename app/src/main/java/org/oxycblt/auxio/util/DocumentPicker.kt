/*
 * Copyright (c) 2026 Auxio Project
 * DocumentPicker.kt is part of Auxio.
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

package org.oxycblt.auxio.util

import androidx.activity.result.ActivityResultLauncher
import kotlinx.coroutines.CancellationException
import timber.log.Timber as L

/**
 * Keep the failure boundary at dispatch. A null result from a working picker is user cancellation.
 */
internal fun <I> ActivityResultLauncher<I>?.tryLaunchPicker(input: I): Boolean {
    if (this == null) {
        L.w("Document picker unavailable: launcher not registered")
        return false
    }
    return try {
        launch(input)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        // OEM pickers may be missing, disabled, denied or unavailable during recreation.
        L.w(e, "Document picker unavailable")
        false
    }
}
