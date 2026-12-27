/*
 * Copyright (c) 2023 Auxio Project
 * DocumentPathFactory.kt is part of Auxio.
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

package org.oxycblt.musikr.fs.path

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import org.oxycblt.musikr.fs.Components
import org.oxycblt.musikr.fs.Path
import org.oxycblt.musikr.fs.StoragePathAliasPolicy
import org.oxycblt.musikr.fs.Volume
import org.oxycblt.musikr.fs.saf.contentResolverSafe
import org.oxycblt.musikr.fs.saf.useQuery

/**
 * A factory for parsing the reverse-engineered format of the URIs obtained from document picker.
 *
 * @author Alexander Capehart (OxygenCobalt)
 */
internal interface DocumentPathFactory {
    /**
     * Unpacks a document URI into a [Path] instance.
     *
     * @param uri The document URI to unpack.
     * @return The [Path] instance, or null if the URI could not be unpacked.
     */
    fun unpackDocumentUri(uri: Uri): Path?

    /**
     * Unpacks a document tree URI into a [Path] instance.
     *
     * @param uri The document tree URI to unpack.
     * @return The [Path] instance, or null if the URI could not be unpacked.
     */
    fun unpackDocumentTreeUri(uri: Uri): Path?

    /**
     * Unpacks a file-scheme URI into a [Path] instance.
     *
     * @param uri The file URI to unpack.
     * @return The [Path] instance, or null if the URI could not be unpacked.
     */
    fun unpackFileUri(uri: Uri): Path?

    companion object {
        fun from(context: Context): DocumentPathFactory =
            create(context, VolumeManager.from(context))

        internal fun create(context: Context, volumeManager: VolumeManager): DocumentPathFactory {
            val pathInterpreter = MediaStorePathInterpreter.Factory.from(volumeManager)
            return DocumentPathFactoryImpl(context, volumeManager, pathInterpreter)
        }
    }
}

private class DocumentPathFactoryImpl(
    private val context: Context,
    private val volumeManager: VolumeManager,
    private val mediaStorePathInterpreterFactory: MediaStorePathInterpreter.Factory,
) : DocumentPathFactory {
    override fun unpackDocumentUri(uri: Uri): Path? {
        // GetContent can return an ordinary stream URI without a document ID.
        val id =
            try {
                DocumentsContract.getDocumentId(uri)
            } catch (_: IllegalArgumentException) {
                return null
            } ?: return null
        val numericId = id.toLongOrNull()
        return if (numericId != null) {
            // Numeric IDs are provider-local. Never use an unrelated provider's ID for Downloads.
            if (uri.authority != "com.android.providers.downloads.documents") return null
            for (prefix in POSSIBLE_CONTENT_URI_PREFIXES) {
                val contentUri = ContentUris.withAppendedId(prefix, numericId)

                val path =
                    try {
                        context.contentResolverSafe.useQuery(
                            contentUri,
                            mediaStorePathInterpreterFactory.projection,
                        ) { cursor ->
                            if (!cursor.moveToFirst()) return@useQuery null
                            mediaStorePathInterpreterFactory.wrap(cursor).extract()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: OperationCanceledException) {
                        throw e
                    } catch (_: RuntimeException) {
                        // Path metadata is optional. Retain the original stream and its grant.
                        null
                    }

                if (path != null) {
                    return path
                }
            }

            null
        } else {
            fromDocumentId(id)
        }
    }

    override fun unpackDocumentTreeUri(uri: Uri): Path? {
        val treeId =
            try {
                DocumentsContract.getTreeDocumentId(uri)
            } catch (_: IllegalArgumentException) {
                return null
            } ?: return null
        return fromDocumentId(treeId)
    }

    override fun unpackFileUri(uri: Uri): Path? {
        if (uri.scheme != "file") return null
        val rawPathString = uri.path ?: return null
        // Resolve symlinks (like /sdcard -> /storage/emulated/0) to ensure matching against volume
        // paths.
        val pathFile = File(rawPathString)
        val pathString =
            try {
                pathFile.canonicalPath
            } catch (e: Exception) {
                pathFile.absolutePath
            }

        // Some TS18 firmware omits primary shared storage from StorageManager's volume list. Never
        // demote /storage/emulated/0 to a ThirdParty volume: doing so changes source identity
        // across
        // launches and can strand incremental generations even though the same files remain
        // present.
        FileUriStoragePolicy.relativeToPrimarySharedStorage(
                StoragePathAliasPolicy.normalize(pathString)
            )
            ?.let { relativePath ->
                return Path(volumeManager.getInternalVolume(), Components.parseUnix(relativePath))
            }

        val volumes = volumeManager.getVolumes()

        // Find the volume that this path is on.
        for (volume in volumes) {
            val volumePath = volume.components?.unixString ?: continue
            val normalizedVolumePath = normalizeRootPath(volumePath)
            if (isPathWithinRoot(pathString, normalizedVolumePath)) {
                val relativePath = pathString.removePrefix(normalizedVolumePath)
                return Path(volume, Components.parseUnix(relativePath))
            }
        }

        // Fallback to internal volume if no external volume matches.
        val internalVolume = volumeManager.getInternalVolume()
        val internalPath = internalVolume.components?.unixString
        if (internalPath != null) {
            val normalizedInternalPath = normalizeRootPath(internalPath)
            if (isPathWithinRoot(pathString, normalizedInternalPath)) {
                val relativePath = pathString.removePrefix(normalizedInternalPath)
                return Path(internalVolume, Components.parseUnix(relativePath))
            }
        }

        // TS18/OEM fallback: if path is under a recognizable storage root but not reported by
        // StorageManager (common on TS18 where /storage/usbdisk0 may not appear in
        // storageVolumes), create a ThirdParty volume so the path is still usable.
        // This prevents fallback source selections from being rejected as unrecognized.
        // Guard: only apply for paths under /storage/ or /mnt/ — typical Android mount points.
        if (pathString.startsWith("/storage/") || pathString.startsWith("/mnt/")) {
            Log.d("DocumentPathFactory", "ThirdParty fallback for unmapped path: $pathString")
            return Path(Volume.ThirdParty(Uri.fromFile(File(pathString))), Components.root())
        }

        Log.w("DocumentPathFactory", "Rejecting unrecognized path: $pathString")
        return null
    }

    private fun normalizeRootPath(rootPath: String) =
        rootPath.trimEnd(File.separatorChar).ifEmpty { File.separator }

    private fun isPathWithinRoot(path: String, root: String) =
        if (root == File.separator) {
            path.startsWith(File.separator)
        } else {
            path == root || path.startsWith(root + File.separator)
        }

    private fun fromDocumentId(path: String): Path? {
        // Document tree URIs consist of a prefixed volume name followed by a relative path,
        // delimited with a colon.
        val split = path.split(File.pathSeparator, limit = 2)
        val volume =
            when (split[0]) {
                // The primary storage has a volume prefix of "primary", regardless
                // of if it's internal or not.
                DOCUMENT_URI_PRIMARY_NAME -> volumeManager.getInternalVolume()
                // Removable storage has a volume prefix of it's UUID, try to find it
                // within StorageManager's volume list.
                else ->
                    volumeManager.getVolumes().find { it is Volume.External && it.id == split[0] }
            }
        val relativePath = split.getOrNull(1) ?: return null
        return Path(volume ?: return null, Components.parseUnix(relativePath))
    }

    private companion object {
        const val DOCUMENT_URI_PRIMARY_NAME = "primary"

        private val POSSIBLE_CONTENT_URI_PREFIXES =
            arrayOf(
                Uri.parse("content://downloads/public_downloads"),
                Uri.parse("content://downloads/my_downloads"),
            )
    }
}

internal object FileUriStoragePolicy {
    private const val PRIMARY_SHARED_STORAGE = "/storage/emulated/0"

    fun relativeToPrimarySharedStorage(path: String): String? =
        when {
            path == PRIMARY_SHARED_STORAGE -> ""
            path.startsWith("$PRIMARY_SHARED_STORAGE/") -> path.removePrefix(PRIMARY_SHARED_STORAGE)
            else -> null
        }
}
