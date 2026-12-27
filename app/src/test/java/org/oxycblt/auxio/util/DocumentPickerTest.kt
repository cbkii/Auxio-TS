/*
 * Copyright (c) 2026 Auxio Project
 * DocumentPickerTest.kt is part of Auxio.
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

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DocumentPickerTest {
    private class Picker(private val failure: RuntimeException? = null) :
        ActivityResultLauncher<String>() {
        val requests = mutableListOf<String>()
        override val contract = ActivityResultContracts.GetContent()

        override fun launch(input: String, options: ActivityOptionsCompat?) {
            requests.add(input)
            failure?.let { throw it }
        }

        override fun unregister() = Unit
    }

    @Test
    fun `unavailable picker returns failure without repeating the request`() {
        val missing: Picker? = null
        assertFalse(missing.tryLaunchPicker("mix.m3u"))
        for (failure in
            listOf(ActivityNotFoundException(), SecurityException(), IllegalStateException())) {
            val picker = Picker(failure)
            assertFalse(picker.tryLaunchPicker("mix.m3u"))
            assertEquals(listOf("mix.m3u"), picker.requests)
        }
    }

    @Test
    fun `working picker receives original input once`() {
        val picker = Picker()
        assertTrue(picker.tryLaunchPicker("audio/x-mpegurl"))
        assertEquals(listOf("audio/x-mpegurl"), picker.requests)
    }

    @Test(expected = CancellationException::class)
    fun `cancellation is not a picker failure`() {
        Picker(CancellationException()).tryLaunchPicker("mix.m3u")
    }
}
