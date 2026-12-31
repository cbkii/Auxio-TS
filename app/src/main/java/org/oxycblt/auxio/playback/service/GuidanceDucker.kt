/*
 * Copyright (c) 2026 Auxio Project
 * GuidanceDucker.kt is part of Auxio.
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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Sole writer of the music player's focus gain. All callbacks run on the player's main looper. */
internal class GuidanceDucker(
    private val context: Context,
    private val player: Player,
    private val handler: Handler,
    private val scope: CoroutineScope,
) : BroadcastReceiver(), Runnable {
    private val window = GuidanceWindow()
    private val verification = Mutex()
    private var stopObservation: (() -> Unit)? = null
    private var registered = false
    private var enabled = false
    private var preference = 0.12f
    private var original: Float? = null
    private var applied = 1f
    private var from = 1f
    private var target = 1f
    private var start = 0L
    private var duration = 0L

    fun attach() {
        if (Build.VERSION.SDK_INT < 28 || registered) return
        try {
            ContextCompat.registerReceiver(
                context,
                this,
                IntentFilter(ACTION),
                PERMISSION,
                handler,
                ContextCompat.RECEIVER_EXPORTED,
            )
            registered = true
        } catch (_: RuntimeException) {
            Log.w(TAG, "focus only")
        }
    }

    fun release() {
        stopObserving()
        handler.removeCallbacks(this)
        enabled = false
        if (registered) {
            registered = false
            context.unregisterReceiver(this)
        }
    }

    // Android checks the sender's signature permission. Verify its declaring package and signing
    // identity too, including on API 29 where a receiver cannot directly inspect the sender UID.
    private fun trustedOwner(): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        val pm = context.packageManager
        val info = pm.getPermissionInfo(PERMISSION, 0)
        return info.packageName == MAPS &&
            info.protection == PermissionInfo.PROTECTION_SIGNATURE &&
            info.protectionFlags == 0 &&
            pm.hasSigningCertificate(MAPS, CERT, PackageManager.CERT_INPUT_SHA256)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!registered || intent.action != ACTION || intent.`package` != context.packageName)
            return
        val slot = intent.getIntExtra("channel", -1)
        val state = intent.getIntExtra("active", -1)
        val stamp = intent.getLongExtra("stamp", 0L)
        if (state !in 0..1 || slot !in 0..1) return
        // Scope is cancelled on release. Recheck the signature off the playback looper
        // instead of retaining a trust result across a package replacement.
        scope.launch {
            verification.withLock {
                val percent = withContext(Dispatchers.IO) { trustedPercent() } ?: return@withLock
                if (
                    !registered ||
                        !window.signal(slot, stamp, state == 1, SystemClock.elapsedRealtimeNanos())
                )
                    return@withLock
                preference = percent / 100f
                if (enabled) run()
            }
        }
    }

    private fun trustedPercent(): Int? =
        try {
            if (!trustedOwner()) null
            else
                PreferenceManager.getDefaultSharedPreferences(context)
                    .getInt("auxio_guidance_percent", 12)
                    .coerceIn(5, 40)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }

    fun acquired() {
        if (enabled) return
        enabled = true
        run()
    }

    fun focus(gain: Float) {
        enabled = true
        stopObserving()
        val now = SystemClock.elapsedRealtime()
        window.focus(gain, now)
        if (Build.VERSION.SDK_INT >= 26 && window.observeFallback(now)) observePlayback()
        run()
    }

    private fun stopObserving() {
        stopObservation?.invoke()
        stopObservation = null
    }

    // Only while an unpaired native duck is outstanding. Android provides an
    // anonymous list of active attributes. Never inspect app IDs or media.
    @RequiresApi(26)
    private fun observePlayback() {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val listener =
            object : AudioManager.AudioPlaybackCallback() {
                var open = true
                var reported = false

                override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                    if (!open || !enabled) return
                    reported = true
                    val speaking =
                        configs.any {
                            it.audioAttributes.usage ==
                                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE &&
                                it.audioAttributes.contentType ==
                                    AudioAttributes.CONTENT_TYPE_SPEECH
                        }
                    if (window.playback(SystemClock.elapsedRealtime(), speaking))
                        this@GuidanceDucker.run()
                }
            }
        try {
            audio.registerAudioPlaybackCallback(listener, handler)
            stopObservation = {
                listener.open = false
                try {
                    audio.unregisterAudioPlaybackCallback(listener)
                } catch (_: RuntimeException) {
                    Log.w(TAG, "playback callback already gone")
                }
            }
            // Registration can follow the first syllable. Seed only if a live callback has
            // not already arrived. A failed snapshot must leave the listener registered.
            handler.post {
                if (listener.open && !listener.reported) {
                    try {
                        listener.onPlaybackConfigChanged(audio.activePlaybackConfigurations)
                    } catch (_: RuntimeException) {
                        Log.w(TAG, "playback snapshot unavailable")
                    }
                }
            }
        } catch (_: RuntimeException) {
            Log.w(TAG, "focus timeout fallback")
        }
    }

    fun reset() {
        stopObserving()
        enabled = false
        handler.removeCallbacks(this)
        window.focus(1f, SystemClock.elapsedRealtime())
        val prior = original
        if (prior != null && player.volume == applied) player.volume = prior
        original = null
        target = 1f
        duration = 0L
    }

    override fun run() {
        handler.removeCallbacks(this)
        if (!enabled) return
        val now = SystemClock.elapsedRealtime()
        if (!window.observeFallback(now)) stopObserving()
        val level = window.gain(now, preference)
        val current = player.volume
        if (original != null && current != applied) {
            // Never write a captured volume over a newer external choice.
            enabled = false
            stopObserving()
            original = null
            target = 1f
            duration = 0L
            return
        }
        if (original == null && level == 1f) return
        val base =
            original
                ?: current.also {
                    original = it
                    applied = it
                }
        val wanted = base * level
        updateTarget(now, current, wanted)
        if (!advanceRamp(now, current)) return
        if (level == 1f) original = null
        else handler.postDelayed(this, (window.nextBoundary(now) - now).coerceAtLeast(1L))
    }

    private fun updateTarget(now: Long, current: Float, wanted: Float) {
        if (wanted != target || (duration == 0L && current != wanted)) {
            from = current
            target = wanted
            val restoring = wanted > current
            start = now + if (restoring) 300L else 0L
            duration = if (restoring) 440L else 80L
            Log.i(TAG, "target=" + (target * 1000).toInt())
        }
    }

    private fun advanceRamp(now: Long, current: Float): Boolean {
        if (now < start) {
            handler.postDelayed(this, start - now)
            return false
        }
        if (duration > 0L) {
            val f = ((now - start).toFloat() / duration).coerceIn(0f, 1f)
            applied = if (f == 1f) target else from + (target - from) * f * f * (3 - 2 * f)
            if (current != applied) player.volume = applied
            if (f < 1f) {
                handler.postDelayed(this, 16L)
                return false
            }
            duration = 0L
            Log.i(TAG, "player=" + (player.volume * 1000).toInt())
        }
        return true
    }

    private companion object {
        const val TAG = "TS18Duck"
        const val MAPS = "app.organicmaps.incar"
        const val PERMISSION = "$MAPS.permission.GUIDANCE"
        const val ACTION = "$MAPS.GUIDANCE_V1"
        val CERT =
            "40ad32351bf55902c617df2351a5761bb5e5462cc2f2ed268503082331139780"
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
    }
}
