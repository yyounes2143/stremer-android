package com.streamer.android.data.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

enum class StorageAccessStatus {
    READY_CUSTOM_SAF,
    READY_DEFAULT_MEDIASTORE,
    NEEDS_SETUP,
    CUSTOM_PERMISSION_REVOKED
}

/**
 * Policy-compliant storage manager for offline downloads & subtitles:
 * - Zero prohibited broad storage permissions (no WRITE_EXTERNAL_STORAGE / MANAGE_EXTERNAL_STORAGE).
 * - Uses Android MediaStore.Downloads (`Downloads/Streamer/...`) by default on API 29+.
 * - Supports user-chosen custom folder via SAF `OpenDocumentTree` (`DocumentsContract`) with
 *   runtime persisted-permission verification so downloads never fail silently at 95–100%.
 * - Stores matching `.srt` subtitles inside the EXACT same folder as their parent video file.
 */
class DownloadStorageManager(
    private val context: Context
) {
    fun getStagingRoot(): File {
        // Use native internal storage (ext4/f2fs) for active libtorrent/HTTP staging so C++ disk I/O
        // never hits Android 11-16 FUSE /sdcard/Android/data errors; completed files are exported
        // to visible Downloads/Streamer (MediaStore) or the user's chosen SAF folder.
        return File(context.filesDir, "downloads_staging").apply { mkdirs() }
    }

    fun getAvailableStagingBytes(): Long {
        return runCatching {
            val stat = StatFs(getStagingRoot().absolutePath)
            stat.availableBytes
        }.getOrDefault(Long.MAX_VALUE)
    }

    /**
     * Verifies whether the app currently has valid, confirmed write access for downloads.
     * - If a custom SAF folder is configured, verifies the persisted read+write URI grant is
     *   still active AND the root document is reachable.
     * - If using the default Downloads/Streamer location, ensures the user explicitly confirmed
     *   it (on first launch / after update) and that MediaStore/app-external storage is writable.
     */
    fun checkStorageWriteAccess(customTreeUri: String, isConfirmed: Boolean): StorageAccessStatus {
        return runCatching {
            if (customTreeUri.isNotBlank()) {
                val uri = runCatching { Uri.parse(customTreeUri) }.getOrNull()
                    ?: return@runCatching StorageAccessStatus.CUSTOM_PERMISSION_REVOKED
                val hasPersistedGrant = runCatching {
                    context.contentResolver.persistedUriPermissions.any { perm ->
                        perm.uri == uri && perm.isWritePermission && perm.isReadPermission
                    }
                }.getOrDefault(false)
                if (!hasPersistedGrant) {
                    return@runCatching StorageAccessStatus.CUSTOM_PERMISSION_REVOKED
                }
                val rootReachable = runCatching {
                    val rootDocId = DocumentsContract.getTreeDocumentId(uri)
                    val rootUri = DocumentsContract.buildDocumentUriUsingTree(uri, rootDocId)
                    context.contentResolver.query(
                        rootUri,
                        arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                        null,
                        null,
                        null
                    )?.use { cursor -> cursor.moveToFirst() } == true
                }.getOrDefault(false)
                return@runCatching if (rootReachable) {
                    StorageAccessStatus.READY_CUSTOM_SAF
                } else {
                    StorageAccessStatus.CUSTOM_PERMISSION_REVOKED
                }
            }
            if (!isConfirmed) {
                return@runCatching StorageAccessStatus.NEEDS_SETUP
            }
            if (verifyDefaultMediaStoreWriteAccess()) {
                StorageAccessStatus.READY_DEFAULT_MEDIASTORE
            } else {
                StorageAccessStatus.NEEDS_SETUP
            }
        }.getOrDefault(StorageAccessStatus.NEEDS_SETUP)
    }

    fun verifyDefaultMediaStoreWriteAccess(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                dir.exists() || dir.mkdirs()
            }
        }.getOrDefault(true)
    }

    fun buildRelativeFolder(
        mediaType: String,
        mediaTitle: String,
        season: Int?
    ): String {
        val cleanTitle = sanitizePathSegment(mediaTitle, if (mediaType == "series") "Series" else "Movie")
        return if (mediaType.equals("series", ignoreCase = true)) {
            val seasonNum = (season ?: 1).coerceAtLeast(0)
            val seasonFolder = String.format(Locale.US, "Season %02d", seasonNum)
            "Streamer/Series/$cleanTitle/$seasonFolder"
        } else {
            "Streamer/Movies/$cleanTitle"
        }
    }

    fun buildVideoFileName(
        mediaTitle: String,
        season: Int?,
        episode: Int?,
        qualityBadge: String,
        originalFileName: String?,
        uniqueSuffix: String
    ): String {
        val ext = originalFileName
            ?.substringAfterLast('.', "")
            ?.lowercase(Locale.US)
            ?.takeIf { it in VIDEO_EXTENSIONS }
            ?: "mp4"

        val cleanTitle = sanitizePathSegment(mediaTitle, "Video").take(60)
        val epPart = if (season != null && episode != null) {
            String.format(Locale.US, " - S%02dE%02d", season, episode)
        } else if (episode != null) {
            String.format(Locale.US, " - E%02d", episode)
        } else {
            ""
        }
        val cleanQuality = sanitizePathSegment(qualityBadge.ifBlank { "HD" }, "HD").take(14)
        val shortTag = sanitizePathSegment(uniqueSuffix.take(6), "v1")
        return "$cleanTitle$epPart [$cleanQuality] [$shortTag].$ext"
    }

    fun buildSubtitleFileName(
        videoFileName: String,
        langCode: String,
        extraTag: String? = null
    ): String {
        val base = videoFileName.substringBeforeLast('.').ifBlank { "subtitle" }
        val cleanLang = sanitizePathSegment(langCode.ifBlank { "ar" }.lowercase(Locale.US), "ar").take(8)
        val tagPart = extraTag?.takeIf { it.isNotBlank() }?.let { ".${sanitizePathSegment(it, "sub").take(8)}" }.orEmpty()
        return "$base.$cleanLang$tagPart.srt"
    }

    fun detectVideoMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "ts" -> "video/mp2t"
            "mov" -> "video/quicktime"
            else -> "video/mp4"
        }
    }

    fun getFriendlyFolderLabel(customTreeUri: String, customDisplayName: String): String {
        if (customTreeUri.isNotBlank()) {
            return customDisplayName.ifBlank {
                runCatching { extractDisplayNameFromTreeUri(Uri.parse(customTreeUri)) }
                    .getOrDefault("مجلد مخصص")
            }
        }
        return "Downloads/Streamer"
    }

    fun extractDisplayNameFromTreeUri(treeUri: Uri): String {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val cleaned = docId.substringAfter(':', docId).trim('/')
            if (cleaned.isBlank()) "مجلد مخصص" else cleaned
        }.getOrDefault("مجلد مخصص")
    }

    /**
     * Copies a completed video file from staging to the final visible destination
     * (custom SAF tree if configured, otherwise `Downloads/Streamer/...` via MediaStore),
     * reporting smooth export progress (0..100%) and verifying output integrity.
     */
    suspend fun publishVideoFile(
        sourceFile: File,
        relativeFolder: String,
        fileName: String,
        mimeType: String,
        customTreeUri: String,
        onProgress: ((Int) -> Unit)? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(sourceFile.exists() && sourceFile.length() > 0L) {
                "الملف المؤقت غير موجود أو فارغ."
            }

            // 1) Try user's custom SAF folder if configured
            if (customTreeUri.isNotBlank()) {
                val status = checkStorageWriteAccess(customTreeUri, isConfirmed = true)
                if (status == StorageAccessStatus.CUSTOM_PERMISSION_REVOKED) {
                    error("انتهت صلاحية الكتابة لمجلد الحفظ المخصص — يرجى إعادة اختيار المجلد ثم الضغط على إعادة المحاولة لحفظ الملف فوراً دون إعادة تنزيله.")
                }
                val safResult = runCatching {
                    writeFileToSafTree(
                        treeUri = Uri.parse(customTreeUri),
                        relativeFolder = relativeFolder,
                        fileName = fileName,
                        mimeType = mimeType,
                        sourceFile = sourceFile,
                        onProgress = onProgress
                    )
                }
                if (safResult.isSuccess) {
                    return@runCatching safResult.getOrThrow()
                } else {
                    val err = safResult.exceptionOrNull()
                    if (err is SecurityException) {
                        error("انتهت صلاحية الكتابة لمجلد الحفظ المخصص — يرجى إعادة منح الإذن للمجلد ثم المحاولة مرة أخرى.")
                    }
                    Log.w(TAG, "SAF export failed, falling back to MediaStore Downloads", err)
                }
            }

            // 2) Android 10+ (API 29+) MediaStore.Downloads -> visible in Downloads/Streamer/...
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return@runCatching writeFileToMediaStoreDownloads(
                    sourceFile = sourceFile,
                    relativeFolder = relativeFolder,
                    fileName = fileName,
                    mimeType = mimeType,
                    onProgress = onProgress
                )
            }

            // 3) Legacy API 26-28 fallback: app-scoped external Downloads folder
            val destDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                relativeFolder
            ).apply { mkdirs() }
            val destFile = File(destDir, fileName)
            if (destFile.exists()) runCatching { destFile.delete() }
            if (sourceFile.renameTo(destFile)) {
                onProgress?.invoke(100)
            } else {
                copyFileToFileZeroCopy(sourceFile, destFile, onProgress)
            }
            Uri.fromFile(destFile).toString()
        }
    }

    /**
     * Saves clean UTF-8 BOM `.srt` bytes inside the EXACT same folder as the video.
     */
    suspend fun publishSubtitleBytes(
        bytes: ByteArray,
        relativeFolder: String,
        fileName: String,
        customTreeUri: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(bytes.isNotEmpty()) { "Subtitle bytes are empty" }

            if (customTreeUri.isNotBlank()) {
                val safResult = runCatching {
                    writeBytesToSafTree(
                        treeUri = Uri.parse(customTreeUri),
                        relativeFolder = relativeFolder,
                        fileName = fileName,
                        mimeType = "application/x-subrip",
                        bytes = bytes
                    )
                }
                if (safResult.isSuccess) {
                    return@runCatching safResult.getOrThrow()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return@runCatching writeBytesToMediaStoreDownloads(
                    bytes = bytes,
                    relativeFolder = relativeFolder,
                    fileName = fileName,
                    mimeType = "application/x-subrip"
                )
            }

            val destDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                relativeFolder
            ).apply { mkdirs() }
            val destFile = File(destDir, fileName)
            destFile.writeBytes(bytes)
            Uri.fromFile(destFile).toString()
        }
    }

    suspend fun deleteSavedUri(
        uriString: String?,
        relativeFolder: String? = null,
        customTreeUri: String? = null
    ) = withContext(Dispatchers.IO) {
        if (uriString.isNullOrBlank()) return@withContext
        runCatching {
            val uri = Uri.parse(uriString)
            when (uri.scheme) {
                "file" -> {
                    val f = uri.path?.let { File(it) }
                    if (f != null) {
                        val parent = f.parentFile
                        f.delete()
                        pruneEmptyDiskFolders(parent)
                    }
                }
                "content" -> {
                    val deletedDoc = if (DocumentsContract.isDocumentUri(context, uri)) {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                            .getOrDefault(false)
                    } else false
                    if (!deletedDoc) {
                        runCatching { context.contentResolver.delete(uri, null, null) }
                    }
                    // Prune empty parent folders inside custom SAF tree if applicable
                    if (!customTreeUri.isNullOrBlank() && !relativeFolder.isNullOrBlank()) {
                        runCatching {
                            pruneEmptySafFolders(Uri.parse(customTreeUri), relativeFolder)
                        }
                    }
                    // Also attempt pruning empty directory under Downloads/Streamer if filesystem-accessible
                    if (!relativeFolder.isNullOrBlank()) {
                        runCatching {
                            @Suppress("DEPRECATION")
                            val pubDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                            val targetDir = File(pubDownloads, relativeFolder)
                            pruneEmptyDiskFolders(targetDir)
                        }
                    }
                }
            }
        }
    }

    private fun pruneEmptyDiskFolders(startDir: File?) {
        var cur = startDir
        repeat(4) {
            if (cur == null || !cur!!.exists() || !cur!!.isDirectory) return
            val name = cur!!.name
            // Never delete root Downloads or app root folders
            if (name.equals("Downloads", ignoreCase = true) ||
                name.equals("Download", ignoreCase = true) ||
                name.equals("Streamer", ignoreCase = true)
            ) {
                return
            }
            val children = cur!!.listFiles()
            if (children != null && children.isEmpty()) {
                val parent = cur!!.parentFile
                if (!cur!!.delete()) return
                cur = parent
            } else {
                return
            }
        }
    }

    private fun pruneEmptySafFolders(treeUri: Uri, relativeFolder: String) {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val segments = relativeFolder.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return

        // Walk down collecting existing directory URIs
        val chain = mutableListOf<Pair<String, Uri>>()
        var current = rootDirUri
        for (segment in segments) {
            val child = findChildDocument(treeUri, current, segment) ?: break
            chain.add(segment to child)
            current = child
        }

        // Walk bottom-up (Season -> Series/Movie -> Series/Movies) deleting only empty folders; keep top Streamer folder
        for ((segment, dirUri) in chain.asReversed()) {
            if (segment.equals("Streamer", ignoreCase = true)) break
            if (isSafDirectoryEmpty(treeUri, dirUri)) {
                val deleted = runCatching {
                    DocumentsContract.deleteDocument(context.contentResolver, dirUri)
                }.getOrDefault(false)
                if (!deleted) break
            } else {
                break
            }
        }
    }

    private fun isSafDirectoryEmpty(treeUri: Uri, dirUri: Uri): Boolean {
        val docId = DocumentsContract.getDocumentId(dirUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        return context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            !cursor.moveToFirst()
        } ?: false
    }

    fun isUriAccessible(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return runCatching {
            val uri = Uri.parse(uriString)
            when (uri.scheme) {
                "file" -> uri.path?.let { File(it).exists() } == true
                "content" -> context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } == true
                else -> false
            }
        }.getOrDefault(false)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeFileToMediaStoreDownloads(
        sourceFile: File,
        relativeFolder: String,
        fileName: String,
        mimeType: String,
        onProgress: ((Int) -> Unit)? = null
    ): String {
        val resolver = context.contentResolver
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$relativeFolder"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("تعذر إنشاء ملف في مجلد التنزيلات: $fileName")

        try {
            copyFileToContentUriFast(sourceFile, itemUri, "مجلد التنزيلات", onProgress)

            val commitValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, commitValues, null, null)
            onProgress?.invoke(100)
            return itemUri.toString()
        } catch (e: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw e
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeBytesToMediaStoreDownloads(
        bytes: ByteArray,
        relativeFolder: String,
        fileName: String,
        mimeType: String
    ): String {
        val resolver = context.contentResolver
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$relativeFolder"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create MediaStore subtitle entry for $fileName")

        try {
            resolver.openOutputStream(itemUri, "w")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: error("Could not open MediaStore subtitle output stream")

            val commitValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, commitValues, null, null)
            return itemUri.toString()
        } catch (e: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw e
        }
    }

    private fun writeFileToSafTree(
        treeUri: Uri,
        relativeFolder: String,
        fileName: String,
        mimeType: String,
        sourceFile: File,
        onProgress: ((Int) -> Unit)? = null
    ): String {
        val parentDocUri = ensureSafSubdirectory(treeUri, relativeFolder)
        val existingUri = findChildDocument(treeUri, parentDocUri, fileName)
        if (existingUri != null) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, existingUri) }
        }
        val docUri = DocumentsContract.createDocument(
            context.contentResolver,
            parentDocUri,
            mimeType,
            fileName
        ) ?: error("تعذر إنشاء الملف $fileName داخل المجلد المخصص")

        copyFileToContentUriFast(sourceFile, docUri, "المجلد المخصص", onProgress)
        onProgress?.invoke(100)
        return docUri.toString()
    }

    /**
     * Ultra-fast kernel-space export via `FileChannel.transferTo` (Linux `sendfile` in 4 MB slices)
     * with automatic fallback to a 1 MB buffered stream copy for pipe-backed SAF providers.
     */
    private fun copyFileToContentUriFast(
        sourceFile: File,
        destUri: Uri,
        destLabel: String,
        onProgress: ((Int) -> Unit)?
    ) {
        val totalLen = sourceFile.length().coerceAtLeast(1L)
        val fastPathOk = runCatching {
            val pfd = context.contentResolver.openFileDescriptor(destUri, "w") ?: return@runCatching false
            pfd.use { descriptor ->
                FileInputStream(sourceFile).use { fis ->
                    FileOutputStream(descriptor.fileDescriptor).use { fos ->
                        val copied = copyChannelsFast(fis.channel, fos.channel, totalLen, onProgress)
                        fos.flush()
                        copied >= sourceFile.length()
                    }
                }
            }
        }.getOrDefault(false)

        if (fastPathOk) return

        // Fallback for non-seekable / pipe-backed SAF providers: 1 MB buffered copy
        var copied = 0L
        var lastPct = -1
        context.contentResolver.openOutputStream(destUri, "w")?.use { out ->
            FileInputStream(sourceFile).use { input ->
                val buffer = ByteArray(FALLBACK_STREAM_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    copied += read
                    val pct = ((copied * 100L) / totalLen).toInt().coerceIn(0, 100)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress?.invoke(pct)
                    }
                }
                out.flush()
            }
        } ?: error("تعذر فتح مسار الكتابة في $destLabel")
    }

    private fun copyFileToFileZeroCopy(
        sourceFile: File,
        destFile: File,
        onProgress: ((Int) -> Unit)?
    ) {
        val totalLen = sourceFile.length().coerceAtLeast(1L)
        FileInputStream(sourceFile).use { fis ->
            FileOutputStream(destFile).use { fos ->
                copyChannelsFast(fis.channel, fos.channel, totalLen, onProgress)
                fos.flush()
            }
        }
    }

    private fun copyChannelsFast(
        src: FileChannel,
        dst: FileChannel,
        totalLen: Long,
        onProgress: ((Int) -> Unit)?
    ): Long {
        val fileLen = src.size()
        var pos = 0L
        var lastPct = -1
        var useFallbackBuffer = false
        var fallbackBuf: ByteBuffer? = null

        while (pos < fileLen) {
            val remaining = fileLen - pos
            val transferred = if (!useFallbackBuffer) {
                val chunk = minOf(ZERO_COPY_CHUNK_BYTES, remaining)
                val n = runCatching { src.transferTo(pos, chunk, dst) }.getOrDefault(-1L)
                if (n <= 0L) {
                    useFallbackBuffer = true
                    0L
                } else {
                    n
                }
            } else {
                val bb = fallbackBuf ?: ByteBuffer.allocate(FALLBACK_STREAM_BUFFER_BYTES).also { fallbackBuf = it }
                bb.clear()
                val read = src.read(bb, pos)
                if (read <= 0) break
                bb.flip()
                var writtenTotal = 0L
                while (bb.hasRemaining()) {
                    val w = dst.write(bb)
                    if (w <= 0) break
                    writtenTotal += w
                }
                writtenTotal
            }
            if (transferred > 0L) {
                pos += transferred
                val pct = ((pos * 100L) / totalLen).toInt().coerceIn(0, 100)
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress?.invoke(pct)
                }
            }
        }
        return pos
    }

    private fun writeBytesToSafTree(
        treeUri: Uri,
        relativeFolder: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): String {
        val parentDocUri = ensureSafSubdirectory(treeUri, relativeFolder)
        val existingUri = findChildDocument(treeUri, parentDocUri, fileName)
        if (existingUri != null) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, existingUri) }
        }
        val docUri = DocumentsContract.createDocument(
            context.contentResolver,
            parentDocUri,
            mimeType,
            fileName
        ) ?: error("Could not create subtitle $fileName in custom folder")

        context.contentResolver.openOutputStream(docUri, "w")?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: error("Could not open SAF subtitle stream")
        return docUri.toString()
    }

    private fun ensureSafSubdirectory(treeUri: Uri, relativeFolder: String): Uri {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        var currentDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val segments = relativeFolder.split('/').filter { it.isNotBlank() }
        for (segment in segments) {
            val existing = findChildDocument(treeUri, currentDirUri, segment)
            currentDirUri = existing ?: DocumentsContract.createDocument(
                context.contentResolver,
                currentDirUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                segment
            ) ?: error("Failed to create folder $segment")
        }
        return currentDirUri
    }

    private fun findChildDocument(treeUri: Uri, parentDocUri: Uri, displayName: String): Uri? {
        val parentDocId = DocumentsContract.getDocumentId(parentDocUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        return context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                if (name.equals(displayName, ignoreCase = true) && idCol >= 0) {
                    val childId = cursor.getString(idCol)
                    return@use DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                }
            }
            null
        }
    }

    fun sanitizePathSegment(raw: String, fallback: String): String {
        val cleaned = raw
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimEnd('.', ' ')
        return cleaned.ifBlank { fallback }.take(85)
    }

    companion object {
        private const val TAG = "DownloadStorageManager"
        private const val ZERO_COPY_CHUNK_BYTES = 4L * 1024L * 1024L
        private const val FALLBACK_STREAM_BUFFER_BYTES = 2 * 1024 * 1024
        private val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "m4v", "webm", "avi", "ts", "mov", "wmv")
    }
}
