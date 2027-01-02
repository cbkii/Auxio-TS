/*
 * Copyright (c) 2026 Auxio Project
 * PrimitiveTransportOwnerTest.kt is part of Auxio.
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

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.ShuffleOrder
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.oxycblt.auxio.headunit.ts18.RawFastResumeItem
import org.oxycblt.auxio.image.ImageSettings
import org.oxycblt.auxio.music.*
import org.oxycblt.auxio.playback.PlaybackSettings
import org.oxycblt.auxio.playback.persist.*
import org.oxycblt.auxio.playback.replaygain.ReplayGainAudioProcessor
import org.oxycblt.auxio.playback.state.*
import org.oxycblt.musikr.Library
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Actual playback owner; only the player and persistence/platform boundaries are doubles. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class PrimitiveTransportOwnerTest {
    private lateinit var holder: ExoPlaybackStateHolder
    private val items = mutableListOf<MediaItem>()
    private var index = 0
    private var offMainPlayerReads = 0
    private var position = 2300L
    private var gain = 0.8f
    private var playing = true
    private var forwardFocusCommands = false
    private var prepares = 0
    private var stops = 0
    private var replaced = 0
    private var engineRepeat = Player.REPEAT_MODE_OFF
    private var playbackState = Player.STATE_READY
    private var effectId = 7
    private var skipsOnFailure = 0
    private var launchAutoplay = false
    private val fallbackDirections = mutableListOf<Boolean>()
    private var itemReads = 0
    private var shuffleOrder: ShuffleOrder? = null
    private var rememberPause = true
    private var rewindWithPrev = false
    private var descriptor =
        QueueDescriptor(17, 3, 0, 2300, RepeatMode.NONE, ShuffleScope.OFF, 1, 1)
    private var rows = (0..2).map(::item)
    @Volatile private var blockRead = false
    @Volatile private var waiting: Continuation<QueueWindow?>? = null
    private var readEntered = CountDownLatch(1)
    @Volatile private var allQueueReads = 0
    private var library: Library? = null
    private var sourceOutcome: SourceScanOutcome? = null
    private var savedState: PlaybackStateManager.SavedState? = null
    private val legacyStateReads = java.util.concurrent.atomic.AtomicInteger()
    private var rescans = 0
    private var shuffleEnabled = false
    private var rejectReorder = false
    private var reorderCalls = 0
    private var callbackOnTopologyMutation = false
    private var moveAcknowledgements = 0
    private var synchronousCallbacks = 0
    private var publicationsDuringCommit = 0
    private val fastSnapshotWrites = java.util.concurrent.atomic.AtomicInteger()

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        val manager =
            proxy<PlaybackStateManager> { method, args ->
                if (method.name == "play" && args?.lastOrNull() is Boolean) {
                    fallbackDirections.add(args.last() as Boolean)
                }
                if (method.name == "ack" && args?.lastOrNull() is StateAck.Move)
                    moveAcknowledgements++
                if (method.name == "next") {
                    skipsOnFailure++
                    holder.next()
                }
                if (forwardFocusCommands && method.name == "playing") {
                    holder.playing(args!![0] as Boolean)
                }
                if (
                    method.name == "ack" &&
                        this::holder.isInitialized &&
                        ReflectionHelpers.getField<Boolean>(holder, "queueCommitInProgress")
                )
                    publicationsDuringCommit += 1
                defaultValue(method)
            }
        val settings =
            proxy<PlaybackSettings> { method, _ ->
                when (method.name) {
                    "getRememberPause" -> rememberPause
                    "getRewindWithPrev" -> rewindWithPrev
                    "getAutoplayOnLaunch",
                    "getAlwaysPlayImmediately" -> launchAutoplay
                    else -> defaultValue(method)
                }
            }
        val player =
            proxy<ExoPlayer> { method, args ->
                if (Looper.myLooper() != Looper.getMainLooper()) offMainPlayerReads += 1
                when (method.name) {
                    "getVolume" -> gain
                    "setVolume" -> {
                        gain = args!![0] as Float
                        null
                    }
                    "getPlayWhenReady",
                    "isPlaying" -> playing
                    "setPlayWhenReady" -> {
                        playing = args!![0] as Boolean
                        null
                    }
                    "play" -> {
                        playing = true
                        null
                    }
                    "pause" -> {
                        playing = false
                        null
                    }
                    "getCurrentPosition" -> position
                    "getCurrentMediaItemIndex" -> index
                    "getCurrentMediaItem" -> items.getOrNull(index)
                    "hasNextMediaItem" -> index + 1 < items.size
                    "hasPreviousMediaItem" -> index > 0
                    "seekToNext" -> {
                        index += 1
                        position = 0L
                        holder.onMediaItemTransition(
                            items[index],
                            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK,
                        )
                        null
                    }
                    "seekToPreviousMediaItem" -> {
                        index -= 1
                        position = 0L
                        holder.onMediaItemTransition(
                            items[index],
                            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK,
                        )
                        null
                    }
                    "getMediaItemCount" -> items.size
                    "getMediaItemAt" -> {
                        itemReads++
                        items[args!![0] as Int]
                    }
                    "getRepeatMode" -> engineRepeat
                    "setRepeatMode" -> {
                        engineRepeat = args!![0] as Int
                        null
                    }
                    "getPlaybackState" -> playbackState
                    "getAudioSessionId" -> effectId
                    "getCurrentTimeline" -> queueTimeline()
                    "setShuffleOrder" -> {
                        shuffleOrder = args!![0] as ShuffleOrder
                        null
                    }
                    "moveMediaItem" -> {
                        val current = items[index]
                        val moved = items.removeAt(args!![0] as Int)
                        items.add(args[1] as Int, moved)
                        index = items.indexOfFirst { it === current }
                        null
                    }
                    "setMediaItems" -> {
                        items.clear()
                        items.addAll((args!![0] as List<*>).filterIsInstance<MediaItem>())
                        index = args.getOrNull(1) as? Int ?: 0
                        if (args.size == 3) position = args[2] as Long
                        null
                    }
                    "seekTo" -> {
                        val value =
                            if (args!!.size == 2) {
                                index = args[0] as Int
                                args[1] as Long
                            } else args[0] as Long
                        position = if (value == C.TIME_UNSET) 0 else value
                        null
                    }
                    "stop" -> {
                        stops++
                        playbackState = Player.STATE_IDLE
                        null
                    }
                    "prepare" -> {
                        prepares++
                        null
                    }
                    "removeMediaItems" -> {
                        val first = args!![0] as Int
                        val last = args[1] as Int
                        items.subList(first, last).clear()
                        if (index >= last) index -= last - first
                        if (callbackOnTopologyMutation) {
                            synchronousCallbacks += 1
                            holder.onMediaItemTransition(
                                items.getOrNull(index),
                                Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
                            )
                        }
                        null
                    }
                    "addMediaItems" -> {
                        val at = if (args!!.size == 2) args[0] as Int else items.size
                        val added = (args.last() as List<*>).filterIsInstance<MediaItem>()
                        items.addAll(at, added)
                        if (at <= index) index += added.size
                        if (callbackOnTopologyMutation) {
                            synchronousCallbacks += 1
                            holder.onMediaItemTransition(
                                items.getOrNull(index),
                                Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
                            )
                        }
                        null
                    }
                    "replaceMediaItem" -> {
                        replaced++
                        items[args!![0] as Int] = args[1] as MediaItem
                        null
                    }
                    "getShuffleModeEnabled" -> shuffleEnabled
                    "setShuffleModeEnabled" -> {
                        shuffleEnabled = args!![0] as Boolean
                        null
                    }
                    else -> defaultValue(method)
                }
            }
        val persistence =
            proxy<PersistenceRepository> { method, args ->
                when (method.name) {
                    "saveFastResumeSnapshot" -> {
                        fastSnapshotWrites.incrementAndGet()
                        true
                    }
                    "updateQueuePosition" -> true
                    "readAllQueueItems" -> {
                        allQueueReads += 1
                        rows
                    }
                    "reorderQueue" -> {
                        reorderCalls += 1
                        if (rejectReorder) return@proxy null
                        val order = (args!![1] as List<*>).filterIsInstance<Int>()
                        val currentCanonical =
                            rows[descriptor.currentLogicalPosition].canonicalPosition
                        rows =
                            order.mapIndexed { logical, canonical ->
                                rows
                                    .first { it.canonicalPosition == canonical }
                                    .copy(logicalPosition = logical)
                            }
                        descriptor =
                            descriptor.copy(
                                currentLogicalPosition = order.indexOf(currentCanonical),
                                shuffleScope = args[2] as ShuffleScope,
                                revision = descriptor.revision + 1,
                            )
                        descriptor
                    }
                    "readQueueWindowAround" -> {
                        if (blockRead) {
                            blockRead = false
                            @Suppress("UNCHECKED_CAST")
                            waiting = args!!.last() as Continuation<QueueWindow?>
                            readEntered.countDown()
                            COROUTINE_SUSPENDED
                        } else QueueWindow(args!![0] as QueueDescriptor, 0, rows)
                    }
                    "readQueueWindow" -> {
                        val start = args!![1] as Int
                        QueueWindow(
                            args[0] as QueueDescriptor,
                            start,
                            rows.subList(start, args[2] as Int),
                        )
                    }
                    "readState" -> {
                        legacyStateReads.incrementAndGet()
                        savedState
                    }
                    else -> defaultValue(method)
                }
            }
        val readiness = StartupReadinessController()
        holder =
            ExoPlaybackStateHolder(
                context,
                player,
                manager,
                persistence,
                settings,
                proxy<PlaybackCommand.Factory> { method, _ ->
                    if (method.name == "all") proxy<PlaybackCommand>() else defaultValue(method)
                },
                ReplayGainAudioProcessor(manager, settings),
                proxy<MusicRepository> { method, _ ->
                    when (method.name) {
                        "getLibrary" -> library
                        "getLastSourceScanOutcome" -> sourceOutcome
                        "requestIndex" -> {
                            rescans += 1
                            null
                        }
                        else -> defaultValue(method)
                    }
                },
                proxy<ImageSettings>(),
                readiness,
                ConfiguredSourcePolicy(proxy<MusicSettings>()),
                StartupOptionalWorkGate(readiness),
            )
        ReflectionHelpers.setField(holder, "hasAudioFocus", true)
        installWindow(QueueWindow(descriptor, 0, rows))
    }

    @After
    fun tearDown() {
        holder.release()
    }

    private fun focus(event: Int) {
        ReflectionHelpers.getField<AudioManager.OnAudioFocusChangeListener>(
                holder,
                "focusChangeListener",
            )
            .onAudioFocusChange(event)
    }

    @Test
    fun onlySupportedClearFlacOnAndroidTenUsesTheTolerantDecoder() {
        val flac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_FLAC).build()
        val supported = RendererCapabilities.create(C.FORMAT_HANDLED)
        assertTrue(preferFlacExtension(29, flac) { supported })
        assertFalse(
            preferFlacExtension(29, flac) { RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE) }
        )
        assertFalse(preferFlacExtension(30, flac) { error("unexpected decoder probe") })
        val encrypted = flac.buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build()
        assertFalse(preferFlacExtension(29, encrypted) { error("protected") })
        for (mime in listOf(MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_ALAC)) {
            val other = flac.buildUpon().setSampleMimeType(mime).build()
            assertFalse(preferFlacExtension(29, other) { error("non-FLAC") })
        }
    }

    private fun simulateOutputStall() {
        val player = ReflectionHelpers.getField<ExoPlayer>(holder, "player")
        val event =
            Player.Events(FlagSet.Builder().add(Player.EVENT_PLAYBACK_STATE_CHANGED).build())
        val main = shadowOf(Looper.getMainLooper())
        repeat(14) {
            playbackState = Player.STATE_READY
            holder.onEvents(player, event)
            main.idleFor(110, TimeUnit.MILLISECONDS)
            playbackState = Player.STATE_BUFFERING
            holder.onEvents(player, event)
            main.idleFor(10, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun outputLoopReopensOnceAtTheSamePositionAndDoesNotSkip() {
        val item = items[index]
        simulateOutputStall()
        assertEquals(1, stops)
        assertEquals(1, prepares)
        assertSame(item, items[index])
        assertEquals(2300L, position)
        assertTrue(playing)
        assertTrue(holder.isAudioFocusHeld)
        simulateOutputStall()
        assertEquals(1, stops)
        assertEquals(1, prepares)
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
        assertEquals(0, skipsOnFailure)
        assertSame(item, items[index])
    }

    @Test
    fun rebufferingCannotOverrideExplicitPauseOrInterruptedFocus() {
        forwardFocusCommands = true
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(playing)
        simulateOutputStall()
        holder.playing(false)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        simulateOutputStall()
        assertEquals(0, prepares)
        assertEquals(0, stops)
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
    }

    @Test
    fun suppressionDoesNotRenewAStalledOutputsRetryBudget() {
        simulateOutputStall()
        val player = ReflectionHelpers.getField<ExoPlayer>(holder, "player")
        holder.onEvents(
            player,
            Player.Events(
                FlagSet.Builder().add(Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED).build()
            ),
        )
        simulateOutputStall()
        assertEquals(1, prepares)
        assertFalse(playing)
    }

    @Test
    fun deliberateReopenPlaysPreparedQueueOnceWithoutRewind() {
        playing = false
        val item = items[index]
        val action =
            requireNotNull(
                org.oxycblt.auxio.playback.StartupPlaybackPolicy.restoreActionForReentry(
                    true,
                    true,
                    false,
                )
            )
        assertTrue(holder.handleDeferred(action))
        assertTrue(playing)
        assertTrue(holder.handleDeferred(action))
        assertSame(item, items[index])
        assertEquals(2300L, position)
        assertEquals(0, prepares)
        assertNull(ReflectionHelpers.getField<Any?>(holder, "currentRestoreJob"))
        holder.playing(false)
        holder.handleDeferred(DeferredPlayback.RestoreState(play = false))
        assertFalse(playing)
    }

    @Test
    fun bootDoesNotInterruptAnotherSourceOrCall() {
        playing = false
        val audio = ReflectionHelpers.getField<AudioManager>(holder, "audioManager")
        val boot = org.oxycblt.auxio.playback.StartupPlaybackPolicy.restoreActionForBoot(true)
        shadowOf(audio).setIsMusicActive(true)
        holder.handleDeferred(boot)
        assertFalse(playing)
        shadowOf(audio).setIsMusicActive(false)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        holder.handleDeferred(boot)
        assertFalse(playing)
        assertNull(ReflectionHelpers.getField<Any?>(holder, "currentRestoreJob"))
    }

    @Test
    fun duckRampsOnceAndRestoresOnlyItsOwnLevel() {
        val main = shadowOf(Looper.getMainLooper())
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        main.idleFor(40, TimeUnit.MILLISECONDS)
        assertTrue(gain > 0.16f && gain < 0.8f)
        main.idleFor(120, TimeUnit.MILLISECONDS)
        assertEquals(0.16f, gain, 0.001f)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        main.idleFor(150, TimeUnit.MILLISECONDS)
        assertEquals(0.16f, gain, 0.001f)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(0.16f, gain, 0.001f)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        main.idleFor(900, TimeUnit.MILLISECONDS)
        assertEquals(0.8f, gain, 0.001f)
        assertTrue(playing)
    }

    @Test
    fun guidanceOverridesRatherThanMultipliesFocusAndDoesNotUndoNewGain() {
        val main = shadowOf(Looper.getMainLooper())
        val ducker = ReflectionHelpers.getField<GuidanceDucker>(holder, "ducker")
        val window = ReflectionHelpers.getField<GuidanceWindow>(ducker, "window")
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        main.idleFor(10, TimeUnit.MILLISECONDS)
        val stamp = android.os.SystemClock.elapsedRealtimeNanos()
        assertTrue(window.signal(0, stamp, true, stamp))
        ducker.run()
        main.idleFor(160, TimeUnit.MILLISECONDS)
        assertEquals(0.096f, gain, 0.001f)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        main.idleFor(900, TimeUnit.MILLISECONDS)
        assertEquals(0.096f, gain, 0.001f)
        gain = 0.55f
        main.idleFor(3000, TimeUnit.MILLISECONDS)
        assertEquals(0.55f, gain, 0f)
        assertTrue(playing)
    }

    @Test
    fun pauseCancelsPendingGainWithoutResumingPlayback() {
        val main = shadowOf(Looper.getMainLooper())
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        main.idleFor(60, TimeUnit.MILLISECONDS)
        assertTrue(gain < 0.8f)
        holder.playing(false)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        main.idleFor(1000, TimeUnit.MILLISECONDS)
        assertFalse(playing)
        assertEquals(0.8f, gain, 0.001f)
    }

    @Test
    fun temporaryLossStopsHomeAndOrdinaryPlayUntilGain() {
        forwardFocusCommands = true
        ReflectionHelpers.setField(holder, "sessionOngoing", true)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(playing)
        holder.playingBefore(android.os.SystemClock.elapsedRealtime() + 5000L)
        assertFalse(playing)
        holder.playing(true)
        assertFalse(playing)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        holder.playingBefore(android.os.SystemClock.elapsedRealtime() + 5000L)
        assertFalse(playing)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(playing)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        holder.playing(false)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(playing)
    }

    @Test
    fun rejectedHomeWhileAlreadySilentDoesNotStartOnGain() {
        forwardFocusCommands = true
        playing = false
        ReflectionHelpers.setField(holder, "sessionOngoing", true)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        holder.playingBefore(android.os.SystemClock.elapsedRealtime() + 5000L)
        assertFalse(playing)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(playing)
        holder.playing(true)
        assertTrue(playing)
    }

    @Test
    fun queuedFastSnapshotClearCannotOverwriteANewerTransportGeneration() = runBlocking {
        val mutex = ReflectionHelpers.getField<Mutex>(holder, "fastResumeSaveMutex")
        val generation =
            ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicLong>(
                holder,
                "persistenceGeneration",
            )
        val commit =
            ExoPlaybackStateHolder::class
                .java
                .declaredMethods
                .single { it.name == "commitFastResumeSnapshot" }
                .apply { isAccessible = true }
        suspend fun clear(at: Long) =
            suspendCoroutine<Unit> { continuation ->
                val result = commit.invoke(holder, null, at, continuation)
                if (result !== COROUTINE_SUSPENDED) continuation.resume(Unit)
            }
        mutex.lock()
        val oldGeneration = generation.get()
        val entered = CountDownLatch(1)
        val stale =
            async(Dispatchers.IO) {
                entered.countDown()
                clear(oldGeneration)
            }
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        generation.incrementAndGet()
        mutex.unlock()
        withTimeout(5000) { stale.await() }
        assertEquals(0, fastSnapshotWrites.get())
        clear(generation.get())
        assertEquals(1, fastSnapshotWrites.get())
    }

    @Test
    fun newerTransportGenerationCannotStrandTheSessionEndCallback() {
        val generation =
            ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicLong>(
                holder,
                "persistenceGeneration",
            )
        val save =
            ExoPlaybackStateHolder::class
                .java
                .declaredMethods
                .single { it.name == "save" }
                .apply { isAccessible = true }
        var ended = 0
        val callback: () -> Unit = { ended += 1 }
        save.invoke(holder, callback)
        // Main is paused, so this newer command always precedes the callback check.
        val before = generation.get()
        ReflectionHelpers.setField(holder, "sessionOngoing", true)
        holder.playing(false)
        assertTrue(generation.get() > before)
        val deadline = System.currentTimeMillis() + 5000L
        while (ended == 0 && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        assertEquals(1, ended)
    }

    @Test
    fun resolvedPauseAtLibraryFallbackTakesPrecedenceOverLaunchAutoplay() {
        launchAutoplay = true
        library = libraryOf(listOf(songAt(1)))
        val arbiter = RestoreIntentArbiter()
        val launch = org.oxycblt.auxio.playback.StartupPlaybackPolicy.restoreActionForLaunch(true)
        arbiter.begin(launch)
        arbiter.updatePlay(false)
        assertTrue(holder.handleDeferred(requireNotNull(arbiter.finish().fallback)))
        arbiter.begin(launch)
        assertTrue(holder.handleDeferred(requireNotNull(arbiter.finish().fallback)))
        assertEquals(listOf(false, true), fallbackDirections)
    }

    @Test
    fun emptyDrainBeforeFirstPcmAndAfterResetPreservesPlayback() {
        val processor =
            ReflectionHelpers.getField<ReplayGainAudioProcessor>(holder, "replayGainProcessor")
        repeat(2) {
            processor.reset()
            processor.queueInput(AudioProcessor.EMPTY_BUFFER)
            assertFalse(processor.output.hasRemaining())
            val input = ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN)
            input.putInt(0x12345678)
            input.flip()
            processor.queueInput(input)
            processor.queueInput(AudioProcessor.EMPTY_BUFFER)
            assertFalse(input.hasRemaining())
            assertEquals(0x12345678, processor.output.order(ByteOrder.LITTLE_ENDIAN).int)
        }
    }

    @Test
    fun metadataUpdatesCannotFlushUnreadPcmAndGainIsAppliedPerBuffer() {
        val processor =
            ReflectionHelpers.getField<ReplayGainAudioProcessor>(holder, "replayGainProcessor")
        val input = ByteBuffer.allocateDirect(10).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in listOf(41, 20000, -20000, 3, -3)) input.putShort(sample.toShort())
        input.position(2)
        ReflectionHelpers.setField(processor, "volume", 2f)
        processor.queueInput(input)
        assertEquals(10, input.position())
        processor.onNewPlayback(null, emptyList(), -1, false)
        fun output(): List<Int> {
            val result = processor.output.order(ByteOrder.LITTLE_ENDIAN)
            return List(result.remaining() / 2) { result.short.toInt() }
        }
        assertEquals(listOf(32767, -32768, 6, -6), output())
        input.position(2)
        processor.queueInput(input)
        assertEquals(10, input.position())
        assertEquals(listOf(20000, -20000, 3, -3), output())
    }

    private fun missingTrack() =
        PlaybackException("missing track", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)

    @Test
    fun passivePrepareFailureKeepsTheQueueSilentAndAnExplicitRetryCanReopenTheDecoder() {
        rememberPause = false
        playing = false
        val queue = items.toList()
        holder.onPlayerError(missingTrack())
        playbackState = Player.STATE_IDLE
        assertFalse(playing)
        assertEquals(0, skipsOnFailure)
        assertEquals(0, prepares)
        assertEquals(0, index)
        assertEquals(queue, items)
        assertFalse(holder.isAudioFocusHeld)

        holder.playing(true)
        assertTrue(playing)
        assertEquals(1, prepares)
        assertEquals(0, index)
    }

    @Test
    fun failedDecoderCannotSpendPendingHomePlayOnAnotherItemOrLaterReadyCallback() {
        rememberPause = false
        playing = false
        playbackState = Player.STATE_BUFFERING
        holder.playingBefore(android.os.SystemClock.elapsedRealtime() + 5000L)
        holder.onPlayerError(missingTrack())
        playbackState = Player.STATE_READY
        holder.onPlaybackStateChanged(playbackState)
        assertFalse(playing)
        assertEquals(0, skipsOnFailure)
        assertEquals(0, prepares)
        assertEquals(0, index)
    }

    @Test
    fun failingActiveQueueCannotCycleForeverWithoutAnyAdvancingAudio() {
        rememberPause = false
        repeat(8) { holder.onPlayerError(missingTrack()) }
        assertTrue(skipsOnFailure <= 1)
        assertTrue(prepares <= 1)
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
    }

    @Test
    fun advancingAudioMaySkipOneMissingItemAndThenStopsOnTheNextFailure() {
        ReflectionHelpers.setField(holder, "advancingAudioSinceError", true)
        playbackState = Player.STATE_IDLE
        holder.onPlayerError(missingTrack())
        assertEquals(1, skipsOnFailure)
        assertEquals(1, prepares)
        assertEquals(1, index)
        assertTrue(playing)
        holder.onPlayerError(missingTrack())
        assertEquals(1, skipsOnFailure)
        assertEquals(1, prepares)
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
    }

    @Test
    fun homeRetryReopensIdleItemWithoutFocusUntilTheDecoderIsReady() {
        playing = false
        playbackState = Player.STATE_IDLE
        ReflectionHelpers.setField(holder, "hasAudioFocus", false)
        holder.playingBefore(android.os.SystemClock.elapsedRealtime() + 5000L)
        assertEquals(1, prepares)
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
        playbackState = Player.STATE_READY
        holder.onPlaybackStateChanged(playbackState)
        assertTrue(playing)
        assertTrue(holder.isAudioFocusHeld)
    }

    @Test
    fun pauseSupersedesTheBufferedSeekWithACurrentSave() {
        ReflectionHelpers.setField(holder, "sessionOngoing", true)
        holder.seekTo(7800)
        val old = ReflectionHelpers.getField<kotlinx.coroutines.Job>(holder, "currentSaveJob")
        holder.playing(false)
        val current = ReflectionHelpers.getField<kotlinx.coroutines.Job>(holder, "currentSaveJob")
        assertNotSame(old, current)
        assertTrue(old.isCancelled)
        assertTrue(current.isActive)
        assertFalse(playing)
        assertEquals(7800L, position)
    }

    @Test
    fun effectsFollowTheActualOpenedSessionAcrossIdChangesAndPause() {
        val application = shadowOf(RuntimeEnvironment.getApplication())
        val before = application.broadcastIntents.size
        effectId = C.AUDIO_SESSION_ID_UNSET
        holder.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        for (id in listOf(7, 7, 23)) {
            effectId = id
            holder.onAudioSessionIdChanged(id)
        }
        playing = false
        holder.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        effectId = 29
        holder.onAudioSessionIdChanged(effectId)
        val open = AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION
        val close = AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION
        val events =
            application.broadcastIntents
                .drop(before)
                .filter { it.action == open || it.action == close }
                .map { it.action to it.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1) }
        assertEquals(listOf(open to 7, close to 7, open to 23, close to 23), events)
    }

    private fun queueTimeline() =
        object : Timeline() {
            override fun getWindowCount() = items.size

            override fun getPeriodCount() = items.size

            override fun getPeriod(i: Int, p: Period, ids: Boolean) = p

            override fun getWindow(i: Int, w: Window, projection: Long) = w

            override fun getIndexOfPeriod(uid: Any) = uid as Int

            override fun getUidOfPeriod(i: Int): Any = i

            override fun getNextWindowIndex(i: Int, r: Int, shuffle: Boolean) =
                if (shuffle) requireNotNull(shuffleOrder).getNextIndex(i)
                else super.getNextWindowIndex(i, r, false)

            override fun getPreviousWindowIndex(i: Int, r: Int, shuffle: Boolean) =
                if (shuffle) requireNotNull(shuffleOrder).getPreviousIndex(i)
                else super.getPreviousWindowIndex(i, r, false)
        }

    @Test
    fun advancingInACanonicalQueueReusesOnlyTheMatchingPlaylist() {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        val songs = List(5) { songAt(it + 1) }
        items.clear()
        items.addAll(songs.map(::mediaItemOf))
        val original = holder.resolveQueue()
        itemReads = 0
        index = 2
        val advanced = holder.resolveQueueAfterSeek(original)
        assertSame(original.heap, advanced.heap)
        assertEquals(2, advanced.resolveIndex())
        assertEquals(0, itemReads)
        items[index] = mediaItemOf(songs[4])
        val replaced = holder.resolveQueueAfterSeek(advanced)
        assertNotSame(original.heap, replaced.heap)
        assertSame(songs[4], replaced.heap[index])
        assertEquals(5, itemReads)
    }

    @Test
    fun largeShuffledMoveLeavesPreviousSnapshotAndDecoderIntact() {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        val songs = List(1069) { songAt(it + 1) }
        items.clear()
        items.addAll(songs.map(::mediaItemOf))
        index = 534
        val decoder = items[index]
        shuffleEnabled = true
        shuffleOrder = BetterShuffleOrder(IntArray(songs.size) { songs.lastIndex - it })
        val before = holder.resolveQueue()
        holder.move(index, index, StateAck.Move(index, index))
        assertEquals(1, moveAcknowledgements)
        assertEquals(before.resolveSongs(), holder.resolveQueue().resolveSongs())
        holder.move(index, 0, StateAck.Move(index, 0))
        val after = holder.resolveQueue()
        assertEquals(songs.reversed(), before.resolveSongs())
        assertEquals(songs[index], after.resolveSongs().first())
        assertEquals(0, after.resolveIndex())
        assertSame(decoder, items[index])
        assertEquals(2300L, position)
        assertEquals(0, prepares)
    }

    @Test
    fun nonAdjacentMovesShiftIntermediateSongsWithoutChangingTheDecoder() {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        val songs = List(4) { songAt(it + 1) }
        items.clear()
        items.addAll(songs.map(::mediaItemOf))
        index = 1
        val decoder = items[index]
        holder.move(0, 3, StateAck.Move(0, 3))
        assertEquals(
            listOf(songs[1], songs[2], songs[3], songs[0]),
            holder.resolveQueue().resolveSongs(),
        )
        assertSame(decoder, items[index])
        holder.move(3, 0, StateAck.Move(3, 0))
        assertEquals(songs, holder.resolveQueue().resolveSongs())
        assertSame(decoder, items[index])
        shuffleEnabled = true
        shuffleOrder = BetterShuffleOrder(intArrayOf(2, 0, 3, 1))
        holder.move(3, 0, StateAck.Move(3, 0))
        val moved = holder.resolveQueue()
        assertEquals(listOf(songs[1], songs[2], songs[0], songs[3]), moved.resolveSongs())
        assertEquals(0, moved.resolveIndex())
        assertSame(decoder, items[index])
        shuffleEnabled = false
        assertEquals(songs, holder.resolveQueue().resolveSongs())
        assertEquals(2300L, position)
        assertEquals(0, prepares)
    }

    @Test
    fun rememberPausePreservesPlayingAndPausedIntentThroughLocalNavigation() {
        holder.next()
        assertTrue(playing)
        assertEquals(1, index)
        holder.prev()
        assertTrue(playing)
        assertEquals(0, index)
        holder.goto(2)
        assertTrue(playing)
        assertEquals(2, index)
        holder.playing(false)
        holder.prev()
        assertFalse(playing)
        assertEquals(1, index)
        holder.next()
        assertFalse(playing)
        assertEquals(2, index)
    }

    @Test
    fun primitivePreviousUsesLivePositionAtTheThresholdWithEitherCommittedShuffleScope() {
        rewindWithPrev = true
        for (scope in listOf(ShuffleScope.OFF, ShuffleScope.ALL)) {
            val order = if (scope == ShuffleScope.ALL) listOf(2, 0, 1) else listOf(0, 1, 2)
            rows =
                order.mapIndexed { logical, canonical ->
                    item(canonical).copy(logicalPosition = logical)
                }
            for (paused in listOf(false, true)) {
                for (decisionPosition in listOf(0L, 2999L, 3000L, 3001L)) {
                    descriptor = descriptor.copy(currentLogicalPosition = 1, shuffleScope = scope)
                    installWindow(QueueWindow(descriptor, 0, rows))
                    position = decisionPosition
                    playing = !paused
                    val current = items[index]

                    holder.prev()

                    val expected = if (decisionPosition > 3000L) 1 else 0
                    assertEquals(
                        "scope=$scope paused=$paused position=$decisionPosition",
                        expected,
                        index,
                    )
                    assertEquals(rows[expected].uri, holder.currentSourceUri)
                    assertEquals(0L, position)
                    assertEquals(!paused, playing)
                    assertEquals(scope, holder.primitiveQueueWindow?.descriptor?.shuffleScope)
                    if (expected == 1) assertSame(current, items[index])
                }
            }
        }
        assertEquals(0, prepares)
        assertEquals(0, rescans)
    }

    @Test
    fun nextNextPreviousReturnsOneCommittedItemWithoutRewindingToAnOlderSavedTarget() {
        rewindWithPrev = true
        holder.next()
        holder.next()
        assertEquals(2, index)
        holder.prev()
        assertEquals(1, index)
        assertEquals(rows[1].uri, holder.currentSourceUri)
        assertEquals(0L, position)
        assertTrue(playing)
        assertEquals(0, prepares)
        assertEquals(0, rescans)
    }

    private fun loadPart(first: Int, end: Int, current: Int, total: Int = 100) {
        rows = (0 until total).map(::item)
        descriptor = descriptor.copy(totalCount = total, currentLogicalPosition = current)
        installWindow(QueueWindow(descriptor, first, rows.subList(first, end)))
    }

    private fun endWindow() {
        blockRead = true
        playbackState = Player.STATE_ENDED
        holder.onPlaybackStateChanged(playbackState)
        awaitRead()
    }

    private fun finishRead(at: Int, first: Int) {
        val requested = descriptor.copy(currentLogicalPosition = at)
        waiting!!.resume(QueueWindow(requested, first, rows.subList(first, first + 51)))
        drainUntil { ReflectionHelpers.getField<Any?>(holder, "primitiveNavigationJob") == null }
        assertEquals(at, holder.primitiveQueueWindow!!.descriptor.currentLogicalPosition)
        assertEquals(at - first, index)
    }

    @Test
    fun trueQueueEndAbandonsFocusBeforeDelayedRewindAndDoesNotRestartPlayback() {
        loadPart(25, 100, 99)
        rememberPause = false
        endWindow()
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
        finishRead(0, 0)
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
    }

    @Test
    fun trueQueueEndHonoursANewerPlayDuringTheDelayedRewind() {
        loadPart(25, 100, 99)
        endWindow()
        holder.playing(true)
        finishRead(0, 0)
        assertTrue(playing)
    }

    @Test
    fun endOfAnInteriorWindowContinuesWithTheNextLogicalItem() {
        loadPart(8, 83, 82)
        endWindow()
        finishRead(83, 49)
        assertTrue(playing)
    }

    @Test
    fun repeatAllCannotWrapInsideAPartialWindowOrIgnoreANewerPause() {
        loadPart(0, 75, 74)
        holder.repeatMode(RepeatMode.ALL)
        assertEquals(RepeatMode.ALL, holder.repeatMode)
        assertEquals(Player.REPEAT_MODE_OFF, engineRepeat)
        endWindow()
        holder.playing(false)
        finishRead(75, 49)
        assertFalse(playing)
        assertEquals(RepeatMode.ALL, holder.repeatMode)
    }

    @Test
    fun repeatAllWrapsAtTheActualEndAndRemainsEnabledOnTheFullQueue() {
        loadPart(25, 100, 99)
        holder.repeatMode(RepeatMode.ALL)
        endWindow()
        finishRead(0, 0)
        assertTrue(playing)
        assertEquals(RepeatMode.ALL, holder.repeatMode)
        loadPart(0, 3, 2, 3)
        holder.repeatMode(RepeatMode.ALL)
        assertEquals(Player.REPEAT_MODE_ALL, engineRepeat)
        holder.repeatMode(RepeatMode.TRACK)
        assertEquals(Player.REPEAT_MODE_ONE, engineRepeat)
    }

    @Test
    fun prefetchSlidesAFullWindowWithoutReplacingTheDecoderOrUnchangedNeighbours() {
        loadPart(0, 75, 69)
        val decoder = items[index]
        val previous = items[index - 1]
        callbackOnTopologyMutation = true
        holder.onMediaItemTransition(decoder, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        drainUntil { holder.primitiveQueueWindow!!.endLogicalPositionExclusive == 100 }
        assertEquals(25, holder.primitiveQueueWindow!!.startLogicalPosition)
        assertEquals(44, index)
        assertEquals(75, items.size)
        assertSame(decoder, items[index])
        assertSame(previous, items[index - 1])
        assertEquals(69, holder.primitiveQueueWindow!!.descriptor.currentLogicalPosition)
        assertEquals(0, prepares)
        assertEquals(0, replaced)
        assertEquals(2300L, position)
        assertTrue(playing)
    }

    @Test
    fun prefetchCanSlideBackWithTheCurrentDecoderAndNoSpuriousSwitch() {
        loadPart(25, 100, 30)
        val decoder = items[index]
        callbackOnTopologyMutation = true
        holder.onMediaItemTransition(decoder, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        drainUntil { holder.primitiveQueueWindow!!.startLogicalPosition == 0 }
        assertSame(decoder, items[index])
        assertEquals(30, index)
        assertEquals(75, items.size)
        assertEquals(0, replaced)
        assertEquals(0, prepares)
    }

    @Test
    fun missingNextRowAtTheBoundaryGivesUpFocusWithoutLooping() {
        loadPart(8, 83, 82)
        endWindow()
        waiting!!.resume(null)
        drainUntil { ReflectionHelpers.getField<Any?>(holder, "primitiveNavigationJob") == null }
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
        assertEquals(82, holder.primitiveQueueWindow!!.descriptor.currentLogicalPosition)
        assertEquals(0, prepares)
    }

    @Test
    fun fullQueueStopsBeforeRewindRegardlessOfManualSkipAutoplay() {
        loadPart(0, 3, 2, 3)
        rememberPause = false
        playbackState = Player.STATE_ENDED
        holder.onPlaybackStateChanged(playbackState)
        assertFalse(playing)
        assertFalse(holder.isAudioFocusHeld)
        assertEquals(0, index)
        assertEquals(0, holder.primitiveQueueWindow!!.descriptor.currentLogicalPosition)
        assertEquals(0, prepares)
    }

    @Test
    fun expandingAShortWindowOnlyAddsMissingNeighbours() {
        loadPart(0, 51, 45, 60)
        val decoder = items[index]
        holder.onMediaItemTransition(decoder, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        drainUntil { items.size == 60 }
        assertSame(decoder, items[index])
        assertEquals(0, replaced)
        assertEquals(0, prepares)
    }

    @Test
    fun pauseDuringOutOfWindowReadCannotBeReplayedAsPlay() {
        installWindow(QueueWindow(descriptor, 0, rows.take(1)))
        blockRead = true
        holder.next()
        awaitRead()
        holder.playing(false)
        waiting!!.resume(QueueWindow(descriptor.copy(currentLogicalPosition = 1), 0, rows))
        drainUntil { holder.primitiveQueueWindow?.descriptor?.currentLogicalPosition == 1 }
        assertFalse(playing)
        assertEquals(1, index)
    }

    @Test
    fun seekSupersedesAnOlderOutOfWindowNavigation() {
        installWindow(QueueWindow(descriptor, 0, rows.take(1)))
        blockRead = true
        holder.next()
        awaitRead()
        holder.seekTo(6700L)
        waiting!!.resume(QueueWindow(descriptor.copy(currentLogicalPosition = 1), 0, rows))
        drainUntil { ReflectionHelpers.getField<Any?>(holder, "primitiveNavigationJob") == null }
        assertEquals(0, index)
        assertEquals(6700L, position)
        assertEquals(0, prepares)
    }

    @Test
    fun shuffleCommitKeepsCurrentSourceLatestPauseAndLatestPosition() {
        val current = items[index]
        blockRead = true
        holder.shuffled(true)
        awaitRead()
        holder.playing(false)
        holder.seekTo(4200L)
        waiting!!.resume(QueueWindow(descriptor, 0, rows))
        drainUntil { holder.primitiveQueueWindow?.descriptor?.shuffleScope == ShuffleScope.ALL }
        assertSame(current, items[index])
        assertEquals(4200L, position)
        assertFalse(playing)
        assertEquals(0, prepares)
    }

    @Test
    fun outOfWindowSkipIsRevalidatedAfterAConcurrentMutationChangesRevision() {
        val oldDescriptor = descriptor
        val oldRows = rows
        installWindow(QueueWindow(descriptor, 0, rows.take(1)))
        blockRead = true
        holder.next()
        awaitRead()
        holder.shuffled(true)
        drainUntil { holder.primitiveQueueWindow?.descriptor?.shuffleScope == ShuffleScope.ALL }
        holder.playing(false)
        waiting!!.resume(QueueWindow(oldDescriptor.copy(currentLogicalPosition = 1), 0, oldRows))
        drainUntil { ReflectionHelpers.getField<Any?>(holder, "primitiveNavigationJob") == null }
        assertEquals(1, index)
        assertEquals(ShuffleScope.ALL, holder.primitiveQueueWindow?.descriptor?.shuffleScope)
        assertFalse(playing)
    }

    @Test
    fun libraryReadinessWaitsForCommittedQueueMutationBeforePreparingHandoff() {
        blockRead = true
        holder.shuffled(true)
        awaitRead()
        library =
            proxy<Library> { method, _ ->
                when (method.name) {
                    "empty" -> false
                    "getSongs",
                    "getAlbums",
                    "getArtists",
                    "getGenres",
                    "getPlaylists" -> emptyList<Any>()
                    else -> defaultValue(method)
                }
            }
        sourceOutcome = SourceScanOutcome.Success(emptySet())
        holder.onMusicChanges(MusicRepository.Changes(true, false, 1, 0, sourceOutcome))
        assertNull(ReflectionHelpers.getField<Any?>(holder, "primitivePromotionPreparationJob"))
        assertEquals(1, allQueueReads)
        waiting!!.resume(QueueWindow(descriptor, 0, rows))
        drainUntil {
            holder.primitiveQueueWindow?.descriptor?.shuffleScope == ShuffleScope.ALL &&
                allQueueReads > 1
        }
        assertTrue(playing)
        assertEquals(0, prepares)
    }

    @Test
    fun rawNextRetainsSoundAndCoalescesUntilTheOwningQueueIsAvailable() {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        val uri = Uri.parse("file:///music/0.mp3")
        ReflectionHelpers.setField(
            holder,
            "rawFastResumeItem",
            RawFastResumeItem(uri, uri.toString(), null, "0", "Artist", null, 10000, 0, 1),
        )
        holder.next()
        holder.next()
        assertTrue(playing)
        assertEquals(0, prepares)
        val pending = ReflectionHelpers.getField<Any>(holder, "rawFastResumePendingNavigation")
        assertEquals(2, ReflectionHelpers.getField<Int>(pending, "skipDelta").toInt())
        holder.seekTo(9100L)
        assertNull(ReflectionHelpers.getField<Any?>(holder, "rawFastResumePendingNavigation"))
        assertEquals(9100L, position)
        assertTrue(playing)
    }

    @Test
    fun cachedLibraryWithoutSourceScanHandsOffAndKeepsTheSavedPlaylistContext() {
        val songs = (0..2).map(::songAt)
        val playlist =
            proxy<org.oxycblt.musikr.Playlist> { method, _ ->
                if (method.name == "getUid") uid('p', 9) else defaultValue(method)
            }
        library = libraryOf(songs)
        // No source enumeration has run in this process (TS18 cold start from the committed cache).
        sourceOutcome = null
        // The legacy heap no longer equals the persisted queue (it was edited before hydration);
        // the playlist context must still be restored.
        savedState =
            PlaybackStateManager.SavedState(
                positionMs = 0L,
                repeatMode = RepeatMode.NONE,
                parent = playlist,
                heap = listOf(songs[2], songs[0]),
                shuffledMapping = emptyList(),
                index = 1,
                songUid = songs[0].uid,
                shuffleScope = ShuffleScope.OFF,
            )
        val current = items[index]

        holder.onMusicChanges(MusicRepository.Changes(true, false, 1, 0, null))
        drainUntil { holder.primitiveQueueWindow == null }

        assertSame(current, items[index])
        assertEquals(current.localConfiguration?.uri?.toString(), holder.currentSourceUri)
        assertEquals(3, items.size)
        assertSame(playlist, holder.parent)
        assertEquals(2300L, position)
        assertTrue(playing)
        assertEquals(0, prepares)
        assertEquals("Healthy cached library must not force a rescan", 0, rescans)
    }

    @Test
    fun queueReplacementKeepsTheDecodingItemWithoutPrepareOrSeek() {
        val songs = (0..4).map(::songAt)
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        items.clear()
        items.addAll(listOf(songs[1], songs[2]).map(::mediaItemOf))
        index = 0
        position = 5100L
        val current = items[index]

        val replaced =
            holder.replaceQueuePreservingCurrent(
                listOf(songs[3], songs[0], songs[1], songs[4]),
                shuffled = true,
                ack = StateAck.QueueReordered,
            )

        assertTrue(replaced)
        assertSame(current, items[index])
        assertEquals(2, index)
        assertEquals(4, items.size)
        assertEquals(5100L, position)
        assertTrue(playing)
        assertTrue(shuffleEnabled)
        assertEquals(0, prepares)
    }

    @Test
    fun queueReplacementRejectsWithoutTouchingThePlayer() {
        val songs = (0..3).map(::songAt)
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        items.clear()
        items.addAll(listOf(songs[1], songs[2]).map(::mediaItemOf))
        index = 0
        val before = items.toList()

        assertFalse(
            holder.replaceQueuePreservingCurrent(
                listOf(songs[0], songs[3]),
                shuffled = false,
                ack = StateAck.QueueReordered,
            )
        )
        assertEquals(before, items)
    }

    @Test
    fun queueReplacementIsRefusedWhilePrimitiveAuthorityOwnsTheQueue() {
        val before = items.toList()
        assertFalse(
            holder.replaceQueuePreservingCurrent(
                listOf(songAt(0)),
                shuffled = false,
                ack = StateAck.QueueReordered,
            )
        )
        assertEquals(before, items)
    }

    @Test
    fun rawFastResumePublishesThePersistedAndRequestedShuffleScope() {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        val uri = Uri.parse("file:///music/0.mp3")
        ReflectionHelpers.setField(
            holder,
            "rawFastResumeItem",
            RawFastResumeItem(uri, uri.toString(), null, "0", "Artist", null, 10000, 0, 1),
        )
        ReflectionHelpers.setField(
            holder,
            "rawFastResumeQueueDescriptor",
            descriptor.copy(shuffleScope = ShuffleScope.GENRE),
        )
        assertEquals(ShuffleScope.GENRE, holder.shuffleScopeHint)

        holder.shuffled(false)

        assertEquals(ShuffleScope.OFF, holder.shuffleScopeHint)
        assertTrue(playing)
        assertEquals(0, prepares)
    }

    @Test
    fun passivePrepareJoinsPlayerEvenWhenMetadataMirrorsAreEmpty() {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        assertNull(holder.rawPlaybackMetadata)
        assertTrue(holder.ownsPlaybackWork)
        assertTrue(
            holder.handleDeferred(DeferredPlayback.RestoreState(play = false, fallback = null))
        )
        assertNull(ReflectionHelpers.getField<Any?>(holder, "currentRestoreJob"))
        assertEquals(0, prepares)
    }

    @Test
    fun rawShuffleCommitsOrderAndScopeWithoutChangingTheDecoder() {
        rawFastResumePublishesThePersistedAndRequestedShuffleScope()
        drainUntil { ReflectionHelpers.getField<Int>(holder, "pendingRawMutations") == 0 }
        val current = items[index]
        holder.shuffled(true)
        holder.shuffled(false)
        holder.seekTo(4700L)
        holder.playing(false)
        drainUntil { ReflectionHelpers.getField<Int>(holder, "pendingRawMutations") == 0 }
        assertEquals(ShuffleScope.OFF, descriptor.shuffleScope)
        assertEquals(listOf(0, 1, 2), rows.map { it.canonicalPosition })
        assertEquals(ShuffleScope.OFF, holder.shuffleScopeHint)
        assertSame(current, items[index])
        assertEquals(4700L, position)
        assertFalse(playing)
        assertEquals(0, prepares)
        assertTrue(reorderCalls > 0)
    }

    @Test
    fun rejectedRawReorderDoesNotPublishUncommittedScope() {
        rawFastResumePublishesThePersistedAndRequestedShuffleScope()
        drainUntil { ReflectionHelpers.getField<Int>(holder, "pendingRawMutations") == 0 }
        rejectReorder = true
        holder.shuffled(true)
        drainUntil { ReflectionHelpers.getField<Int>(holder, "pendingRawMutations") == 0 }
        assertEquals(ShuffleScope.OFF, descriptor.shuffleScope)
        assertEquals(ShuffleScope.OFF, holder.shuffleScopeHint)
        assertTrue(playing)
        assertEquals(0, prepares)
    }

    @Test
    fun canonicalPromotionDoesNotPublishSynchronousIntermediatePlayerCallbacks() {
        callbackOnTopologyMutation = true
        cachedLibraryWithoutSourceScanHandsOffAndKeepsTheSavedPlaylistContext()
        assertTrue(synchronousCallbacks >= 2)
        assertEquals(0, publicationsDuringCommit)
    }

    @Test
    fun missingSnapshotDiagnosticsNeverReadPlayerOnTheRestoreWorker() {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        items.clear()
        playing = false
        holder.handleDeferred(DeferredPlayback.RestoreState(play = false))
        drainUntil { ReflectionHelpers.getField<Any?>(holder, "currentRestoreJob") == null }
        assertEquals(0, offMainPlayerReads)
        assertEquals(0, prepares)
    }

    @Test
    fun retainedDecoderSlotSurvivesThirtyTransitionsAndReturnToOriginal() {
        cachedLibraryWithoutSourceScanHandsOffAndKeepsTheSavedPlaylistContext()
        val retained = items[0]
        repeat(30) { turn ->
            index = (turn + 1) % items.size
            holder.onMediaItemTransition(items[index], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            val queue = holder.resolveQueue()
            assertEquals(
                "All slots must resolve after leaving the retained decoder",
                3,
                queue.heap.size,
            )
            assertEquals(index, queue.heapIndex)
            assertEquals(songAt(index).uid, queue.heap[index].uid)
        }
        index = 0
        holder.onMediaItemTransition(items[index], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        assertSame(retained, items[index])
        assertEquals(songAt(0).uid, holder.resolveQueue().heap[0].uid)
        assertEquals(0, prepares)
    }

    @Test
    fun canonicalDecoderIdentityDoesNotDependOnBrowseLibraryAvailability() {
        cachedLibraryWithoutSourceScanHandsOffAndKeepsTheSavedPlaylistContext()
        library = null
        index = 1
        holder.onMediaItemTransition(items[index], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        assertEquals(3, holder.resolveQueue().heap.size)
        assertEquals(songAt(1).uid, holder.resolveQueue().heap[index].uid)
        assertEquals(0, prepares)
    }

    @Test
    fun capturedSizeQueueKeepsIdentityThroughThirtyNextCommandsAfterCachedHandoff() {
        // Match the captured 1,069-item membership, without manufactured publication gaps.
        rows = (0 until 1069).map(::item)
        descriptor = descriptor.copy(totalCount = rows.size)
        installWindow(QueueWindow(descriptor, 0, rows))
        val songs = rows.indices.map(::songAt)
        library = libraryOf(songs)
        val retainedDecoder = items[0]
        holder.onMusicChanges(MusicRepository.Changes(true, false, 1, 0, null))
        drainUntil { holder.primitiveQueueWindow == null }
        assertSame(retainedDecoder, items[0])
        for (expected in 1..30) {
            holder.next()
            val queue = holder.resolveQueue()
            assertEquals(1069, queue.heap.size)
            assertEquals(expected, queue.heapIndex)
            assertEquals(songs[expected].uid, queue.heap[queue.heapIndex].uid)
            assertEquals(songs[expected].uri.toString(), holder.currentSourceUri)
        }
        // Previous must also resolve the original untagged decoder slot correctly.
        repeat(30) { holder.prev() }
        assertEquals(0, holder.resolveQueue().heapIndex)
        assertEquals(songs[0].uid, holder.resolveQueue().heap[0].uid)
        assertSame(retainedDecoder, items[0])
        assertTrue(playing)
        assertEquals(0, prepares)
        assertEquals(0, rescans)
    }

    @Test
    fun backgroundRestoreRecoversLegacyQueueWithoutPrimitiveDescriptorOrSnapshot() {
        val songs = (0..2).map(::songAt)
        library = libraryOf(songs)
        savedState =
            PlaybackStateManager.SavedState(
                2300L,
                RepeatMode.NONE,
                null,
                songs,
                emptyList(),
                1,
                songs[1].uid,
                ShuffleScope.OFF,
            )
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        items.clear()
        playing = false
        assertTrue(holder.handleDeferred(DeferredPlayback.RestoreState(play = false)))
        drainUntil { items.size == 3 }
        assertEquals(1, index)
        assertEquals(2300L, position)
        assertFalse(playing)
        assertEquals(1, prepares)
        assertEquals(songAt(1).uid, holder.resolveQueue().heap[index].uid)
        assertEquals(0, rescans)
    }

    @Test
    fun legacyRestoreRejectsIncompleteMembershipWithoutSubstitutingAllSongs() {
        val songs = (0..2).map(::songAt)
        library = libraryOf(songs)
        savedState =
            PlaybackStateManager.SavedState(
                2300L,
                RepeatMode.NONE,
                null,
                listOf(songs[0], null, songs[2]),
                emptyList(),
                0,
                songs[0].uid,
                ShuffleScope.OFF,
            )
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", null)
        items.clear()
        playing = false

        assertTrue(holder.handleDeferred(DeferredPlayback.RestoreState(play = false)))
        drainUntil {
            legacyStateReads.get() > 0 &&
                ReflectionHelpers.getField<Any?>(holder, "currentRestoreJob") == null
        }

        assertEquals(1, legacyStateReads.get())
        assertTrue(items.isEmpty())
        assertFalse(playing)
        assertSame(songs[0], savedState!!.heap[0])
        assertNull(savedState!!.heap[1])
        assertEquals(0, prepares)
        assertEquals(0, rescans)
    }

    private fun songAt(at: Int): org.oxycblt.musikr.Song {
        val songUid = uid('s', at)
        val uri = Uri.parse("file:///music/$at.mp3")
        return proxy { method, _ ->
            when (method.name) {
                "getUid" -> songUid
                "getUri" -> uri
                "getDurationMs" -> 10000L
                else -> defaultValue(method)
            }
        }
    }

    private fun mediaItemOf(song: org.oxycblt.musikr.Song): MediaItem =
        MediaItem.Builder().setUri(song.uri).setTag(song).build()

    private fun libraryOf(songs: List<org.oxycblt.musikr.Song>): Library = proxy { method, _ ->
        when (method.name) {
            "empty" -> false
            "getSongs" -> songs
            "getAlbums",
            "getArtists",
            "getGenres",
            "getPlaylists" -> emptyList<Any>()
            else -> defaultValue(method)
        }
    }

    private fun uid(item: Char, id: Int): org.oxycblt.musikr.Music.UID =
        requireNotNull(
            org.oxycblt.musikr.Music.UID.fromString(
                "ua${item}00000000-0000-0000-0000-${"%012d".format(id)}"
            )
        )

    private fun installWindow(window: QueueWindow) {
        ReflectionHelpers.setField(holder, "activePrimitiveWindow", window)
        items.clear()
        items.addAll(window.items.map { MediaItem.fromUri(it.uri!!) })
        index = window.currentLocalPosition
    }

    private fun awaitRead() {
        drainUntil { readEntered.count == 0L }
        assertTrue(readEntered.await(1, TimeUnit.SECONDS))
    }

    private fun drainUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue("Production owner did not finish within test deadline", done())
    }

    private fun item(at: Int) =
        QueueItemRef(at, at, null, "file:///music/$at.mp3", null, "$at", "Artist", null, 10000)

    private fun defaultValue(method: Method): Any? =
        when (method.returnType) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            else -> null
        }

    private inline fun <reified T> proxy(
        noinline call: (Method, Array<out Any?>?) -> Any? = { m, _ -> defaultValue(m) }
    ): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) {
            instance,
            method,
            args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()
                "toString" -> T::class.java.simpleName
                else -> call(method, args)
            }
        } as T
}
