/*
 * Copyright (c) 2026 Auxio Project
 * BootReceiverTest.kt is part of Auxio.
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

package org.oxycblt.auxio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.oxycblt.auxio.headunit.BootStartupMode
import org.oxycblt.auxio.headunit.overlay.FloatingOnlyStartupCoordinator
import org.oxycblt.auxio.playback.StartupPlaybackPolicy

class BootReceiverTest {
    @Test
    fun backgroundPlaybackStartsOnlyTheService() {
        val route = BootLaunchPolicy.route(BootStartupMode.BACKGROUND_PLAYBACK)
        assertEquals(BootLaunchPolicy.Route.BACKGROUND_PLAYBACK, route)
        assertTrue(BootLaunchPolicy.shouldStartCanonicalServiceDirectly(route))
        assertFalse(BootLaunchPolicy.opensPlayer(route))
        assertTrue(BootLaunchPolicy.opensPlayer(BootLaunchPolicy.Route.FULL_PLAYER))
    }

    @Test
    fun `disabled startup does not launch`() {
        val route = BootLaunchPolicy.route(BootStartupMode.DISABLED)
        assertEquals(BootLaunchPolicy.Route.DISABLED, route)
        assertFalse(BootLaunchPolicy.shouldStartCanonicalService(route))
        assertFalse(BootLaunchPolicy.shouldStartCanonicalServiceDirectly(route))
    }

    @Test
    fun `floating-only startup owns the headless coordinator route`() {
        val route = BootLaunchPolicy.route(BootStartupMode.FLOATING_CONTROLS_ONLY)
        assertEquals(BootLaunchPolicy.Route.FLOATING_CONTROLS_ONLY, route)
        assertTrue(BootLaunchPolicy.shouldStartCanonicalService(route))
        assertFalse(BootLaunchPolicy.shouldStartCanonicalServiceDirectly(route))
    }

    @Test
    fun `full-player startup owns the direct service route`() {
        val route = BootLaunchPolicy.route(BootStartupMode.FULL_PLAYER)
        assertEquals(BootLaunchPolicy.Route.FULL_PLAYER, route)
        assertTrue(BootLaunchPolicy.shouldStartCanonicalService(route))
        assertTrue(BootLaunchPolicy.shouldStartCanonicalServiceDirectly(route))
    }

    @Test
    fun `background-ready startup owns a paused direct service route`() {
        val route = BootLaunchPolicy.route(BootStartupMode.BACKGROUND_READY)
        assertEquals(BootLaunchPolicy.Route.BACKGROUND_READY, route)
        assertTrue(BootLaunchPolicy.shouldStartCanonicalService(route))
        assertTrue(BootLaunchPolicy.shouldStartCanonicalServiceDirectly(route))
        assertFalse(StartupPlaybackPolicy.restoreActionForBackgroundReady().play)
    }

    @Test
    fun `full-player boot keeps service initialisation independent from autoplay`() {
        val route = BootLaunchPolicy.route(BootStartupMode.FULL_PLAYER)
        assertTrue(BootLaunchPolicy.shouldStartCanonicalServiceDirectly(route))
        assertFalse(StartupPlaybackPolicy.restoreActionForBoot(autoplayOnLaunch = false).play)
        assertTrue(StartupPlaybackPolicy.restoreActionForBoot(autoplayOnLaunch = true).play)
    }

    @Test
    fun `headless floating startup requires both boot and floating-only preferences`() {
        assertTrue(
            FloatingOnlyStartupCoordinator.isConfigured(autostartOnBoot = true, floatingOnly = true)
        )
        assertFalse(
            FloatingOnlyStartupCoordinator.isConfigured(
                autostartOnBoot = true,
                floatingOnly = false,
            )
        )
        assertFalse(
            FloatingOnlyStartupCoordinator.isConfigured(
                autostartOnBoot = false,
                floatingOnly = true,
            )
        )
    }
}
