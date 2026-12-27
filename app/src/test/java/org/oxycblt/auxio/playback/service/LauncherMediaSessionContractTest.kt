/*
 * Copyright (c) 2026 Auxio Project
 * LauncherMediaSessionContractTest.kt is part of Auxio.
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

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.widget.RemoteViews
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.oxycblt.auxio.ForegroundListener
import org.oxycblt.auxio.diagnostics.DiagnosticJournal
import org.oxycblt.auxio.headunit.topway.LauncherIntegrationTelemetry
import org.oxycblt.auxio.headunit.topway.TopwayLauncherIntegrationCoordinator
import org.oxycblt.auxio.image.BitmapProvider
import org.oxycblt.auxio.image.ImageSettingsImpl
import org.oxycblt.auxio.list.adapter.UpdateInstructions
import org.oxycblt.auxio.music.MusicRepository
import org.oxycblt.auxio.playback.PlaybackSettings
import org.oxycblt.auxio.playback.state.DeferredPlayback
import org.oxycblt.auxio.playback.state.PlaybackCommand
import org.oxycblt.auxio.playback.state.PlaybackStateManager
import org.oxycblt.auxio.playback.state.Progression
import org.oxycblt.auxio.playback.state.QueueChange
import org.oxycblt.auxio.playback.state.RawPlaybackMetadata
import org.oxycblt.auxio.playback.state.RepeatMode
import org.oxycblt.auxio.ui.UISettings
import org.oxycblt.auxio.widgets.WidgetComponent
import org.oxycblt.auxio.widgets.WidgetProvider
import org.oxycblt.musikr.Album
import org.oxycblt.musikr.Artist
import org.oxycblt.musikr.Genre
import org.oxycblt.musikr.Music
import org.oxycblt.musikr.Song
import org.oxycblt.musikr.tag.interpret.Naming
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaSession
import org.robolectric.util.ReflectionHelpers

/**
 * Exercise the public transport callbacks and actual published session metadata used by ts-theme.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [MetadataPublishingSession::class])
class LauncherMediaSessionContractTest {
    private lateinit var context: Context
    private lateinit var manager: PlaybackStateManager
    private lateinit var imageLoader: ImageLoader
    private lateinit var holder: MediaSessionHolder
    private lateinit var callback: MediaSessionInterface
    private var raw: RawPlaybackMetadata? = null
    private var progression = Progression.nil()
    private var shuffled = false
    private var index = 6
    private var queue = emptyList<Song>()
    private val commands = mutableListOf<Pair<String, Any?>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val journal = DiagnosticJournal()
        val telemetry = LauncherIntegrationTelemetry(context, journal)
        manager =
            proxy<PlaybackStateManager> { method, args ->
                when (method) {
                    "getCurrentSong" -> queue.getOrNull(index)
                    "getParent",
                    "getQueueWindow" -> null
                    "getRawPlaybackMetadata" -> raw
                    "getOwnsPlaybackWork" -> raw != null || queue.isNotEmpty()
                    "getProgression" -> progression
                    "getQueue" -> queue
                    "getIndex" -> index
                    "getRepeatMode" -> RepeatMode.NONE
                    "isShuffled" -> shuffled
                    "playDeferred",
                    "playing",
                    "next",
                    "prev",
                    "seekTo" -> {
                        commands.add(method to args?.firstOrNull())
                        null
                    }
                    else -> null
                }
            }
        callback =
            MediaSessionInterface(
                context,
                manager,
                proxy<PlaybackCommand.Factory>(),
                proxy<MusicRepository>(),
                telemetry,
            )
        imageLoader = ImageLoader.Builder(context).build()
        holder =
            MediaSessionHolder.Factory(
                    manager,
                    BitmapProvider(context, imageLoader),
                    ImageSettingsImpl(context),
                    callback,
                    TopwayLauncherIntegrationCoordinator(context, journal),
                    telemetry,
                )
                .create(context, proxy<ForegroundListener>())
        holder.attach()
    }

    @After
    fun tearDown() {
        holder.release()
        imageLoader.shutdown()
    }

    @Test
    @Config(shadows = [WidgetPublications::class])
    fun `generic widget skips absent hosts and bounds every layout failure`() {
        val framework = Shadow.extract<WidgetPublications>(AppWidgetManager.getInstance(context))
        val widget = WidgetProvider()
        val state =
            WidgetComponent.PlaybackState.fromRaw(rawTrack(), false, RepeatMode.NONE, false, 0L)
        var settingsReads = 0
        val settings =
            proxy<UISettings> { _, _ ->
                settingsReads++
                false
            }
        widget.update(context, settings, state)
        assertEquals(0, settingsReads)
        assertEquals(0, framework.updates)
        framework.ids = intArrayOf(12)
        widget.update(context, settings, state)
        assertEquals(1, framework.updates)
        assertEquals(2, framework.queries)
        framework.failure = IllegalStateException("host unavailable")
        widget.update(context, settings, state)
        assertEquals(2, framework.updates)
        assertEquals(1, framework.resets)
        framework.failure =
            IllegalArgumentException(
                "RemoteViews for widget update exceeds maximum bitmap memory usage"
            )
        widget.update(context, settings, state)
        assertEquals(9, framework.updates)
        assertEquals(2, framework.resets)
        assertEquals(4, framework.queries)
    }

    @Test
    fun `real unplug and noisy edges pause raw playback without requiring a canonical song`() {
        val widgets =
            WidgetComponent.Factory(
                    ImageSettingsImpl(context),
                    BitmapProvider(context, imageLoader),
                    manager,
                    proxy<UISettings>(),
                )
                .create(context)
        val receiver =
            SystemPlaybackReceiver.Factory(manager, proxy<PlaybackSettings> { _, _ -> false })
                .create(context, widgets) {}
        val noisy = Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        receiver.onReceive(context, noisy)
        assertTrue(commands.isEmpty())
        raw = rawTrack()
        receiver.onReceive(context, noisy)
        receiver.onReceive(context, Intent(AudioManager.ACTION_HEADSET_PLUG).putExtra("state", 1))
        receiver.onReceive(context, Intent(AudioManager.ACTION_HEADSET_PLUG).putExtra("state", 0))
        assertEquals(listOf("playing" to false, "playing" to false), commands)
    }

    @Test
    fun `bounded HOME Play dispatches one cold restore with the original expiry`() {
        val deadline = SystemClock.elapsedRealtime() + MediaSessionInterface.HOME_PLAY_MAX_WINDOW_MS
        callback.onCustomAction(
            "org.oxycblt.auxio.action.HOME_PLAY_V1",
            Bundle().apply {
                putInt("protocol", 1)
                putLong("deadline_elapsed_ms", deadline)
            },
        )
        assertEquals(
            listOf(
                "playDeferred" to
                    DeferredPlayback.RestoreState(
                        play = true,
                        fallback = null,
                        deadlineElapsedMs = deadline,
                    )
            ),
            commands,
        )
    }

    @Test
    fun `expired malformed and oversized HOME Play cannot resume a prepared track`() {
        raw = rawTrack()
        val now = SystemClock.elapsedRealtime()
        for (remaining in listOf(-1L, 0L, 6_100L, 7_700L)) {
            callback.onCustomAction(
                "org.oxycblt.auxio.action.HOME_PLAY_V1",
                Bundle().apply {
                    putInt("protocol", 1)
                    putLong("deadline_elapsed_ms", now + remaining)
                },
            )
        }
        callback.onCustomAction("org.oxycblt.auxio.action.HOME_PLAY_V1", null)
        assertEquals(emptyList<Pair<String, Any?>>(), commands)
        callback.onPlay()
        callback.onPause()
        assertEquals(listOf("playing" to true, "playing" to false), commands)
    }

    @Test
    fun `primitive shuffle notification updates the standard session mode`() {
        val session = ReflectionHelpers.getField<MediaSessionCompat>(holder, "mediaSession")
        shuffled = true
        holder.onQueueWindowChanged(null)
        assertEquals(
            android.support.v4.media.session.PlaybackStateCompat.SHUFFLE_MODE_ALL,
            session.controller.shuffleMode,
        )
        shuffled = false
        holder.onQueueWindowChanged(null)
        assertEquals(
            android.support.v4.media.session.PlaybackStateCompat.SHUFFLE_MODE_NONE,
            session.controller.shuffleMode,
        )
    }

    @Test
    fun `cold prepare never plays and one Play requests one restore`() {
        callback.onPrepare()
        callback.onPlay()
        assertEquals(
            listOf(
                "playDeferred" to DeferredPlayback.RestoreState(play = false),
                "playDeferred" to
                    DeferredPlayback.RestoreState(
                        play = true,
                        fallback = DeferredPlayback.ShuffleAll(play = true),
                    ),
            ),
            commands,
        )
    }

    @Test
    fun `prepared raw controls use existing playback without another queue restore`() {
        raw = rawTrack()
        callback.onPrepare()
        callback.onPlay()
        callback.onPause()
        callback.onSkipToNext()
        callback.onSkipToPrevious()
        callback.onSeekTo(1200L)
        assertEquals(
            listOf(
                "playing" to true,
                "playing" to false,
                "next" to null,
                "prev" to null,
                "seekTo" to 1200L,
            ),
            commands,
        )
    }

    @Test
    fun `raw restore and natural next publish an actual current queue item without library hydration`() {
        raw = rawTrack()
        holder.onNewPlayback(null, emptyList(), index, false)
        assertRawQueue()
        // The primitive queue moves before the rich Song library is available.
        index = 7
        raw = rawTrack().copy(uriString = "file:///storage/usbdisk0/next.flac", title = "Next")
        holder.onRawPlaybackMetadataChanged(raw)
        assertRawQueue()
        holder.onQueueWindowChanged(null)
        assertRawQueue()
        holder.onQueueChanged(
            emptyList(),
            index,
            QueueChange(QueueChange.Type.MAPPING, UpdateInstructions.Diff),
        )
        assertRawQueue()
        index = 6
        raw = rawTrack()
        holder.onRawPlaybackMetadataChanged(raw)
        assertRawQueue()
        // Losing current identity may not advertise a phantom queue index.
        raw = null
        holder.onRawPlaybackMetadataChanged(null)
        val publication = publication()
        assertEquals(0, publication.publishedQueue?.size ?: 0)
        assertEquals(
            MediaSession.QueueItem.UNKNOWN_ID.toLong(),
            publication.publishedState?.activeQueueItemId,
        )
    }

    @Test
    fun `index acknowledgement keeps current primitive metadata and explicit source loss clears it`() {
        raw = rawTrack()
        holder.onRawPlaybackMetadataChanged(raw)
        holder.onIndexMoved(index)
        assertEquals(
            raw?.uriString,
            publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID),
        )
        assertEquals(
            "Cold track",
            publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_TITLE),
        )
        raw = rawTrack().copy(uriString = "file:///storage/usbdisk0/next.flac", title = "Next")
        index++
        holder.onIndexMoved(index)
        assertEquals("Next", publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_TITLE))
        raw = null
        holder.onIndexMoved(index)
        assertTrue(
            publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_TITLE).isNullOrEmpty()
        )
    }

    @Test
    fun `session acknowledges Play only when decoder advances and keeps raw metadata while buffering`() {
        raw = rawTrack()
        holder.onRawPlaybackMetadataChanged(raw)
        assertSessionProgression(true, false, PlaybackState.STATE_BUFFERING)
        assertSessionProgression(true, true, PlaybackState.STATE_PLAYING)
        assertSessionProgression(true, false, PlaybackState.STATE_BUFFERING)
        assertSessionProgression(false, false, PlaybackState.STATE_PAUSED)
    }

    @Test
    fun `buffer transitions keep Pause controls and metadata while publishing every state`() {
        raw = rawTrack()
        holder.onRawPlaybackMetadataChanged(raw)
        val output = publication()
        val metadataCount = output.metadataCount
        val paused = holder.notification.contentRevision
        assertSessionProgression(true, false, PlaybackState.STATE_BUFFERING)
        val playing = holder.notification.contentRevision
        assertTrue(playing != paused)
        raw = rawTrack().copy(positionMs = 1200L, isPlaying = true)
        holder.onRawPlaybackMetadataChanged(raw)
        assertSessionProgression(true, true, PlaybackState.STATE_PLAYING)
        assertSessionProgression(true, false, PlaybackState.STATE_BUFFERING)
        assertEquals(playing, holder.notification.contentRevision)
        assertEquals(metadataCount, output.metadataCount)
        assertSessionProgression(false, false, PlaybackState.STATE_PAUSED)
        assertTrue(playing != holder.notification.contentRevision)
        raw = rawTrack().copy(title = "Corrected title")
        holder.onRawPlaybackMetadataChanged(raw)
        assertEquals(metadataCount + 1, output.metadataCount)
        assertEquals(
            "Corrected title",
            publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_TITLE),
        )
    }

    @Test
    fun `raw position callbacks publish once per decoder acknowledgement without rebuilding the queue`() {
        raw = rawTrack()
        holder.onRawPlaybackMetadataChanged(raw)
        val output = publication()
        val beforeQueues = output.queueCount
        val beforeStates = output.stateCount
        repeat(10) { n ->
            raw = rawTrack().copy(positionMs = 1200L + n, savedAtMs = 90L + n)
            progression = Progression.from(true, true, 1200L + n)
            holder.onProgressionChanged(progression)
            holder.onRawPlaybackMetadataChanged(raw)
        }
        assertEquals(beforeQueues, output.queueCount)
        assertEquals(beforeStates + 10, output.stateCount)
        assertEquals(1209L, output.publishedState?.position)
        assertRawQueue()

        // A later timestamp on an equal-valued Progression is a real update.
        progression = Progression.from(true, true, 1209L)
        holder.onProgressionChanged(progression)
        progression = Progression.from(true, true, 1209L)
        holder.onRawPlaybackMetadataChanged(raw)
        assertEquals(beforeStates + 12, output.stateCount)
        raw = raw?.copy(title = "Retitled", artist = "New artist")
        holder.onRawPlaybackMetadataChanged(raw)
        assertEquals(beforeQueues + 1, output.queueCount)
        assertEquals("Retitled", output.publishedQueue?.single()?.description?.title)
        assertEquals("New artist", output.publishedQueue?.single()?.description?.subtitle)
        index++
        holder.onRawPlaybackMetadataChanged(raw)
        assertEquals(beforeQueues + 2, output.queueCount)
        assertRawQueue()

        raw = null
        holder.onRawPlaybackMetadataChanged(null)
        holder.onQueueWindowChanged(null)
        assertEquals(beforeQueues + 3, output.queueCount)
        assertTrue(output.publishedQueue.isNullOrEmpty())
        assertEquals(
            MediaSession.QueueItem.UNKNOWN_ID.toLong(),
            output.publishedState?.activeQueueItemId,
        )
    }

    @Test
    fun `removing the current last song immediately publishes the remaining active index`() {
        queue = listOf(song(1), song(2))
        index = 1
        holder.onNewPlayback(null, queue, index, false)
        val output = publication()
        assertEquals(1L, output.publishedState?.activeQueueItemId)

        queue = queue.take(1)
        index = 0
        holder.onQueueChanged(
            queue,
            index,
            QueueChange(QueueChange.Type.SONG, UpdateInstructions.Remove(1, 1)),
        )

        assertEquals(0L, output.publishedQueue?.single()?.queueId)
        assertEquals(0L, output.publishedState?.activeQueueItemId)
        assertEquals(
            "Track 1",
            publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_TITLE),
        )
    }

    @Test
    fun `large canonical sessions publish a bounded queue with absolute identifiers`() {
        val first = song(1)
        val second = song(2)
        queue = List(5000) { if (it % 2 == 0) first else second }
        index = 2400
        holder.onNewPlayback(null, queue, index, false)
        val output = publication()
        fun checkWindow() {
            val published = requireNotNull(output.publishedQueue)
            assertTrue("published ${published.size} items", published.size in 1..128)
            val active = published.single { it.queueId == index.toLong() }
            assertEquals(
                index,
                active.description.extras?.getInt(MediaSessionInterface.KEY_QUEUE_POS),
            )
            assertEquals(index.toLong(), output.publishedState?.activeQueueItemId)
            assertEquals(
                (published.first().queueId..published.last().queueId).toList(),
                published.map { it.queueId },
            )
        }
        checkWindow()
        val before = output.queueCount
        repeat(30) {
            index++
            holder.onIndexMoved(index)
            checkWindow()
        }
        assertEquals(before, output.queueCount)
        for (jump in listOf(0, 4999, 2000)) {
            index = jump
            holder.onIndexMoved(index)
            checkWindow()
        }
        queue = queue.reversed()
        holder.onQueueReordered(queue, index, true)
        checkWindow()
        assertEquals(
            "Track 2",
            output.publishedQueue!!.single { it.queueId == index.toLong() }.description.title,
        )
        queue = emptyList()
        raw = rawTrack()
        holder.onNewPlayback(null, queue, index, false)
        assertRawQueue()
        index = -1
        raw = null
        holder.onRawPlaybackMetadataChanged(null)
        assertTrue(output.publishedQueue.isNullOrEmpty())
    }

    @Test
    fun `one primitive window change publishes one session state`() {
        raw = rawTrack()
        holder.onRawPlaybackMetadataChanged(raw)
        val output = publication()
        val before = output.stateCount
        holder.onQueueWindowChanged(null)
        assertEquals(before + 1, output.stateCount)
        assertRawQueue()
    }

    private fun assertSessionProgression(desired: Boolean, advancing: Boolean, expected: Int) {
        progression = Progression.from(desired, advancing, 1200L)
        holder.onProgressionChanged(progression)
        assertEquals(expected, publication().publishedState?.state)
        assertEquals(if (advancing) 1f else 0f, publication().publishedState?.playbackSpeed)
        assertEquals(
            "Cold track",
            publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_TITLE),
        )
        assertTrue(
            publication().publishedState?.customActions?.any {
                it.action == "org.oxycblt.auxio.action.HOME_PLAY_V1"
            } == true
        )
    }

    private fun assertRawQueue() {
        val publication = publication()
        val queue = requireNotNull(publication.publishedQueue)
        assertEquals(1, queue.size)
        assertEquals(index.toLong(), queue.single().queueId)
        assertEquals(index.toLong(), publication.publishedState?.activeQueueItemId)
        assertEquals(raw?.uriString, queue.single().description.mediaId)
        assertEquals(
            raw?.uriString,
            publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID),
        )
    }

    private fun publication(): MetadataPublishingSession {
        val compat = ReflectionHelpers.getField<MediaSessionCompat>(holder, "mediaSession")
        return Shadow.extract(compat.mediaSession as MediaSession)
    }

    @Test
    fun `artwork settings retain raw title artist and identity until explicit clear`() {
        raw = rawTrack()
        holder.onRawPlaybackMetadataChanged(raw)
        val initial = publishedMetadata()
        assertEquals("Cold track", initial.getString(MediaMetadataCompat.METADATA_KEY_TITLE))
        holder.onImageSettingsChanged()
        val refreshed = publishedMetadata()
        val keys =
            listOf(
                MediaMetadataCompat.METADATA_KEY_TITLE,
                MediaMetadataCompat.METADATA_KEY_ARTIST,
                MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE,
                MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE,
                MediaMetadataCompat.METADATA_KEY_MEDIA_ID,
            )
        for (key in keys) {
            assertEquals(key, initial.getString(key), refreshed.getString(key))
        }
        raw = null
        holder.onRawPlaybackMetadataChanged(null)
        assertEquals("", publishedMetadata().getString(MediaMetadataCompat.METADATA_KEY_TITLE))
    }

    private fun publishedMetadata(): MediaMetadataCompat {
        val compat = ReflectionHelpers.getField<MediaSessionCompat>(holder, "mediaSession")
        val framework = compat.mediaSession as MediaSession
        val publishingSession = Shadow.extract<MetadataPublishingSession>(framework)
        return requireNotNull(
            MediaMetadataCompat.fromMediaMetadata(publishingSession.publishedMetadata)
        )
    }

    private fun song(id: Int): Song {
        fun uid(type: Char) =
            requireNotNull(Music.UID.fromString("ua${type}00000000-0000-0000-0000-00000000000$id"))
        val naming = Naming.simple()
        val artist =
            proxy<Artist> { method, _ ->
                when (method) {
                    "getUid" -> uid('r')
                    "getName" -> naming.name("Artist", null)
                    else -> null
                }
            }
        val album =
            proxy<Album> { method, _ ->
                when (method) {
                    "getUid" -> uid('a')
                    "getName" -> naming.name("Album", null)
                    "getArtists" -> listOf(artist)
                    else -> null
                }
            }
        return proxy { method, _ ->
            when (method) {
                "getUid" -> uid('s')
                "getName" -> naming.name("Track $id", null)
                "getAlbum" -> album
                "getArtists" -> listOf(artist)
                "getGenres" -> emptyList<Genre>()
                "getUri" -> Uri.parse("content://test/track/$id")
                "getDurationMs" -> 180000L
                else -> null
            }
        }
    }

    private fun rawTrack() =
        RawPlaybackMetadata(
            title = "Cold track",
            artist = "Cold artist",
            album = "Cold album",
            uriString = "file:///storage/usbdisk0/track.flac",
            path = "/storage/usbdisk0/track.flac",
            durationMs = 10000L,
            positionMs = 800L,
            isPlaying = false,
            savedAtMs = 1L,
        )

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> proxy(
        noinline invoke: (String, Array<out Any?>?) -> Any? = { _, _ -> null }
    ): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) {
            instance,
            method,
            args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()
                "toString" -> T::class.java.simpleName
                else -> invoke(method.name, args)
            }
        } as T
}

@Implements(AppWidgetManager::class)
class WidgetPublications {
    var ids = intArrayOf()
    var queries = 0
    var updates = 0
    var resets = 0
    var failure: RuntimeException? = null

    @Implementation
    fun getAppWidgetIds(component: ComponentName): IntArray {
        queries++
        return ids
    }

    @Implementation fun getAppWidgetOptions(id: Int) = Bundle()

    @Implementation
    fun updateAppWidget(id: Int, views: RemoteViews) {
        updates++
        failure?.let { throw it }
    }

    @Implementation
    fun updateAppWidget(component: ComponentName, views: RemoteViews) {
        resets++
    }
}

/**
 * Capture the outbound framework publication; Robolectric controllers do not mirror session IPC.
 */
@Implements(MediaSession::class)
class MetadataPublishingSession : ShadowMediaSession() {
    var publishedMetadata: MediaMetadata? = null
        private set

    var publishedQueue: List<MediaSession.QueueItem>? = null
        private set

    var queueCount = 0
        private set

    var stateCount = 0
        private set

    var metadataCount = 0
        private set

    var publishedState: PlaybackState? = null
        private set

    @Implementation
    protected fun setQueue(queue: List<MediaSession.QueueItem>?) {
        queueCount++
        publishedQueue = queue
    }

    @Implementation
    protected fun setPlaybackState(state: PlaybackState?) {
        stateCount++
        publishedState = state
    }

    @Implementation
    protected fun setMetadata(metadata: MediaMetadata?) {
        metadataCount++
        publishedMetadata = metadata
    }
}
