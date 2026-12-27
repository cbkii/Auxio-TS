/*
 * Copyright (c) 2026 Auxio Project
 * IncrementalScanStore.kt is part of Auxio.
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

package org.oxycblt.musikr.cache.db

import android.net.Uri
import androidx.room.withTransaction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.oxycblt.musikr.cache.Audio
import org.oxycblt.musikr.cache.CachedFile
import org.oxycblt.musikr.cache.IncrementalCache
import org.oxycblt.musikr.cache.IncrementalScanCommit
import org.oxycblt.musikr.cache.IncrementalScanPlan
import org.oxycblt.musikr.cache.SourceFingerprintReusePolicy
import org.oxycblt.musikr.cache.SourceScanReason
import org.oxycblt.musikr.cache.incrementalRank
import org.oxycblt.musikr.fs.AddedMs
import org.oxycblt.musikr.fs.Components
import org.oxycblt.musikr.fs.File
import org.oxycblt.musikr.fs.Path
import org.oxycblt.musikr.fs.SourceFingerprintStrength
import org.oxycblt.musikr.fs.SourceIdentity
import org.oxycblt.musikr.fs.SourceSnapshot
import org.oxycblt.musikr.fs.Volume
import org.oxycblt.musikr.library.MetadataProfile
import org.oxycblt.musikr.metadata.Properties
import org.oxycblt.musikr.tag.parse.ParsedTags

/** Room implementation of the source-scoped pending/commit protocol. */
internal class IncrementalScanStore(
    private val db: CacheDatabase,
    private val readDao: CacheReadDao,
    private val writeDao: CacheWriteDao,
    private val dao: IncrementalScanDao,
) : IncrementalCache {
    // Publish immutable source-level decisions with the scan that owns them. No per-file
    // memoization, and no artwork revision can leak across abort, repair or source replacement.
    private data class ActiveScan(val plan: IncrementalScanPlan, val needsArtwork: Set<String>)

    @Volatile private var active: ActiveScan? = null
    private val currentPlan: IncrementalScanPlan?
        get() = active?.plan

    private val sourceFailures = ConcurrentHashMap<String, String>()
    private val unavailableItemUris = ConcurrentHashMap<String, MutableSet<String>>()

    override fun activePlan(): IncrementalScanPlan? = currentPlan

    override suspend fun planScan(
        snapshots: List<SourceSnapshot>,
        force: Boolean,
        metadataProfile: MetadataProfile,
        configurationRevision: Long,
    ): IncrementalScanPlan {
        check(currentPlan == null) { "Cannot plan a second scan while one is active" }
        val scanSources = mutableListOf<SourceSnapshot>()
        val scanReasons = linkedMapOf<String, SourceScanReason>()
        val reuse = linkedSetOf<String>()
        val unavailable = linkedSetOf<String>()
        val removed = linkedSetOf<String>()
        val distinctSnapshots = snapshots.distinctBy { it.sourceKey }
        val currentSourceKeys = distinctSnapshots.mapTo(linkedSetOf()) { it.sourceKey }
        val nowMs = System.currentTimeMillis()

        db.withTransaction {
            val ledgers = dao.sourceLedgers().associateBy { it.sourceKey }
            for (ledger in ledgers.values) {
                if (
                    ledger.available &&
                        ledger.sourceKey !in currentSourceKeys &&
                        ledger.lastCommittedGeneration != null
                ) {
                    // Omission is a candidate removal only. Keep the old generation visible until
                    // the replacement source configuration commits successfully.
                    removed += ledger.sourceKey
                }
            }
            for (snapshot in distinctSnapshots) {
                val previous = ledgers[snapshot.sourceKey]
                val observed =
                    if (previous == null) {
                        SourceLedgerData(
                            sourceKey = snapshot.sourceKey,
                            sourceType = snapshot.sourceType,
                            rootUri = snapshot.rootUri,
                            rootPath = snapshot.rootPath,
                            fingerprint = null,
                            fingerprintStrength = SourceFingerprintStrength.NONE.name,
                            available = snapshot.available,
                            lastSeenMs = snapshot.observedAtMs,
                            lastCommittedGeneration = null,
                            pendingGeneration = null,
                            lastSuccessfulScanMs = null,
                            configurationRevision = configurationRevision,
                            invalidationVersion = 0L,
                            committedInvalidationVersion = 0L,
                            committedProfile = null,
                            enrichmentRevision = 0L,
                            incomplete = false,
                        )
                    } else {
                        previous
                            .observed(snapshot)
                            .copy(
                                // Planning may observe physical availability, but only a successful
                                // source-generation commit may change committed visibility. This
                                // keeps an active source readable through a transient unmount and
                                // keeps a user-removed source hidden until a re-add succeeds.
                                available =
                                    if (previous.lastCommittedGeneration != null) {
                                        previous.available
                                    } else {
                                        snapshot.available
                                    }
                            )
                    }
                dao.upsertSourceLedger(observed)

                if (!snapshot.available) {
                    unavailable += snapshot.sourceKey
                    if (previous?.lastCommittedGeneration != null) reuse += snapshot.sourceKey
                    continue
                }
                val previousProfile =
                    previous?.committedProfile?.let {
                        runCatching { MetadataProfile.valueOf(it) }.getOrNull()
                    }
                val enrichmentUpgrade =
                    metadataProfile == MetadataProfile.FULL &&
                        (previous?.enrichmentRevision ?: 0L) < FULL_ENRICHMENT_REVISION
                val profileUpgrade =
                    previousProfile == null ||
                        metadataProfile.incrementalRank > previousProfile.incrementalRank ||
                        enrichmentUpgrade
                val reason =
                    SourceFingerprintReusePolicy.scanReason(
                        strength = snapshot.fingerprintStrength,
                        fingerprint = snapshot.fingerprint,
                        previous = previous?.reuseState(),
                        force = force,
                        profileUpgrade = profileUpgrade,
                        configurationRevision = configurationRevision,
                        nowMs = nowMs,
                    )
                if (reason == null) {
                    reuse += snapshot.sourceKey
                } else {
                    scanSources += snapshot
                    scanReasons[snapshot.sourceKey] = reason
                }
            }
        }

        val enrichmentOnly =
            IncrementalScanPlan.isEnrichmentOnly(
                scanSources = scanSources,
                removedSourceKeys = removed,
                scanReasons = scanReasons,
            )
        return IncrementalScanPlan(
            scanId = UUID.randomUUID().toString(),
            scanSources = scanSources,
            reuseSourceKeys = reuse,
            unavailableSourceKeys = unavailable,
            metadataProfile = metadataProfile,
            configurationRevision = configurationRevision,
            force = force,
            scanReasons = scanReasons,
            removedSourceKeys = removed,
            enrichmentOnly = enrichmentOnly,
        )
    }

    override suspend fun beginScan(plan: IncrementalScanPlan) {
        check(currentPlan == null) { "An incremental scan is already active" }
        sourceFailures.clear()
        unavailableItemUris.clear()
        val now = System.currentTimeMillis()
        val needsArtwork = mutableSetOf<String>()
        db.withTransaction {
            for (snapshot in plan.scanSources) {
                val ledger = requireNotNull(dao.sourceLedger(snapshot.sourceKey))
                if (ledger.enrichmentRevision < FULL_ENRICHMENT_REVISION) {
                    needsArtwork += snapshot.sourceKey
                }
                dao.deletePendingForSource(snapshot.sourceKey)
                dao.deleteSeenForSource(snapshot.sourceKey)
                if (plan.enrichmentOnly) {
                    check(ledger.lastCommittedGeneration != null) {
                        "Enrichment requires a committed source generation"
                    }
                    continue
                }
                val generation = (ledger.lastCommittedGeneration ?: 0L) + 1L
                dao.upsertSourceLedger(
                    ledger.copy(
                        pendingGeneration = generation,
                        configurationRevision = plan.configurationRevision,
                        incomplete = true,
                    )
                )
                dao.upsertGeneration(
                    SourceScanGenerationData(
                        scanId = plan.scanId,
                        sourceKey = snapshot.sourceKey,
                        generation = generation,
                        state = STATE_PENDING,
                        startedAtMs = now,
                        completedAtMs = null,
                        error = null,
                    )
                )
            }
        }
        active = ActiveScan(plan, needsArtwork)
    }

    override suspend fun markSeen(file: File, cachedFile: CachedFile?) {
        val plan = currentPlan ?: return
        val sourceKey = SourceIdentity.forFile(file)
        if (sourceKey !in plan.scanSourceKeys) return
        recordSeen(plan, sourceKey, file, cachedFile, dao.uriState(sourceKey, file.uri.toString()))
    }

    private suspend fun recordSeen(
        plan: IncrementalScanPlan,
        sourceKey: String,
        file: File,
        cachedFile: CachedFile?,
        state: IndexedUriStateData?,
    ) {
        if (plan.enrichmentOnly && state?.available != true) return
        val profile = state?.metadataProfile ?: plan.metadataProfile.name
        upsertSeen(plan, sourceKey, file, cachedFile, profile)
    }

    private suspend fun upsertSeen(
        plan: IncrementalScanPlan,
        sourceKey: String,
        file: File,
        cachedFile: CachedFile?,
        profile: String,
        artworkRef: String? = cachedFile?.audio?.coverId,
    ) {
        val cached = cachedFile?.audio
        val tags = cached?.tags
        val fileName = file.path.name ?: file.uri.lastPathSegment ?: file.uri.toString()
        dao.upsertSeen(
            ScanSeenData(
                scanId = plan.scanId,
                sourceKey = sourceKey,
                uri = file.uri.toString(),
                displayPath = file.uri.path ?: file.path.components.unixString,
                fileName = fileName,
                sizeBytes = file.size,
                modifiedTimeMs = file.modifiedMs,
                dateAddedMs = cachedFile?.addedMs ?: 0L,
                mimeType = cached?.properties?.mimeType ?: file.mimeType,
                title = tags?.name ?: fileName,
                titleSort = tags?.sortName ?: tags?.name ?: fileName,
                primaryArtistName = tags?.artistNames?.firstOrNull(),
                primaryArtistSort =
                    tags?.artistSortNames?.firstOrNull() ?: tags?.artistNames?.firstOrNull(),
                albumName = tags?.albumName,
                albumSort = tags?.albumSortName ?: tags?.albumName,
                trackNumber = tags?.track,
                discNumber = tags?.disc,
                durationMs = cached?.properties?.durationMs,
                artworkRef = artworkRef,
                metadataProfile = profile,
            )
        )
    }

    /** Use one committed URI state for both metadata admission and generation membership. */
    internal suspend fun acceptAndMarkSeen(cachedFile: CachedFile): Boolean {
        val scan = active ?: return true
        val plan = scan.plan
        if (plan.force) return false
        val file = cachedFile.file
        val sourceKey = SourceIdentity.forFile(file)
        if (sourceKey !in plan.scanSourceKeys) return true
        if (plan.metadataProfile == MetadataProfile.FULL && sourceKey in scan.needsArtwork) {
            return false
        }
        val state = dao.uriState(sourceKey, file.uri.toString())
        if (state == null) {
            if (plan.metadataProfile != MetadataProfile.LEAN) return false
        } else {
            val profile = runCatching { MetadataProfile.valueOf(state.metadataProfile) }.getOrNull()
            if (profile == null || profile.incrementalRank < plan.metadataProfile.incrementalRank) {
                return false
            }
        }
        recordSeen(plan, sourceKey, file, cachedFile, state)
        return true
    }

    override suspend fun stage(cachedFile: CachedFile): Boolean {
        val plan = currentPlan ?: return false
        val sourceKey = SourceIdentity.forFile(cachedFile.file)
        if (sourceKey !in plan.scanSourceKeys) return false
        if (
            plan.enrichmentOnly &&
                dao.uriState(sourceKey, cachedFile.file.uri.toString())?.available != true
        ) {
            // Consume a newly observed file without leaking it through the legacy write path.
            return true
        }
        val audio = cachedFile.audio
        val tags = audio?.tags
        val durableCoverId = audio?.coverId ?: readDao.selectSongByUri(cachedFile.file.uri)?.coverId
        dao.upsertPending(
            PendingCachedFileData(
                scanId = plan.scanId,
                sourceKey = sourceKey,
                uri = cachedFile.file.uri.toString(),
                modifiedMs = cachedFile.file.modifiedMs,
                addedMs = cachedFile.addedMs,
                mimeType = audio?.properties?.mimeType,
                durationMs = audio?.properties?.durationMs,
                bitrateKbps = audio?.properties?.bitrateKbps,
                sampleRateHz = audio?.properties?.sampleRateHz,
                musicBrainzId = tags?.musicBrainzId,
                name = tags?.name,
                sortName = tags?.sortName,
                track = tags?.track,
                disc = tags?.disc,
                subtitle = tags?.subtitle,
                date = tags?.date,
                albumMusicBrainzId = tags?.albumMusicBrainzId,
                albumName = tags?.albumName,
                albumSortName = tags?.albumSortName,
                releaseTypes = tags?.releaseTypes,
                artistMusicBrainzIds = tags?.artistMusicBrainzIds,
                artistNames = tags?.artistNames,
                artistSortNames = tags?.artistSortNames,
                albumArtistMusicBrainzIds = tags?.albumArtistMusicBrainzIds,
                albumArtistNames = tags?.albumArtistNames,
                albumArtistSortNames = tags?.albumArtistSortNames,
                genreNames = tags?.genreNames,
                replayGainTrackAdjustment = tags?.replayGainTrackAdjustment,
                replayGainAlbumAdjustment = tags?.replayGainAlbumAdjustment,
                coverId = durableCoverId,
            )
        )
        upsertSeen(
            plan = plan,
            sourceKey = sourceKey,
            file = cachedFile.file,
            cachedFile = cachedFile,
            profile = plan.metadataProfile.name,
            artworkRef = durableCoverId,
        )
        return true
    }

    override fun reusedCachedFiles(sourceKeys: Set<String>): Flow<CachedFile> = flow {
        if (sourceKeys.isEmpty()) return@flow
        var offset = 0
        while (true) {
            val page = dao.committedCachedPage(sourceKeys, PAGE_SIZE, offset)
            if (page.isEmpty()) break
            for (row in page) emit(row.toCachedFile())
            if (page.size < PAGE_SIZE) break
            offset += page.size
        }
    }

    internal fun compatibilityCachedFiles(): Flow<CachedFile> = flow {
        var offset = 0
        while (true) {
            val page = dao.compatibilityCachedPage(PAGE_SIZE, offset)
            if (page.isEmpty()) break
            for (row in page) emit(row.toCachedFile())
            if (page.size < PAGE_SIZE) break
            offset += page.size
        }
    }

    override suspend fun markItemUnavailable(file: File): Boolean {
        val plan = currentPlan ?: return false
        if (plan.enrichmentOnly) return false
        val sourceKey = SourceIdentity.forFile(file)
        if (sourceKey !in plan.scanSourceKeys) return false
        return unavailableItemUris
            .computeIfAbsent(sourceKey) { ConcurrentHashMap.newKeySet() }
            .add(file.uri.toString())
    }

    override suspend fun markSourceFailed(sourceKey: String, detail: String) {
        val plan = currentPlan ?: return
        if (sourceKey in plan.scanSourceKeys) {
            sourceFailures[sourceKey] = detail.take(MAX_ERROR_LENGTH)
        }
    }

    override suspend fun commitScan(commitGuard: () -> Boolean): IncrementalScanCommit {
        val plan = requireNotNull(currentPlan) { "No incremental scan is active" }
        var changedRows = 0
        var removedRows = 0
        var enrichmentComplete = true
        val committed = linkedSetOf<String>()
        val removed = linkedSetOf<String>()
        var committedSuccessfully = false
        try {
            ensureCommitCurrent(commitGuard)
            db.withTransaction {
                // Last safe point before ledger, fingerprint, tombstone or enrichment writes.
                ensureCommitCurrent(commitGuard)
                if (plan.enrichmentOnly) {
                    for (snapshot in plan.scanSources) {
                        val ledger = requireNotNull(dao.sourceLedger(snapshot.sourceKey))
                        val generation = requireNotNull(ledger.lastCommittedGeneration)
                        if (sourceFailures[snapshot.sourceKey] != null) {
                            enrichmentComplete = false
                            dao.deletePendingForSource(snapshot.sourceKey)
                            dao.deleteSeenForSource(snapshot.sourceKey)
                            continue
                        }
                        var offset = 0
                        while (true) {
                            val page =
                                dao.pendingPage(plan.scanId, snapshot.sourceKey, PAGE_SIZE, offset)
                            if (page.isEmpty()) break
                            writeDao.updateSongs(page.map { it.toCachedFileData() })
                            changedRows += page.size
                            if (page.size < PAGE_SIZE) break
                            offset += page.size
                        }
                        val committedCount = dao.committedSongCount(snapshot.sourceKey, generation)
                        val seenCount = dao.seenCount(plan.scanId, snapshot.sourceKey)
                        val sourceEnrichmentComplete = seenCount == committedCount
                        val publishedEnrichmentRevision =
                            if (sourceEnrichmentComplete) {
                                FULL_ENRICHMENT_REVISION
                            } else {
                                ledger.enrichmentRevision
                            }
                        dao.publishSeenSongs(
                            plan.scanId,
                            snapshot.sourceKey,
                            generation,
                            publishedEnrichmentRevision,
                        )
                        dao.publishSeenUriStates(plan.scanId, snapshot.sourceKey, generation)
                        if (sourceEnrichmentComplete) {
                            dao.upsertSourceLedger(
                                ledger.copy(
                                    committedProfile = MetadataProfile.FULL.name,
                                    enrichmentRevision = FULL_ENRICHMENT_REVISION,
                                )
                            )
                        } else {
                            enrichmentComplete = false
                        }
                        committed += snapshot.sourceKey
                    }
                } else {
                    for (snapshot in plan.scanSources) {
                        val ledger = requireNotNull(dao.sourceLedger(snapshot.sourceKey))
                        val generation = requireNotNull(ledger.pendingGeneration)
                        val unresolvedUris = unavailableItemUris[snapshot.sourceKey].orEmpty()
                        val unresolvedItemCount = unresolvedUris.size
                        var retainedItemCount = 0
                        ledger.lastCommittedGeneration?.let { committedGeneration ->
                            for (uriBatch in unresolvedUris.chunked(UNAVAILABLE_URI_BATCH_SIZE)) {
                                val uris = uriBatch.toSet()
                                val retainedInBatch =
                                    dao.committedUriCount(
                                        snapshot.sourceKey,
                                        committedGeneration,
                                        uris,
                                    )
                                if (retainedInBatch > 0) {
                                    dao.carryForwardCommittedUris(
                                        scanId = plan.scanId,
                                        sourceKey = snapshot.sourceKey,
                                        generation = committedGeneration,
                                        uris = uris,
                                    )
                                    retainedItemCount += retainedInBatch
                                }
                            }
                        }
                        if (
                            unresolvedItemCount > 0 &&
                                dao.seenCount(plan.scanId, snapshot.sourceKey) <= retainedItemCount
                        ) {
                            sourceFailures.putIfAbsent(
                                snapshot.sourceKey,
                                ("TEMPORARILY_UNAVAILABLE|No enumerated candidate item " +
                                        "could be resolved ($unresolvedItemCount unavailable)")
                                    .take(MAX_ERROR_LENGTH),
                            )
                        }
                        val sourceFailure = sourceFailures[snapshot.sourceKey]
                        if (sourceFailure != null) {
                            dao.deletePendingForSource(snapshot.sourceKey)
                            dao.deleteSeenForSource(snapshot.sourceKey)
                            dao.upsertSourceLedger(
                                ledger.copy(pendingGeneration = null, incomplete = true)
                            )
                            dao.completeGeneration(
                                plan.scanId,
                                snapshot.sourceKey,
                                STATE_FAILED,
                                System.currentTimeMillis(),
                                sourceFailure,
                            )
                            continue
                        }
                        val sourceChangedRows = dao.pendingCount(plan.scanId, snapshot.sourceKey)
                        var offset = 0
                        while (true) {
                            val page =
                                dao.pendingPage(plan.scanId, snapshot.sourceKey, PAGE_SIZE, offset)
                            if (page.isEmpty()) break
                            writeDao.updateSongs(page.map { it.toCachedFileData() })
                            changedRows += page.size
                            if (page.size < PAGE_SIZE) break
                            offset += page.size
                        }
                        val sourceCoverageComplete = unresolvedItemCount == 0
                        val publishedEnrichmentRevision =
                            if (
                                plan.metadataProfile == MetadataProfile.FULL &&
                                    sourceCoverageComplete
                            ) {
                                FULL_ENRICHMENT_REVISION
                            } else {
                                ledger.enrichmentRevision
                            }
                        dao.publishSeenSongs(
                            plan.scanId,
                            snapshot.sourceKey,
                            generation,
                            publishedEnrichmentRevision,
                        )
                        dao.publishSeenUriStates(plan.scanId, snapshot.sourceKey, generation)
                        ledger.lastCommittedGeneration?.let { oldGeneration ->
                            dao.tombstoneMissingUris(
                                plan.scanId,
                                snapshot.sourceKey,
                                oldGeneration,
                                generation,
                            )
                            removedRows +=
                                dao.deleteMissingCachedRows(
                                    plan.scanId,
                                    snapshot.sourceKey,
                                    oldGeneration,
                                )
                        }
                        val completedAt = System.currentTimeMillis()
                        dao.upsertSourceLedger(
                            ledger.copy(
                                sourceType = snapshot.sourceType,
                                rootUri = snapshot.rootUri,
                                rootPath = snapshot.rootPath,
                                fingerprint = snapshot.fingerprint,
                                fingerprintStrength = snapshot.fingerprintStrength.name,
                                available = true,
                                lastSeenMs = snapshot.observedAtMs,
                                lastCommittedGeneration = generation,
                                pendingGeneration = null,
                                lastSuccessfulScanMs = completedAt,
                                configurationRevision = plan.configurationRevision,
                                committedInvalidationVersion = ledger.invalidationVersion,
                                committedProfile =
                                    run {
                                        val proposed =
                                            if (
                                                sourceChangedRows == 0 &&
                                                    ledger.committedProfile ==
                                                        MetadataProfile.FULL.name
                                            ) {
                                                MetadataProfile.FULL
                                            } else {
                                                plan.metadataProfile
                                            }
                                        val prior =
                                            ledger.committedProfile?.let {
                                                runCatching { MetadataProfile.valueOf(it) }
                                                    .getOrNull()
                                            }
                                        if (
                                            !sourceCoverageComplete &&
                                                prior != null &&
                                                prior.incrementalRank < proposed.incrementalRank
                                        ) {
                                            prior.name
                                        } else {
                                            proposed.name
                                        }
                                    },
                                enrichmentRevision = publishedEnrichmentRevision,
                                incomplete = !sourceCoverageComplete,
                            )
                        )
                        dao.completeGeneration(
                            plan.scanId,
                            snapshot.sourceKey,
                            STATE_COMMITTED,
                            completedAt,
                            null,
                        )
                        dao.deleteOlderIndexedRows(snapshot.sourceKey, generation)
                        committed += snapshot.sourceKey
                    }
                    val replacementComplete =
                        sourceFailures.isEmpty() &&
                            plan.unavailableSourceKeys.isEmpty() &&
                            committed.containsAll(plan.scanSourceKeys)
                    if (replacementComplete) {
                        val removedAt = System.currentTimeMillis()
                        for (sourceKey in plan.removedSourceKeys) {
                            val ledger = dao.sourceLedger(sourceKey) ?: continue
                            dao.upsertSourceLedger(
                                ledger.copy(available = false, lastSeenMs = removedAt)
                            )
                            removed += sourceKey
                        }
                    }
                }
                dao.deletePending(plan.scanId)
                dao.deleteSeen(plan.scanId)
            }
            committedSuccessfully = true
        } finally {
            if (committedSuccessfully) active = null
        }
        val failed = sourceFailures.toMap()
        val unresolvedItems = unavailableItemUris.values.sumOf { it.size }
        sourceFailures.clear()
        unavailableItemUris.clear()
        return IncrementalScanCommit(
            scanId = plan.scanId,
            committedSources = committed,
            reusedSources = plan.reuseSourceKeys,
            unavailableSources = plan.unavailableSourceKeys,
            failedSources = failed,
            changedRows = changedRows,
            removedRows = removedRows,
            metadataProfile = plan.metadataProfile,
            removedSources = removed,
            enrichmentOnly = plan.enrichmentOnly,
            enrichmentComplete = enrichmentComplete,
            unresolvedItems = unresolvedItems,
        )
    }

    private fun ensureCommitCurrent(commitGuard: () -> Boolean) {
        if (!commitGuard()) {
            throw CancellationException("Incremental source commit lost current authority")
        }
    }

    override suspend fun abortScan(cause: Throwable?) {
        val plan = currentPlan ?: return
        try {
            db.withTransaction {
                if (!plan.enrichmentOnly) {
                    for (snapshot in plan.scanSources) {
                        val ledger = dao.sourceLedger(snapshot.sourceKey) ?: continue
                        dao.upsertSourceLedger(
                            ledger.copy(pendingGeneration = null, incomplete = true)
                        )
                        dao.completeGeneration(
                            plan.scanId,
                            snapshot.sourceKey,
                            if (cause is CancellationException) STATE_CANCELLED else STATE_FAILED,
                            System.currentTimeMillis(),
                            cause?.message?.take(MAX_ERROR_LENGTH),
                        )
                    }
                }
                dao.deletePending(plan.scanId)
                dao.deleteSeen(plan.scanId)
            }
        } finally {
            active = null
            sourceFailures.clear()
            unavailableItemUris.clear()
        }
    }

    override suspend fun invalidateSource(sourceKey: String?) {
        if (sourceKey == null) dao.invalidateAllSources() else dao.invalidateSource(sourceKey)
    }

    private fun PendingCachedFileData.toCachedFileData() =
        CachedFileData(
            uri = Uri.parse(uri),
            modifiedMs = modifiedMs,
            addedMs = addedMs,
            mimeType = mimeType,
            durationMs = durationMs,
            bitrateKbps = bitrateKbps,
            sampleRateHz = sampleRateHz,
            musicBrainzId = musicBrainzId,
            name = name,
            sortName = sortName,
            track = track,
            disc = disc,
            subtitle = subtitle,
            date = date,
            albumMusicBrainzId = albumMusicBrainzId,
            albumName = albumName,
            albumSortName = albumSortName,
            releaseTypes = releaseTypes,
            artistMusicBrainzIds = artistMusicBrainzIds,
            artistNames = artistNames,
            artistSortNames = artistSortNames,
            albumArtistMusicBrainzIds = albumArtistMusicBrainzIds,
            albumArtistNames = albumArtistNames,
            albumArtistSortNames = albumArtistSortNames,
            genreNames = genreNames,
            replayGainTrackAdjustment = replayGainTrackAdjustment,
            replayGainAlbumAdjustment = replayGainAlbumAdjustment,
            coverId = coverId,
        )

    private fun CommittedCachedRow.toCachedFile(): CachedFile {
        val uri = cache.uri
        val path =
            Path(
                Volume.ThirdParty(
                    committedSourceUri?.let(Uri::parse) ?: Uri.parse("source://${sourceKey}")
                ),
                committedDisplayPath
                    ?.substringAfter(committedRootPath.orEmpty())
                    ?.let(Components::parseUnix) ?: Components.root(),
            )
        val file =
            File(
                uri = uri,
                path = path,
                addedMs = FixedAddedMs(cache.addedMs),
                modifiedMs = cache.modifiedMs,
                mimeType = cache.mimeType ?: "application/octet-stream",
                size = committedSizeBytes,
                parent = null,
            )
        val audio =
            cache.durationMs?.let { duration ->
                Audio(
                    Properties(
                        cache.mimeType ?: "application/octet-stream",
                        duration,
                        cache.bitrateKbps ?: 0,
                        cache.sampleRateHz ?: 0,
                    ),
                    ParsedTags(
                        durationMs = duration,
                        replayGainTrackAdjustment = cache.replayGainTrackAdjustment,
                        replayGainAlbumAdjustment = cache.replayGainAlbumAdjustment,
                        musicBrainzId = cache.musicBrainzId,
                        name = cache.name,
                        sortName = cache.sortName,
                        track = cache.track,
                        disc = cache.disc,
                        subtitle = cache.subtitle,
                        date = cache.date,
                        albumMusicBrainzId = cache.albumMusicBrainzId,
                        albumName = cache.albumName,
                        albumSortName = cache.albumSortName,
                        releaseTypes = cache.releaseTypes.orEmpty(),
                        artistMusicBrainzIds = cache.artistMusicBrainzIds.orEmpty(),
                        artistNames = cache.artistNames.orEmpty(),
                        artistSortNames = cache.artistSortNames.orEmpty(),
                        albumArtistMusicBrainzIds = cache.albumArtistMusicBrainzIds.orEmpty(),
                        albumArtistNames = cache.albumArtistNames.orEmpty(),
                        albumArtistSortNames = cache.albumArtistSortNames.orEmpty(),
                        genreNames = cache.genreNames.orEmpty(),
                    ),
                    cache.coverId,
                )
            }
        return CachedFile(file, audio, cache.addedMs)
    }

    private class FixedAddedMs(private val value: Long) : AddedMs {
        override suspend fun resolve(): Long = value
    }

    /** Projects only the durable fields the pure reuse policy is allowed to consult. */
    private fun SourceLedgerData.reuseState() =
        SourceFingerprintReusePolicy.LedgerState(
            hasCommittedGeneration = lastCommittedGeneration != null,
            incomplete = incomplete,
            configurationRevision = configurationRevision,
            invalidated = invalidationVersion > committedInvalidationVersion,
            fingerprint = fingerprint,
            fingerprintStrength = fingerprintStrength,
            lastSuccessfulScanMs = lastSuccessfulScanMs,
        )

    companion object {
        private const val PAGE_SIZE = 256
        private const val UNAVAILABLE_URI_BATCH_SIZE = 200
        // Revision 1 was committed while FULL still advertised VISIBLE_ITEMS and therefore did not
        // actually create artwork. Revision 2 makes existing FULL ledgers re-enter a bounded
        // enrichment pass after the corrected FULL_INDEXING policy ships.
        private const val FULL_ENRICHMENT_REVISION = 2L
        private const val MAX_ERROR_LENGTH = 512
        private const val STATE_PENDING = "PENDING"
        private const val STATE_COMMITTED = "COMMITTED"
        private const val STATE_CANCELLED = "CANCELLED"
        private const val STATE_FAILED = "FAILED"
    }
}
