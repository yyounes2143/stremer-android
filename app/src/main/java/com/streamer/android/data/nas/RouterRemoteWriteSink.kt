package com.streamer.android.data.nas

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import org.apache.commons.net.ftp.FTPClient
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.util.EnumSet
import java.util.Locale

/**
 * Positional random-access write handle on the Router HDD (SMB 2/3).
 * Used by a dedicated single-writer coroutine fed by a bounded RAM slice channel
 * so multiple parallel HTTP workers can write at full LAN speed with zero phone disk usage.
 */
interface RouterPositionalWriter : Closeable {
    @Throws(IOException::class)
    fun writeAt(fileOffset: Long, data: ByteArray, offset: Int = 0, length: Int = data.size)

    @Throws(IOException::class)
    fun flush()
}

/**
 * Unified abstraction for writing directly to the Router HDD over SMB 2/3 or FTP/FTPS.
 * Uses an atomic `.streamerpart` staging file ON THE ROUTER HDD ITSELF (0 bytes on phone storage)
 * and atomically renames it to the final organized media path on 100% completion.
 */
interface RouterRemoteWriteTarget {
    val protocol: RouterProtocol
    val supportsPositionalWrite: Boolean
    val finalRelativePath: String
    val partRelativePath: String
    val shareName: String

    @Throws(IOException::class)
    fun ensureParentDirs()

    @Throws(IOException::class)
    fun getExistingPartSize(): Long

    @Throws(IOException::class)
    fun openPositionalWriter(): RouterPositionalWriter

    @Throws(IOException::class)
    fun openSequentialWriter(resumeOffset: Long): OutputStream

    @Throws(IOException::class)
    fun commitAtomicRename()

    @Throws(IOException::class)
    fun deletePartFile()

    @Throws(IOException::class)
    fun deleteRemotePath(relativePath: String)

    @Throws(IOException::class)
    fun writeSmallFileBytes(relativePath: String, bytes: ByteArray)
}

/**
 * SMB 2/3 remote write target backed by smbj.
 * Supports true random-access positional writes (for multi-connection HTTP/Debrid acceleration)
 * as well as sequential writes (for Torrent / non-Range streams), with automatic reconnect on idle drop.
 */
internal class SmbRemoteWriteTarget(
    private val client: RouterStorageClient,
    private val config: RouterStorageConfig,
    override val shareName: String,
    private val finalInsideSharePath: String,
    override val finalRelativePath: String
) : RouterRemoteWriteTarget {

    override val protocol: RouterProtocol = RouterProtocol.SMB
    override val supportsPositionalWrite: Boolean = true
    override val partRelativePath: String = "$finalRelativePath$PART_SUFFIX"
    private val partInsideSharePath: String = "$finalInsideSharePath$PART_SUFFIX"

    private fun requireValidShare(): String {
        val clean = shareName.trim()
        if (clean.isBlank()) {
            throw IOException("لم يتم تحديد مجلد المشاركة (Share) على قرص الراوتر — اختر مجلد التنزيل من متصفح القرص أولاً.")
        }
        return clean
    }

    override fun ensureParentDirs() {
        val share = requireValidShare()
        val parentInside = RouterPathUtils.parentPath(finalInsideSharePath)
        if (parentInside.isBlank()) return
        client.withSmbSessionInternal(config, streaming = false) { _, session ->
            (session.connectShare(share) as DiskShare).use { diskShare ->
                ensureSmbDirChain(diskShare, parentInside)
            }
        }
    }

    override fun getExistingPartSize(): Long {
        val share = requireValidShare()
        return runCatching {
            client.withSmbSessionInternal(config, streaming = false) { _, session ->
                (session.connectShare(share) as DiskShare).use { diskShare ->
                    val smbPart = RouterPathUtils.toSmbPath(partInsideSharePath)
                    if (!diskShare.fileExists(smbPart)) return@use 0L
                    diskShare.openFile(
                        smbPart,
                        EnumSet.of(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                    ).use { file ->
                        file.fileInformation.standardInformation.endOfFile.coerceAtLeast(0L)
                    }
                }
            }
        }.getOrDefault(0L)
    }

    override fun openPositionalWriter(): RouterPositionalWriter {
        val share = requireValidShare()
        return SmbPersistentPositionalWriter(
            client = client,
            config = config,
            shareName = share,
            smbFilePath = RouterPathUtils.toSmbPath(partInsideSharePath)
        )
    }

    override fun openSequentialWriter(resumeOffset: Long): OutputStream {
        val writer = openPositionalWriter()
        return object : OutputStream() {
            private var cursor = resumeOffset.coerceAtLeast(0L)
            private var closed = false
            private val singleByte = ByteArray(1)

            override fun write(b: Int) {
                singleByte[0] = b.toByte()
                write(singleByte, 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed) throw IOException("SMB writer already closed")
                if (len <= 0) return
                writer.writeAt(cursor, b, off, len)
                cursor += len
            }

            override fun flush() {
                if (!closed) writer.flush()
            }

            override fun close() {
                if (closed) return
                closed = true
                runCatching { writer.flush() }
                writer.close()
            }
        }
    }

    override fun commitAtomicRename() {
        val share = requireValidShare()
        val smbPart = RouterPathUtils.toSmbPath(partInsideSharePath)
        val smbFinal = RouterPathUtils.toSmbPath(finalInsideSharePath)
        client.withSmbSessionInternal(config, streaming = false) { _, session ->
            (session.connectShare(share) as DiskShare).use { diskShare ->
                if (!diskShare.fileExists(smbPart)) {
                    throw IOException("ملف التحميل المؤقت غير موجود على القرص عند الإتمام")
                }
                if (diskShare.fileExists(smbFinal)) {
                    runCatching { diskShare.rm(smbFinal) }
                }
                diskShare.openFile(
                    smbPart,
                    EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                ).use { file ->
                    file.rename(smbFinal, true)
                }
            }
        }
    }

    override fun deletePartFile() {
        deleteRemotePath(partRelativePath)
    }

    override fun deleteRemotePath(relativePath: String) {
        val norm = RouterPathUtils.normalizeRelativePath(relativePath)
        if (norm.isBlank()) return
        val (resolvedShare, insidePath) = client.resolveSmbTarget(config, norm, shareName)
        if (resolvedShare.isBlank() || insidePath.isBlank()) return
        val smbPath = RouterPathUtils.toSmbPath(insidePath)
        client.withSmbSessionInternal(config, streaming = false) { _, session ->
            (session.connectShare(resolvedShare) as DiskShare).use { diskShare ->
                if (diskShare.fileExists(smbPath)) {
                    diskShare.rm(smbPath)
                }
            }
        }
    }

    override fun writeSmallFileBytes(relativePath: String, bytes: ByteArray) {
        val norm = RouterPathUtils.normalizeRelativePath(relativePath)
        val (resolvedShare, insidePath) = client.resolveSmbTarget(config, norm, shareName)
        if (resolvedShare.isBlank() || insidePath.isBlank()) {
            throw IOException("مسار الكتابة على القرص غير صالح")
        }
        val parentInside = RouterPathUtils.parentPath(insidePath)
        val smbPath = RouterPathUtils.toSmbPath(insidePath)
        client.withSmbSessionInternal(config, streaming = false) { _, session ->
            (session.connectShare(resolvedShare) as DiskShare).use { diskShare ->
                if (parentInside.isNotBlank()) {
                    ensureSmbDirChain(diskShare, parentInside)
                }
                diskShare.openFile(
                    smbPath,
                    EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OVERWRITE_IF,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                ).use { file ->
                    var written = 0
                    while (written < bytes.size) {
                        val step = minOf(SMB_MAX_WRITE_CHUNK, bytes.size - written)
                        val n = file.write(bytes, written.toLong(), written, step).toInt()
                        if (n <= 0) throw IOException("SMB small file write returned $n bytes")
                        written += n
                    }
                    file.flush()
                }
            }
        }
    }

    private fun ensureSmbDirChain(diskShare: DiskShare, insideRelativeDir: String) {
        val segments = RouterPathUtils.normalizeRelativePath(insideRelativeDir)
            .split('/')
            .filter { it.isNotBlank() }
        var current = ""
        for (seg in segments) {
            current = if (current.isEmpty()) seg else "$current\\$seg"
            if (!diskShare.folderExists(current)) {
                runCatching { diskShare.mkdir(current) }.onFailure { err ->
                    // Ignore race condition if another concurrent worker created the folder first
                    if (!diskShare.folderExists(current)) throw err
                }
            }
        }
    }

    companion object {
        const val PART_SUFFIX = ".streamerpart"
        const val SMB_MAX_WRITE_CHUNK = 512 * 1024 // 512 KB per SMB2 WRITE frame — maximum throughput & ASUSWRT compatibility
    }
}

private class SmbPersistentPositionalWriter(
    private val client: RouterStorageClient,
    private val config: RouterStorageConfig,
    private val shareName: String,
    private val smbFilePath: String
) : RouterPositionalWriter {

    private var smbClient: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var diskShare: DiskShare? = null
    private var smbFile: SmbFile? = null
    private var useFallbackConfig = false
    @Volatile
    private var closed = false

    init {
        openInternal()
    }

    private fun openInternal() {
        closeHandlesOnly()
        val c = SMBClient(client.buildSmbWriteConfig(config, fallback = useFallbackConfig))
        try {
            val conn = c.connect(config.sanitizedHost, config.effectivePort)
            val sess = client.authenticateSmbSessionInternal(conn, config)
            val share = sess.connectShare(shareName) as DiskShare
            val file = share.openFile(
                smbFilePath,
                EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                SMB2CreateDisposition.FILE_OPEN_IF,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
            )
            smbClient = c
            connection = conn
            session = sess
            diskShare = share
            smbFile = file
        } catch (t: Throwable) {
            runCatching { c.close() }
            if (!useFallbackConfig) {
                useFallbackConfig = true
                openInternal()
                return
            }
            throw IOException("تعذر فتح ملف الكتابة على القرص (SMB): ${t.message}", t)
        }
    }

    override fun writeAt(fileOffset: Long, data: ByteArray, offset: Int, length: Int) {
        if (closed) throw IOException("SMB positional writer closed")
        if (length <= 0) return

        var written = 0
        while (written < length) {
            val step = minOf(SmbRemoteWriteTarget.SMB_MAX_WRITE_CHUNK, length - written)
            val targetOffset = fileOffset + written
            var attempt = 0
            var stepWritten = 0
            while (attempt < 2) {
                attempt++
                try {
                    val file = smbFile ?: run {
                        openInternal()
                        smbFile!!
                    }
                    stepWritten = file.write(data, targetOffset, offset + written, step).toInt()
                    if (stepWritten <= 0) {
                        throw IOException("SMB write returned $stepWritten bytes at offset $targetOffset")
                    }
                    break
                } catch (e: Throwable) {
                    if (closed) throw IOException("SMB writer closed during write", e)
                    RouterDownloadPathBuilder.detectFat32LimitError(targetOffset + step, e)?.let { fat32Msg ->
                        throw IOException(fat32Msg, e)
                    }
                    if (attempt >= 2) {
                        throw IOException("خطأ كتابة SMB عند الإزاحة $targetOffset: ${e.message}", e)
                    }
                    openInternal()
                }
            }
            written += stepWritten
        }
    }

    override fun flush() {
        if (closed) return
        runCatching { smbFile?.flush() }
    }

    private fun closeHandlesOnly() {
        runCatching { smbFile?.close() }
        runCatching { diskShare?.close() }
        runCatching { session?.close() }
        runCatching { connection?.close() }
        runCatching { smbClient?.close() }
        smbFile = null
        diskShare = null
        session = null
        connection = null
        smbClient = null
    }

    override fun close() {
        if (closed) return
        closed = true
        closeHandlesOnly()
    }
}

/**
 * FTP/FTPS remote write target backed by Apache Commons Net.
 * Streams sequentially with 512 KB RAM buffering and 1 MB TCP SO_SNDBUF,
 * supports byte-exact resume via `APPE` when existing `.streamerpart` matches [resumeOffset],
 * and performs atomic rename on completion.
 */
internal class FtpRemoteWriteTarget(
    private val client: RouterStorageClient,
    private val config: RouterStorageConfig,
    override val finalRelativePath: String
) : RouterRemoteWriteTarget {

    override val protocol: RouterProtocol = RouterProtocol.FTP
    override val supportsPositionalWrite: Boolean = false
    override val partRelativePath: String = "$finalRelativePath${SmbRemoteWriteTarget.PART_SUFFIX}"
    override val shareName: String = ""

    override fun ensureParentDirs() {
        val parent = RouterPathUtils.parentPath(finalRelativePath)
        if (parent.isBlank()) return
        client.withFtpWriteSessionInternal(config) { ftp ->
            ensureFtpDirChain(ftp, parent)
        }
    }

    override fun getExistingPartSize(): Long {
        val ftpPart = RouterPathUtils.toFtpPath(partRelativePath)
        return runCatching {
            client.withFtpWriteSessionInternal(config) { ftp ->
                queryFtpSize(ftp, ftpPart)
            }
        }.getOrDefault(0L)
    }

    override fun openPositionalWriter(): RouterPositionalWriter {
        throw UnsupportedOperationException("FTP does not support arbitrary positional writes; use sequential writer")
    }

    override fun openSequentialWriter(resumeOffset: Long): OutputStream {
        val ftpPart = RouterPathUtils.toFtpPath(partRelativePath)
        val ftp = client.openFtpWriteClientInternal(config)
        return try {
            val parent = RouterPathUtils.parentPath(finalRelativePath)
            if (parent.isNotBlank()) {
                ensureFtpDirChain(ftp, parent)
            }
            val rawOut = if (resumeOffset > 0L) {
                val remoteSize = queryFtpSize(ftp, ftpPart)
                if (remoteSize == resumeOffset) {
                    ftp.appendFileStream(ftpPart)
                        ?: throw IOException("فشل استئناف الكتابة FTP APPE (${ftp.replyString?.trim()})")
                } else {
                    // Remote file size diverged — restart cleanly from offset 0
                    runCatching { ftp.deleteFile(ftpPart) }
                    throw FtpResumeMismatchException(remoteSize, resumeOffset)
                }
            } else {
                ftp.storeFileStream(ftpPart)
                    ?: throw IOException("فشل فتح الكتابة FTP STOR (${ftp.replyString?.trim()})")
            }

            val buffered = BufferedOutputStream(rawOut, FTP_OUT_BUFFER_BYTES)
            object : OutputStream() {
                @Volatile
                private var closed = false
                private var totalWritten = resumeOffset

                override fun write(b: Int) {
                    buffered.write(b)
                    totalWritten += 1
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    try {
                        buffered.write(b, off, len)
                        totalWritten += len
                    } catch (e: Throwable) {
                        RouterDownloadPathBuilder.detectFat32LimitError(totalWritten + len, e)?.let { fat32 ->
                            throw IOException(fat32, e)
                        }
                        throw e
                    }
                }

                override fun flush() {
                    if (!closed) buffered.flush()
                }

                override fun close() {
                    if (closed) return
                    closed = true
                    var closeErr: Throwable? = null
                    try {
                        buffered.flush()
                        buffered.close()
                        val completed = ftp.completePendingCommand()
                        if (!completed) {
                            closeErr = IOException("لم يؤكد خادم FTP إغلاق الملف (${ftp.replyString?.trim()})")
                        }
                    } catch (t: Throwable) {
                        closeErr = t
                    } finally {
                        runCatching { ftp.logout() }
                        runCatching { ftp.disconnect() }
                    }
                    if (closeErr != null) throw closeErr
                }
            }
        } catch (t: Throwable) {
            runCatching { ftp.logout() }
            runCatching { ftp.disconnect() }
            throw t
        }
    }

    override fun commitAtomicRename() {
        val ftpPart = RouterPathUtils.toFtpPath(partRelativePath)
        val ftpFinal = RouterPathUtils.toFtpPath(finalRelativePath)
        client.withFtpWriteSessionInternal(config) { ftp ->
            runCatching { ftp.deleteFile(ftpFinal) }
            val renamed = ftp.rename(ftpPart, ftpFinal)
            if (!renamed) {
                throw IOException("فشل إعادة تسمية الملف المكتمل على FTP (${ftp.replyString?.trim()})")
            }
        }
    }

    override fun deletePartFile() {
        deleteRemotePath(partRelativePath)
    }

    override fun deleteRemotePath(relativePath: String) {
        val norm = RouterPathUtils.normalizeRelativePath(relativePath)
        if (norm.isBlank()) return
        val ftpPath = RouterPathUtils.toFtpPath(norm)
        client.withFtpWriteSessionInternal(config) { ftp ->
            runCatching { ftp.deleteFile(ftpPath) }
        }
    }

    override fun writeSmallFileBytes(relativePath: String, bytes: ByteArray) {
        val norm = RouterPathUtils.normalizeRelativePath(relativePath)
        val parent = RouterPathUtils.parentPath(norm)
        val ftpPath = RouterPathUtils.toFtpPath(norm)
        client.withFtpWriteSessionInternal(config) { ftp ->
            if (parent.isNotBlank()) {
                ensureFtpDirChain(ftp, parent)
            }
            val out = ftp.storeFileStream(ftpPath)
                ?: throw IOException("فشل كتابة الملف على FTP (${ftp.replyString?.trim()})")
            out.use { stream ->
                stream.write(bytes)
                stream.flush()
            }
            if (!ftp.completePendingCommand()) {
                throw IOException("لم يؤكد خادم FTP حفظ الملف (${ftp.replyString?.trim()})")
            }
        }
    }

    private fun ensureFtpDirChain(ftp: FTPClient, relativeDir: String) {
        val segments = RouterPathUtils.normalizeRelativePath(relativeDir)
            .split('/')
            .filter { it.isNotBlank() }
        var current = ""
        for (seg in segments) {
            current = "$current/$seg"
            // makeDirectory returns false if directory already exists — that is safe and expected
            runCatching { ftp.makeDirectory(current) }
        }
    }

    private fun queryFtpSize(ftp: FTPClient, ftpPath: String): Long {
        val sizeStr = runCatching { ftp.getSize(ftpPath) }.getOrNull()
        return sizeStr?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            ?: runCatching { ftp.mlistFile(ftpPath)?.size }.getOrNull()?.takeIf { it > 0L }
            ?: runCatching { ftp.listFiles(ftpPath)?.firstOrNull()?.size }.getOrNull()?.coerceAtLeast(0L)
            ?: 0L
    }

    companion object {
        private const val FTP_OUT_BUFFER_BYTES = 512 * 1024
    }
}

class FtpResumeMismatchException(val remoteSize: Long, val expectedOffset: Long) :
    IOException("FTP remote partial size ($remoteSize) != expected ($expectedOffset)")

/**
 * Auto-organizes downloaded media on the Router HDD into clean, Plex/Kodi/ASUS-friendly folders:
 * - Movies: `<base>/Movies/<Safe Title>/<Safe Title> [Quality].<ext>`
 * - Series: `<base>/Series/<Safe Show Title>/Season <XX>/<Safe Show Title> S<XX>E<XX> [Quality].<ext>`
 * Also sanitizes filenames for NTFS/exFAT/ext4/SMB/FTP and detects FAT32 4 GB write limits.
 */
object RouterDownloadPathBuilder {
    private val ILLEGAL_FS_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
    private val MULTI_SPACE = Regex("""\s+""")
    private const val FAT32_LIMIT_BYTES = 4_294_967_295L // 4 GiB - 1 byte

    fun sanitizeFsComponent(raw: String, maxLen: Int = 96): String {
        val cleaned = raw
            .replace(ILLEGAL_FS_CHARS, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .trimEnd('.', ' ')
        return if (cleaned.isBlank()) "Media" else cleaned.take(maxLen).trimEnd('.', ' ').ifBlank { "Media" }
    }

    fun inferVideoExtension(fileNameOrUrl: String?): String {
        val clean = fileNameOrUrl.orEmpty()
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val ext = clean.substringAfterLast('.', "").lowercase(Locale.US)
        return if (ext in RouterFileItem.VIDEO_EXTENSIONS) ext else "mkv"
    }

    data class OrganizedTargetPath(
        val relativeDir: String,
        val fileName: String,
        val fullRelativePath: String
    )

    fun buildAutoOrganizedPath(
        baseDownloadFolder: String,
        mediaType: String,
        mediaTitle: String,
        season: Int?,
        episode: Int?,
        qualityBadge: String?,
        originalFileNameOrUrl: String?,
        uniqueSuffix: String? = null
    ): OrganizedTargetPath {
        val cleanBase = RouterPathUtils.normalizeRelativePath(baseDownloadFolder)
        val safeTitle = sanitizeFsComponent(mediaTitle, maxLen = 76)
        val ext = inferVideoExtension(originalFileNameOrUrl)
        val qualityTag = qualityBadge?.trim()?.takeIf { it.isNotBlank() }
            ?.let { sanitizeFsComponent(it, maxLen = 20) }
            ?.let { " [$it]" }
            .orEmpty()
        val suffixTag = uniqueSuffix?.trim()?.takeIf { it.isNotBlank() }
            ?.let { " (${sanitizeFsComponent(it, maxLen = 14)})" }
            .orEmpty()

        val isSeries = mediaType.equals("series", ignoreCase = true) ||
            mediaType.equals("tv", ignoreCase = true) ||
            mediaType.equals("anime", ignoreCase = true) ||
            (season != null && episode != null)

        val relativeDir: String
        val fileName: String
        if (isSeries) {
            val sNum = (season ?: 1).coerceAtLeast(0)
            val seasonFolder = String.format(Locale.US, "Season %02d", sNum)
            relativeDir = RouterPathUtils.joinPath(cleanBase, "Series/$safeTitle/$seasonFolder")
            val epCode = if (episode != null) {
                String.format(Locale.US, "S%02dE%02d", sNum, episode.coerceAtLeast(0))
            } else {
                String.format(Locale.US, "S%02d", sNum)
            }
            fileName = "${sanitizeFsComponent("$safeTitle $epCode", maxLen = 96)}$qualityTag$suffixTag.$ext"
        } else {
            relativeDir = RouterPathUtils.joinPath(cleanBase, "Movies/$safeTitle")
            fileName = "$safeTitle$qualityTag$suffixTag.$ext"
        }

        val fullPath = RouterPathUtils.joinPath(relativeDir, fileName)
        return OrganizedTargetPath(
            relativeDir = relativeDir,
            fileName = fileName,
            fullRelativePath = fullPath
        )
    }

    /**
     * Builds the sibling `.srt` subtitle path right next to a completed video on the Router HDD.
     */
    fun buildSidecarSubtitlePath(
        videoFullRelativePath: String,
        langCode: String = "ar",
        variantIndex: Int = 0
    ): String {
        val norm = RouterPathUtils.normalizeRelativePath(videoFullRelativePath)
        val parent = RouterPathUtils.parentPath(norm)
        val videoName = norm.substringAfterLast('/')
        val baseName = videoName.substringBeforeLast('.', videoName)
        val cleanLang = sanitizeFsComponent(langCode.lowercase(Locale.US), maxLen = 8).ifBlank { "ar" }
        val suffix = if (variantIndex <= 0) ".$cleanLang.srt" else ".$cleanLang.${variantIndex + 1}.srt"
        return RouterPathUtils.joinPath(parent, "$baseName$suffix")
    }

    fun detectFat32LimitError(writtenOffset: Long, err: Throwable): String? {
        if (writtenOffset < FAT32_LIMIT_BYTES - (32L * 1024L * 1024L)) return null
        val msg = generateSequence(err) { it.cause }
            .take(5)
            .mapNotNull { it.message }
            .joinToString(" ")
        val looksLikeSizeLimit = msg.contains("FILE_TOO_LARGE", ignoreCase = true) ||
            msg.contains("EFBIG", ignoreCase = true) ||
            msg.contains("STATUS_DISK_FULL", ignoreCase = true) ||
            msg.contains("552", ignoreCase = true) ||
            msg.contains("File too large", ignoreCase = true) ||
            (writtenOffset >= FAT32_LIMIT_BYTES && msg.contains("write", ignoreCase = true))
        return if (looksLikeSizeLimit) {
            "توقف الكتابة عند حد 4 GB — يبدو أن القرص مهيأ بنظام FAT32. للأفلام الكبيرة (أكبر من 4 GB) يجب أن يكون قرص HDD بنظام NTFS أو exFAT أو ext4."
        } else {
            null
        }
    }
}

/**
 * Compact serializer & interval merger for multi-segment SMB resume ranges stored in Room
 * (`DownloadItemEntity.remoteRangesJson`), keeping 0 temp files on phone storage.
 * Format: `[[start0,end0],[start1,end1]]` using half-open `[start, end)` byte intervals.
 */
object RemoteRangeSerializer {
    data class ByteRange(val start: Long, val endExclusive: Long) {
        val length: Long get() = (endExclusive - start).coerceAtLeast(0L)
    }

    fun merge(ranges: List<ByteRange>): List<ByteRange> {
        val valid = ranges.filter { it.endExclusive > it.start }.sortedBy { it.start }
        if (valid.isEmpty()) return emptyList()
        val merged = ArrayList<ByteRange>(valid.size)
        var cur = valid.first()
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.start <= cur.endExclusive) {
                cur = ByteRange(cur.start, maxOf(cur.endExclusive, next.endExclusive))
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        return merged
    }

    fun totalCoveredBytes(ranges: List<ByteRange>): Long =
        merge(ranges).sumOf { it.length }

    fun encode(ranges: List<ByteRange>): String {
        val merged = merge(ranges)
        if (merged.isEmpty()) return "[]"
        return merged.joinToString(separator = ",", prefix = "[", postfix = "]") { "[${it.start},${it.endExclusive}]" }
    }

    fun decode(json: String?): List<ByteRange> {
        val raw = json?.trim().orEmpty()
        if (raw.length < 4 || raw == "[]") return emptyList()
        val regex = Regex("""\[\s*(\d+)\s*,\s*(\d+)\s*]""")
        val parsed = regex.findAll(raw).mapNotNull { m ->
            val s = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val e = m.groupValues[2].toLongOrNull() ?: return@mapNotNull null
            if (e > s) ByteRange(s, e) else null
        }.toList()
        return merge(parsed)
    }

    /**
     * Computes remaining `[start, endExclusive)` gaps inside `[0, totalBytes)` that have not yet been written.
     */
    fun missingRanges(completed: List<ByteRange>, totalBytes: Long): List<ByteRange> {
        if (totalBytes <= 0L) return emptyList()
        val merged = merge(completed)
        if (merged.isEmpty()) return listOf(ByteRange(0L, totalBytes))
        val missing = ArrayList<ByteRange>()
        var cursor = 0L
        for (r in merged) {
            val clampedStart = r.start.coerceIn(0L, totalBytes)
            val clampedEnd = r.endExclusive.coerceIn(0L, totalBytes)
            if (clampedStart > cursor) {
                missing.add(ByteRange(cursor, clampedStart))
            }
            if (clampedEnd > cursor) {
                cursor = clampedEnd
            }
        }
        if (cursor < totalBytes) {
            missing.add(ByteRange(cursor, totalBytes))
        }
        return missing
    }
}
