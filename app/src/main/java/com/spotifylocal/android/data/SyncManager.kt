package com.spotifylocal.android.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.OffsetDateTime

class SyncManager(
    private val context: Context,
    private val deviceId: String
) {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val deviceSyncFileName: String
        get() = "$deviceId.json"

    companion object {
        const val SYNC_DIR_NAME = ".player-sync"
        const val LIKED_FOLDER_NAME = "musicas curtidas"
    }

    data class TrackLikeMoveResult(
        val merged: MergedSyncData,
        val oldRelPath: String,
        val newRelPath: String,
        val newUri: Uri?,
        val moved: Boolean
    )

    fun nowIsoUtc(): String = Instant.now().toString()

    suspend fun readMergedSyncData(rootTreeUri: Uri): MergedSyncData = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, rootTreeUri) ?: return@withContext MergedSyncData()
        val syncDir = root.findFile(SYNC_DIR_NAME)?.takeIf { it.isDirectory }
            ?: return@withContext MergedSyncData()

        val syncFiles = syncDir.listFiles()
            .filter { it.isFile && (it.name?.endsWith(".json", ignoreCase = true) == true) }
            .mapNotNull { file -> readSyncFile(file) }

        mergeSyncFiles(syncFiles)
    }

    fun mergeSyncFiles(files: List<SyncFile>): MergedSyncData {
        val mergedTracks = mutableMapOf<String, MergedTrackStats>()
        val mergedPlaylists = mutableMapOf<String, MergedPlaylistMeta>()

        for (file in files) {
            for ((relPath, entry) in file.tracks) {
                val existing = mergedTracks[relPath]
                if (existing == null) {
                    mergedTracks[relPath] = MergedTrackStats(
                        playCount = entry.playCount.coerceAtLeast(0),
                        lastPlayedAt = entry.lastPlayedAt,
                        liked = entry.liked,
                        likedUpdatedAt = entry.likedUpdatedAt,
                        originRelPath = entry.originRelPath
                    )
                } else {
                    val totalPlays = existing.playCount + entry.playCount.coerceAtLeast(0)
                    val latestPlayed = pickLatestTimestamp(existing.lastPlayedAt, entry.lastPlayedAt)
                    val useIncomingLike = isLaterTimestamp(entry.likedUpdatedAt, existing.likedUpdatedAt)
                    mergedTracks[relPath] = MergedTrackStats(
                        playCount = totalPlays,
                        lastPlayedAt = latestPlayed,
                        liked = if (useIncomingLike) entry.liked else existing.liked,
                        likedUpdatedAt = if (useIncomingLike) entry.likedUpdatedAt else existing.likedUpdatedAt,
                        originRelPath = entry.originRelPath ?: existing.originRelPath
                    )
                }
            }

            for ((playlistId, entry) in file.playlists) {
                val existing = mergedPlaylists[playlistId]
                if (existing == null || isLaterTimestamp(entry.updatedAt, existing.updatedAt)) {
                    mergedPlaylists[playlistId] = MergedPlaylistMeta(
                        pinned = entry.pinned,
                        sortOrder = entry.sortOrder ?: 0,
                        updatedAt = entry.updatedAt
                    )
                }
            }
        }

        return MergedSyncData(tracks = mergedTracks, playlists = mergedPlaylists)
    }

    suspend fun recordPlay(rootTreeUri: Uri, relPath: String): MergedSyncData = withContext(Dispatchers.IO) {
        updateAndroidSyncFile(rootTreeUri) { current ->
            val now = nowIsoUtc()
            val prev = current.tracks[relPath] ?: SyncTrackEntry()
            val updatedEntry = prev.copy(
                playCount = prev.playCount + 1,
                lastPlayedAt = now
            )
            current.copy(
                version = 1,
                deviceId = deviceId,
                updatedAt = now,
                tracks = current.tracks + (relPath to updatedEntry)
            )
        }
        readMergedSyncData(rootTreeUri)
    }

    suspend fun setTrackLiked(rootTreeUri: Uri, relPath: String, liked: Boolean): MergedSyncData =
        withContext(Dispatchers.IO) {
            updateAndroidSyncFile(rootTreeUri) { current ->
                val now = nowIsoUtc()
                val prev = current.tracks[relPath] ?: SyncTrackEntry()
                val updatedEntry = prev.copy(
                    liked = liked,
                    likedUpdatedAt = now
                )
                current.copy(
                    version = 1,
                    deviceId = deviceId,
                    updatedAt = now,
                    tracks = current.tracks + (relPath to updatedEntry)
                )
            }
            readMergedSyncData(rootTreeUri)
        }

    suspend fun toggleLikeAndMoveFile(
        rootTreeUri: Uri,
        track: Track,
        liked: Boolean,
        knownOriginRelPath: String?
    ): TrackLikeMoveResult = withContext(Dispatchers.IO) {
        val oldRelPath = track.relPath.replace('\\', '/').trimStart('/')
        val fileName = oldRelPath.substringAfterLast('/')
        var newRelPath = oldRelPath
        var newUri: Uri? = null
        var moved = false
        var originToStore: String? = knownOriginRelPath

        val isInLikedFolder = oldRelPath.lowercase().startsWith("$LIKED_FOLDER_NAME/")

        if (liked && !isInLikedFolder) {
            val destRel = "$LIKED_FOLDER_NAME/$fileName"
            val moveOutcome = moveDocumentByRelPath(rootTreeUri, oldRelPath, destRel)
            if (moveOutcome != null) {
                newRelPath = moveOutcome.first
                newUri = moveOutcome.second
                moved = true
                originToStore = oldRelPath
            }
        } else if (!liked && isInLikedFolder) {
            val destRel = knownOriginRelPath
                ?.takeIf { it.isNotBlank() && !it.lowercase().startsWith("$LIKED_FOLDER_NAME/") }
                ?: inferFallbackRelPath(fileName)
            val moveOutcome = moveDocumentByRelPath(rootTreeUri, oldRelPath, destRel)
            if (moveOutcome != null) {
                newRelPath = moveOutcome.first
                newUri = moveOutcome.second
                moved = true
            }
            originToStore = null
        }

        updateAndroidSyncFile(rootTreeUri) { current ->
            val now = nowIsoUtc()
            val prev = current.tracks[oldRelPath] ?: SyncTrackEntry()
            val updatedEntry = prev.copy(
                liked = liked,
                likedUpdatedAt = now,
                originRelPath = if (liked) originToStore else null
            )
            val nextTracks = if (moved && newRelPath != oldRelPath) {
                (current.tracks - oldRelPath) + (newRelPath to updatedEntry)
            } else {
                current.tracks + (newRelPath to updatedEntry)
            }
            current.copy(
                version = 1,
                deviceId = deviceId,
                updatedAt = now,
                tracks = nextTracks
            )
        }

        TrackLikeMoveResult(
            merged = readMergedSyncData(rootTreeUri),
            oldRelPath = oldRelPath,
            newRelPath = newRelPath,
            newUri = newUri,
            moved = moved
        )
    }

    private fun inferFallbackRelPath(fileName: String): String {
        val stem = fileName.substringBeforeLast('.')
        val sepIdx = stem.indexOf(" - ")
        if (sepIdx > 0) {
            val artist = stem.substring(0, sepIdx).trim()
            if (artist.isNotEmpty() && !artist.equals(LIKED_FOLDER_NAME, ignoreCase = true)) {
                return "$artist/$fileName"
            }
        }
        return fileName
    }

    private fun moveDocumentByRelPath(
        rootTreeUri: Uri,
        srcRelPath: String,
        destRelPath: String
    ): Pair<String, Uri>? {
        val root = DocumentFile.fromTreeUri(context, rootTreeUri) ?: return null
        val srcParts = srcRelPath.split('/').filter { it.isNotBlank() }
        val destParts = destRelPath.split('/').filter { it.isNotBlank() }
        if (srcParts.isEmpty() || destParts.isEmpty()) return null

        var srcParent = root
        for (segment in srcParts.dropLast(1)) {
            srcParent = srcParent.findFile(segment)?.takeIf { it.isDirectory } ?: return null
        }
        val srcDoc = srcParent.findFile(srcParts.last())?.takeIf { it.isFile } ?: return null

        var destParent = root
        for (segment in destParts.dropLast(1)) {
            destParent = destParent.findFile(segment)?.takeIf { it.isDirectory }
                ?: destParent.createDirectory(segment)
                ?: return null
        }

        val desiredName = destParts.last()
        val finalName = resolveUniqueFileName(destParent, desiredName)
        val finalRelPath = (destParts.dropLast(1) + finalName).joinToString("/")

        if (finalName == srcParts.last()) {
            val movedUri = runCatching {
                DocumentsContract.moveDocument(
                    context.contentResolver,
                    srcDoc.uri,
                    srcParent.uri,
                    destParent.uri
                )
            }.getOrNull()
            if (movedUri != null) {
                return finalRelPath to movedUri
            }
        }

        val mime = srcDoc.type ?: "audio/mpeg"
        val copiedDoc = destParent.createFile(mime, finalName) ?: return null
        val copyOk = runCatching {
            context.contentResolver.openInputStream(srcDoc.uri)?.use { input ->
                context.contentResolver.openOutputStream(copiedDoc.uri, "wt")?.use { output ->
                    input.copyTo(output)
                    output.flush()
                } ?: return@runCatching false
            } ?: return@runCatching false
            copiedDoc.length() > 0L
        }.getOrDefault(false)

        if (!copyOk) {
            runCatching { copiedDoc.delete() }
            return null
        }

        srcDoc.delete()
        return finalRelPath to copiedDoc.uri
    }

    suspend fun deletePlaylistFolder(
        rootTreeUri: Uri,
        folderName: String,
        relPathsInFolder: List<String>
    ): MergedSyncData? = withContext(Dispatchers.IO) {
        if (folderName.isBlank() || folderName.startsWith(".") || folderName == MusicScanner.PLAYLIST_ROOT_ID) {
            return@withContext null
        }
        val root = DocumentFile.fromTreeUri(context, rootTreeUri) ?: return@withContext null
        val folderDoc = root.findFile(folderName)?.takeIf { it.isDirectory } ?: return@withContext null
        if (!folderDoc.delete()) {
            return@withContext null
        }

        updateAndroidSyncFile(rootTreeUri) { current ->
            val now = nowIsoUtc()
            val removeSet = relPathsInFolder.toSet()
            current.copy(
                version = 1,
                deviceId = deviceId,
                updatedAt = now,
                tracks = current.tracks.filterKeys { it !in removeSet },
                playlists = current.playlists - folderName
            )
        }
        readMergedSyncData(rootTreeUri)
    }

    fun openTrackFolder(rootTreeUri: Uri, track: Track) {
        val root = DocumentFile.fromTreeUri(context, rootTreeUri) ?: return
        val parts = track.relPath.replace('\\', '/').trimStart('/').split('/').filter { it.isNotBlank() }
        var targetDir = root
        for (segment in parts.dropLast(1)) {
            targetDir = targetDir.findFile(segment)?.takeIf { it.isDirectory } ?: break
        }

        val viewDirIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(targetDir.uri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val launched = runCatching {
            context.startActivity(viewDirIntent)
            true
        }.getOrDefault(false)

        if (!launched) {
            val fallbackIntent = Intent(Intent.ACTION_VIEW, targetDir.uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val fallbackLaunched = runCatching {
                context.startActivity(Intent.createChooser(fallbackIntent, "Abrir pasta da música").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                true
            }.getOrDefault(false)

            if (!fallbackLaunched) {
                Toast.makeText(
                    context,
                    "Pasta: ${track.playlistName}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun resolveUniqueFileName(destDir: DocumentFile, desiredName: String): String {
        if (destDir.findFile(desiredName) == null) return desiredName
        val dotIdx = desiredName.lastIndexOf('.')
        val stem = if (dotIdx > 0) desiredName.substring(0, dotIdx) else desiredName
        val ext = if (dotIdx > 0) desiredName.substring(dotIdx) else ""
        var counter = 1
        while (true) {
            val candidate = "$stem ($counter)$ext"
            if (destDir.findFile(candidate) == null) return candidate
            counter++
        }
    }

    suspend fun setPlaylistPinned(
        rootTreeUri: Uri,
        playlistId: String,
        pinned: Boolean,
        sortOrder: Int = 0
    ): MergedSyncData = withContext(Dispatchers.IO) {
        updateAndroidSyncFile(rootTreeUri) { current ->
            val now = nowIsoUtc()
            val updatedEntry = SyncPlaylistEntry(
                pinned = pinned,
                sortOrder = sortOrder,
                updatedAt = now
            )
            current.copy(
                version = 1,
                deviceId = deviceId,
                updatedAt = now,
                playlists = current.playlists + (playlistId to updatedEntry)
            )
        }
        readMergedSyncData(rootTreeUri)
    }

    private fun updateAndroidSyncFile(rootTreeUri: Uri, transform: (SyncFile) -> SyncFile) {
        val root = DocumentFile.fromTreeUri(context, rootTreeUri) ?: return
        val syncDir = root.findFile(SYNC_DIR_NAME)?.takeIf { it.isDirectory }
            ?: root.createDirectory(SYNC_DIR_NAME)
            ?: return

        val existingFile = syncDir.findFile(deviceSyncFileName)?.takeIf { it.isFile }
        val current = existingFile?.let { readSyncFile(it) } ?: SyncFile(
            version = 1,
            deviceId = deviceId,
            updatedAt = nowIsoUtc()
        )

        val updated = transform(current)
        val targetFile = existingFile ?: syncDir.createFile("application/json", deviceSyncFileName) ?: return
        val payload = json.encodeToString(updated)

        runCatching {
            context.contentResolver.openOutputStream(targetFile.uri, "wt")?.use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
    }

    private fun readSyncFile(file: DocumentFile): SyncFile? {
        return runCatching {
            context.contentResolver.openInputStream(file.uri)?.use { input ->
                val text = input.bufferedReader(Charsets.UTF_8).readText()
                if (text.isBlank()) null else json.decodeFromString<SyncFile>(text)
            }
        }.getOrNull()
    }

    private fun pickLatestTimestamp(a: String?, b: String?): String? {
        if (a.isNullOrBlank()) return b
        if (b.isNullOrBlank()) return a
        return if (isLaterTimestamp(b, a)) b else a
    }

    private fun parseIsoInstant(ts: String): Instant? {
        return runCatching { OffsetDateTime.parse(ts).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(ts) }.getOrNull()
    }

    private fun isLaterTimestamp(candidate: String?, baseline: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        if (baseline.isNullOrBlank()) return true
        val candInstant = parseIsoInstant(candidate)
        val baseInstant = parseIsoInstant(baseline)
        return if (candInstant != null && baseInstant != null) {
            candInstant.isAfter(baseInstant)
        } else {
            candidate > baseline
        }
    }
}
