package com.streamer.android

import com.streamer.android.data.download.RouterDirectDownloadEngine
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.nas.DownloadStorageTarget
import com.streamer.android.data.nas.RemoteRangeSerializer
import com.streamer.android.data.nas.RouterDownloadPathBuilder
import com.streamer.android.data.nas.RouterPositionalWriter
import com.streamer.android.data.nas.RouterProtocol
import com.streamer.android.data.nas.RouterRemoteWriteTarget
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.ui.components.RouterDestinationSummary
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class RouterDirectDownloadTest {

    // ---------------------------------------------------------------------------------------------
    // 1. Path Auto-Organizer, NTFS/SMB Sanitizer, Sidecar Subtitles & FAT32 4 GB Detection
    // ---------------------------------------------------------------------------------------------

    @Test
    fun pathBuilder_organizesMoviesAndSanitizesIllegalChars() {
        val path = RouterDownloadPathBuilder.buildAutoOrganizedPath(
            baseDownloadFolder = "USB1/Streamer",
            mediaType = "movie",
            mediaTitle = "Dune: Part Two?*<>/|\"  ",
            season = null,
            episode = null,
            qualityBadge = "4K HDR",
            originalFileNameOrUrl = "https://cdn.example.com/files/dune.part.two.2160p.mkv?token=abc"
        )
        assertEquals("USB1/Streamer/Movies/Dune Part Two", path.relativeDir)
        assertEquals("Dune Part Two [4K HDR].mkv", path.fileName)
        assertEquals("USB1/Streamer/Movies/Dune Part Two/Dune Part Two [4K HDR].mkv", path.fullRelativePath)
        assertFalse(path.fullRelativePath.any { it in ":*?\"<>|\\" })
    }

    @Test
    fun pathBuilder_organizesSeriesIntoSeasonFoldersAndSidecarSubtitles() {
        val path = RouterDownloadPathBuilder.buildAutoOrganizedPath(
            baseDownloadFolder = "/Media/HDD/",
            mediaType = "series",
            mediaTitle = "Breaking Bad",
            season = 2,
            episode = 5,
            qualityBadge = "1080p",
            originalFileNameOrUrl = "Breaking.Bad.S02E05.mp4"
        )
        assertEquals("Media/HDD/Series/Breaking Bad/Season 02", path.relativeDir)
        assertEquals("Breaking Bad S02E05 [1080p].mp4", path.fileName)
        assertEquals("Media/HDD/Series/Breaking Bad/Season 02/Breaking Bad S02E05 [1080p].mp4", path.fullRelativePath)

        val primarySub = RouterDownloadPathBuilder.buildSidecarSubtitlePath(path.fullRelativePath, "ar", 0)
        val secondarySub = RouterDownloadPathBuilder.buildSidecarSubtitlePath(path.fullRelativePath, "ar", 1)
        assertEquals("Media/HDD/Series/Breaking Bad/Season 02/Breaking Bad S02E05 [1080p].ar.srt", primarySub)
        assertEquals("Media/HDD/Series/Breaking Bad/Season 02/Breaking Bad S02E05 [1080p].ar.2.srt", secondarySub)
    }

    @Test
    fun pathBuilder_detectsFat32LimitOnlyNear4GbBoundary() {
        val fat32Err = IOException("SMB write failed: STATUS_DISK_FULL (EFBIG)")
        assertNull(RouterDownloadPathBuilder.detectFat32LimitError(500L * 1024L * 1024L, fat32Err))
        val detected = RouterDownloadPathBuilder.detectFat32LimitError(4L * 1024L * 1024L * 1024L - 1024L, fat32Err)
        assertNotNull(detected)
        assertTrue(detected!!.contains("FAT32"))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. RemoteRangeSerializer (Multi-Segment SMB Resume Metadata in Room — 0 Phone Temp Files)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun remoteRangeSerializer_mergesRoundTripsAndComputesMissingGaps() {
        val raw = listOf(
            RemoteRangeSerializer.ByteRange(1000, 2000),
            RemoteRangeSerializer.ByteRange(0, 1000),
            RemoteRangeSerializer.ByteRange(1500, 2500),
            RemoteRangeSerializer.ByteRange(5000, 7000)
        )
        val encoded = RemoteRangeSerializer.encode(raw)
        assertEquals("[[0,2500],[5000,7000]]", encoded)

        val decoded = RemoteRangeSerializer.decode(encoded)
        assertEquals(2, decoded.size)
        assertEquals(4500L, RemoteRangeSerializer.totalCoveredBytes(decoded))

        val missing = RemoteRangeSerializer.missingRanges(decoded, totalBytes = 10_000L)
        assertEquals(
            listOf(
                RemoteRangeSerializer.ByteRange(2500L, 5000L),
                RemoteRangeSerializer.ByteRange(7000L, 10_000L)
            ),
            missing
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Zero-Phone-Storage SMB Multi-Connection Positional HTTP + 50% Resume + SHA-256 Integrity
    // ---------------------------------------------------------------------------------------------

    @Test
    fun routerDirectEngine_smbMultiConnectionDownloadsAndResumesWithExactSha256() = runBlocking {
        // 6 MB payload > MULTI_SEGMENT_MIN_BYTES (4 MB) so true multi-connection SMB workers run
        val payload = generateDeterministicBytes(6 * 1024 * 1024, seed = 42L)
        val expectedHash = sha256(payload)

        LocalRangeHttpServer(payload).use { server ->
            val okHttp = OkHttpClient()
            val engine = RouterDirectDownloadEngine(okHttp, TorrServerClient(okHttp))

            // A) Fresh full multi-connection download
            val freshTarget = FakeInMemoryRemoteWriteTarget(
                protocol = RouterProtocol.SMB,
                supportsPositionalWrite = true,
                finalRelativePath = "USB1/Movies/Test/Test [1080p].mkv",
                expectedSize = payload.size
            )
            var lastRangesJson: String? = null
            val freshResult = engine.downloadHttpDirectToRouter(
                initialUrl = "${server.baseUrl}/movie.mkv",
                target = freshTarget,
                existingRangesJson = null,
                desiredConnections = 4,
                isNetworkAvailable = { true },
                onRangesUpdated = { json, _, _ -> lastRangesJson = json },
                onProgress = {}
            )

            assertTrue("Atomic rename must be called on completion", freshTarget.committed)
            assertEquals(payload.size.toLong(), freshResult.totalBytes)
            assertArrayEquals(expectedHash, sha256(freshTarget.finalBytes!!))
            assertTrue("Multiple Range requests should be issued for SMB acceleration", server.requestedRangeStarts.size >= 4)
            assertNotNull(lastRangesJson)

            // B) Resumed download from 50% (first 3 MB already on Router HDD)
            server.requestedRangeStarts.clear()
            val halfOffset = 3 * 1024 * 1024
            val resumedTarget = FakeInMemoryRemoteWriteTarget(
                protocol = RouterProtocol.SMB,
                supportsPositionalWrite = true,
                finalRelativePath = "USB1/Movies/Test/TestResumed.mkv",
                expectedSize = payload.size
            ).apply {
                prepopulatePartPrefix(payload, halfOffset)
            }
            val existingRanges = RemoteRangeSerializer.encode(
                listOf(RemoteRangeSerializer.ByteRange(0L, halfOffset.toLong()))
            )

            val resumeResult = engine.downloadHttpDirectToRouter(
                initialUrl = "${server.baseUrl}/movie.mkv",
                target = resumedTarget,
                existingRangesJson = existingRanges,
                desiredConnections = 4,
                isNetworkAvailable = { true },
                onProgress = {}
            )

            assertTrue(resumedTarget.committed)
            assertEquals(payload.size.toLong(), resumeResult.totalBytes)
            assertArrayEquals(expectedHash, sha256(resumedTarget.finalBytes!!))
            // Ignore the initial 1-byte Range probe ("0-0"); all worker GETs must start >= halfOffset
            val workerStarts = server.requestedRangeStarts.filter { it > 0L }
            assertTrue("Expected resumed worker requests >= $halfOffset", workerStarts.isNotEmpty())
            assertTrue(
                "Resume must NOT re-download completed bytes < $halfOffset; got $workerStarts",
                workerStarts.all { it >= halfOffset.toLong() }
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Zero-Phone-Storage FTP Ordered Multi-Connection Prefetch + Resume + SHA-256 Integrity
    // ---------------------------------------------------------------------------------------------

    @Test
    fun routerDirectEngine_ftpOrderedPrefetchDownloadsAndResumesWithExactSha256() = runBlocking {
        // 6 MB payload > MULTI_SEGMENT_MIN_BYTES (4 MB) so FTP ordered 4-chunk prefetcher activates
        val payload = generateDeterministicBytes(6 * 1024 * 1024, seed = 99L)
        val expectedHash = sha256(payload)

        LocalRangeHttpServer(payload).use { server ->
            val okHttp = OkHttpClient()
            val engine = RouterDirectDownloadEngine(okHttp, TorrServerClient(okHttp))

            // A) Fresh FTP ordered prefetch
            val ftpTarget = FakeInMemoryRemoteWriteTarget(
                protocol = RouterProtocol.FTP,
                supportsPositionalWrite = false,
                finalRelativePath = "Movies/FtpMovie/FtpMovie.mkv",
                expectedSize = payload.size
            )
            val result = engine.downloadHttpDirectToRouter(
                initialUrl = "${server.baseUrl}/ftp_movie.mkv",
                target = ftpTarget,
                existingRangesJson = null,
                desiredConnections = 4,
                isNetworkAvailable = { true },
                onProgress = {}
            )

            assertTrue(ftpTarget.committed)
            assertEquals(payload.size.toLong(), result.totalBytes)
            assertArrayEquals(expectedHash, sha256(ftpTarget.finalBytes!!))
            assertFalse("FTP must never open positional writer", ftpTarget.positionalWriterOpened)

            // B) Resumed FTP prefetch starting from 2 MB already on Router HDD
            server.requestedRangeStarts.clear()
            val resumeAt = 2 * 1024 * 1024
            val resumedFtpTarget = FakeInMemoryRemoteWriteTarget(
                protocol = RouterProtocol.FTP,
                supportsPositionalWrite = false,
                finalRelativePath = "Movies/FtpMovie/FtpResumed.mkv",
                expectedSize = payload.size
            ).apply {
                prepopulatePartPrefix(payload, resumeAt)
            }

            val resumeResult = engine.downloadHttpDirectToRouter(
                initialUrl = "${server.baseUrl}/ftp_movie.mkv",
                target = resumedFtpTarget,
                existingRangesJson = null,
                desiredConnections = 4,
                isNetworkAvailable = { true },
                onProgress = {}
            )

            assertTrue(resumedFtpTarget.committed)
            assertEquals(payload.size.toLong(), resumeResult.totalBytes)
            assertArrayEquals(expectedHash, sha256(resumedFtpTarget.finalBytes!!))
            val workerStarts = server.requestedRangeStarts.filter { it > 0L }
            assertTrue(workerStarts.isNotEmpty())
            assertTrue("FTP resume must start >= $resumeAt; got $workerStarts", workerStarts.all { it >= resumeAt.toLong() })
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Zero-Phone-Storage Torrent RAM Stream + Guaranteed dropTorrent() Cleanup
    // ---------------------------------------------------------------------------------------------

    @Test
    fun routerDirectEngine_torrentStreamsViaRamAndAlwaysDropsTorrentInFinally() = runBlocking {
        val payload = generateDeterministicBytes(768 * 1024, seed = 777L)
        val expectedHash = sha256(payload)
        val infoHash = "0123456789abcdef0123456789abcdef01234567"

        LocalMockTorrServer(infoHash = infoHash, fileName = "Show.S01E01.1080p.mkv", payload = payload).use { mockTorr ->
            val okHttp = OkHttpClient()
            val engine = RouterDirectDownloadEngine(okHttp, TorrServerClient(okHttp))
            val target = FakeInMemoryRemoteWriteTarget(
                protocol = RouterProtocol.SMB,
                supportsPositionalWrite = true,
                finalRelativePath = "USB1/Series/Show/Season 01/Show S01E01.mkv",
                expectedSize = payload.size
            )

            val result = engine.downloadTorrentDirectToRouter(
                torrServerBaseUrl = mockTorr.baseUrl,
                infoHash = infoHash,
                magnetUrl = "magnet:?xt=urn:btih:$infoHash",
                extraSources = emptyList(),
                requestedFileIdx = 0,
                displayName = "Show S01E01",
                isNetworkAvailable = { true },
                targetFactory = { _, _ -> target },
                onProgress = {}
            )

            assertTrue(target.committed)
            assertEquals(payload.size.toLong(), result.totalBytes)
            assertArrayEquals(expectedHash, sha256(target.finalBytes!!))
            assertTrue("TorrServer /torrents drop MUST be called in finally to free phone RAM", mockTorr.dropCalled.get())
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Phone vs Router HDD Entity & Destination Picker Readiness
    // ---------------------------------------------------------------------------------------------

    @Test
    fun destinationSummaryAndEntityFlags_gateRouterHddPickerAccurately() {
        val disabled = RouterDestinationSummary.fromPreferences(
            UserPreferences(routerStorageEnabled = true, routerHost = "192.168.1.1", routerDownloadEnabled = false)
        )
        assertFalse(disabled.isReady)

        val ready = RouterDestinationSummary.fromPreferences(
            UserPreferences(
                routerStorageEnabled = true,
                routerProtocol = "SMB",
                routerHost = "192.168.1.1",
                routerShareName = "USB1",
                routerDownloadEnabled = true,
                routerDownloadFolderPath = "USB1/Streamer",
                routerDownloadWriteVerified = true
            )
        )
        assertTrue(ready.isReady)
        assertEquals("/USB1/Streamer", ready.folderDisplay)

        val phoneEntity = DownloadItemEntity(
            id = "dl_1",
            mediaType = "movie",
            mediaId = "tt1",
            mediaTitle = "Phone Movie",
            posterUrl = "",
            streamUrl = "https://example.com/a.mkv",
            storageTarget = DownloadStorageTarget.PHONE
        )
        val hddEntity = phoneEntity.copy(id = "dl_2", storageTarget = DownloadStorageTarget.ROUTER_HDD)
        assertFalse(phoneEntity.isRouterHdd)
        assertTrue(hddEntity.isRouterHdd)
    }

    // ---------------------------------------------------------------------------------------------
    // Test Helpers
    // ---------------------------------------------------------------------------------------------

    private fun generateDeterministicBytes(size: Int, seed: Long): ByteArray {
        val bytes = ByteArray(size)
        Random(seed).nextBytes(bytes)
        return bytes
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /**
     * Pure in-memory RemoteWriteTarget (zero disk I/O) validating positional vs sequential contracts
     * and atomic `.streamerpart` -> final rename.
     */
    private class FakeInMemoryRemoteWriteTarget(
        override val protocol: RouterProtocol,
        override val supportsPositionalWrite: Boolean,
        override val finalRelativePath: String,
        expectedSize: Int
    ) : RouterRemoteWriteTarget {
        override val partRelativePath: String = "$finalRelativePath.streamerpart"
        override val shareName: String = "USB1"

        private val buffer = ByteArray(expectedSize)
        private var partHighWater: Int = 0
        @Volatile var committed: Boolean = false
        @Volatile var finalBytes: ByteArray? = null
        @Volatile var positionalWriterOpened: Boolean = false

        fun prepopulatePartPrefix(source: ByteArray, prefixLen: Int) {
            System.arraycopy(source, 0, buffer, 0, prefixLen)
            partHighWater = prefixLen
        }

        override fun ensureParentDirs() = Unit

        override fun getExistingPartSize(): Long = partHighWater.toLong()

        override fun openPositionalWriter(): RouterPositionalWriter {
            positionalWriterOpened = true
            return object : RouterPositionalWriter {
                override fun writeAt(fileOffset: Long, data: ByteArray, offset: Int, length: Int) {
                    val dst = fileOffset.toInt()
                    synchronized(buffer) {
                        System.arraycopy(data, offset, buffer, dst, length)
                        if (dst + length > partHighWater) partHighWater = dst + length
                    }
                }

                override fun flush() = Unit
                override fun close() = Unit
            }
        }

        override fun openSequentialWriter(resumeOffset: Long): OutputStream {
            if (resumeOffset != partHighWater.toLong()) {
                throw IOException("Sequential resume mismatch: expected $partHighWater got $resumeOffset")
            }
            return object : OutputStream() {
                private var cursor = resumeOffset.toInt()
                override fun write(b: Int) {
                    buffer[cursor++] = b.toByte()
                    partHighWater = maxOf(partHighWater, cursor)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    System.arraycopy(b, off, buffer, cursor, len)
                    cursor += len
                    partHighWater = maxOf(partHighWater, cursor)
                }
            }
        }

        override fun commitAtomicRename() {
            committed = true
            finalBytes = buffer.copyOf(partHighWater)
        }

        override fun deletePartFile() {
            partHighWater = 0
        }

        override fun deleteRemotePath(relativePath: String) = Unit
        override fun writeSmallFileBytes(relativePath: String, bytes: ByteArray) = Unit
    }

    /**
     * Minimal HTTP/1.1 Range-capable loopback server for testing SMB multi-connection & FTP prefetch.
     */
    private class LocalRangeHttpServer(private val payload: ByteArray) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        private val running = AtomicBoolean(true)
        val requestedRangeStarts = CopyOnWriteArrayList<Long>()
        val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"

        init {
            pool.execute {
                while (running.get()) {
                    val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    pool.execute { handle(socket) }
                }
            }
        }

        private fun handle(socket: java.net.Socket) {
            socket.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrElse(0) { "GET" }
                var rangeHeader: String? = null
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val out = s.getOutputStream()
                if (method.equals("HEAD", ignoreCase = true)) {
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.flush()
                    return
                }

                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val spec = rangeHeader.removePrefix("bytes=")
                    val start = spec.substringBefore('-').toLongOrNull() ?: 0L
                    val endRaw = spec.substringAfter('-', "")
                    val end = if (endRaw.isBlank()) payload.size - 1L else endRaw.toLong().coerceAtMost(payload.size - 1L)
                    requestedRangeStarts.add(start)
                    val len = (end - start + 1L).toInt()
                    val headers = "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Length: $len\r\n" +
                        "Content-Range: bytes $start-$end/${payload.size}\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.write(payload, start.toInt(), len)
                    out.flush()
                } else {
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.write(payload)
                    out.flush()
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    /**
     * Minimal loopback TorrServer mock implementing POST /torrents (add/get/drop) and GET /stream/...
     */
    private class LocalMockTorrServer(
        private val infoHash: String,
        private val fileName: String,
        private val payload: ByteArray
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        private val running = AtomicBoolean(true)
        val dropCalled = AtomicBoolean(false)
        val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"

        init {
            pool.execute {
                while (running.get()) {
                    val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    pool.execute { handle(socket) }
                }
            }
        }

        private fun handle(socket: java.net.Socket) {
            socket.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrElse(0) { "GET" }
                val path = parts.getOrElse(1) { "/" }
                var contentLength = 0
                var rangeHeader: String? = null
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    } else if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }
                val body = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(buf, 0, read)
                } else ""

                val out = s.getOutputStream()
                if (method.equals("POST", ignoreCase = true) && path.startsWith("/torrents")) {
                    if (body.contains("\"drop\"")) {
                        dropCalled.set(true)
                        val respBody = "{}"
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBody.length}\r\nConnection: close\r\n\r\n$respBody")
                                .toByteArray()
                        )
                        out.flush()
                        return
                    }
                    val json = """
                        {
                          "hash": "$infoHash",
                          "title": "$fileName",
                          "stat": 3,
                          "stat_string": "Torrent working",
                          "connected_seeders": 12,
                          "active_peers": 18,
                          "total_peers": 25,
                          "torrent_size": ${payload.size},
                          "file_stats": [
                            {"id": 1, "path": "$fileName", "length": ${payload.size}}
                          ]
                        }
                    """.trimIndent()
                    val jsonBytes = json.toByteArray()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${jsonBytes.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray()
                    )
                    out.write(jsonBytes)
                    out.flush()
                    return
                }

                if (path.startsWith("/stream/")) {
                    val start = rangeHeader?.removePrefix("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0L
                    val end = payload.size - 1L
                    val len = (end - start + 1L).toInt()
                    val statusLine = if (rangeHeader != null) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                    val rangeLine = if (rangeHeader != null) "Content-Range: bytes $start-$end/${payload.size}\r\n" else ""
                    out.write(
                        ("$statusLine\r\nContent-Length: $len\r\n${rangeLine}Accept-Ranges: bytes\r\nConnection: close\r\n\r\n")
                            .toByteArray()
                    )
                    out.write(payload, start.toInt(), len)
                    out.flush()
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    companion object {
        private fun readLine(input: BufferedInputStream): String? {
            val baos = ByteArrayOutputStream()
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (baos.size() == 0) null else baos.toString("UTF-8")
                }
                if (b == '\n'.code) {
                    val bytes = baos.toByteArray()
                    val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, end, Charsets.UTF_8)
                }
                baos.write(b)
                prev = b
            }
        }
    }
}
