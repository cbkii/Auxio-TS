/*
 * Copyright (c) 2024 Auxio Project
 * ExoPlaybackStateHolder.kt is part of Auxio.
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

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.oxycblt.auxio.headunit.ts18.RawFastResumeItem
import org.oxycblt.auxio.headunit.ts18.RawFastResumeValidator
import org.oxycblt.auxio.headunit.ts18.Ts18FirstAudioLatency
import org.oxycblt.auxio.image.ImageSettings
import org.oxycblt.auxio.music.ConfiguredSourcePolicy
import org.oxycblt.auxio.music.IndexingState
import org.oxycblt.auxio.music.MusicRepository
import org.oxycblt.auxio.music.PlaybackReadinessState
import org.oxycblt.auxio.music.SourceScanOutcome
import org.oxycblt.auxio.music.StartupOptionalWorkGate
import org.oxycblt.auxio.music.StartupReadinessController
import org.oxycblt.auxio.music.StartupReadinessState
import org.oxycblt.auxio.music.resolve
import org.oxycblt.auxio.music.resolveNames
import org.oxycblt.auxio.playback.PlaybackSettings
import org.oxycblt.auxio.playback.persist.FastResumeSnapshot
import org.oxycblt.auxio.playback.persist.PersistenceRepository
import org.oxycblt.auxio.playback.persist.QueueDescriptor
import org.oxycblt.auxio.playback.persist.QueueItemRef
import org.oxycblt.auxio.playback.persist.QueueWindow
import org.oxycblt.auxio.playback.persist.QueueWindowPolicy
import org.oxycblt.auxio.playback.replaygain.ReplayGainAudioProcessor
import org.oxycblt.auxio.playback.state.DeferredPlayback
import org.oxycblt.auxio.playback.state.PlaybackCommand
import org.oxycblt.auxio.playback.state.PlaybackStateHolder
import org.oxycblt.auxio.playback.state.PlaybackStateManager
import org.oxycblt.auxio.playback.state.Progression
import org.oxycblt.auxio.playback.state.RawPlaybackMetadata
import org.oxycblt.auxio.playback.state.RawQueue
import org.oxycblt.auxio.playback.state.RepeatMode
import org.oxycblt.auxio.playback.state.RestoreOutcome
import org.oxycblt.auxio.playback.state.ShuffleMode
import org.oxycblt.auxio.playback.state.ShuffleScope
import org.oxycblt.auxio.playback.state.StateAck
import org.oxycblt.musikr.Library
import org.oxycblt.musikr.MusicParent
import org.oxycblt.musikr.Song
import timber.log.Timber as L

// Android 10's FLAC decoder can wedge on malformed residuals. The bundled FFmpeg
// renderer discards just the invalid buffer. Check the actual decoder and sink first.
@OptIn(UnstableApi::class)
internal fun preferFlacExtension(sdk: Int, format: Format, support: (Format) -> Int): Boolean =
    sdk == 29 &&
        format.sampleMimeType == MimeTypes.AUDIO_FLAC &&
        format.cryptoType == C.CRYPTO_TYPE_NONE &&
        format.drmInitData == null &&
        RendererCapabilities.getFormatSupport(support(format)) == C.FORMAT_HANDLED

@OptIn(UnstableApi::class)
class ExoPlaybackStateHolder(
    private val context: Context,
    private val player: ExoPlayer,
    private val playbackManager: PlaybackStateManager,
    private val persistenceRepository: PersistenceRepository,
    private val playbackSettings: PlaybackSettings,
    private val commandFactory: PlaybackCommand.Factory,
    private val replayGainProcessor: ReplayGainAudioProcessor,
    private val musicRepository: MusicRepository,
    private val imageSettings: ImageSettings,
    private val startupReadinessController: StartupReadinessController,
    private val configuredSourcePolicy: ConfiguredSourcePolicy,
    private val optionalWorkGate: StartupOptionalWorkGate,
) :
    PlaybackStateHolder,
    Player.Listener,
    AnalyticsListener,
    MusicRepository.UpdateListener,
    PlaybackSettings.Listener,
    ImageSettings.Listener {
    private val saveJob = SupervisorJob()
    private val mainJob = SupervisorJob()
    private val saveScope = CoroutineScope(Dispatchers.IO + saveJob)
    private val restoreScope = CoroutineScope(Dispatchers.IO + saveJob)
    private val mainScope = CoroutineScope(Dispatchers.Main.immediate + mainJob)
    private var currentSaveJob: Job? = null
    private val persistenceGeneration = java.util.concurrent.atomic.AtomicLong()
    private val fastResumeSaveMutex = Mutex()
    @Volatile private var currentRestoreJob: Job? = null
    @Volatile private var restoreGeneration = 0L
    private val restoreIntentArbiter =
        RestoreIntentArbiter(startupAudioAvailable = ::startupAudioAvailable)
    // Main-thread owner of a bounded HOME request waiting for decoder readiness. No audio
    // focus or playWhenReady is acquired until STATE_READY inside the original deadline.
    private val homePlayGate = HomePlayDeadlineGate { android.os.SystemClock.elapsedRealtime() }
    private var homePlayExpiry: Job? = null
    private var openAudioEffectSession = C.AUDIO_SESSION_ID_UNSET
    private var advancingAudioSinceError = false
    private val stallRecovery = AudioStallRecovery()
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ducker = GuidanceDucker(context, player, mainHandler, mainScope)
    private var audioFocusState = AudioFocusPolicy.State()
    // Keep the request registered through transient loss to receive gain and accept
    // explicit Pause. Registration alone cannot authorise a new playback commit.
    private var hasAudioFocus = false
    private var focusInterrupted = false
    private var pauseFromAudioFocus = false
    private var rawFastResumeItem: RawFastResumeItem? = null
    private var rawFastResumeQueueDescriptor: QueueDescriptor? = null
    private var rawFastResumeAllowsAllSongsFallback = false
    private var rawFastResumePendingNavigation: RawPendingNavigation? = null
    private var rawFastResumeReconciliationJob: Job? = null
    private var rawFastResumeReconciliationGeneration: Long? = null
    private var rawFastResumeReconciliationOutcome: SourceScanOutcome? = null
    private var activePrimitiveWindow: QueueWindow? = null
    private var canonicalCurrentSourceLease: CanonicalCurrentSourceLease? = null
    private val primitiveHandoffGate = PrimitiveQueueHandoffGate()
    private var primitivePromotionPreparationJob: Job? = null
    private var primitivePromotionPreparationKey: PrimitiveQueueHandoffGate.Key? = null
    private var primitivePromotionPreparationGeneration: Long? = null
    private var preparedPrimitivePromotion: PreparedPrimitivePromotion? = null
    private var fastResumeCanonicalRetryJob: Job? = null
    private var latestDeviceLibraryGeneration = 0L
    private var latestDeviceSourceOutcome: SourceScanOutcome? = null
    /** Library generation against which persisted-queue hydration most recently failed. */
    private var fastResumeHydrationFailedGeneration: Long? = null
    private val pendingPrimitivePromotionActions = mutableListOf<() -> Unit>()
    private var primitiveNavigationJob: Job? = null
    private var primitivePrefetchJob: Job? = null
    private val primitiveMutationMutex = Mutex()
    private var pendingPrimitiveMutations = 0
    private var released = false

    private data class PrimitiveNavigationRequest(
        val target: Int,
        val generation: Long,
        val intentVersion: Long,
        val play: Boolean,
        val remainingRevisionReads: Int = 4,
    )

    private var pendingPrimitiveRequest: PrimitiveNavigationRequest? = null
    private var pendingPrimitiveTarget: Int? = null
    private var primitiveNavigationGeneration = 0L
    private var transportIntentVersion = 0L
    private var pendingRawShuffle: Boolean? = null
    private var rawShuffleGeneration = 0L
    private var pendingRawMutations = 0
    private var queueCommitInProgress = false
    private var transportLogStart = 0L
    private var transportLogCount = 0
    private var transportCommandId = 0L

    private fun traceTransport(event: String, target: Int = -1) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - transportLogStart >= 1000L) {
            transportLogStart = now
            transportLogCount = 0
        }
        if (transportLogCount++ >= 24) return
        val descriptor = activePrimitiveWindow?.descriptor ?: rawFastResumeQueueDescriptor
        L.tag("TS18Transport")
            .i(
                "event=$event command=$transportCommandId transport=$transportIntentVersion restore=$restoreGeneration navigation=$primitiveNavigationGeneration session=${descriptor?.sessionId ?: -1} revision=${descriptor?.revision ?: -1} committed=${descriptor?.currentLogicalPosition ?: player.currentMediaItemIndex} target=$target positionMs=${player.currentPosition.coerceAtLeast(0L)} rewindPrev=${playbackSettings.rewindWithPrev} player=${player.playbackState} play=${player.playWhenReady} raw=${rawFastResumeItem != null} primitive=${activePrimitiveWindow != null} commit=$queueCommitInProgress"
            )
    }

    private var pendingLibraryRestoreAfterRawFailure: DeferredPlayback.RestoreState? = null
    private var markedFirstAdvancingAudio = false

    // The retained decoder item remains in the timeline after Next. Its mapping belongs to
    // that immutable item, not to whichever item happens to be current on the next callback.
    private data class CanonicalCurrentSourceLease(val item: MediaItem, val song: Song)

    private fun retainedSong(item: MediaItem?): Song? =
        canonicalCurrentSourceLease?.takeIf { it.item == item }?.song

    private data class RawPendingNavigation(val skipDelta: Int, val seekPositionMs: Long?)

    private data class PersistedQueueHydration(
        val songs: List<Song>,
        val currentHeapIndex: Int,
        val shuffledMapping: List<Int>,
        val parent: MusicParent?,
    )

    private data class PreparedPrimitivePromotion(
        val key: PrimitiveQueueHandoffGate.Key,
        val libraryGeneration: Long,
        val library: Library,
        val songs: List<Song>,
        val currentHeapIndex: Int,
        val shuffledMapping: List<Int>,
        val parent: MusicParent?,
        val droppedCount: Int,
    )

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener(::onAudioFocusChanged)
    private val focusRequest: AudioFocusRequestCompat =
        AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributesCompat.Builder()
                    .setUsage(AudioAttributesCompat.USAGE_MEDIA)
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            // Android Q otherwise applies VolumeShaper itself and may suppress CAN_DUCK.
            // Request the callback and apply a single player ramp.
            .setWillPauseWhenDucked(true)
            .build()

    var sessionOngoing = false
        private set

    val hasRawFastResume: Boolean
        get() = rawFastResumeItem != null

    val rawFastResumeDurationMs: Long?
        get() = rawFastResumeItem?.durationMs?.takeIf { it > 0L }

    override val isAudioFocusHeld: Boolean
        get() = hasAudioFocus

    override val primitiveQueueWindow: QueueWindow?
        get() = activePrimitiveWindow

    override val shuffleScopeHint: ShuffleScope?
        get() =
            if (rawFastResumeItem == null) {
                null
            } else {
                pendingRawShuffle?.let { if (it) ShuffleScope.ALL else ShuffleScope.OFF }
                    ?: rawFastResumeQueueDescriptor?.shuffleScope
            }

    fun attach() {
        playbackManager.registerStateHolder(this)
        musicRepository.addUpdateListener(this)
        player.addListener(this)
        player.addAnalyticsListener(this)
        replayGainProcessor.attach()
        ducker.attach()
        playbackSettings.registerListener(this)
        imageSettings.registerListener(this)
    }

    fun release() {
        released = true
        cancelActiveRestore("holder-release", notify = false)
        mainJob.cancel()
        saveJob.cancel()
        playbackManager.unregisterStateHolder(this)
        musicRepository.removeUpdateListener(this)
        player.removeAnalyticsListener(this)
        player.removeListener(this)
        ducker.release()
        replayGainProcessor.release()
        imageSettings.unregisterListener(this)
        playbackSettings.unregisterListener(this)
        abandonAudioFocus()
        updateAudioEffectSession(C.AUDIO_SESSION_ID_UNSET)
        player.release()
    }

    override var parent: MusicParent? = null
        private set

    override val progression: Progression
        get() {
            if (player.currentMediaItem == null) return Progression.nil()
            val duration = activeDurationLimitMs()
            val clampedPosition = player.currentPosition.coerceAtLeast(0).coerceAtMost(duration)
            return Progression.from(player.playWhenReady, player.isPlaying, clampedPosition)
        }

    private fun activeDurationLimitMs(): Long {
        activePrimitiveWindow
            ?.currentItem
            ?.durationMs
            ?.takeIf { it > 0L }
            ?.let {
                return it
            }
        rawFastResumeItem
            ?.durationMs
            ?.takeIf { it > 0L }
            ?.let {
                return it
            }
        retainedSong(player.currentMediaItem)
            ?.durationMs
            ?.takeIf { it > 0L }
            ?.let {
                return it
            }
        player.currentMediaItem
            ?.song
            ?.durationMs
            ?.takeIf { it > 0L }
            ?.let {
                return it
            }
        return Long.MAX_VALUE
    }

    override val repeatMode
        get() =
            activePrimitiveWindow?.descriptor?.repeatMode
                ?: when (val repeatMode = player.repeatMode) {
                    Player.REPEAT_MODE_OFF -> RepeatMode.NONE
                    Player.REPEAT_MODE_ONE -> RepeatMode.TRACK
                    Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                    else -> throw IllegalStateException("Unknown repeat mode: $repeatMode")
                }

    override val audioSessionId: Int
        get() = player.audioSessionId

    override val ownsPlaybackWork: Boolean
        get() =
            player.mediaItemCount > 0 ||
                currentRestoreJob?.isActive == true ||
                activePrimitiveWindow != null ||
                rawFastResumeItem != null ||
                pendingPrimitiveTarget != null ||
                queueCommitInProgress

    override val currentSourceUri: String?
        get() = player.currentMediaItem?.localConfiguration?.uri?.toString()

    override val rawPlaybackMetadata: RawPlaybackMetadata?
        get() {
            rawFastResumeItem?.let {
                val state = progression
                return it.toRawPlaybackMetadata(
                    positionMs = state.calculateElapsedPositionMs().coerceAtLeast(0L),
                    playing = state.isPlaying,
                )
            }
            val window = activePrimitiveWindow ?: return null
            val item = window.currentItem ?: return null
            val state = progression
            return RawPlaybackMetadata(
                title = item.titleFallback,
                artist = item.artistFallback,
                album = item.albumFallback,
                uriString = item.uri.orEmpty(),
                path = item.pathFallback,
                durationMs = item.durationMs,
                positionMs = state.calculateElapsedPositionMs().coerceAtLeast(0L),
                isPlaying = state.isPlaying,
                savedAtMs = window.descriptor.updatedAtMs,
            )
        }

    override fun resolveQueue(): RawQueue {
        if (activePrimitiveWindow != null) return RawQueue.nil()
        // Canonical MediaItem tags already own this queue. A temporarily unavailable
        // browse library must not erase the identity of an existing decoding timeline.
        val currentPlayerIndex = player.currentMediaItemIndex
        val songs =
            List(player.mediaItemCount) { i ->
                val item = player.getMediaItemAt(i)
                item.song
                    ?: retainedSong(item)
                    ?: run {
                        L.w("Canonical queue contains unresolved player items after handoff")
                        return RawQueue.nil()
                    }
            }
        val shuffledMapping =
            if (player.shuffleModeEnabled) {
                player.unscrambleQueueIndices()
            } else {
                emptyList()
            }
        return RawQueue(songs, shuffledMapping, currentPlayerIndex)
    }

    override fun resolveQueueAfterSeek(previous: RawQueue): RawQueue {
        // IndexMoved is a transport acknowledgement only. Every structural edit
        // publishes its own new queue. Retain the mirror when the decoder agrees.
        val i = player.currentMediaItemIndex
        val current = player.currentMediaItem
        if (
            activePrimitiveWindow == null &&
                rawFastResumeItem == null &&
                current != null &&
                i in previous.heap.indices &&
                previous.heap.size == player.mediaItemCount &&
                previous.isShuffled == player.shuffleModeEnabled &&
                (current.song ?: retainedSong(current)) === previous.heap[i]
        ) {
            return previous.copy(heapIndex = i)
        }
        return resolveQueue()
    }

    override fun handleDeferred(action: DeferredPlayback): Boolean {
        if (action is DeferredPlayback.RestoreState) {
            if (action.startup) {
                // The dashboard can already own a prepared decoder even with empty UI mirrors.
                // Never rewind it or take another source's focus for automatic playback.
                if (player.currentMediaItem != null) {
                    if (action.play && !player.playWhenReady && startupAudioAvailable())
                        playing(true)
                    return true
                }
                if (action.play && !startupAudioAvailable()) {
                    return handleDeferred(DeferredPlayback.RestoreState(play = false))
                }
            }
            if (!action.play && action.fallback == null && ownsPlaybackWork) {
                traceTransport("prepare-joined")
                return true
            }
            Ts18FirstAudioLatency.mark("restore_requested")
            startPrimitiveQueueRestore(action)
            return true
        }

        val library = musicRepository.library?.takeIf { !it.empty() }
        if (library == null) {
            if (action is DeferredPlayback.Open) {
                startDirectOpen(action)
                return true
            }
            return false
        }

        when (action) {
            is DeferredPlayback.RestoreState -> return false
            is DeferredPlayback.ShuffleAll -> {
                L.d("Shuffling all tracks")
                playbackManager.play(
                    requireNotNull(commandFactory.all(ShuffleMode.ON)) {
                        "Invalid playback parameters"
                    },
                    // Launch policy ran at admission. The resolved fallback can carry
                    // a newer Pause or a passive request even when autoplay is enabled.
                    action.play,
                )
            }
            is DeferredPlayback.Open -> {
                L.d("Opening specified file")
                restoreScope.launch {
                    val song = findDeferredOpenSong(action, library)
                    if (song == null) {
                        L.w("Unable to resolve opened file ${action.uri}")
                        return@launch
                    }
                    val command =
                        requireNotNull(commandFactory.songFromAll(song, ShuffleMode.IMPLICIT)) {
                            "Invalid playback command"
                        }
                    withContext(Dispatchers.Main) { playbackManager.play(command) }
                }
            }
        }

        return true
    }

    private fun startDirectOpen(action: DeferredPlayback.Open) {
        cancelActiveRestore("direct-open", notify = false)
        val generation = ++restoreGeneration
        currentRestoreJob =
            restoreScope.launch {
                try {
                    val uri = action.uri
                    val snapshot =
                        FastResumeSnapshot(
                            uri = uri.toString(),
                            path =
                                uri.path.takeIf {
                                    uri.scheme.isNullOrBlank() || uri.scheme == "file"
                                },
                            title = uri.lastPathSegment,
                            artist = null,
                            album = null,
                            durationMs = 0L,
                            positionMs = 0L,
                            playing = true,
                            savedAtMs = System.currentTimeMillis(),
                        )
                    val validation =
                        RawFastResumeValidator.validate(context, snapshot, configuredSourcePolicy)
                    withContext(Dispatchers.Main) {
                        if (generation != restoreGeneration) return@withContext
                        when (validation) {
                            is RawFastResumeValidator.Result.Valid -> {
                                startRawFastResume(
                                    validation.item,
                                    play = true,
                                    descriptor = null,
                                    allowAllSongsFallback = true,
                                )
                                completeRestore(generation, RestoreOutcome.RAW_FAST_RESUME_ACTIVE)
                            }
                            is RawFastResumeValidator.Result.Invalid -> {
                                L.w(
                                    "Ignoring invalid Fast Start media ${action.uri}: " +
                                        "${validation.reason} ${validation.detail}"
                                )
                                completeRestore(generation, RestoreOutcome.FAILED)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    L.w(e, "Unable to open Fast Start media ${action.uri}")
                    withContext(Dispatchers.Main) {
                        if (generation == restoreGeneration) {
                            completeRestore(generation, RestoreOutcome.FAILED)
                        }
                    }
                } finally {
                    if (generation == restoreGeneration) currentRestoreJob = null
                }
            }
    }

    private fun startupAudioAvailable(): Boolean =
        audioManager.mode == AudioManager.MODE_NORMAL && !audioManager.isMusicActive

    private fun startPrimitiveQueueRestore(action: DeferredPlayback.RestoreState) {
        traceTransport("prepare-admitted")
        val newlyStarted = restoreIntentArbiter.begin(action)
        // A replacement restore must not inherit an already armed HOME deadline for the
        // previous current source. Coalesced requests retain their shared intent.
        if (newlyStarted) clearHomePlay()
        if (!newlyStarted && currentRestoreJob?.isActive == true) {
            Ts18FirstAudioLatency.mark("restore_coalesced")
            L.d("Coalescing saved-state restore into the active restore generation")
            return
        }
        currentRestoreJob?.cancel()
        optionalWorkGate.onRestoreStarted()
        playbackManager.notifyRestoreOutcome(RestoreOutcome.WAITING_FOR_PLAYER)
        val generation = ++restoreGeneration
        currentRestoreJob =
            restoreScope.launch {
                var rawFallbackDescriptor: QueueDescriptor? = null
                try {
                    Ts18FirstAudioLatency.mark("queue_descriptor_read_start")
                    val descriptor = persistenceRepository.readQueueDescriptor()
                    rawFallbackDescriptor = descriptor
                    Ts18FirstAudioLatency.mark("queue_descriptor_read_end")
                    if (descriptor == null) {
                        if (!publishQueueReadyIfCurrent(generation)) return@launch
                        startRawFallback(generation, descriptor)
                        return@launch
                    }

                    var attempts = 0
                    while (generation == restoreGeneration) {
                        val intent = restoreIntentArbiter.snapshot()
                        val target =
                            (descriptor.currentLogicalPosition.toLong() + intent.skipDelta)
                                .coerceIn(0L, (descriptor.totalCount - 1).coerceAtLeast(0).toLong())
                                .toInt()
                        val requested = descriptor.copy(currentLogicalPosition = target)
                        Ts18FirstAudioLatency.mark("queue_window_read_start")
                        var window = persistenceRepository.readQueueWindowAround(requested, target)
                        Ts18FirstAudioLatency.mark("queue_window_read_end")
                        var current = window?.currentItem
                        if (current?.hasPlayableReference != true) {
                            val snapshot = persistenceRepository.readFastResumeSnapshot()
                            if (snapshot != null) {
                                persistenceRepository.enrichQueueItem(descriptor, target, snapshot)
                                window =
                                    persistenceRepository.readQueueWindowAround(requested, target)
                                current = window?.currentItem
                            }
                        }
                        val playableWindow = window?.contiguousPlayableWindow()
                        if (playableWindow == null || current?.hasPlayableReference != true) {
                            if (!publishQueueReadyIfCurrent(generation)) return@launch
                            startRawFallback(generation, descriptor)
                            return@launch
                        }

                        val attached =
                            withContext(Dispatchers.Main) {
                                if (generation != restoreGeneration) return@withContext true
                                val latest = restoreIntentArbiter.snapshot()
                                if (latest.version != intent.version && attempts < 3) {
                                    return@withContext false
                                }
                                val latestTarget =
                                    (descriptor.currentLogicalPosition.toLong() + latest.skipDelta)
                                        .coerceIn(
                                            0L,
                                            (descriptor.totalCount - 1).coerceAtLeast(0).toLong(),
                                        )
                                        .toInt()
                                if (
                                    latestTarget != target &&
                                        playableWindow.globalToLocal(latestTarget) == null
                                ) {
                                    return@withContext false
                                }
                                val finalIntent = restoreIntentArbiter.finish()
                                val position =
                                    finalIntent.seekPositionMs
                                        ?: if (finalIntent.skipDelta != 0) 0L
                                        else descriptor.positionMs
                                attachPrimitiveWindow(
                                    window = playableWindow,
                                    targetLogicalPosition = latestTarget,
                                    positionMs = position,
                                    play =
                                        finalIntent.deadlineElapsedMs == null &&
                                            restoredPlayAllowed(finalIntent),
                                )
                                armHomePlay(finalIntent)
                                Ts18FirstAudioLatency.mark("primitive_window_attached")
                                if (!publishQueueReadyIfCurrent(generation)) return@withContext true
                                completeRestore(
                                    generation,
                                    RestoreOutcome.RESTORED_EXISTING_SESSION,
                                )
                                true
                            }
                        if (attached) return@launch
                        attempts += 1
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    L.w(e, "Unable to restore primitive playback queue")
                    if (publishQueueReadyIfCurrent(generation)) {
                        startRawFallback(generation, rawFallbackDescriptor)
                    }
                } finally {
                    if (generation == restoreGeneration) currentRestoreJob = null
                }
            }
    }

    private fun publishQueueReadyIfCurrent(generation: Long): Boolean {
        if (generation != restoreGeneration) return false
        startupReadinessController.publishCapability(StartupReadinessState.QueueReady)
        return true
    }

    private suspend fun startRawFallback(generation: Long, descriptor: QueueDescriptor?) {
        if (generation != restoreGeneration) return
        playbackManager.notifyRestoreOutcome(RestoreOutcome.WAITING_FOR_LIBRARY)
        tryStartRawFastResume(generation, descriptor)
    }

    private fun QueueWindow.contiguousPlayableWindow(): QueueWindow? {
        val current = currentLocalPosition
        if (current !in items.indices || !items[current].hasPlayableReference) return null
        var start = current
        while (start > 0 && items[start - 1].hasPlayableReference) start--
        var end = current + 1
        while (end < items.size && items[end].hasPlayableReference) end++
        val subset = items.subList(start, end)
        return QueueWindow(
            descriptor = descriptor,
            startLogicalPosition = startLogicalPosition + start,
            items = subset,
        )
    }

    private fun attachPrimitiveWindow(
        window: QueueWindow,
        targetLogicalPosition: Int,
        positionMs: Long,
        play: Boolean,
        allowImmediatePromotion: Boolean = true,
    ) {
        val localTarget = window.globalToLocal(targetLogicalPosition) ?: return
        persistenceGeneration.incrementAndGet()
        val mediaItems = window.items.mapNotNull { it.buildPrimitiveMediaItemOrNull() }
        if (mediaItems.size != window.items.size) {
            L.w("Primitive queue window contains unresolved media references")
            return
        }
        val descriptor =
            window.descriptor.copy(
                currentLogicalPosition = targetLogicalPosition,
                repeatMode =
                    activePrimitiveWindow
                        ?.descriptor
                        ?.takeIf { it.sessionId == window.descriptor.sessionId }
                        ?.repeatMode ?: window.descriptor.repeatMode,
                positionMs = positionMs.coerceAtLeast(0L),
                updatedAtMs = System.currentTimeMillis(),
            )
        activePrimitiveWindow = window.copy(descriptor = descriptor)
        traceTransport("window-committed", targetLogicalPosition)
        canonicalCurrentSourceLease = null
        clearRawFastResumeState()
        pendingLibraryRestoreAfterRawFailure = null
        parent = null
        player.shuffleModeEnabled = false
        queueCommitInProgress = true
        try {
            applyRepeat(descriptor.repeatMode)
            player.setMediaItems(mediaItems, localTarget, descriptor.positionMs)
        } finally {
            queueCommitInProgress = false
        }
        Ts18FirstAudioLatency.mark("player_prepare")
        player.prepare()
        sessionOngoing = true
        startupReadinessController.publishPlaybackReadiness(PlaybackReadinessState.QUEUE_RESTORED)
        if (play) playing(true) else player.playWhenReady = false
        if (playbackManager.repeatMode != descriptor.repeatMode)
            playbackManager.ack(this, StateAck.RepeatModeChanged)
        playbackManager.ack(this, StateAck.QueueWindowChanged)
        playbackManager.ack(this, StateAck.ProgressionChanged)
        deferSave()
        maybePrefetchPrimitiveWindow()
        armFastResumeCanonicalRetry()
        if (allowImmediatePromotion) {
            fastResumeHydrationLibrary()?.let { library ->
                primitiveHandoffGate.onLibraryChanged(activePrimitiveWindow!!.promotionKey())
                preparePrimitivePromotion(library, force = true)
            }
        }
    }

    private fun QueueItemRef.buildPrimitiveMediaItemOrNull(): MediaItem? {
        val parsed =
            uri?.takeIf { it.isNotBlank() }?.let(Uri::parse)
                ?: pathFallback
                    ?.takeIf { RawFastResumeValidator.isAllowedDirectPath(it) }
                    ?.let { Uri.fromFile(java.io.File(it)) }
                ?: return null
        val scheme = parsed.scheme?.lowercase()
        if (scheme !in setOf("content", "file")) return null
        val metadata =
            MediaMetadata.Builder()
                .setTitle(displayTitle)
                .setArtist(artistFallback)
                .setAlbumTitle(albumFallback)
                .build()
        return MediaItem.Builder().setUri(parsed).setMediaMetadata(metadata).setTag(this).build()
    }

    private fun navigatePrimitive(targetLogicalPosition: Int, play: Boolean) {
        val window = activePrimitiveWindow ?: return
        val navigationGeneration = ++primitiveNavigationGeneration
        val intentVersion = transportIntentVersion
        val safeTarget = targetLogicalPosition.coerceIn(0, window.descriptor.totalCount - 1)
        val local = window.globalToLocal(safeTarget)
        if (local != null && window.items[local].hasPlayableReference) {
            pendingPrimitiveTarget = null
            pendingPrimitiveRequest = null
            activePrimitiveWindow =
                window.copy(
                    descriptor =
                        window.descriptor.copy(
                            currentLogicalPosition = safeTarget,
                            positionMs = 0L,
                            updatedAtMs = System.currentTimeMillis(),
                        )
                )
            if (!play) playing(false)
            player.seekTo(local, C.TIME_UNSET)
            if (play) playing(true)
            playbackManager.ack(this, StateAck.QueueWindowChanged)
            playbackManager.ack(this, StateAck.ProgressionChanged)
            deferSave()
            maybePrefetchPrimitiveWindow()
            return
        }

        synchronized(this) {
            pendingPrimitiveTarget = safeTarget
            pendingPrimitiveRequest =
                PrimitiveNavigationRequest(safeTarget, navigationGeneration, intentVersion, play)
            if (primitiveNavigationJob?.isActive == true) return
            primitiveNavigationJob =
                restoreScope.launch {
                    try {
                        while (true) {
                            val request =
                                synchronized(this@ExoPlaybackStateHolder) {
                                    pendingPrimitiveRequest?.also { pendingPrimitiveRequest = null }
                                } ?: break
                            val descriptor =
                                withContext(Dispatchers.Main) { activePrimitiveWindow?.descriptor }
                                    ?: break
                            if (descriptor.totalCount <= 0) break
                            val target = request.target.coerceIn(0, descriptor.totalCount - 1)
                            val requested = descriptor.copy(currentLogicalPosition = target)
                            val loaded =
                                persistenceRepository
                                    .readQueueWindowAround(requested, target)
                                    ?.contiguousPlayableWindow()
                            withContext(Dispatchers.Main) {
                                commitPrimitiveNavigation(request, descriptor, loaded, target)
                            }
                        }
                    } finally {
                        val pending =
                            synchronized(this@ExoPlaybackStateHolder) {
                                primitiveNavigationJob = null
                                pendingPrimitiveRequest?.also { pendingPrimitiveRequest = null }
                            }
                        if (pending != null) {
                            withContext(Dispatchers.Main) {
                                navigatePrimitive(
                                    pending.target,
                                    if (pending.intentVersion == transportIntentVersion)
                                        pending.play
                                    else player.playWhenReady,
                                )
                            }
                        }
                    }
                }
        }
    }

    /**
     * Commit on the main playback owner; persistence results carry no independent play authority.
     */
    private fun commitPrimitiveNavigation(
        request: PrimitiveNavigationRequest,
        descriptor: QueueDescriptor,
        loaded: QueueWindow?,
        target: Int,
    ) {
        val current = activePrimitiveWindow?.descriptor ?: return
        if (
            request.generation != primitiveNavigationGeneration ||
                current.sessionId != descriptor.sessionId
        )
            return
        if (current.revision != descriptor.revision && request.remainingRevisionReads > 0) {
            // A mutation invalidates old rows, not the still-current transport command.
            // Only a changed revision permits another read, with a fixed request budget.
            synchronized(this) {
                pendingPrimitiveRequest =
                    request.copy(remainingRevisionReads = request.remainingRevisionReads - 1)
            }
            return
        }
        pendingPrimitiveTarget = null
        if (loaded == null || current.revision != descriptor.revision) {
            if (
                player.playbackState == Player.STATE_ENDED &&
                    request.intentVersion == transportIntentVersion
            )
                playing(false)
            L.w("Unable to load primitive queue target $target")
            return
        }
        attachPrimitiveWindow(
            window = loaded,
            targetLogicalPosition = target,
            positionMs = 0L,
            play =
                if (request.intentVersion == transportIntentVersion) request.play
                else player.playWhenReady,
        )
    }

    private fun maybePrefetchPrimitiveWindow() {
        val window = activePrimitiveWindow ?: return
        val current = window.descriptor.currentLogicalPosition
        if (
            !QueueWindowPolicy.shouldPrefetchBefore(window, current) &&
                !QueueWindowPolicy.shouldPrefetchAfter(window, current)
        )
            return
        if (primitivePrefetchJob?.isActive == true || pendingPrimitiveTarget != null) return
        val descriptor = window.descriptor
        val range =
            QueueWindowPolicy.around(
                descriptor.totalCount,
                current,
                QueueWindowPolicy.MAX_LOADED_ITEMS / 2,
            )
        primitivePrefetchJob =
            restoreScope.launch {
                val expanded =
                    persistenceRepository
                        .readQueueWindow(descriptor, range.startInclusive, range.endExclusive)
                        ?.contiguousPlayableWindow() ?: return@launch
                withContext(Dispatchers.Main) {
                    if (released || pendingPrimitiveTarget != null) return@withContext
                    val active = activePrimitiveWindow ?: return@withContext
                    if (
                        active.descriptor.sessionId != descriptor.sessionId ||
                            active.descriptor.revision != descriptor.revision ||
                            active.descriptor.currentLogicalPosition != current ||
                            active.items !== window.items
                    )
                        return@withContext
                    slidePrimitiveWindow(active, expanded)
                }
            }
    }

    private fun slidePrimitiveWindow(active: QueueWindow, expanded: QueueWindow) {
        val oldStart = active.startLogicalPosition
        val oldEnd = active.endLogicalPositionExclusive
        val start = expanded.startLogicalPosition
        val end = expanded.endLogicalPositionExclusive
        val current = active.descriptor.currentLogicalPosition
        if (start >= oldStart && end <= oldEnd) return
        if (
            expanded.descriptor.sessionId != active.descriptor.sessionId ||
                expanded.descriptor.revision != active.descriptor.revision ||
                expanded.descriptor.totalCount != active.descriptor.totalCount ||
                !expanded.containsGlobal(current) ||
                player.mediaItemCount != active.items.size ||
                player.currentMediaItemIndex != active.currentLocalPosition
        )
            return

        // Reuse all overlapping sources. Never prepare, seek or disturb the
        // current decoder for speculative work, even on a changed disk row.
        for (logical in maxOf(start, oldStart) until minOf(end, oldEnd)) {
            if (
                !samePrimitiveSource(
                    active.items[logical - oldStart],
                    expanded.items[logical - start],
                )
            )
                return
        }
        fun additions(from: Int, limit: Int): List<MediaItem>? {
            if (from >= limit) return emptyList()
            return (from until limit).map {
                expanded.items[it - start].buildPrimitiveMediaItemOrNull() ?: return null
            }
        }
        val before = additions(start, oldStart) ?: return
        val after = additions(oldEnd, end) ?: return
        queueCommitInProgress = true
        try {
            if (end < oldEnd) player.removeMediaItems(end - oldStart, active.items.size)
            if (start > oldStart) player.removeMediaItems(0, start - oldStart)
            if (before.isNotEmpty()) player.addMediaItems(0, before)
            if (after.isNotEmpty()) player.addMediaItems(after)
            activePrimitiveWindow =
                expanded.copy(
                    descriptor =
                        active.descriptor.copy(
                            positionMs = player.currentPosition.coerceAtLeast(0L),
                            updatedAtMs = System.currentTimeMillis(),
                        )
                )
            if (
                active.descriptor.repeatMode == RepeatMode.ALL &&
                    expanded.items.size == active.descriptor.totalCount
            ) {
                applyRepeat(RepeatMode.ALL)
            }
        } finally {
            queueCommitInProgress = false
        }
        playbackManager.ack(this, StateAck.QueueWindowChanged)
    }

    private fun synchronizePrimitivePositionFromPlayer(): QueueWindow? {
        val window = activePrimitiveWindow ?: return null
        val global = window.localToGlobal(player.currentMediaItemIndex) ?: return window
        val updated =
            window.copy(
                descriptor =
                    window.descriptor.copy(
                        currentLogicalPosition = global,
                        positionMs = player.currentPosition.coerceAtLeast(0L),
                        updatedAtMs = System.currentTimeMillis(),
                    )
            )
        activePrimitiveWindow = updated
        return updated
    }

    private fun clearPrimitiveQueueState(clearPromotion: Boolean = true) {
        primitiveNavigationGeneration += 1
        primitiveNavigationJob?.cancel()
        primitiveNavigationJob = null
        primitivePrefetchJob?.cancel()
        primitivePrefetchJob = null
        fastResumeCanonicalRetryJob?.cancel()
        fastResumeCanonicalRetryJob = null
        pendingPrimitiveTarget = null
        pendingPrimitiveRequest = null
        val repeat = activePrimitiveWindow?.descriptor?.repeatMode
        activePrimitiveWindow = null
        if (repeat == RepeatMode.ALL && !released) applyRepeat(repeat)
        if (clearPromotion) {
            canonicalCurrentSourceLease = null
            clearPrimitivePromotionState("primitive-queue-cleared")
        }
    }

    private fun clearPrimitivePromotionState(reason: String) {
        if (
            preparedPrimitivePromotion != null ||
                primitivePromotionPreparationJob?.isActive == true ||
                pendingPrimitivePromotionActions.isNotEmpty()
        ) {
            L.d("Clearing Fast Resume canonical handoff state [reason=$reason]")
        }
        primitivePromotionPreparationJob?.cancel()
        primitivePromotionPreparationJob = null
        primitivePromotionPreparationKey = null
        primitivePromotionPreparationGeneration = null
        preparedPrimitivePromotion = null
        pendingPrimitivePromotionActions.clear()
        primitiveHandoffGate.clear()
    }

    private fun QueueWindow.promotionKey() =
        PrimitiveQueueHandoffGate.Key(descriptor.sessionId, descriptor.revision)

    private fun fastResumeHydrationLibrary(): Library? {
        if (
            !FastResumeCanonicalHandoffPolicy.mayHydratePersistedQueue(
                outcome = latestDeviceSourceOutcome,
                expectedOutcome = musicRepository.lastSourceScanOutcome,
            )
        ) {
            return null
        }
        return musicRepository.library?.takeIf { !it.empty() }
    }

    private fun recordFastResumeHydrationFailure(libraryGeneration: Long) {
        fastResumeHydrationFailedGeneration = libraryGeneration
    }

    private fun armFastResumeCanonicalRetry() {
        if (activePrimitiveWindow == null && rawFastResumeItem == null) return
        if (fastResumeCanonicalRetryJob?.isActive == true) return
        fastResumeCanonicalRetryJob =
            mainScope.launch {
                repeat(FastResumeCanonicalHandoffPolicy.MAX_RETRY_ATTEMPTS) { attempt ->
                    delay(FastResumeCanonicalHandoffPolicy.RETRY_INTERVAL_MS)
                    if (activePrimitiveWindow == null && rawFastResumeItem == null) return@launch

                    val library = fastResumeHydrationLibrary()
                    val forceRescan =
                        FastResumeCanonicalHandoffPolicy.shouldForceRescan(
                            hydrationFailedForCurrentGeneration =
                                fastResumeHydrationFailedGeneration ==
                                    latestDeviceLibraryGeneration,
                            libraryAvailable = library != null,
                            outcome = latestDeviceSourceOutcome,
                        )
                    if (library != null && !forceRescan) {
                        activePrimitiveWindow?.let { window ->
                            val key = window.promotionKey()
                            primitiveHandoffGate.onRetry(key)
                            preparePrimitivePromotion(library, force = true)
                        }
                        if (rawFastResumeItem != null) {
                            reconcileRawFastResume(
                                library = library,
                                libraryGeneration = latestDeviceLibraryGeneration,
                                sourceOutcome = latestDeviceSourceOutcome,
                            )
                        }
                    } else if (
                        forceRescan &&
                            (activePrimitiveWindow != null || rawFastResumeItem != null) &&
                            musicRepository.indexingState !is IndexingState.Indexing
                    ) {
                        L.i(
                            "Fast Resume canonical retry forcing source refresh " +
                                "[attempt=${attempt + 1}/" +
                                "${FastResumeCanonicalHandoffPolicy.MAX_RETRY_ATTEMPTS}]"
                        )
                        musicRepository.requestIndex(
                            FastResumeCanonicalHandoffPolicy.forcedRescanRequest()
                        )
                    }
                }
                if (activePrimitiveWindow != null || rawFastResumeItem != null) {
                    L.w(
                        "Fast Resume remained non-canonical after bounded retry window " +
                            "[windowMs=${FastResumeCanonicalHandoffPolicy.RETRY_WINDOW_MS}]"
                    )
                }
                fastResumeCanonicalRetryJob = null
            }
    }

    private fun preparePrimitivePromotion(
        library: Library,
        libraryGeneration: Long = latestDeviceLibraryGeneration,
        force: Boolean = false,
    ) {
        if (pendingPrimitiveMutations > 0 || pendingPrimitiveTarget != null) return
        if (fastResumeHydrationLibrary() !== library) {
            armFastResumeCanonicalRetry()
            return
        }
        val active = activePrimitiveWindow ?: return
        val descriptor = active.descriptor
        val key = active.promotionKey()
        if (
            !force &&
                preparedPrimitivePromotion?.key == key &&
                preparedPrimitivePromotion?.libraryGeneration == libraryGeneration
        ) {
            return
        }
        if (
            !force &&
                primitivePromotionPreparationJob?.isActive == true &&
                primitivePromotionPreparationKey == key &&
                primitivePromotionPreparationGeneration == libraryGeneration
        ) {
            return
        }

        primitivePromotionPreparationJob?.cancel()
        primitivePromotionPreparationKey = key
        primitivePromotionPreparationGeneration = libraryGeneration
        preparedPrimitivePromotion = null
        Ts18FirstAudioLatency.mark("canonical_prepare_start")
        primitivePromotionPreparationJob =
            restoreScope.launch {
                val allItems = persistenceRepository.readAllQueueItems(descriptor)
                val layout = PrimitiveQueuePromotionPolicy.layout(descriptor, allItems)
                val canonicalItems = layout?.itemsByCanonicalPosition.orEmpty()
                val resolver = PrimitiveQueuePromotionResolver(context, library)
                val songsByCanonicalPosition: List<Song?> = canonicalItems.map(resolver::resolve)
                val resolvedHeapIndices =
                    songsByCanonicalPosition
                        .mapIndexedNotNull { index, song -> index.takeIf { song != null } }
                        .toSet()
                val hydrated =
                    layout?.let {
                        PrimitiveQueuePromotionPolicy.hydratedLayout(
                            it,
                            descriptor.currentLogicalPosition,
                            resolvedHeapIndices,
                        )
                    }
                val hydratedSongs =
                    hydrated?.keptHeapIndices?.mapNotNull { songsByCanonicalPosition[it] }.orEmpty()
                val restoredParent =
                    if (hydrated != null && hydrated.droppedCount == 0) {
                        resolvePreparedParent()
                    } else {
                        null
                    }

                withContext(Dispatchers.Main) {
                    if (
                        primitivePromotionPreparationKey != key ||
                            primitivePromotionPreparationGeneration != libraryGeneration
                    ) {
                        return@withContext
                    }
                    primitivePromotionPreparationJob = null
                    primitivePromotionPreparationKey = null
                    primitivePromotionPreparationGeneration = null
                    val current = activePrimitiveWindow ?: return@withContext
                    if (
                        libraryGeneration != latestDeviceLibraryGeneration ||
                            musicRepository.library !== library ||
                            latestDeviceSourceOutcome != musicRepository.lastSourceScanOutcome
                    ) {
                        L.d(
                            "Discarding stale Fast Resume library preparation " +
                                "[preparedGeneration=$libraryGeneration " +
                                "currentGeneration=$latestDeviceLibraryGeneration " +
                                "libraryCurrent=${musicRepository.library === library} " +
                                "outcomeCurrent=" +
                                "${latestDeviceSourceOutcome == musicRepository.lastSourceScanOutcome}]"
                        )
                        fastResumeHydrationLibrary()?.let { currentLibrary ->
                            preparePrimitivePromotion(currentLibrary, force = true)
                        }
                        return@withContext
                    }
                    val currentKey = current.promotionKey()
                    if (currentKey != key) {
                        L.d(
                            "Discarding stale Fast Resume canonical preparation " +
                                "[prepared=$key current=$currentKey]"
                        )
                        preparePrimitivePromotion(library, force = true)
                        return@withContext
                    }

                    if (
                        layout == null ||
                            hydrated == null ||
                            hydratedSongs.size != hydrated.keptHeapIndices.size
                    ) {
                        val unresolved = songsByCanonicalPosition.count { it == null }
                        preparedPrimitivePromotion = null
                        primitiveHandoffGate.onFailed(key)
                        L.w(
                            "Unable to hydrate current Fast Resume item; keeping primitive " +
                                "authority [session=${key.sessionId} revision=${key.revision} " +
                                "items=${allItems.size}/${descriptor.totalCount} unresolved=$unresolved]"
                        )
                        Ts18FirstAudioLatency.mark("canonical_fail_open_current_unresolved")
                        recordFastResumeHydrationFailure(libraryGeneration)
                        armFastResumeCanonicalRetry()
                        drainPendingPrimitivePromotionActions()
                        return@withContext
                    }

                    preparedPrimitivePromotion =
                        PreparedPrimitivePromotion(
                            key = key,
                            libraryGeneration = libraryGeneration,
                            library = library,
                            songs = hydratedSongs,
                            currentHeapIndex = hydrated.currentHeapIndex,
                            shuffledMapping = hydrated.shuffledMapping,
                            parent = restoredParent,
                            droppedCount = hydrated.droppedCount,
                        )
                    primitiveHandoffGate.onPrepared(key)
                    Ts18FirstAudioLatency.mark("canonical_prepare_complete")
                    L.i(
                        "Fast Resume canonical queue prepared for automatic handoff " +
                            "[session=${key.sessionId} revision=${key.revision} " +
                            "count=${hydratedSongs.size} dropped=${hydrated.droppedCount}]"
                    )
                    if (!promotePreparedPrimitiveQueue("library-ready")) {
                        primitiveHandoffGate.onFailed(key)
                        armFastResumeCanonicalRetry()
                    }
                    drainPendingPrimitivePromotionActions()
                }
            }
    }

    /**
     * Resolve the playback context (album/artist/genre/playlist, or null for All Songs) that owns
     * the persisted queue lineage.
     *
     * Queue sessions are only ever created by [PersistenceRepository.saveState], in the same
     * transaction as the legacy row that stores the parent UID; later primitive moves, inserts,
     * removals and reorders mutate that session in place. The parent therefore remains the context
     * of the hydrated queue even when the queue no longer equals the legacy heap snapshot.
     * Requiring exact heap/mapping equality (the previous rule) discarded the parent after any
     * pre-library queue edit, and the following canonical save then erased the persisted parent
     * permanently.
     */
    private suspend fun resolvePreparedParent(): MusicParent? =
        persistenceRepository.readState()?.parent

    private fun deferPrimitiveQueueInteractionUntilPromotion(
        reason: String,
        replay: () -> Unit,
    ): Boolean {
        if (pendingPrimitiveMutations > 0 || pendingPrimitiveTarget != null) return false
        val active = activePrimitiveWindow ?: return false
        val library = fastResumeHydrationLibrary() ?: return false
        val key = active.promotionKey()
        return when (primitiveHandoffGate.requestHandoff(key, libraryReady = true)) {
            PrimitiveQueueHandoffGate.Decision.BYPASS -> false
            PrimitiveQueueHandoffGate.Decision.PROMOTE -> {
                if (!promotePreparedPrimitiveQueue(reason)) {
                    primitiveHandoffGate.onFailed(key)
                    armFastResumeCanonicalRetry()
                }
                false
            }
            PrimitiveQueueHandoffGate.Decision.PREPARE -> {
                L.i(
                    "Deferring Fast Resume queue interaction until automatic canonical handoff " +
                        "[reason=$reason session=${key.sessionId} revision=${key.revision}]"
                )
                pendingPrimitivePromotionActions.add(replay)
                preparePrimitivePromotion(library)
                true
            }
        }
    }

    private fun promotePreparedPrimitiveQueue(reason: String): Boolean {
        if (pendingPrimitiveMutations > 0 || pendingPrimitiveTarget != null) return false
        val active = activePrimitiveWindow ?: return false
        val key = active.promotionKey()
        val prepared = preparedPrimitivePromotion ?: return false
        if (
            prepared.key != key ||
                prepared.libraryGeneration != latestDeviceLibraryGeneration ||
                musicRepository.library !== prepared.library ||
                latestDeviceSourceOutcome != musicRepository.lastSourceScanOutcome ||
                !primitiveHandoffGate.isPrepared(key) ||
                fastResumeHydrationLibrary() == null
        ) {
            return false
        }
        val currentSong = prepared.songs.getOrNull(prepared.currentHeapIndex) ?: return false
        val currentPositionBefore = player.currentPosition.coerceAtLeast(0L)
        val playWhenReadyBefore = player.playWhenReady
        val isPlayingBefore = player.isPlaying
        val playbackStateBefore = player.playbackState
        val audioSessionBefore = player.audioSessionId
        val currentUriBefore = player.currentMediaItem?.localConfiguration?.uri

        persistenceGeneration.incrementAndGet()
        Ts18FirstAudioLatency.mark("canonical_commit_start")
        if (
            !installCanonicalQueueAroundCurrentSource(
                songs = prepared.songs,
                currentHeapIndex = prepared.currentHeapIndex,
                shuffleModeEnabled = prepared.shuffledMapping.isNotEmpty(),
                shuffledMapping = prepared.shuffledMapping,
            )
        ) {
            L.e("Canonical handoff invariant failed; restoring primitive neighbours in place")
            canonicalCurrentSourceLease = null
            if (!restorePrimitiveNeighboursAroundCurrentSource(active)) {
                L.e("Unable to restore primitive neighbours without resetting current source")
            }
            armFastResumeCanonicalRetry()
            return false
        }

        currentSaveJob?.cancel()
        currentSaveJob = null
        primitivePromotionPreparationJob?.cancel()
        primitivePromotionPreparationJob = null
        primitivePromotionPreparationKey = null
        clearPrimitiveQueueState(clearPromotion = false)
        preparedPrimitivePromotion = null
        primitiveHandoffGate.clear()
        clearRawFastResumeState()
        pendingLibraryRestoreAfterRawFailure = null
        parent = prepared.parent
        sessionOngoing = true
        playbackManager.notifyRestoreOutcome(RestoreOutcome.RESTORED_EXISTING_SESSION)
        playbackManager.ack(this, StateAck.NewPlayback)
        playbackManager.ack(this, StateAck.ProgressionChanged)
        traceTransport("canonical-committed")
        Ts18FirstAudioLatency.mark("primitive_queue_promoted")
        Ts18FirstAudioLatency.mark("canonical_active")
        startupReadinessController.publishPlaybackReadiness(PlaybackReadinessState.CANONICAL)
        deferSave()
        L.i(
            "Promoted Fast Resume queue to canonical library authority without current-source " +
                "reset [reason=$reason count=${prepared.songs.size} dropped=${prepared.droppedCount} " +
                "heap=${prepared.currentHeapIndex} positionBefore=$currentPositionBefore " +
                "positionAfter=${player.currentPosition.coerceAtLeast(0L)} " +
                "playWhenReadyBefore=$playWhenReadyBefore playWhenReadyAfter=${player.playWhenReady} " +
                "isPlayingBefore=$isPlayingBefore isPlayingAfter=${player.isPlaying} " +
                "stateBefore=$playbackStateBefore stateAfter=${player.playbackState} " +
                "uriStable=${currentUriBefore == player.currentMediaItem?.localConfiguration?.uri} " +
                "audioSessionBefore=$audioSessionBefore audioSessionAfter=${player.audioSessionId} " +
                "currentUid=${currentSong.uid}]"
        )
        return true
    }

    private fun installCanonicalQueueAroundCurrentSource(
        songs: List<Song>,
        currentHeapIndex: Int,
        shuffleModeEnabled: Boolean,
        shuffledMapping: List<Int>,
    ): Boolean {
        queueCommitInProgress = true
        return try {
            installCanonicalQueueAroundCurrentSourceNow(
                songs,
                currentHeapIndex,
                shuffleModeEnabled,
                shuffledMapping,
            )
        } finally {
            queueCommitInProgress = false
        }
    }

    private fun installCanonicalQueueAroundCurrentSourceNow(
        songs: List<Song>,
        currentHeapIndex: Int,
        shuffleModeEnabled: Boolean,
        shuffledMapping: List<Int>,
    ): Boolean {
        val currentMediaItem = player.currentMediaItem ?: return false
        val originalItemCount = player.mediaItemCount
        val originalCurrentIndex = player.currentMediaItemIndex
        val plan =
            SeamlessQueueHandoffPolicy.plan(
                originalItemCount = originalItemCount,
                originalCurrentIndex = originalCurrentIndex,
                canonicalItemCount = songs.size,
                targetCurrentIndex = currentHeapIndex,
            ) ?: return false
        val sourceUri = currentMediaItem.localConfiguration?.uri
        canonicalCurrentSourceLease =
            CanonicalCurrentSourceLease(currentMediaItem, songs[currentHeapIndex])

        if (plan.originalCurrentIndex + 1 < plan.originalItemCount) {
            player.removeMediaItems(plan.originalCurrentIndex + 1, plan.originalItemCount)
        }
        if (plan.originalCurrentIndex > 0) {
            player.removeMediaItems(0, plan.originalCurrentIndex)
        }
        if (plan.prependCount > 0) {
            player.addMediaItems(0, songs.subList(0, currentHeapIndex).map { it.buildMediaItem() })
        }
        if (plan.appendCount > 0) {
            player.addMediaItems(
                songs.subList(currentHeapIndex + 1, songs.size).map { it.buildMediaItem() }
            )
        }

        val currentUriAfter = player.currentMediaItem?.localConfiguration?.uri
        val nonCurrentItemsMatch =
            player.mediaItemCount == songs.size &&
                songs.indices.all { index ->
                    index == currentHeapIndex ||
                        player.getMediaItemAt(index).song?.uid == songs[index].uid
                }
        if (
            !SeamlessQueueHandoffPolicy.installedMatches(
                expectedItemCount = songs.size,
                expectedCurrentIndex = currentHeapIndex,
                sourceUriBefore = sourceUri?.toString(),
                actualItemCount = player.mediaItemCount,
                actualCurrentIndex = player.currentMediaItemIndex,
                sourceUriAfter = currentUriAfter?.toString(),
                nonCurrentItemsMatch = nonCurrentItemsMatch,
            )
        ) {
            L.e(
                "Canonical handoff did not preserve the expected player topology " +
                    "[expectedCount=${songs.size} actualCount=${player.mediaItemCount} " +
                    "expectedIndex=$currentHeapIndex actualIndex=${player.currentMediaItemIndex} " +
                    "uriStable=${currentUriAfter == sourceUri} " +
                    "nonCurrentMatch=$nonCurrentItemsMatch]"
            )
            canonicalCurrentSourceLease = null
            return false
        }

        if (shuffleModeEnabled) {
            val order =
                if (shuffledMapping.isNotEmpty()) {
                    BetterShuffleOrder(shuffledMapping.toIntArray())
                } else {
                    BetterShuffleOrder(songs.size, currentHeapIndex)
                }
            player.setShuffleOrder(order)
            player.shuffleModeEnabled = true
        } else {
            player.shuffleModeEnabled = false
        }
        return true
    }

    private fun restorePrimitiveNeighboursAroundCurrentSource(window: QueueWindow): Boolean {
        val currentLogical = window.descriptor.currentLogicalPosition
        val currentLocal = window.globalToLocal(currentLogical) ?: return false
        val expectedItems = window.items.mapNotNull { it.buildPrimitiveMediaItemOrNull() }
        if (expectedItems.size != window.items.size) return false
        val restored = restoreNeighboursAroundCurrentSource(expectedItems, currentLocal)
        if (!restored) return false
        player.shuffleModeEnabled = false
        val mode = activePrimitiveWindow?.descriptor?.repeatMode ?: window.descriptor.repeatMode
        activePrimitiveWindow =
            window.copy(
                descriptor =
                    window.descriptor.copy(
                        repeatMode = mode,
                        positionMs = player.currentPosition.coerceAtLeast(0L),
                        updatedAtMs = System.currentTimeMillis(),
                    )
            )
        applyRepeat(mode)
        playbackManager.ack(this, StateAck.QueueWindowChanged)
        playbackManager.ack(this, StateAck.ProgressionChanged)
        return true
    }

    private fun restoreRawNeighboursAroundCurrentSource(): Boolean {
        val current = player.currentMediaItem ?: return false
        return restoreNeighboursAroundCurrentSource(listOf(current), 0)
    }

    private fun restoreNeighboursAroundCurrentSource(
        expectedItems: List<MediaItem>,
        expectedCurrentIndex: Int,
    ): Boolean {
        if (expectedItems.isEmpty() || expectedCurrentIndex !in expectedItems.indices) return false
        val current = player.currentMediaItem ?: return false
        val sourceUri = current.localConfiguration?.uri?.toString()
        val originalIndex = player.currentMediaItemIndex
        val originalCount = player.mediaItemCount
        if (originalIndex !in 0 until originalCount) return false

        if (originalIndex + 1 < originalCount) {
            player.removeMediaItems(originalIndex + 1, originalCount)
        }
        if (originalIndex > 0) {
            player.removeMediaItems(0, originalIndex)
        }
        if (expectedCurrentIndex > 0) {
            player.addMediaItems(0, expectedItems.subList(0, expectedCurrentIndex))
        }
        if (expectedCurrentIndex + 1 < expectedItems.size) {
            player.addMediaItems(
                expectedItems.subList(expectedCurrentIndex + 1, expectedItems.size)
            )
        }

        val nonCurrentItemsMatch =
            expectedItems.indices.all { index ->
                index == expectedCurrentIndex ||
                    player.getMediaItemAt(index).localConfiguration?.uri ==
                        expectedItems[index].localConfiguration?.uri
            }
        return SeamlessQueueHandoffPolicy.installedMatches(
            expectedItemCount = expectedItems.size,
            expectedCurrentIndex = expectedCurrentIndex,
            sourceUriBefore = sourceUri,
            actualItemCount = player.mediaItemCount,
            actualCurrentIndex = player.currentMediaItemIndex,
            sourceUriAfter = player.currentMediaItem?.localConfiguration?.uri?.toString(),
            nonCurrentItemsMatch = nonCurrentItemsMatch,
        )
    }

    private fun drainPendingPrimitivePromotionActions() {
        if (pendingPrimitivePromotionActions.isEmpty()) return
        val actions = pendingPrimitivePromotionActions.toList()
        pendingPrimitivePromotionActions.clear()
        actions.forEach { action -> action() }
    }

    private fun launchPrimitiveMutation(
        operation: String,
        preservePosition: Boolean = true,
        mutate:
            suspend (
                org.oxycblt.auxio.playback.persist.QueueDescriptor
            ) -> org.oxycblt.auxio.playback.persist.QueueDescriptor?,
    ) {
        val initial = activePrimitiveWindow ?: return
        // Reserve on the main owner before dispatch: library readiness must not overtake queued IO.
        pendingPrimitiveMutations += 1
        primitivePromotionPreparationJob?.cancel()
        primitivePromotionPreparationJob = null
        preparedPrimitivePromotion = null
        primitiveHandoffGate.clear()
        restoreScope.launch {
            try {
                primitiveMutationMutex.withLock {
                    val active =
                        withContext(Dispatchers.Main) { synchronizePrimitivePositionFromPlayer() }
                            ?: return@withLock
                    if (active.descriptor.sessionId != initial.descriptor.sessionId) return@withLock
                    persistenceRepository.updateQueuePosition(
                        active.descriptor,
                        active.descriptor.currentLogicalPosition,
                        active.descriptor.positionMs,
                        active.descriptor.repeatMode,
                    )
                    val descriptor = mutate(active.descriptor)
                    if (descriptor == null) {
                        if (operation == "remove" && active.descriptor.totalCount == 1) {
                            withContext(Dispatchers.Main) {
                                if (
                                    activePrimitiveWindow?.descriptor?.sessionId !=
                                        active.descriptor.sessionId
                                )
                                    return@withContext
                                clearPrimitiveQueueState()
                                player.clearMediaItems()
                                sessionOngoing = false
                                playbackManager.ack(
                                    this@ExoPlaybackStateHolder,
                                    StateAck.SessionEnded,
                                )
                            }
                        } else L.w("Primitive queue $operation did not commit")
                        return@withLock
                    }
                    var refreshed =
                        persistenceRepository
                            .readQueueWindowAround(descriptor)
                            ?.contiguousPlayableWindow() ?: return@withLock
                    while (true) {
                        val retryFor =
                            withContext(Dispatchers.Main) {
                                val current =
                                    synchronizePrimitivePositionFromPlayer()
                                        ?: return@withContext null
                                if (current.descriptor.sessionId != descriptor.sessionId)
                                    return@withContext null
                                val currentItem = current.currentItem
                                // Navigation during persistence owns the current item. Reload
                                // around
                                // its identity rather than applying the mutation's old saved
                                // position.
                                if (
                                    currentItem != null &&
                                        currentItem != active.currentItem &&
                                        !samePrimitiveSource(currentItem, refreshed.currentItem)
                                ) {
                                    return@withContext currentItem
                                }
                                if (samePrimitiveSource(currentItem, refreshed.currentItem)) {
                                    // Reorder only neighbours; keep the decoder/current source
                                    // intact.
                                    if (!restorePrimitiveNeighboursAroundCurrentSource(refreshed)) {
                                        L.w(
                                            "Unable to install primitive $operation without resetting current source"
                                        )
                                    }
                                } else {
                                    attachPrimitiveWindow(
                                        refreshed,
                                        refreshed.descriptor.currentLogicalPosition,
                                        if (preservePosition)
                                            player.currentPosition.coerceAtLeast(0L)
                                        else 0L,
                                        player.playWhenReady,
                                    )
                                }
                                deferSave()
                                null
                            } ?: break
                        // Only a newer real navigation can repeat this read; no polling/relaunch.
                        val rows = persistenceRepository.readAllQueueItems(descriptor)
                        val matches = rows.filter { samePrimitiveSource(retryFor, it) }
                        val target =
                            matches.firstOrNull {
                                it.canonicalPosition == retryFor.canonicalPosition
                            } ?: matches.singleOrNull() ?: break
                        refreshed =
                            persistenceRepository
                                .readQueueWindowAround(
                                    descriptor.copy(
                                        currentLogicalPosition = target.logicalPosition
                                    ),
                                    target.logicalPosition,
                                )
                                ?.contiguousPlayableWindow() ?: break
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    pendingPrimitiveMutations -= 1
                    if (
                        !released && pendingPrimitiveMutations == 0 && activePrimitiveWindow != null
                    ) {
                        fastResumeHydrationLibrary()?.let {
                            preparePrimitivePromotion(it, force = true)
                        }
                    }
                }
            }
        }
    }

    private fun samePrimitiveSource(first: QueueItemRef?, second: QueueItemRef?): Boolean =
        first != null &&
            second != null &&
            first.stableSongUid == second.stableSongUid &&
            first.uri == second.uri &&
            first.pathFallback == second.pathFallback

    private fun Song.toPrimitiveQueueItem() =
        QueueItemRef(
            logicalPosition = 0,
            canonicalPosition = 0,
            stableSongUid = uid,
            uri = uri.toString(),
            pathFallback = path.toString(),
            titleFallback = name.raw,
            artistFallback = artists.resolveNames(context),
            albumFallback = album.name.resolve(context),
            durationMs = durationMs,
        )

    private suspend fun findDeferredOpenSong(
        action: DeferredPlayback.Open,
        library: Library,
    ): Song? =
        withContext(Dispatchers.IO) {
            try {
                context.applicationContext.contentResolver
                    .query(
                        action.uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null,
                        null,
                        null,
                    )
                    ?.use { cursor ->
                        val displayNameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (displayNameIndex == -1 || sizeIndex == -1 || !cursor.moveToFirst()) {
                            return@use null
                        }
                        val displayName = cursor.getString(displayNameIndex) ?: return@use null
                        val size = cursor.getLong(sizeIndex)
                        library.songs.find { it.path.name == displayName && it.size == size }
                    }
            } catch (e: SecurityException) {
                L.w(e, "No permission to resolve opened file ${action.uri}")
                null
            } catch (e: Exception) {
                L.w(e, "Unable to resolve opened file ${action.uri}")
                null
            }
        }

    private fun completeRestore(generation: Long, outcome: RestoreOutcome) {
        if (generation != restoreGeneration) return
        currentRestoreJob = null
        optionalWorkGate.onRestoreFinished()
        playbackManager.notifyRestoreOutcome(outcome)
    }

    private fun cancelActiveRestore(reason: String, notify: Boolean = true) {
        clearHomePlay()
        val job = currentRestoreJob
        val outcome = playbackManager.restoreOutcome
        val jobActive = job?.isActive == true
        val transientOutcome =
            outcome == RestoreOutcome.WAITING_FOR_PLAYER ||
                outcome == RestoreOutcome.WAITING_FOR_LIBRARY ||
                outcome == RestoreOutcome.RAW_FAST_RESUME_ACTIVE
        if (!jobActive && !transientOutcome) return

        L.i("Cancelling pending playback restore [reason=$reason outcome=$outcome]")
        restoreGeneration += 1
        currentRestoreJob = null
        pendingLibraryRestoreAfterRawFailure = null
        restoreIntentArbiter.cancel()
        job?.cancel()
        optionalWorkGate.onRestoreFinished()
        if (notify && (jobActive || transientOutcome)) {
            playbackManager.notifyRestoreOutcome(RestoreOutcome.CANCELLED)
        }
    }

    override fun playing(playing: Boolean) {
        if (!pauseFromAudioFocus) {
            persistenceGeneration.incrementAndGet()
            if (!playing) stallRecovery.reset()
        }
        transportCommandId += 1
        traceTransport("direction")
        clearHomePlay()
        transportIntentVersion += 1
        if (restoreIntentArbiter.updatePlay(playing)) {
            if (!playing && !pauseFromAudioFocus && audioFocusState.wasPlayingBeforeTransientLoss) {
                audioFocusState = AudioFocusPolicy.State()
            }
            Ts18FirstAudioLatency.mark("restore_play_state_coalesced")
            return
        }
        if (playing && !requestAudioFocus()) {
            L.w("Cannot start playback: audio focus request denied")
            player.playWhenReady = false
            return
        }
        if (playing) prepareIdleItem()
        player.playWhenReady = playing
        if (!playing && !pauseFromAudioFocus) abandonAudioFocus()
        if (!pauseFromAudioFocus && sessionOngoing) deferSave()
    }

    private fun prepareIdleItem() {
        if (player.playbackState == Player.STATE_IDLE && player.currentMediaItem != null) {
            player.prepare()
        }
    }

    private fun resumeAfterSkip() {
        if (!playbackSettings.rememberPause || player.playWhenReady) {
            prepareIdleItem()
            if (!player.playWhenReady) player.play()
        }
    }

    override fun seekTo(positionMs: Long) {
        persistenceGeneration.incrementAndGet()
        transportCommandId += 1
        traceTransport("seek")
        // A later explicit seek cancels an earlier HOME start, including after raw attach.
        clearHomePlay()
        transportIntentVersion += 1
        primitiveNavigationGeneration += 1
        pendingPrimitiveTarget = null
        pendingPrimitiveRequest = null
        // An explicit seek owns the currently audible raw item, superseding deferred skips.
        if (rawFastResumeItem != null) rawFastResumePendingNavigation = null
        if (restoreIntentArbiter.updateSeek(positionMs)) {
            Ts18FirstAudioLatency.mark("restore_seek_coalesced")
            return
        }
        player.seekTo(positionMs)
        deferSave()
    }

    private fun applyRepeat(mode: RepeatMode) {
        val window = activePrimitiveWindow
        // ExoPlayer must never loop a partial window. The logical queue owns
        // repeat-all until every row is present or the library takes over.
        player.repeatMode =
            when (mode) {
                RepeatMode.NONE -> Player.REPEAT_MODE_OFF
                RepeatMode.ALL ->
                    if (window != null && window.items.size < window.descriptor.totalCount)
                        Player.REPEAT_MODE_OFF
                    else Player.REPEAT_MODE_ALL
                RepeatMode.TRACK -> Player.REPEAT_MODE_ONE
            }
        updatePauseOnRepeat()
    }

    override fun repeatMode(repeatMode: RepeatMode) {
        activePrimitiveWindow =
            activePrimitiveWindow?.let {
                it.copy(descriptor = it.descriptor.copy(repeatMode = repeatMode))
            }
        applyRepeat(repeatMode)
        playbackManager.ack(this, StateAck.RepeatModeChanged)
        deferSave()
    }

    override fun newPlayback(command: PlaybackCommand, play: Boolean) {
        persistenceGeneration.incrementAndGet()
        cancelActiveRestore("new-playback")
        clearRawFastResumeState()
        clearPrimitiveQueueState()
        pendingLibraryRestoreAfterRawFailure = null
        parent = command.parent
        player.shuffleModeEnabled = command.shuffled
        player.setMediaItems(command.queue.map { it.buildMediaItem() })
        val startIndex =
            command.song
                ?.let { command.queue.indexOf(it) }
                .also { check(it != -1) { "Start song not in queue" } }
        if (command.shuffled) {
            player.setShuffleOrder(BetterShuffleOrder(command.queue.size, startIndex ?: -1))
        }
        val target = startIndex ?: player.currentTimeline.getFirstWindowIndex(command.shuffled)
        player.seekTo(target, C.TIME_UNSET)
        player.prepare()
        if (play) {
            player.play()
        } else {
            player.pause()
        }
        playbackManager.ack(this, StateAck.NewPlayback)
        startupReadinessController.publishPlaybackReadiness(PlaybackReadinessState.CANONICAL)
        deferSave()
    }

    /** Reorder the persisted raw queue without replacing the currently decoding source. */
    private fun persistRawShuffle(shuffled: Boolean) {
        val raw = rawFastResumeItem ?: return
        val initial = rawFastResumeQueueDescriptor
        if (initial == null) {
            // No complete persisted queue exists. Do not manufacture one from a partial library.
            playbackManager.ack(this, StateAck.QueueReordered)
            return
        }
        val generation = ++rawShuffleGeneration
        pendingRawShuffle = shuffled
        pendingRawMutations += 1
        rawFastResumeReconciliationJob?.cancel()
        rawFastResumeReconciliationJob = null
        playbackManager.ack(this, StateAck.QueueReordered)
        restoreScope.launch {
            try {
                primitiveMutationMutex.withLock {
                    val descriptor =
                        withContext(Dispatchers.Main) {
                            rawFastResumeQueueDescriptor?.takeIf {
                                !released &&
                                    rawFastResumeItem === raw &&
                                    generation == rawShuffleGeneration &&
                                    it.sessionId == initial.sessionId
                            }
                        } ?: return@withLock
                    val rows = persistenceRepository.readAllQueueItems(descriptor)
                    if (rows.size != descriptor.totalCount) return@withLock
                    val current =
                        rows
                            .singleOrNull {
                                it.logicalPosition == descriptor.currentLogicalPosition
                            }
                            ?.canonicalPosition ?: return@withLock
                    val order =
                        if (shuffled) {
                            rows
                                .map { it.canonicalPosition }
                                .filter { it != current }
                                .shuffled()
                                .toMutableList()
                                .also {
                                    it.add(
                                        descriptor.currentLogicalPosition.coerceIn(0, it.size),
                                        current,
                                    )
                                }
                        } else rows.sortedBy { it.canonicalPosition }.map { it.canonicalPosition }
                    val stillOwned =
                        withContext(Dispatchers.Main) {
                            !released &&
                                rawFastResumeItem === raw &&
                                generation == rawShuffleGeneration &&
                                rawFastResumeQueueDescriptor == descriptor
                        }
                    if (!stillOwned) return@withLock
                    val committed =
                        persistenceRepository.reorderQueue(
                            descriptor,
                            order,
                            if (shuffled) ShuffleScope.ALL else ShuffleScope.OFF,
                        )
                    withContext(Dispatchers.Main) {
                        // A newer toggle can join an in-flight DB transaction. Advance its lease,
                        // but only the latest request may settle the visible requested scope.
                        if (
                            !released &&
                                rawFastResumeItem === raw &&
                                rawFastResumeQueueDescriptor == descriptor
                        ) {
                            if (committed != null) {
                                persistenceGeneration.incrementAndGet()
                                rawFastResumeQueueDescriptor = committed
                            }
                            L.tag("TS18Transport")
                                .i(
                                    "rawShuffle=${if (committed != null) "committed" else "rejected"} generation=$generation revision=${committed?.revision ?: descriptor.revision}"
                                )
                            deferSave()
                        }
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    pendingRawMutations -= 1
                    if (generation == rawShuffleGeneration && rawFastResumeItem === raw) {
                        pendingRawShuffle = null
                        playbackManager.ack(this@ExoPlaybackStateHolder, StateAck.QueueReordered)
                    }
                    if (!released && pendingRawMutations == 0) armFastResumeCanonicalRetry()
                }
            }
        }
    }

    override fun shuffled(shuffled: Boolean) {
        persistenceGeneration.incrementAndGet()
        cancelActiveRestore("queue-reordered")
        if (deferPrimitiveQueueInteractionUntilPromotion("shuffle") { shuffled(shuffled) }) return
        if (rawFastResumeItem != null) {
            persistRawShuffle(shuffled)
            return
        }
        activePrimitiveWindow?.let { window ->
            launchPrimitiveMutation("reorder") { descriptor ->
                val all = persistenceRepository.readAllQueueItems(descriptor)
                if (all.size != descriptor.totalCount) return@launchPrimitiveMutation null
                val currentCanonical =
                    all.firstOrNull { it.logicalPosition == descriptor.currentLogicalPosition }
                        ?.canonicalPosition ?: return@launchPrimitiveMutation null
                val canonicalOrder =
                    if (shuffled) {
                        val others =
                            all.map { it.canonicalPosition }
                                .filter { it != currentCanonical }
                                .shuffled()
                        others.toMutableList().also {
                            it.add(
                                descriptor.currentLogicalPosition.coerceIn(0, it.size),
                                currentCanonical,
                            )
                        }
                    } else {
                        all.sortedBy { it.canonicalPosition }.map { it.canonicalPosition }
                    }
                persistenceRepository.reorderQueue(
                    descriptor,
                    canonicalOrder,
                    if (shuffled) org.oxycblt.auxio.playback.state.ShuffleScope.ALL
                    else org.oxycblt.auxio.playback.state.ShuffleScope.OFF,
                )
            }
            return
        }
        player.setShuffleModeEnabled(shuffled)
        if (player.shuffleModeEnabled) {
            player.setShuffleOrder(
                BetterShuffleOrder(player.mediaItemCount, player.currentMediaItemIndex)
            )
        }
        playbackManager.ack(this, StateAck.QueueReordered)
        deferSave()
    }

    override fun replaceQueuePreservingCurrent(
        queue: List<Song>,
        shuffled: Boolean,
        ack: StateAck.QueueReordered,
    ): Boolean {
        if (activePrimitiveWindow != null || rawFastResumeItem != null) return false
        val current = player.currentMediaItem?.song ?: retainedSong(player.currentMediaItem)
        if (current == null) return false
        val currentIndex = queue.indexOfFirst { it.uid == current.uid }
        if (currentIndex < 0) return false
        // Validate everything that can be checked before the first playlist edit so a rejection
        // leaves the player untouched.
        if (
            player.currentMediaItem == null ||
                SeamlessQueueHandoffPolicy.plan(
                    originalItemCount = player.mediaItemCount,
                    originalCurrentIndex = player.currentMediaItemIndex,
                    canonicalItemCount = queue.size,
                    targetCurrentIndex = currentIndex,
                ) == null
        ) {
            return false
        }
        // An explicit queue-context replacement supersedes an earlier bounded HOME Play.
        // Cancel only after the preflight checks, before mutating the playlist; automatic
        // raw/primitive canonical handoff uses a separate path and retains its own intent.
        clearHomePlay()
        val positionBefore = player.currentPosition.coerceAtLeast(0L)
        val uriBefore = player.currentMediaItem?.localConfiguration?.uri
        if (
            !installCanonicalQueueAroundCurrentSource(
                songs = queue,
                currentHeapIndex = currentIndex,
                shuffleModeEnabled = shuffled,
                shuffledMapping = emptyList(),
            )
        ) {
            // The player was already edited, so reporting "no change" would let the manager restore
            // the old scope over a changed player. Report the change and resynchronise the mirror
            // from what the player now holds; its scope is normalised against the real shuffle
            // flag.
            L.e("In-place queue replacement failed its topology invariant; resynchronising")
        }
        playbackManager.ack(this, ack)
        deferSave()
        L.i(
            "Replaced queue around current source [count=${queue.size} shuffled=$shuffled " +
                "positionBefore=$positionBefore positionAfter=${player.currentPosition} " +
                "uriStable=${uriBefore == player.currentMediaItem?.localConfiguration?.uri}]"
        )
        return true
    }

    private fun queueRawNavigation(delta: Int) {
        val pending = rawFastResumePendingNavigation
        rawFastResumePendingNavigation =
            RawPendingNavigation(((pending?.skipDelta ?: 0) + delta).coerceIn(-32, 32), null)
        // Preserve the existing source while its canonical queue is unavailable.
        // Reconciliation consumes the latest delta, not the worker's old snapshot.
        fastResumeHydrationLibrary()?.let {
            reconcileRawFastResume(it, latestDeviceLibraryGeneration, latestDeviceSourceOutcome)
        }
        armFastResumeCanonicalRetry()
    }

    override fun next() {
        persistenceGeneration.incrementAndGet()
        transportCommandId += 1
        traceTransport("next")
        if (restoreIntentArbiter.addSkip(1)) {
            Ts18FirstAudioLatency.mark("restore_skip_coalesced")
            return
        }
        cancelActiveRestore("next")
        if (deferPrimitiveQueueInteractionUntilPromotion("next") { next() }) return
        activePrimitiveWindow?.let { window ->
            val current = pendingPrimitiveTarget ?: window.descriptor.currentLogicalPosition
            val target =
                if (current + 1 < window.descriptor.totalCount) {
                    current + 1
                } else {
                    0
                }
            val shouldContinue =
                current + 1 < window.descriptor.totalCount || repeatMode == RepeatMode.ALL
            navigatePrimitive(
                target,
                if (playbackSettings.rememberPause) player.playWhenReady else shouldContinue,
            )
            return
        }
        if (rawFastResumeItem != null) {
            queueRawNavigation(1)
            return
        }
        if (player.repeatMode == Player.REPEAT_MODE_ALL || player.hasNextMediaItem()) {
            player.seekToNext()
            resumeAfterSkip()
        } else {
            player.seekTo(
                player.currentTimeline.getFirstWindowIndex(player.shuffleModeEnabled),
                C.TIME_UNSET,
            )
            if (!playbackSettings.rememberPause) {
                player.pause()
            }
        }
        playbackManager.ack(this, StateAck.IndexMoved)
        deferSave()
    }

    override fun prev() {
        persistenceGeneration.incrementAndGet()
        transportCommandId += 1
        traceTransport("previous")
        if (restoreIntentArbiter.addSkip(-1)) {
            Ts18FirstAudioLatency.mark("restore_skip_coalesced")
            return
        }
        cancelActiveRestore("previous")
        if (deferPrimitiveQueueInteractionUntilPromotion("previous") { prev() }) return
        activePrimitiveWindow?.let { window ->
            if (playbackSettings.rewindWithPrev && player.currentPosition > 3000L) {
                seekTo(0L)
                playbackManager.ack(this, StateAck.ProgressionChanged)
                deferSave()
                return
            }
            val current = pendingPrimitiveTarget ?: window.descriptor.currentLogicalPosition
            val target = (current - 1).coerceAtLeast(0)
            navigatePrimitive(target, !playbackSettings.rememberPause || player.playWhenReady)
            return
        }
        if (rawFastResumeItem != null) {
            if (playbackSettings.rewindWithPrev && player.currentPosition > 3000L) {
                seekTo(0L)
            } else {
                queueRawNavigation(-1)
            }
            return
        }
        if (playbackSettings.rewindWithPrev) {
            player.seekToPrevious()
        } else if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem()
        } else {
            player.seekTo(0)
        }
        resumeAfterSkip()
        playbackManager.ack(this, StateAck.IndexMoved)
        deferSave()
    }

    override fun goto(index: Int) {
        persistenceGeneration.incrementAndGet()
        transportCommandId += 1
        traceTransport("goto")
        cancelActiveRestore("queue-index")
        if (deferPrimitiveQueueInteractionUntilPromotion("goto") { goto(index) }) return
        activePrimitiveWindow?.let { window ->
            if (index !in 0 until window.descriptor.totalCount) {
                L.w("Ignoring primitive goto with out-of-bounds index $index")
                return
            }
            navigatePrimitive(index, !playbackSettings.rememberPause || player.playWhenReady)
            return
        }
        val trueIndex = queuePlayerIndex(index) ?: return
        player.seekTo(trueIndex, C.TIME_UNSET)
        resumeAfterSkip()
        playbackManager.ack(this, StateAck.IndexMoved)
        deferSave()
    }

    override fun playNext(songs: List<Song>, ack: StateAck.PlayNext) {
        cancelActiveRestore("play-next")
        if (deferPrimitiveQueueInteractionUntilPromotion("play-next") { playNext(songs, ack) }) {
            return
        }
        activePrimitiveWindow?.let { window ->
            val insertion = window.descriptor.currentLogicalPosition + 1
            val refs = songs.map { it.toPrimitiveQueueItem() }
            launchPrimitiveMutation("play-next") { descriptor ->
                persistenceRepository.insertQueueItems(descriptor, insertion, refs)
            }
            return
        }
        val currTimeline = player.currentTimeline
        val nextIndex =
            if (currTimeline.isEmpty) {
                C.INDEX_UNSET
            } else {
                currTimeline.getNextWindowIndex(
                    player.currentMediaItemIndex,
                    Player.REPEAT_MODE_OFF,
                    player.shuffleModeEnabled,
                )
            }

        if (nextIndex == C.INDEX_UNSET) {
            player.addMediaItems(songs.map { it.buildMediaItem() })
        } else {
            player.addMediaItems(nextIndex, songs.map { it.buildMediaItem() })
        }
        playbackManager.ack(this, ack)
        deferSave()
    }

    override fun addToQueue(songs: List<Song>, ack: StateAck.AddToQueue) {
        cancelActiveRestore("add-to-queue")
        if (
            deferPrimitiveQueueInteractionUntilPromotion("add-to-queue") { addToQueue(songs, ack) }
        ) {
            return
        }
        activePrimitiveWindow?.let { window ->
            val refs = songs.map { it.toPrimitiveQueueItem() }
            launchPrimitiveMutation("append") { descriptor ->
                persistenceRepository.insertQueueItems(descriptor, descriptor.totalCount, refs)
            }
            return
        }
        player.addMediaItems(songs.map { it.buildMediaItem() })
        playbackManager.ack(this, ack)
        deferSave()
    }

    override fun move(from: Int, to: Int, ack: StateAck.Move) {
        cancelActiveRestore("move-queue-item")
        if (deferPrimitiveQueueInteractionUntilPromotion("move") { move(from, to, ack) }) return
        activePrimitiveWindow?.let {
            launchPrimitiveMutation("move") { descriptor ->
                persistenceRepository.moveQueueItem(descriptor, from, to)
            }
            return
        }
        val count = player.mediaItemCount
        if (from !in 0 until count || to !in 0 until count) return
        if (from == to) {
            playbackManager.ack(this, ack)
            return
        }
        if (player.shuffleModeEnabled) {
            // Move within the visible permutation. The canonical playlist, decoder
            // identity and original order after leaving shuffle must stay intact.
            val order = player.unscrambleQueueIndices()
            if (order.size != count) return
            order.add(to, order.removeAt(from))
            player.setShuffleOrder(BetterShuffleOrder(order.toIntArray()))
        } else {
            player.moveMediaItem(from, to)
        }
        playbackManager.ack(this, ack)
        deferSave()
    }

    override fun remove(at: Int, ack: StateAck.Remove) {
        cancelActiveRestore("remove-queue-item")
        if (deferPrimitiveQueueInteractionUntilPromotion("remove") { remove(at, ack) }) return
        activePrimitiveWindow?.let { window ->
            val removingCurrent = at == window.descriptor.currentLogicalPosition
            launchPrimitiveMutation("remove", preservePosition = !removingCurrent) { descriptor ->
                persistenceRepository.removeQueueItem(descriptor, at)
            }
            return
        }
        val trueIndex = queuePlayerIndex(at) ?: return
        val songWillChange = player.currentMediaItemIndex == trueIndex
        player.removeMediaItem(trueIndex)
        if (songWillChange && !playbackSettings.rememberPause) {
            player.play()
        }
        playbackManager.ack(this, ack)
        deferSave()
    }

    override fun applySavedState(
        parent: MusicParent?,
        rawQueue: RawQueue,
        positionMs: Long,
        repeatMode: RepeatMode,
        ack: StateAck.NewPlayback?,
    ) {
        clearRawFastResumeState()
        clearPrimitiveQueueState()
        pendingLibraryRestoreAfterRawFailure = null
        var sendNewPlaybackEvent = false
        var shouldSeek = false
        if (this.parent != parent) {
            this.parent = parent
            sendNewPlaybackEvent = true
        }
        if (rawQueue != resolveQueue()) {
            val wasPlaying = player.playWhenReady
            player.setMediaItems(rawQueue.heap.map { it.buildMediaItem() })
            if (rawQueue.isShuffled) {
                player.shuffleModeEnabled = true
                player.setShuffleOrder(BetterShuffleOrder(rawQueue.shuffledMapping.toIntArray()))
            } else {
                player.shuffleModeEnabled = false
            }
            player.seekTo(rawQueue.heapIndex, C.TIME_UNSET)
            player.prepare()
            if (wasPlaying) {
                player.play()
            } else {
                player.pause()
            }
            sendNewPlaybackEvent = true
            shouldSeek = true
        }

        repeatMode(repeatMode)
        if (shouldSeek || abs(player.currentPosition - positionMs) > 1000L) {
            player.seekTo(positionMs)
        }

        if (sendNewPlaybackEvent) {
            ack?.let { playbackManager.ack(this, it) }
        }
    }

    override fun endSession() {
        playbackManager.playing(false)
        abandonAudioFocus()
        save {
            if (!playbackManager.progression.isPlaying) {
                sessionOngoing = false
                playbackManager.ack(this, StateAck.SessionEnded)
            }
        }
    }

    override fun reset(ack: StateAck.NewPlayback) {
        persistenceGeneration.incrementAndGet()
        cancelActiveRestore("reset")
        clearRawFastResumeState()
        clearPrimitiveQueueState()
        pendingLibraryRestoreAfterRawFailure = null
        player.setMediaItems(listOf())
        abandonAudioFocus()
        playbackManager.ack(this, ack)
        deferSave()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        super<Player.Listener>.onPlayWhenReadyChanged(playWhenReady, reason)

        if (player.playWhenReady) {
            if (!requestAudioFocus()) {
                L.w("Cannot continue playback: audio focus request denied")
                player.pause()
                return
            }
            L.d("Player has started playing")
            sessionOngoing = true
        } else {
            advancingAudioSinceError = false
        }
        updateAudioEffectSession(
            if (player.playWhenReady) player.audioSessionId else C.AUDIO_SESSION_ID_UNSET
        )
        if (!player.playWhenReady && !pauseFromAudioFocus) resetFocusPlayback()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        super<Player.Listener>.onPlaybackStateChanged(playbackState)
        tryHomePlay()

        PlaybackReadinessPolicy.fromPlayer(
                playbackState = playbackState,
                hasMediaItem = player.currentMediaItem != null,
                isPlaying = player.isPlaying,
            )
            ?.let(startupReadinessController::publishPlaybackReadiness)

        if (
            playbackState != Player.STATE_ENDED ||
                released ||
                queueCommitInProgress ||
                player.playbackState != Player.STATE_ENDED ||
                player.currentMediaItem == null ||
                player.repeatMode != Player.REPEAT_MODE_OFF ||
                pendingPrimitiveTarget != null
        )
            return

        val window = activePrimitiveWindow
        if (window != null) {
            // The player can reach the last loaded row before the next rows
            // arrive. Only the persisted logical queue can decide when to stop.
            val current = window.localToGlobal(player.currentMediaItemIndex) ?: return
            val hasNext = current + 1 < window.descriptor.totalCount
            val continueQueue = hasNext || window.descriptor.repeatMode == RepeatMode.ALL
            // A local seek pauses synchronously. For a delayed rewind give up
            // focus before reading, and let newer transport intent win at commit.
            if (!continueQueue && !window.containsGlobal(0)) playing(false)
            navigatePrimitive(
                if (hasNext) current + 1 else 0,
                continueQueue && player.playWhenReady,
            )
            return
        }
        // A natural end is not an explicit seek or skip. Do not apply the
        // user's manual skip autoplay preference to this rewind.
        playing(false)
        val first = player.currentTimeline.getFirstWindowIndex(player.shuffleModeEnabled)
        if (first != C.INDEX_UNSET) {
            player.seekTo(first, C.TIME_UNSET)
            playbackManager.ack(this, StateAck.IndexMoved)
            deferSave()
        }
    }

    override fun onAudioPositionAdvancing(
        eventTime: AnalyticsListener.EventTime,
        playoutStartSystemTimeMs: Long,
    ) {
        if (player.playWhenReady && !focusInterrupted) advancingAudioSinceError = true
        Ts18FirstAudioLatency.mark("audio_position_advancing")
        if (!markedFirstAdvancingAudio) {
            markedFirstAdvancingAudio = true
            Ts18FirstAudioLatency.mark("first_audio")
        }
    }

    override fun onAudioSessionIdChanged(audioSessionId: Int) {
        super<Player.Listener>.onAudioSessionIdChanged(audioSessionId)
        L.d("Audio session ID changed to $audioSessionId")
        updateAudioEffectSession(
            if (player.playWhenReady) audioSessionId else C.AUDIO_SESSION_ID_UNSET
        )
        playbackManager.ack(this, StateAck.AudioSessionIdChanged(audioSessionId))
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        super<Player.Listener>.onMediaItemTransition(mediaItem, reason)
        stallRecovery.reset()
        if (queueCommitInProgress) return
        persistenceGeneration.incrementAndGet()

        if (activePrimitiveWindow != null) {
            synchronizePrimitivePositionFromPlayer()
            playbackManager.ack(this, StateAck.QueueWindowChanged)
            deferSave()
            maybePrefetchPrimitiveWindow()
            fastResumeHydrationLibrary()?.let { library ->
                mainHandler.post { preparePrimitivePromotion(library, force = true) }
            }
        } else {
            // Do not discard the retained item's mapping when leaving it: resolveQueue
            // still needs that non-current slot, including when Previous returns to it.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                playbackManager.ack(this, StateAck.IndexMoved)
                deferSave()
            }
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        // All seek paths, including same-item Previous and rewinds. A decoder time
        // correction after recovery is not a new attempt.
        if (reason == Player.DISCONTINUITY_REASON_SEEK) stallRecovery.reset()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        super<Player.Listener>.onEvents(player, events)
        if (
            events.containsAny(
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
            )
        ) {
            stallRecovery.interrupt()
        }
        if (queueCommitInProgress) return

        PlaybackReadinessPolicy.fromPlayer(
                playbackState = player.playbackState,
                hasMediaItem = player.currentMediaItem != null,
                isPlaying = player.isPlaying,
            )
            ?.let(startupReadinessController::publishPlaybackReadiness)

        if (
            events.containsAny(
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_POSITION_DISCONTINUITY,
            )
        ) {
            L.d("Player state changed, must synchronize state")
            playbackManager.ack(this, StateAck.ProgressionChanged)
        }
        if (
            events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) &&
                player.playbackState == Player.STATE_BUFFERING
        ) {
            recoverStalledOutput()
        }
    }

    private fun canRecoverOutput() =
        !released &&
            !queueCommitInProgress &&
            player.playWhenReady &&
            hasAudioFocus &&
            !focusInterrupted &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            player.playerError == null &&
            player.currentMediaItem != null &&
            homePlayGate.expiresAt == null &&
            pendingPrimitiveTarget == null &&
            rawFastResumePendingNavigation == null &&
            currentRestoreJob?.isActive != true

    private fun recoverStalledOutput() {
        val action =
            stallRecovery.buffering(
                android.os.SystemClock.elapsedRealtime(),
                player.currentPosition,
                canRecoverOutput(),
            )
        if (action == AudioStallRecovery.Action.NONE) return
        android.util.Log.w(
            "TS18Media",
            "output_stall action=$action bufferedMs=${player.totalBufferedDuration}",
        )
        if (action == AudioStallRecovery.Action.PAUSE) {
            playing(false)
            return
        }
        // stop releases the wedged pipeline but preserves playlist, position and playWhenReady.
        // A same-position seek can be ignored by Media3. Never issue play, skip or reclaim focus.
        advancingAudioSinceError = false
        player.stop()
        if (canRecoverOutput() && player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    override fun onPlayerError(error: PlaybackException) {
        L.e("Player error: ${error.errorCodeName}")
        // A prepared queue and a HOME deadline are not permission to skip or play.
        // Continue once only after advancing audio, never loop over unavailable USB.
        val continuePlayback =
            advancingAudioSinceError &&
                player.playWhenReady &&
                hasAudioFocus &&
                !focusInterrupted &&
                homePlayGate.expiresAt == null &&
                rawFastResumeItem == null &&
                pendingPrimitiveTarget == null &&
                player.hasNextMediaItem()
        advancingAudioSinceError = false
        startupReadinessController.publishPlaybackReadiness(
            if (rawFastResumeItem == null && player.currentMediaItem != null)
                PlaybackReadinessState.QUEUE_RESTORED
            else PlaybackReadinessState.SERVICE_READY
        )
        if (continuePlayback) {
            playbackManager.next()
            return
        }
        cancelActiveRestore("decoder-error")
        transportIntentVersion++
        player.pause()
        abandonAudioFocus()
        if (rawFastResumeItem != null) {
            L.w("TS18 raw fast-resume item failed; clearing raw playback without unsafe next()")
            clearRawFastResumeState()
            fastResumeCanonicalRetryJob?.cancel()
            fastResumeCanonicalRetryJob = null
            player.setMediaItems(emptyList())
            val generation = persistenceGeneration.incrementAndGet()
            saveScope.launch { commitFastResumeSnapshot(null, generation) }
        }
        playbackManager.ack(this, StateAck.ProgressionChanged)
    }

    private fun updateAudioEffectSession(requestedId: Int) {
        val next = if (requestedId > 0) requestedId else C.AUDIO_SESSION_ID_UNSET
        if (next == openAudioEffectSession) return
        if (openAudioEffectSession > 0) {
            broadcastAudioEffectAction(
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION,
                openAudioEffectSession,
            )
        }
        openAudioEffectSession = next
        if (next > 0)
            broadcastAudioEffectAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION, next)
    }

    private fun broadcastAudioEffectAction(event: String, sessionId: Int) {
        L.d("Broadcasting AudioEffect event: $event")
        context.sendBroadcast(
            Intent(event)
                .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
                .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
        )
    }

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) {
            if (!focusInterrupted) ducker.acquired()
            return !focusInterrupted
        }
        val result = AudioManagerCompat.requestAudioFocus(audioManager, focusRequest)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (hasAudioFocus) ducker.acquired()
        return hasAudioFocus
    }

    private fun resetFocusPlayback() {
        if (audioFocusState.wasPlayingBeforeTransientLoss)
            audioFocusState = AudioFocusPolicy.State()
        if (!released) ducker.reset()
    }

    private fun abandonAudioFocus() {
        advancingAudioSinceError = false
        resetFocusPlayback()
        if (!hasAudioFocus) return
        hasAudioFocus = false
        focusInterrupted = false
        AudioManagerCompat.abandonAudioFocusRequest(audioManager, focusRequest)
    }

    private fun onAudioFocusChanged(focusChange: Int) {
        if (!hasAudioFocus) return
        val event =
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS -> AudioFocusPolicy.Event.LOSS
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> AudioFocusPolicy.Event.LOSS_TRANSIENT
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                    AudioFocusPolicy.Event.LOSS_TRANSIENT_CAN_DUCK
                AudioManager.AUDIOFOCUS_GAIN -> AudioFocusPolicy.Event.GAIN
                else -> return
            }

        // Update before calling the manager, which can synchronously change player
        // intent. An overlapping duck is not a grant to restart interrupted audio.
        when (event) {
            AudioFocusPolicy.Event.LOSS,
            AudioFocusPolicy.Event.LOSS_TRANSIENT -> focusInterrupted = true
            AudioFocusPolicy.Event.GAIN -> focusInterrupted = false
            AudioFocusPolicy.Event.LOSS_TRANSIENT_CAN_DUCK -> Unit
        }

        // isPlaying is false while buffering. Only include an already committed Play,
        // never a prepared queue or a HOME request still waiting for its deadline gate.
        val decision =
            AudioFocusPolicy.decide(
                event,
                audioFocusState,
                player.isPlaying,
                bufferingPlay =
                    player.playWhenReady &&
                        player.playbackState == Player.STATE_BUFFERING &&
                        player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            )
        decision.rememberTransientPlayback?.let { remember ->
            if (remember != audioFocusState.wasPlayingBeforeTransientLoss) {
                audioFocusState = AudioFocusPolicy.State(remember)
            }
        }
        if (decision.pause) {
            pauseFromAudioFocus = true
            try {
                playbackManager.playing(false)
            } finally {
                pauseFromAudioFocus = false
            }
        }
        android.util.Log.i("TS18Duck", "focus=$focusChange")
        if (decision.pause) ducker.reset() else ducker.focus(decision.volume)
        if (
            AudioFocusPolicy.shouldResumePlayback(
                decision = decision,
                playWhenReady = player.playWhenReady,
                sessionOngoing = sessionOngoing,
                hasCurrentSong =
                    playbackManager.currentSong != null ||
                        activePrimitiveWindow?.currentItem != null ||
                        rawFastResumeItem != null,
            )
        ) {
            playbackManager.playing(true)
        }
        if (event == AudioFocusPolicy.Event.LOSS) {
            abandonAudioFocus()
        }
    }

    override fun onMusicChanges(changes: MusicRepository.Changes) {
        if (!changes.deviceLibrary && !changes.deviceSourceAuthority) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainScope.launch { handleDeviceLibraryChange(changes) }
            return
        }
        handleDeviceLibraryChange(changes)
    }

    private fun handleDeviceLibraryChange(changes: MusicRepository.Changes) {
        if (changes.deviceGeneration < latestDeviceLibraryGeneration) return
        latestDeviceLibraryGeneration = changes.deviceGeneration
        latestDeviceSourceOutcome = changes.deviceSourceScanOutcome
        val library = musicRepository.library?.takeIf { !it.empty() }
        val hydrationLibrary = fastResumeHydrationLibrary()

        activePrimitiveWindow?.let { window ->
            if (hydrationLibrary == null) {
                L.i(
                    "Device library generation is not usable for Fast Resume handoff " +
                        "[generation=${changes.deviceGeneration} " +
                        "outcome=${changes.deviceSourceScanOutcome?.javaClass?.simpleName}]"
                )
                armFastResumeCanonicalRetry()
                return
            }
            val key = window.promotionKey()
            primitiveHandoffGate.onLibraryChanged(key)
            L.d(
                "Usable library obtained while primitive queue is active; starting " +
                    "automatic canonical handoff"
            )
            Ts18FirstAudioLatency.mark("library_ready")
            preparePrimitivePromotion(hydrationLibrary, changes.deviceGeneration, force = true)
            return
        }
        rawFastResumeItem?.let {
            if (hydrationLibrary == null) {
                L.i(
                    "Device library generation is not usable for raw Fast Resume handoff " +
                        "[generation=${changes.deviceGeneration} " +
                        "outcome=${changes.deviceSourceScanOutcome?.javaClass?.simpleName}]"
                )
                armFastResumeCanonicalRetry()
                return
            }
            L.d("Usable library obtained while raw Fast Resume is active; reconciling")
            reconcileRawFastResume(
                library = hydrationLibrary,
                libraryGeneration = changes.deviceGeneration,
                sourceOutcome = changes.deviceSourceScanOutcome,
            )
            return
        }

        if (!changes.deviceLibrary) return
        if (library == null) return
        pendingLibraryRestoreAfterRawFailure?.let {
            L.d("Library obtained after raw fast-resume miss; replaying saved-state restore")
            pendingLibraryRestoreAfterRawFailure = null
            playbackManager.playDeferred(restoreIntentArbiter.snapshot().toRestoreState())
            return
        }
        L.d("Library obtained, requesting action")
        playbackManager.requestAction(this)
    }

    private suspend fun tryStartRawFastResume(generation: Long, descriptor: QueueDescriptor?) {
        pendingLibraryRestoreAfterRawFailure = restoreIntentArbiter.snapshot().toRestoreState()
        Ts18FirstAudioLatency.mark("snapshot_read_start")
        val snapshot = persistenceRepository.readFastResumeSnapshot()
        Ts18FirstAudioLatency.mark("snapshot_read_end")
        if (snapshot == null) {
            if (tryRestoreLegacyQueue(generation)) return
            withContext(Dispatchers.Main) { traceTransport("restore-no-snapshot") }
            L.d("No TS18 fast-resume snapshot available")
            optionalWorkGate.onNoSavedSession()
            withContext(Dispatchers.Main) {
                if (generation == restoreGeneration && musicRepository.library != null) {
                    pendingLibraryRestoreAfterRawFailure = null
                    val finalIntent = restoreIntentArbiter.finish()
                    if (finalIntent.fallback != null) {
                        completeRestore(generation, RestoreOutcome.FALLBACK_QUEUE_CREATED)
                        playbackManager.playDeferred(finalIntent.fallback)
                    } else {
                        completeRestore(generation, RestoreOutcome.NO_SAVED_SESSION)
                    }
                }
            }
            return
        }
        Ts18FirstAudioLatency.mark("raw_media_validation_start")
        val validation = RawFastResumeValidator.validate(context, snapshot, configuredSourcePolicy)
        Ts18FirstAudioLatency.mark("raw_media_validation_end")
        withContext(Dispatchers.Main) {
            when (validation) {
                is RawFastResumeValidator.Result.Valid -> {
                    if (generation != restoreGeneration) {
                        L.d(
                            "Skipping late TS18 raw fast-resume result; restore was already consumed"
                        )
                        return@withContext
                    }
                    pendingLibraryRestoreAfterRawFailure = null
                    val finalIntent = restoreIntentArbiter.finish()
                    val rawDescriptor =
                        FastResumeCanonicalHandoffPolicy.descriptorForRawIntent(
                            descriptor = descriptor,
                            skipDelta = finalIntent.skipDelta,
                            seekPositionMs = finalIntent.seekPositionMs,
                        )
                    startRawFastResume(
                        item = validation.item,
                        play =
                            finalIntent.deadlineElapsedMs == null &&
                                restoredPlayAllowed(finalIntent),
                        descriptor = rawDescriptor,
                        allowAllSongsFallback = rawDescriptor == null,
                        pendingNavigation =
                            RawPendingNavigation(
                                skipDelta = finalIntent.skipDelta,
                                seekPositionMs = finalIntent.seekPositionMs,
                            ),
                    )
                    armHomePlay(finalIntent)
                    optionalWorkGate.onRestoreFinished()
                    playbackManager.notifyRestoreOutcome(RestoreOutcome.RAW_FAST_RESUME_ACTIVE)
                }
                is RawFastResumeValidator.Result.Invalid -> {
                    traceTransport("restore-invalid-snapshot")
                    if (tryRestoreLegacyQueue(generation)) return@withContext
                    optionalWorkGate.onNoSavedSession()
                    L.w(
                        "Ignoring invalid TS18 fast-resume snapshot: " +
                            validation.reason +
                            " " +
                            validation.detail
                    )
                    if (generation == restoreGeneration && musicRepository.library != null) {
                        pendingLibraryRestoreAfterRawFailure = null
                        val finalIntent = restoreIntentArbiter.finish()
                        if (finalIntent.fallback != null) {
                            completeRestore(generation, RestoreOutcome.FALLBACK_QUEUE_CREATED)
                            playbackManager.playDeferred(finalIntent.fallback)
                        } else {
                            completeRestore(generation, RestoreOutcome.NO_SAVED_SESSION)
                        }
                    }
                }
            }
        }
    }

    /** Upgrade/recovery path for an existing legacy queue without primitive refs/snapshot. */
    private suspend fun tryRestoreLegacyQueue(generation: Long): Boolean {
        val library = musicRepository.library ?: return false
        val saved = persistenceRepository.readState() ?: return false
        // Incomplete source hydration must not destructively filter the saved membership.
        if (saved.heap.isEmpty() || saved.heap.any { it == null }) return false
        if (saved.shuffledMapping.any { it !in saved.heap.indices }) return false
        val heap = saved.heap.filterNotNull()
        val mapping = saved.shuffledMapping
        val order = mapping.ifEmpty { heap.indices.toList() }
        if (order.distinct().size != heap.size || order.size != heap.size) return false
        val savedHeapIndex = order.getOrNull(saved.index) ?: return false
        if (heap[savedHeapIndex].uid != saved.songUid) return false
        return withContext(Dispatchers.Main) {
            if (
                generation != restoreGeneration ||
                    musicRepository.library !== library ||
                    player.mediaItemCount > 0
            )
                return@withContext false
            val intent = restoreIntentArbiter.finish()
            val logical =
                (saved.index.toLong() + intent.skipDelta)
                    .coerceIn(0L, order.lastIndex.toLong())
                    .toInt()
            val position =
                intent.seekPositionMs ?: if (intent.skipDelta != 0) 0L else saved.positionMs
            applySavedState(
                saved.parent,
                RawQueue(heap, mapping, order[logical]),
                position,
                saved.repeatMode,
                StateAck.NewPlayback,
            )
            sessionOngoing = true
            if (intent.deadlineElapsedMs != null) armHomePlay(intent)
            else if (restoredPlayAllowed(intent)) playing(true)
            completeRestore(generation, RestoreOutcome.RESTORED_EXISTING_SESSION)
            traceTransport("legacy-queue-restored")
            true
        }
    }

    private fun RestoreIntentArbiter.Snapshot.toRestoreState() =
        DeferredPlayback.RestoreState(
            play = play,
            skipDelta = skipDelta,
            fallback = fallback,
            deadlineElapsedMs = deadlineElapsedMs,
            startup = startup,
        )

    override fun cancelDeferredRestore() {
        cancelActiveRestore("external-cancel")
    }

    private fun startRawFastResume(
        item: RawFastResumeItem,
        play: Boolean,
        descriptor: QueueDescriptor?,
        allowAllSongsFallback: Boolean,
        pendingNavigation: RawPendingNavigation? = null,
    ) {
        Ts18FirstAudioLatency.mark("raw_media_item_set")
        clearPrimitiveQueueState()
        clearRawFastResumeState()
        rawFastResumeItem = item
        rawFastResumeQueueDescriptor = descriptor
        rawFastResumeAllowsAllSongsFallback = allowAllSongsFallback
        rawFastResumePendingNavigation = pendingNavigation
        parent = null
        player.shuffleModeEnabled = false
        descriptor?.repeatMode?.let { persistedRepeat -> applyRepeat(persistedRepeat) }
        player.setMediaItems(listOf(item.buildMediaItem()))
        val rawPositionMs =
            descriptor?.positionMs
                ?: pendingNavigation?.takeIf { it.skipDelta == 0 }?.seekPositionMs
                ?: item.positionMs
        player.seekTo(0, rawPositionMs.coerceAtLeast(0L))
        Ts18FirstAudioLatency.mark("raw_seek")
        Ts18FirstAudioLatency.mark("player_prepare")
        player.prepare()
        Ts18FirstAudioLatency.mark("raw_prepare")
        sessionOngoing = true
        startupReadinessController.publishPlaybackReadiness(PlaybackReadinessState.QUEUE_RESTORED)
        if (play) {
            playing(true)
        } else {
            player.playWhenReady = false
        }
        if (descriptor != null && playbackManager.repeatMode != descriptor.repeatMode)
            playbackManager.ack(this, StateAck.RepeatModeChanged)
        playbackManager.ack(this, StateAck.NewPlayback)
        playbackManager.ack(this, StateAck.ProgressionChanged)
        deferSave()
        armFastResumeCanonicalRetry()
    }

    private fun clearRawFastResumeState(cancelReconciliation: Boolean = true) {
        rawFastResumeItem = null
        rawFastResumeQueueDescriptor = null
        rawFastResumeAllowsAllSongsFallback = false
        rawFastResumePendingNavigation = null
        pendingRawShuffle = null
        if (cancelReconciliation) rawFastResumeReconciliationJob?.cancel()
        rawFastResumeReconciliationJob = null
        rawFastResumeReconciliationGeneration = null
        rawFastResumeReconciliationOutcome = null
    }

    private suspend fun hydratePersistedQueue(
        descriptor: QueueDescriptor,
        library: Library,
    ): PersistedQueueHydration? {
        val allItems = persistenceRepository.readAllQueueItems(descriptor)
        val layout = PrimitiveQueuePromotionPolicy.layout(descriptor, allItems) ?: return null
        val resolver = PrimitiveQueuePromotionResolver(context, library)
        val songsByCanonicalPosition = layout.itemsByCanonicalPosition.map(resolver::resolve)
        val resolved =
            songsByCanonicalPosition
                .mapIndexedNotNull { index, song -> index.takeIf { song != null } }
                .toSet()
        val hydrated =
            PrimitiveQueuePromotionPolicy.hydratedLayout(
                layout,
                descriptor.currentLogicalPosition,
                resolved,
            ) ?: return null
        val songs = hydrated.keptHeapIndices.map { songsByCanonicalPosition[it] ?: return null }
        val restoredParent = resolvePreparedParent()
        return PersistedQueueHydration(
            songs = songs,
            currentHeapIndex = hydrated.currentHeapIndex,
            shuffledMapping = hydrated.shuffledMapping,
            parent = restoredParent,
        )
    }

    private fun reconcileRawFastResume(
        library: Library,
        libraryGeneration: Long,
        sourceOutcome: SourceScanOutcome?,
    ) {
        if (pendingRawMutations > 0) return
        if (
            musicRepository.library !== library ||
                sourceOutcome != musicRepository.lastSourceScanOutcome ||
                !FastResumeCanonicalHandoffPolicy.mayHydratePersistedQueue(
                    generation = libraryGeneration,
                    expectedGeneration = latestDeviceLibraryGeneration,
                    outcome = sourceOutcome,
                    expectedOutcome = latestDeviceSourceOutcome,
                )
        ) {
            armFastResumeCanonicalRetry()
            return
        }
        val raw = rawFastResumeItem ?: return
        val descriptor = rawFastResumeQueueDescriptor
        val allowAllSongsFallback = rawFastResumeAllowsAllSongsFallback
        if (
            rawFastResumeReconciliationJob?.isActive == true &&
                FastResumeCanonicalHandoffPolicy.isSameReconciliation(
                    activeGeneration = rawFastResumeReconciliationGeneration,
                    activeOutcome = rawFastResumeReconciliationOutcome,
                    requestedGeneration = libraryGeneration,
                    requestedOutcome = sourceOutcome,
                )
        ) {
            return
        }

        rawFastResumeReconciliationJob?.cancel()
        rawFastResumeReconciliationGeneration = libraryGeneration
        rawFastResumeReconciliationOutcome = sourceOutcome
        Ts18FirstAudioLatency.mark("reconciliation_start")
        rawFastResumeReconciliationJob =
            restoreScope.launch {
                val target =
                    FastResumeCanonicalHandoffPolicy.rawCanonicalTarget(
                        hasPersistedQueue = descriptor != null,
                        allowAllSongsFallback = allowAllSongsFallback,
                        libraryAuthoritative =
                            FastResumeCanonicalHandoffPolicy.isAuthoritative(sourceOutcome),
                    )
                val hydration =
                    when (target) {
                        FastResumeCanonicalHandoffPolicy.RawCanonicalTarget.PERSISTED_QUEUE -> {
                            val persisted = descriptor?.let { hydratePersistedQueue(it, library) }
                            val expectedCurrent =
                                persisted?.songs?.getOrNull(persisted.currentHeapIndex)
                            val resolvedRaw = findSongForRawFastResume(raw, library)
                            if (
                                persisted != null &&
                                    FastResumeCanonicalHandoffPolicy.rawCurrentMatchesExpected(
                                        expectedUid = expectedCurrent?.uid,
                                        resolvedRawUid = resolvedRaw?.uid,
                                    )
                            ) {
                                persisted
                            } else {
                                L.w(
                                    "Raw Fast Resume current identity does not match persisted " +
                                        "canonical current item; retaining raw authority " +
                                        "[expected=${expectedCurrent?.uid} resolved=${resolvedRaw?.uid}]"
                                )
                                Ts18FirstAudioLatency.mark("reconciliation_identity_mismatch")
                                null
                            }
                        }
                        FastResumeCanonicalHandoffPolicy.RawCanonicalTarget.ALL_SONGS -> {
                            val song = findSongForRawFastResume(raw, library)
                            val command =
                                song?.let { commandFactory.songFromAll(it, ShuffleMode.IMPLICIT) }
                            val currentHeapIndex =
                                if (song != null && command != null) command.queue.indexOf(song)
                                else -1
                            if (command != null && currentHeapIndex >= 0) {
                                PersistedQueueHydration(
                                    songs = command.queue,
                                    currentHeapIndex = currentHeapIndex,
                                    shuffledMapping = emptyList(),
                                    parent = command.parent,
                                )
                            } else {
                                null
                            }
                        }
                        null -> null
                    }

                withContext(Dispatchers.Main) {
                    if (
                        rawFastResumeItem !== raw ||
                            pendingRawMutations > 0 ||
                            rawFastResumeQueueDescriptor != descriptor ||
                            libraryGeneration != latestDeviceLibraryGeneration ||
                            sourceOutcome != latestDeviceSourceOutcome ||
                            musicRepository.library !== library ||
                            sourceOutcome != musicRepository.lastSourceScanOutcome
                    ) {
                        L.d("Skipping stale TS18 raw reconciliation result")
                        return@withContext
                    }
                    if (hydration == null) {
                        L.i(
                            "Unable to hydrate the authoritative raw Fast Resume target; " +
                                "leaving raw playback active"
                        )
                        Ts18FirstAudioLatency.mark("reconciliation_end_unmatched")
                        rawFastResumeReconciliationJob = null
                        recordFastResumeHydrationFailure(libraryGeneration)
                        armFastResumeCanonicalRetry()
                        return@withContext
                    }

                    val pendingNavigation = rawFastResumePendingNavigation
                    val requestedShuffle = pendingRawShuffle
                    val pendingTarget =
                        pendingNavigation
                            ?.takeIf { it.skipDelta != 0 }
                            ?.let { navigation ->
                                val currentLogicalPosition =
                                    descriptor?.currentLogicalPosition ?: hydration.currentHeapIndex
                                val targetLogicalPosition =
                                    FastResumeCanonicalHandoffPolicy.targetLogicalPosition(
                                        currentLogicalPosition = currentLogicalPosition,
                                        totalCount = hydration.songs.size,
                                        skipDelta = navigation.skipDelta,
                                    )
                                val targetHeapIndex =
                                    if (hydration.shuffledMapping.isEmpty()) {
                                        targetLogicalPosition
                                    } else {
                                        hydration.shuffledMapping.getOrNull(targetLogicalPosition)
                                    }
                                if (
                                    targetHeapIndex == null ||
                                        targetHeapIndex !in hydration.songs.indices
                                ) {
                                    L.w(
                                        "Unable to map pending cold navigation into canonical queue " +
                                            "[logical=$targetLogicalPosition count=${hydration.songs.size}]"
                                    )
                                    rawFastResumeReconciliationJob = null
                                    armFastResumeCanonicalRetry()
                                    return@withContext
                                }
                                targetHeapIndex to
                                    (navigation.seekPositionMs ?: 0L).coerceAtLeast(0L)
                            }

                    persistenceGeneration.incrementAndGet()
                    val positionBefore = player.currentPosition.coerceAtLeast(0L)
                    val audioSessionBefore = player.audioSessionId
                    if (
                        !installCanonicalQueueAroundCurrentSource(
                            songs = hydration.songs,
                            currentHeapIndex = hydration.currentHeapIndex,
                            shuffleModeEnabled = hydration.shuffledMapping.isNotEmpty(),
                            shuffledMapping = hydration.shuffledMapping,
                        )
                    ) {
                        L.w("Unable to perform seamless raw Fast Resume canonical handoff")
                        canonicalCurrentSourceLease = null
                        if (!restoreRawNeighboursAroundCurrentSource()) {
                            L.e(
                                "Unable to strip failed canonical neighbours around raw current source"
                            )
                        }
                        rawFastResumeReconciliationJob = null
                        armFastResumeCanonicalRetry()
                        return@withContext
                    }

                    pendingTarget?.let { (targetIndex, targetPositionMs) ->
                        player.seekTo(targetIndex, targetPositionMs)
                    }
                    currentSaveJob?.cancel()
                    currentSaveJob = null
                    clearRawFastResumeState(cancelReconciliation = false)
                    fastResumeCanonicalRetryJob?.cancel()
                    fastResumeCanonicalRetryJob = null
                    pendingLibraryRestoreAfterRawFailure = null
                    parent = hydration.parent
                    requestedShuffle?.let { shuffled(it) }
                    playbackManager.notifyRestoreOutcome(RestoreOutcome.RESTORED_EXISTING_SESSION)
                    playbackManager.ack(this@ExoPlaybackStateHolder, StateAck.NewPlayback)
                    playbackManager.ack(this@ExoPlaybackStateHolder, StateAck.ProgressionChanged)
                    startupReadinessController.publishPlaybackReadiness(
                        PlaybackReadinessState.CANONICAL
                    )
                    deferSave()
                    L.i(
                        "Reconciled raw Fast Resume to canonical authority " +
                            "[persisted=${descriptor != null} pendingSkip=${pendingNavigation?.skipDelta ?: 0} " +
                            "count=${hydration.songs.size} " +
                            "positionBefore=$positionBefore positionAfter=${player.currentPosition} " +
                            "audioSessionBefore=$audioSessionBefore " +
                            "audioSessionAfter=${player.audioSessionId}]"
                    )
                    Ts18FirstAudioLatency.mark("reconciliation_end_matched")
                    Ts18FirstAudioLatency.mark("canonical_active")
                }
            }
    }

    private fun findSongForRawFastResume(raw: RawFastResumeItem, library: Library): Song? =
        PrimitiveQueuePromotionResolver(context, library)
            .resolve(
                QueueItemRef(
                    logicalPosition = 0,
                    canonicalPosition = 0,
                    stableSongUid = null,
                    uri = raw.uriString,
                    pathFallback = raw.path,
                    titleFallback = raw.title,
                    artistFallback = raw.artist,
                    albumFallback = raw.album,
                    durationMs = raw.durationMs,
                )
            )

    override fun onPauseOnRepeatChanged() {
        super.onPauseOnRepeatChanged()
        updatePauseOnRepeat()
    }

    private fun updatePauseOnRepeat() {
        player.pauseAtEndOfMediaItems =
            player.repeatMode == Player.REPEAT_MODE_ONE && playbackSettings.pauseOnRepeat
    }

    private suspend fun commitFastResumeSnapshot(snapshot: FastResumeSnapshot?, generation: Long) {
        fastResumeSaveMutex.withLock {
            // Metadata resolution and a previous preference commit may suspend this writer.
            // Re-check at the owning commit boundary; a late save/clear cannot replace a new item.
            if (generation != persistenceGeneration.get()) return@withLock
            if (!persistenceRepository.saveFastResumeSnapshot(snapshot)) {
                L.w("Unable to persist TS18 fast-resume snapshot")
            }
        }
    }

    private suspend fun saveFastResumeSnapshot(generation: Long) {
        val (song, progression, raw) =
            withContext(Dispatchers.Main) {
                Triple(playbackManager.currentSong, playbackManager.progression, rawFastResumeItem)
            }

        if (song == null) {
            val primitive =
                withContext(Dispatchers.Main) { synchronizePrimitivePositionFromPlayer() }
            val primitiveItem = primitive?.currentItem
            val snapshot =
                when {
                    raw != null ->
                        raw.toSnapshot(
                            positionMs = progression.calculateElapsedPositionMs().coerceAtLeast(0L),
                            playing = progression.isPlaying,
                        )
                    primitiveItem != null && primitiveItem.hasPlayableReference ->
                        FastResumeSnapshot(
                            uri =
                                primitiveItem.uri?.takeIf { it.isNotBlank() }
                                    ?: primitiveItem.pathFallback
                                        ?.let { Uri.fromFile(java.io.File(it)).toString() }
                                        .orEmpty(),
                            path = primitiveItem.pathFallback,
                            title = primitiveItem.titleFallback,
                            artist = primitiveItem.artistFallback,
                            album = primitiveItem.albumFallback,
                            durationMs = primitiveItem.durationMs,
                            positionMs = progression.calculateElapsedPositionMs().coerceAtLeast(0L),
                            playing = progression.isPlaying,
                            savedAtMs = System.currentTimeMillis(),
                        )
                    else -> null
                }
            commitFastResumeSnapshot(snapshot, generation)
            return
        }

        val appContext = context.applicationContext
        val snapshot =
            FastResumeSnapshot(
                uri = song.uri.toString(),
                path =
                    try {
                        song.path.resolve(appContext)
                    } catch (e: Exception) {
                        L.w(e, "Unable to resolve path for TS18 fast-resume snapshot")
                        null
                    },
                title =
                    try {
                        song.name.resolve(appContext)
                    } catch (e: Exception) {
                        L.w(e, "Unable to resolve title for TS18 fast-resume snapshot")
                        null
                    },
                artist =
                    try {
                        song.artists.resolveNames(appContext)
                    } catch (e: Exception) {
                        L.w(e, "Unable to resolve artist for TS18 fast-resume snapshot")
                        null
                    },
                album =
                    try {
                        song.album.name.resolve(appContext)
                    } catch (e: Exception) {
                        L.w(e, "Unable to resolve album for TS18 fast-resume snapshot")
                        null
                    },
                durationMs = song.durationMs,
                positionMs = progression.calculateElapsedPositionMs().coerceAtLeast(0L),
                playing = progression.isPlaying,
                savedAtMs = System.currentTimeMillis(),
            )

        commitFastResumeSnapshot(snapshot, generation)
    }

    private suspend fun savePlaybackState() {
        val primitiveState =
            withContext(Dispatchers.Main) {
                synchronizePrimitivePositionFromPlayer()?.let { it to repeatMode }
            }
        if (primitiveState != null) {
            val (primitive, primitiveRepeatMode) = primitiveState
            persistenceRepository.updateQueuePosition(
                descriptor = primitive.descriptor,
                logicalPosition = primitive.descriptor.currentLogicalPosition,
                positionMs = primitive.descriptor.positionMs,
                repeatMode = primitiveRepeatMode,
            )
            return
        }

        val rawAuthorityActive = withContext(Dispatchers.Main) { rawFastResumeItem != null }
        if (FastResumeCanonicalHandoffPolicy.suppressCanonicalPersistence(rawAuthorityActive)) {
            val rawState =
                withContext(Dispatchers.Main) {
                    rawFastResumeQueueDescriptor?.let {
                        Triple(it, player.currentPosition.coerceAtLeast(0L), repeatMode)
                    }
                }
            if (rawState != null) {
                val (descriptor, positionMs, rawRepeatMode) = rawState
                persistenceRepository.updateQueuePosition(
                    descriptor = descriptor,
                    logicalPosition = descriptor.currentLogicalPosition,
                    positionMs = positionMs,
                    repeatMode = rawRepeatMode,
                )
            }
            return
        }

        persistenceRepository.saveState(playbackManager.toSavedState())
    }

    private fun save(cb: () -> Unit) {
        val generation = persistenceGeneration.get()
        currentSaveJob?.cancel()
        currentSaveJob = null
        // The buffered position writer may be replaced. The end callback must
        // outlive it and recheck current progression on the main thread.
        saveScope.launch {
            persistIfCurrent(generation)
            // The generation fences persisted state only. The callback (session end) checks the
            // live player itself; a newer transport generation must not strand the session.
            withContext(Dispatchers.Main) { cb() }
        }
    }

    private fun deferSave() {
        val generation = persistenceGeneration.get()
        currentSaveJob?.cancel()
        currentSaveJob =
            saveScope.launch {
                delay(SAVE_BUFFER)
                yield()
                L.d("Committing saved state")
                persistIfCurrent(generation)
            }
    }

    private suspend fun persistIfCurrent(generation: Long) {
        if (!sessionOngoing || generation != persistenceGeneration.get()) return
        persistenceRepository.commitIfCurrent({ generation == persistenceGeneration.get() }) {
            savePlaybackState()
        }
        if (generation == persistenceGeneration.get()) saveFastResumeSnapshot(generation)
    }

    private fun Song.buildMediaItem() = MediaItem.Builder().setUri(uri).setTag(this).build()

    private val MediaItem.song: Song?
        get() = this.localConfiguration?.tag as? Song?

    private fun queuePlayerIndex(index: Int): Int? {
        if (index !in 0 until player.mediaItemCount) return null
        return if (player.shuffleModeEnabled) player.unscrambleQueueIndices().getOrNull(index)
        else index
    }

    // Each traversal owns its permutation. A move can edit it without copying the whole queue.
    private fun Player.unscrambleQueueIndices(): ArrayDeque<Int> {
        val timeline = currentTimeline
        val queue = ArrayDeque<Int>(timeline.windowCount)
        if (timeline.isEmpty) return queue
        val currentMediaItemIndex = currentMediaItemIndex
        queue.add(currentMediaItemIndex)
        var firstMediaItemIndex = currentMediaItemIndex
        var lastMediaItemIndex = currentMediaItemIndex
        val shuffleModeEnabled = shuffleModeEnabled
        while ((firstMediaItemIndex != C.INDEX_UNSET || lastMediaItemIndex != C.INDEX_UNSET)) {
            if (lastMediaItemIndex != C.INDEX_UNSET) {
                lastMediaItemIndex =
                    timeline.getNextWindowIndex(
                        lastMediaItemIndex,
                        Player.REPEAT_MODE_OFF,
                        shuffleModeEnabled,
                    )
                if (lastMediaItemIndex != C.INDEX_UNSET) {
                    queue.add(lastMediaItemIndex)
                }
            }
            if (firstMediaItemIndex != C.INDEX_UNSET) {
                firstMediaItemIndex =
                    timeline.getPreviousWindowIndex(
                        firstMediaItemIndex,
                        Player.REPEAT_MODE_OFF,
                        shuffleModeEnabled,
                    )
                if (firstMediaItemIndex != C.INDEX_UNSET) {
                    queue.addFirst(firstMediaItemIndex)
                }
            }
        }

        return queue
    }

    private fun clearHomePlay() {
        homePlayGate.cancel()
        homePlayExpiry?.cancel()
        homePlayExpiry = null
    }

    private fun armHomePlay(intent: RestoreIntentArbiter.Snapshot) {
        clearHomePlay()
        val deadline = intent.deadlineElapsedMs ?: return
        if (!restoredPlayAllowed(intent)) return
        playingBefore(deadline)
    }

    override fun playingBefore(deadlineElapsedMs: Long) {
        // A playable item may already be published while its restore is still running.
        // Join that restore instead of arming a gate for the soon-to-be-replaced decoder.
        if (restoreIntentArbiter.snapshot().active) {
            restoreIntentArbiter.begin(
                DeferredPlayback.RestoreState(play = true, deadlineElapsedMs = deadlineElapsedMs)
            )
            return
        }
        clearHomePlay()
        val deadline = deadlineElapsedMs
        if (android.os.SystemClock.elapsedRealtime() >= deadline) return
        homePlayGate.arm(deadline)
        homePlayExpiry =
            restoreScope.launch(Dispatchers.Main) {
                delay((deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                homePlayGate.expire(deadline)
            }
        prepareIdleItem()
        tryHomePlay()
    }

    private fun tryHomePlay() {
        val deadline = homePlayGate.expiresAt ?: return
        if (homePlayGate.consumeIfReady(player.playbackState == Player.STATE_READY)) {
            clearHomePlay()
            transportIntentVersion += 1
            HomePlayCommitPolicy.admit(
                focusWasHeld = isAudioFocusHeld,
                requestFocus = { requestAudioFocus() },
                // Recheck after Binder focus admission, immediately before Play.
                deadlinePermitsCommit = { homePlayGate.permitsCommit(deadline) },
                releaseNewFocus = { abandonAudioFocus() },
                commitPlay = {
                    player.playWhenReady = true
                    if (sessionOngoing) deferSave()
                },
            )
        }
    }

    private fun restoredPlayAllowed(intent: RestoreIntentArbiter.Snapshot): Boolean {
        if (!intent.play) return false
        val deadline = intent.deadlineElapsedMs ?: return true
        return android.os.SystemClock.elapsedRealtime() < deadline
    }

    class Factory
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val playbackManager: PlaybackStateManager,
        private val persistenceRepository: PersistenceRepository,
        private val playbackSettings: PlaybackSettings,
        private val commandFactory: PlaybackCommand.Factory,
        private val mediaSourceFactory: MediaSource.Factory,
        private val replayGainProcessor: ReplayGainAudioProcessor,
        private val musicRepository: MusicRepository,
        private val imageSettings: ImageSettings,
        private val startupReadinessController: StartupReadinessController,
        private val configuredSourcePolicy: ConfiguredSourcePolicy,
        private val optionalWorkGate: StartupOptionalWorkGate,
    ) {
        fun create(): ExoPlaybackStateHolder {
            val audioRenderer = RenderersFactory { handler, _, audioListener, _, _ ->
                val extension = FfmpegAudioRenderer(handler, audioListener, replayGainProcessor)
                val platformRenderer =
                    object :
                        MediaCodecAudioRenderer(
                            context,
                            MediaCodecSelector.DEFAULT,
                            handler,
                            audioListener,
                            DefaultAudioSink.Builder(context)
                                .setAudioProcessors(arrayOf(replayGainProcessor))
                                .build(),
                        ) {
                        override fun supportsFormat(
                            mediaCodecSelector: MediaCodecSelector,
                            format: Format,
                        ): Int {
                            if (
                                preferFlacExtension(
                                    android.os.Build.VERSION.SDK_INT,
                                    format,
                                    extension::supportsFormat,
                                )
                            ) {
                                return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
                            }
                            return super.supportsFormat(mediaCodecSelector, format)
                        }
                    }
                arrayOf<BaseRenderer>(platformRenderer, extension)
            }

            val exoPlayer =
                ExoPlayer.Builder(context, audioRenderer)
                    .setMediaSourceFactory(mediaSourceFactory)
                    .setWakeMode(C.WAKE_MODE_LOCAL)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                            .build(),
                        false,
                    )
                    .build()

            return ExoPlaybackStateHolder(
                context,
                exoPlayer,
                playbackManager,
                persistenceRepository,
                playbackSettings,
                commandFactory,
                replayGainProcessor,
                musicRepository,
                imageSettings,
                startupReadinessController,
                configuredSourcePolicy,
                optionalWorkGate,
            )
        }
    }

    private companion object {
        const val SAVE_BUFFER = 5000L
    }
}
