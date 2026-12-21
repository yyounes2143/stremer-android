package com.streamer.android

import com.streamer.android.data.download.DownloadManagerEngine
import com.streamer.android.data.download.ProgressiveDownloadProxyServer
import com.streamer.android.data.download.ProgressiveSourceProvider
import com.streamer.android.data.download.SegmentedHttpDownloader
import com.streamer.android.data.download.TorrServerStreamDownloader
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.player.StreamerMpvSurfaceView
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.data.torrent.TorrentBackendRouter
import com.streamer.android.data.torrent.TorrentEngineBackend
import com.streamer.android.data.torrent.TorrentEngineMode
import com.streamer.android.data.torrent.TorrentMetadataFastFetcher
import com.streamer.android.data.torrent.TorrentStreamState
import com.streamer.android.data.torrent.TorrentStreamingEngine
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import com.streamer.android.ui.screens.MultiTapSeekStateMachine
import com.streamer.android.ui.screens.RelativeSeekAccumulator
import com.streamer.android.ui.screens.TapGestureAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.libtorrent4j.Priority
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TorrentPlaybackAndRouterTest {

    private class FakeBuiltinBackend : TorrentEngineBackend {
        override val id: String = "libtorrent"
        private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
        override val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)

        override suspend fun isAvailable(): Boolean = true

        override fun startStream(
            infoHash: String,
            magnetUri: String?,
            fileIdx: Int?,
            extraSources: List<String>,
            displayName: String,
            onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)?
        ) {
            startCount.incrementAndGet()
            _state.value = TorrentStreamState.Ready(
                localHttpUrl = "http://127.0.0.1:45555/stream/$infoHash",
                fileName = "$displayName.mkv",
                fileSizeBytes = 1_500_000_000L,
                downloadSpeedBps = 4_200_000L,
                seeds = 18,
                peers = 24,
                progressPercent = 1
            )
        }

        override suspend fun stopStreamSync() {
            stopCount.incrementAndGet()
            _state.value = TorrentStreamState.Idle
        }
    }

    /**
     * Real local TCP HTTP server implementing TorrServer MatriX API:
     * GET /echo, POST /settings (get/set), POST /torrents (add/get/drop),
     * AND GET /stream/<file> with HTTP Range resume support!
     */
    private class LocalMockTorrServer(
        private val streamPayload: ByteArray = ByteArray(0)
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val executor = Executors.newCachedThreadPool()
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        val port: Int get() = serverSocket.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port"

        @Volatile var lastSavedSettingsJson: String? = null
        val droppedHashes = CopyOnWriteArrayList<String>()
        val addedLinks = CopyOnWriteArrayList<String>()
        val streamRangeHeaders = CopyOnWriteArrayList<String>()
        val preloadPaths = CopyOnWriteArrayList<String>()

        init {
            executor.submit {
                while (running.get()) {
                    val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    executor.submit {
                        socket.use { s ->
                            s.soTimeout = 4000
                            val input = BufferedInputStream(s.getInputStream())
                            val headerBytes = ByteArrayOutputStream()
                            var prev4 = 0
                            while (true) {
                                val b = input.read()
                                if (b == -1) return@use
                                headerBytes.write(b)
                                prev4 = ((prev4 shl 8) or (b and 0xFF))
                                if (prev4 == 0x0D0A0D0A) break
                            }
                            val headerText = headerBytes.toString(StandardCharsets.UTF_8.name())
                            val lines = headerText.split("\r\n")
                            val requestLine = lines.firstOrNull().orEmpty().split(" ")
                            val method = requestLine.getOrNull(0).orEmpty()
                            val path = requestLine.getOrNull(1).orEmpty()
                            val rangeHeader = lines
                                .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                                ?.substringAfter(":")?.trim()
                            val contentLength = lines
                                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                                ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0

                            val out = s.getOutputStream()

                            if (method == "GET" && path.startsWith("/stream/") && path.contains("preload")) {
                                preloadPaths.add(path)
                                val okResp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                                out.write(okResp.toByteArray(StandardCharsets.US_ASCII))
                                out.flush()
                                return@use
                            }

                            if (method == "GET" && path.startsWith("/stream/") && streamPayload.isNotEmpty()) {
                                if (rangeHeader != null) streamRangeHeaders.add(rangeHeader)
                                var start = 0
                                var end = streamPayload.size - 1
                                var isPartial = false
                                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                    val spec = rangeHeader.removePrefix("bytes=").split("-")
                                    start = spec.getOrNull(0)?.toIntOrNull()?.coerceIn(0, streamPayload.size - 1) ?: 0
                                    end = spec.getOrNull(1)?.toIntOrNull()?.coerceIn(start, streamPayload.size - 1)
                                        ?: (streamPayload.size - 1)
                                    isPartial = true
                                }
                                val length = end - start + 1
                                val responseHeaders = buildString {
                                    if (isPartial) {
                                        append("HTTP/1.1 206 Partial Content\r\n")
                                        append("Content-Range: bytes $start-$end/${streamPayload.size}\r\n")
                                    } else {
                                        append("HTTP/1.1 200 OK\r\n")
                                    }
                                    append("Accept-Ranges: bytes\r\n")
                                    append("Content-Type: video/x-matroska\r\n")
                                    append("Content-Length: $length\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                out.write(responseHeaders.toByteArray(StandardCharsets.US_ASCII))
                                out.write(streamPayload, start, length)
                                out.flush()
                                return@use
                            }

                            val bodyBuf = ByteArray(contentLength)
                            var readTotal = 0
                            while (readTotal < contentLength) {
                                val r = input.read(bodyBuf, readTotal, contentLength - readTotal)
                                if (r <= 0) break
                                readTotal += r
                            }
                            val bodyStr = String(bodyBuf, 0, readTotal, StandardCharsets.UTF_8)

                            val (statusCode, responseBody, contentType) = handleRequest(method, path, bodyStr)
                            val payload = responseBody.toByteArray(StandardCharsets.UTF_8)
                            val responseHeaders = buildString {
                                append("HTTP/1.1 $statusCode OK\r\n")
                                append("Content-Type: $contentType\r\n")
                                append("Content-Length: ${payload.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(responseHeaders.toByteArray(StandardCharsets.US_ASCII))
                            out.write(payload)
                            out.flush()
                        }
                    }
                }
            }
        }

        private fun handleRequest(method: String, path: String, body: String): Triple<Int, String, String> {
            if (method == "GET" && path == "/echo") {
                return Triple(200, "MatriX.151", "text/plain")
            }
            if (method == "POST" && path == "/settings") {
                val root = json.parseToJsonElement(body).jsonObject
                return when (root["action"]?.jsonPrimitive?.content) {
                    "get" -> Triple(
                        200,
                        """{"CacheSize":67108864,"PreloadCache":50,"ResponsiveMode":false,"UseDisk":true}""",
                        "application/json"
                    )
                    "set" -> {
                        lastSavedSettingsJson = root["sets"]?.toString()
                        Triple(200, """{"ok":true}""", "application/json")
                    }
                    else -> Triple(400, "{}", "application/json")
                }
            }
            if (method == "POST" && path == "/torrents") {
                val root = json.parseToJsonElement(body).jsonObject
                return when (root["action"]?.jsonPrimitive?.content) {
                    "add" -> {
                        addedLinks.add(root["link"]?.jsonPrimitive?.content.orEmpty())
                        Triple(200, sampleTorrentJson(), "application/json")
                    }
                    "get" -> Triple(200, sampleTorrentJson(), "application/json")
                    "drop" -> {
                        droppedHashes.add(root["hash"]?.jsonPrimitive?.content.orEmpty())
                        Triple(200, """{"ok":true}""", "application/json")
                    }
                    else -> Triple(400, "{}", "application/json")
                }
            }
            return Triple(404, "Not Found", "text/plain")
        }

        private fun sampleTorrentJson(): String {
            val ep2Length = if (streamPayload.isNotEmpty()) streamPayload.size.toLong() else 1_600_000_000L
            return """
            {
              "hash": "0123456789abcdef0123456789abcdef01234567",
              "title": "Test Show S01",
              "stat": 3,
              "stat_string": "Torrent working",
              "download_speed": 8500000,
              "active_peers": 22,
              "total_peers": 40,
              "connected_seeders": 14,
              "torrent_size": 3100000000,
              "preloaded_bytes": 4000000,
              "preload_size": 5000000,
              "file_stats": [
                {"id": 1, "path": "Test.Show.S01/Test.Show.S01E01.1080p.mkv", "length": 1500000000},
                {"id": 2, "path": "Test.Show.S01/Test.Show.S01E02.1080p.mkv", "length": $ep2Length},
                {"id": 3, "path": "Test.Show.S01/README.txt", "length": 1024}
              ]
            }
            """.trimIndent()
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun verifiedPublicTrackers_hasZeroDeadTrackersAndLiveHttpFallbacks() {
        val allTrackers = VerifiedPublicTrackers.ALL_LIVE_TRACKERS
        assertTrue("Expected at least 10 live UDP trackers", VerifiedPublicTrackers.LIVE_UDP_TRACKERS.size >= 10)
        assertTrue("Expected at least 5 live HTTP/HTTPS trackers", VerifiedPublicTrackers.LIVE_HTTP_ANNOUNCE_TRACKERS.size >= 5)
        assertTrue("Expected at least 4 live HTTP scrape trackers", VerifiedPublicTrackers.LIVE_HTTP_SCRAPE_TRACKERS.size >= 4)

        for (dead in VerifiedPublicTrackers.DEAD_TRACKER_HOSTS) {
            assertFalse(
                "Dead tracker host $dead must not appear in ALL_LIVE_TRACKERS",
                allTrackers.any { it.contains(dead, ignoreCase = true) }
            )
        }

        val filtered = VerifiedPublicTrackers.filterHealthyTrackers(
            listOf(
                "udp://tracker.moeking.me:6969/announce",
                "udp://tracker.tiny-vps.com:6969/announce",
                "udp://tracker.openbittorrent.com:6969/announce",
                "udp://custom.healthy.tracker:6969/announce"
            )
        )
        assertTrue(filtered.contains("udp://custom.healthy.tracker:6969/announce"))
        assertFalse(filtered.any { it.contains("moeking.me") || it.contains("tiny-vps.com") || it.contains("openbittorrent.com") })

        val udpOnlyMagnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Movie&tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce"
        val enriched = VerifiedPublicTrackers.buildRichMagnetUri(
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            existingMagnet = udpOnlyMagnet,
            displayName = "Movie",
            extraSources = emptyList()
        )
        assertTrue("Rich magnet must inject HTTP/HTTPS trackers when magnet only had UDP", enriched.contains("http%3A") || enriched.contains("https%3A"))
    }

    @Test
    fun piece0Readiness_emitsReadyImmediatelyOnPiece0WithoutMultiPieceWait() {
        assertTrue(
            VerifiedPublicTrackers.isStreamPiece0Ready(
                haveFirstPiece = true,
                diskFileExistsAndNonEmpty = true,
                isMp4Family = false,
                mp4NeedsTailMoov = false,
                haveLastPiece = false,
                firstPiece = 0,
                lastPiece = 500,
                elapsedMs = 50L
            )
        )
        assertFalse(
            VerifiedPublicTrackers.isStreamPiece0Ready(
                haveFirstPiece = false,
                diskFileExistsAndNonEmpty = true,
                isMp4Family = false,
                mp4NeedsTailMoov = false,
                haveLastPiece = false,
                firstPiece = 0,
                lastPiece = 500,
                elapsedMs = 5_000L
            )
        )
        assertFalse(
            VerifiedPublicTrackers.isStreamPiece0Ready(
                haveFirstPiece = true,
                diskFileExistsAndNonEmpty = true,
                isMp4Family = true,
                mp4NeedsTailMoov = true,
                haveLastPiece = false,
                firstPiece = 0,
                lastPiece = 500,
                elapsedMs = 800L
            )
        )
        assertTrue(
            VerifiedPublicTrackers.isStreamPiece0Ready(
                haveFirstPiece = true,
                diskFileExistsAndNonEmpty = true,
                isMp4Family = true,
                mp4NeedsTailMoov = true,
                haveLastPiece = true,
                firstPiece = 0,
                lastPiece = 500,
                elapsedMs = 850L
            )
        )
        assertTrue(
            VerifiedPublicTrackers.isStreamPiece0Ready(
                haveFirstPiece = true,
                diskFileExistsAndNonEmpty = true,
                isMp4Family = true,
                mp4NeedsTailMoov = true,
                haveLastPiece = false,
                firstPiece = 0,
                lastPiece = 500,
                elapsedMs = 3_250L
            )
        )
    }

    @Test
    fun torrServerRouter_strictWebtorNeverFallsBackToBuiltinWhenOffline() = runBlocking {
        val builtin = FakeBuiltinBackend()
        val client = TorrServerClient(OkHttpClient())
        val router = TorrentBackendRouter(
            builtinBackend = builtin,
            torrServerClient = client,
            embeddedTorrServer = null,
            engineModeProvider = { TorrentEngineMode.EMBEDDED_TORRSERVE },
            torrServeUrlProvider = { "http://127.0.0.1:8095" },
            torrServeAutoTuneProvider = { true }
        )

        router.startTorrentStream(
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            magnetUri = null,
            fileIdx = 0,
            displayName = "Strict Webtor Movie"
        )

        var errState: TorrentStreamState.Error? = null
        repeat(40) {
            val cur = router.state.value
            if (cur is TorrentStreamState.Error) {
                errState = cur
                return@repeat
            }
            delay(25L)
        }

        assertTrue("Strict Webtor mode must emit Error instead of falling back to libtorrent", errState != null)
        assertEquals("Built-in libtorrent must NEVER start when locked to Webtor", 0, builtin.startCount.get())
        router.stopAndCleanupSync()
    }

    @Test
    fun torrServerRouter_fallsBackFastToBuiltinWhenTorrServeOffline() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val builtin = FakeBuiltinBackend()
        val client = TorrServerClient(OkHttpClient())
        val router = TorrentBackendRouter(
            builtinBackend = builtin,
            torrServerClient = client,
            embeddedTorrServer = null,
            engineModeProvider = { TorrentEngineMode.AUTO },
            torrServeUrlProvider = { "http://127.0.0.1:$closedPort" },
            torrServeAutoTuneProvider = { true }
        )

        val t0 = System.nanoTime()
        router.startTorrentStream(
            infoHash = "fedcba9876543210fedcba9876543210fedcba98",
            magnetUri = null,
            fileIdx = 0,
            displayName = "Fallback Movie"
        )

        var ready: TorrentStreamState.Ready? = null
        repeat(40) {
            val cur = router.state.value
            if (cur is TorrentStreamState.Ready) {
                ready = cur
                return@repeat
            }
            delay(25L)
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        val r = ready ?: throw AssertionError("Expected fast fallback to built-in libtorrent, got ${router.state.value}")
        assertEquals(TorrentBackendRouter.BACKEND_LIBTORRENT, router.activeEngineId.value)
        assertEquals(1, builtin.startCount.get())
        assertTrue("Expected fast fallback under 900ms, took ${elapsedMs}ms", elapsedMs < 900L)
        assertTrue(r.localHttpUrl.contains("fedcba9876543210fedcba9876543210fedcba98"))
        router.stopAndCleanupSync()
    }

    @Test
    fun ghostLibtorrent_computeSafePerFilePriorities_neverMismatchesFileCount() {
        // 1) Multi-file season pack with 10 files, selecting only episode idx=3
        val packPrios = DownloadManagerEngine.computeSafePerFilePriorities(
            totalFiles = 10,
            activeFileIndices = setOf(3)
        )
        assertEquals(10, packPrios.size)
        assertEquals(Priority.DEFAULT, packPrios[3].second)
        assertEquals(9, packPrios.count { it.second == Priority.IGNORE })

        // 2) Out-of-bounds / negative indices from mismatched addon metadata MUST NOT crash or ignore all files
        val outOfBoundsPrios = DownloadManagerEngine.computeSafePerFilePriorities(
            totalFiles = 4,
            activeFileIndices = setOf(-1, 99, 100)
        )
        assertEquals(4, outOfBoundsPrios.size)
        assertTrue("All files fall back to DEFAULT when active indices are out of bounds", outOfBoundsPrios.all { it.second == Priority.DEFAULT })

        // 3) Single-file torrent
        val singlePrios = DownloadManagerEngine.computeSafePerFilePriorities(
            totalFiles = 1,
            activeFileIndices = setOf(0)
        )
        assertEquals(1, singlePrios.size)
        assertEquals(Priority.DEFAULT, singlePrios[0].second)

        // 4) Zero files guard
        assertTrue(DownloadManagerEngine.computeSafePerFilePriorities(0, setOf(0)).isEmpty())
    }

    @Test
    fun torrServerStreamDownloader_downloadsResumesAndVerifiesSha256ThenDropsHash() = runBlocking {
        val totalSize = 2 * 1024 * 1024 // 2 MB deterministic payload
        val payload = ByteArray(totalSize).also { arr ->
            var s = 0x13579BDF
            for (i in arr.indices) {
                s = s * 1664525 + 1013904223
                arr[i] = ((s ushr 16) xor i).toByte()
            }
        }
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(payload).joinToString("") { "%02x".format(it) }

        val tempDir = Files.createTempDirectory("torrserver_dl_test_").toFile()
        val stagingFile = File(tempDir, "ep2.mkv.part")

        try {
            // Pre-populate first 512 KB to verify HTTP Range resume works cleanly!
            val prewritten = 512 * 1024
            stagingFile.writeBytes(payload.copyOfRange(0, prewritten))

            LocalMockTorrServer(streamPayload = payload).use { mockServer ->
                val okHttp = OkHttpClient()
                val torrClient = TorrServerClient(okHttp)
                val downloader = TorrServerStreamDownloader(okHttp, torrClient)
                val testHash = "0123456789abcdef0123456789abcdef01234567"

                var maxReportedBytes = 0L
                val (file, resolvedName) = downloader.downloadTorrentFileViaTorrServer(
                    baseUrl = mockServer.baseUrl,
                    infoHash = testHash,
                    magnetUrl = null,
                    extraSources = emptyList(),
                    requestedFileIdx = 1, // selects file id=2 (S01E02)
                    displayName = "Test Show S01E02",
                    stagingFile = stagingFile,
                    isNetworkAvailable = { true },
                    onProgress = { prog ->
                        if (prog.downloadedBytes > maxReportedBytes) {
                            maxReportedBytes = prog.downloadedBytes
                        }
                    }
                )

                assertEquals("Test.Show.S01E02.1080p.mkv", resolvedName)
                assertEquals(totalSize.toLong(), file.length())
                assertEquals(totalSize.toLong(), maxReportedBytes)
                assertTrue(
                    "Expected Range resume header starting at $prewritten, got ${mockServer.streamRangeHeaders}",
                    mockServer.streamRangeHeaders.any { it.startsWith("bytes=$prewritten-") }
                )

                val actualSha256 = MessageDigest.getInstance("SHA-256")
                    .digest(file.readBytes()).joinToString("") { "%02x".format(it) }
                assertEquals("Resumed TorrServer HTTP stream must match exact SHA-256", expectedSha256, actualSha256)
                assertTrue("TorrServer RAM hash must be dropped after download completes", mockServer.droppedHashes.contains(testHash))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mpvFastStartOptions_removesMultipleRequestsAndUses128KbProbe() {
        assertEquals(131_072, StreamerMpvSurfaceView.FAST_PROBESIZE_BYTES)
        assertEquals("0.25", StreamerMpvSurfaceView.FAST_ANALYZE_DURATION_SEC)
        assertFalse(
            "multiple_requests=1 breaks Keep-Alive & slows startup on many CDNs/proxies",
            StreamerMpvSurfaceView.FAST_STREAM_LAVF_OPTIONS.contains("multiple_requests")
        )
        assertTrue(StreamerMpvSurfaceView.FAST_STREAM_LAVF_OPTIONS.contains("reconnect=1"))
        assertTrue(StreamerMpvSurfaceView.isLocalPath("file:///storage/emulated/0/movie.mkv"))
        assertTrue(StreamerMpvSurfaceView.isLocalPath("content://com.android.externalstorage/doc/1"))
        assertTrue(StreamerMpvSurfaceView.isLocalPath("fdclose://42"))
        assertFalse(StreamerMpvSurfaceView.isLocalPath("http://127.0.0.1:8095/stream/ep1.mkv"))
        assertFalse(StreamerMpvSurfaceView.isLocalPath("https://cdn.example.com/movie.mp4"))
    }

    @Test
    fun dynamicTrackerParser_filtersDeadHostsAndKeepsHealthyTrackers() {
        val raw = """
            udp://tracker.opentrackr.org:1337/announce
            udp://tracker.openbittorrent.com:80/announce
            udp://tracker.publicbt.com:80/announce
            https://tracker.bt4g.com:443/announce
            not-a-tracker-line
            udp://tracker.opentrackr.org:1337/announce
        """.trimIndent()
        val parsed = VerifiedPublicTrackers.parseAndFilterTrackerLines(raw)
        assertEquals(2, parsed.size)
        assertTrue(parsed.contains("udp://tracker.opentrackr.org:1337/announce"))
        assertTrue(parsed.contains("https://tracker.bt4g.com:443/announce"))
        assertFalse(parsed.any { it.contains("openbittorrent") || it.contains("publicbt") })
    }

    @Test
    fun torrServerRouter_cachesOfflineExternalProbeAndDeduplicatesWarmup() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val builtin = FakeBuiltinBackend()
        val client = TorrServerClient(OkHttpClient())
        val router = TorrentBackendRouter(
            builtinBackend = builtin,
            torrServerClient = client,
            embeddedTorrServer = null,
            engineModeProvider = { TorrentEngineMode.AUTO },
            torrServeUrlProvider = { "http://127.0.0.1:$closedPort" },
            torrServeAutoTuneProvider = { true }
        )

        val hash1 = "1111111111111111111111111111111111111111"
        router.startTorrentStream(infoHash = hash1, magnetUri = null, fileIdx = 0, displayName = "Warmup Ep1")
        repeat(40) {
            if (router.state.value is TorrentStreamState.Ready) return@repeat
            delay(20L)
        }
        assertTrue(router.state.value is TorrentStreamState.Ready)
        assertTrue(router.isSameStreamActive(hash1, 0))
        assertEquals(1, builtin.startCount.get())

        // Duplicate call from PlayerScreen attaching to tap-time warmup MUST NOT restart backend!
        router.startTorrentStream(infoHash = hash1, magnetUri = null, fileIdx = 0, displayName = "Warmup Ep1")
        delay(80L)
        assertEquals("Warmup deduplication must prevent double start", 1, builtin.startCount.get())

        // Second distinct episode must skip the cached-offline external probe and route in <150ms!
        val hash2 = "2222222222222222222222222222222222222222"
        val t0 = System.nanoTime()
        router.startTorrentStream(infoHash = hash2, magnetUri = null, fileIdx = 1, displayName = "Warmup Ep2")
        repeat(40) {
            val st = router.state.value
            if (st is TorrentStreamState.Ready && st.localHttpUrl.contains(hash2)) return@repeat
            delay(10L)
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected cached-offline fallback in <150ms, took ${elapsedMs}ms", elapsedMs < 150L)
        assertEquals(2, builtin.startCount.get())
        router.stopAndCleanupSync()
    }

    @Test
    fun torrentProxyHelpers_detectsMimeTypesAndParsesSuffixRanges() {
        assertEquals("video/mp4", TorrentStreamingEngine.mimeTypeForFileName("Episode.01.1080p.MP4"))
        assertEquals("video/x-matroska", TorrentStreamingEngine.mimeTypeForFileName("Anime.S01E02.mkv"))
        assertEquals("video/webm", TorrentStreamingEngine.mimeTypeForFileName("clip.webm"))

        val total = 10_000_000L
        val headRange = TorrentStreamingEngine.parseHttpByteRange("bytes=0-131071", total)
        assertEquals(Triple(0L, 131_071L, true), headRange)

        val openRange = TorrentStreamingEngine.parseHttpByteRange("bytes=500000-", total)
        assertEquals(Triple(500_000L, total - 1L, true), openRange)

        // Suffix range (used by players probing tail MKV Cues / MP4 moov atom)
        val suffixRange = TorrentStreamingEngine.parseHttpByteRange("bytes=-65536", total)
        assertEquals(Triple(total - 65_536L, total - 1L, true), suffixRange)

        val noRange = TorrentStreamingEngine.parseHttpByteRange(null, total)
        assertEquals(Triple(0L, total - 1L, false), noRange)
    }

    @Test
    fun metadataFastFetcher_buildsUppercaseMirrorUrlsAndValidatesBencode() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val urls = TorrentMetadataFastFetcher.buildMirrorUrls(hash)
        assertTrue("Expected at least 3 HTTPS torrent cache mirrors", urls.size >= 3)
        assertTrue(urls.all { it.startsWith("https://") && it.contains(hash, ignoreCase = true) })

        val validTorrent = ("d8:announce24:http://t.example/ann4:infod4:name4:test12:piece lengthi16384e6:pieces20:12345678901234567890ee")
            .toByteArray(StandardCharsets.ISO_8859_1)
        val htmlErrorPage = "<!DOCTYPE html><html><body>404 Not Found</body></html>"
            .toByteArray(StandardCharsets.UTF_8)

        assertTrue(
            "Valid bencoded torrent with 4:info and 6:pieces must pass validation",
            TorrentMetadataFastFetcher.isLikelyValidTorrentBencode(validTorrent)
        )
        assertFalse(
            "HTML error page must be rejected by bencode validator",
            TorrentMetadataFastFetcher.isLikelyValidTorrentBencode(htmlErrorPage)
        )
        assertFalse(
            "Empty bytes must be rejected",
            TorrentMetadataFastFetcher.isLikelyValidTorrentBencode(ByteArray(0))
        )
    }

    @Test
    fun ghostLibtorrent_computeSafePerFilePriorities_boostModeAssignsTopAndLow() {
        val prios = DownloadManagerEngine.computeSafePerFilePriorities(
            totalFiles = 6,
            activeFileIndices = setOf(1, 2, 4),
            boostedFileIndices = setOf(2)
        )
        assertEquals(6, prios.size)
        assertEquals(Priority.IGNORE, prios[0].second)
        assertEquals(Priority.LOW, prios[1].second)
        assertEquals(Priority.TOP_PRIORITY, prios[2].second)
        assertEquals(Priority.IGNORE, prios[3].second)
        assertEquals(Priority.LOW, prios[4].second)
        assertEquals(Priority.IGNORE, prios[5].second)
    }

    @Test
    fun downloadManager_buildShareableDownloadLink_supportsHttpAndRichMagnet() {
        val httpItem = DownloadItemEntity(
            id = "dl_http_1",
            mediaType = "series",
            mediaId = "tt1234567",
            mediaTitle = "Breaking Show",
            season = 2,
            episode = 5,
            streamUrl = "https://cdn.example.com/shows/s02e05.mkv",
            fileName = "s02e05.mkv"
        )
        val httpShare = DownloadManagerEngine.buildShareableDownloadLink(httpItem)
            ?: throw AssertionError("Expected shareable link for direct HTTP download")
        assertEquals("Breaking Show S02E05", httpShare.first)
        assertEquals("https://cdn.example.com/shows/s02e05.mkv", httpShare.second)

        val hash = "abcdef0123456789abcdef0123456789abcdef01"
        val torrentItem = DownloadItemEntity(
            id = "dl_tor_1",
            mediaType = "movie",
            mediaId = "tt7654321",
            mediaTitle = "Space Epic",
            streamUrl = "magnet:?xt=urn:btih:$hash",
            infoHash = hash,
            magnetUrl = "magnet:?xt=urn:btih:$hash",
            fileName = "Space.Epic.mkv"
        )
        val torrentShare = DownloadManagerEngine.buildShareableDownloadLink(torrentItem)
            ?: throw AssertionError("Expected shareable rich magnet for torrent download")
        assertEquals("Space Epic", torrentShare.first)
        assertTrue(torrentShare.second.startsWith("magnet:?xt=urn:btih:$hash"))
        assertTrue("Rich magnet should embed live trackers", torrentShare.second.contains("&tr="))
    }

    @Test
    fun segmentedHttp_computeContiguousAvailableBytes_mergesAndStopsAtGap() {
        val intervals = listOf(
            0L to 500_000L,
            500_000L to 1_200_000L,
            2_000_000L to 2_500_000L
        )
        assertEquals(1_200_000L, SegmentedHttpDownloader.computeContiguousAvailableBytes(intervals, 0L))
        assertEquals(700_000L, SegmentedHttpDownloader.computeContiguousAvailableBytes(intervals, 500_000L))
        assertEquals(200_000L, SegmentedHttpDownloader.computeContiguousAvailableBytes(intervals, 1_000_000L))
        assertEquals(0L, SegmentedHttpDownloader.computeContiguousAvailableBytes(intervals, 1_500_000L))
        assertEquals(500_000L, SegmentedHttpDownloader.computeContiguousAvailableBytes(intervals, 2_000_000L))
        assertEquals(300_000L, SegmentedHttpDownloader.computeContiguousAvailableBytes(intervals, 2_200_000L))
    }

    @Test
    fun progressiveDownloadProxyServer_serves206RangesAndSuffixProbe() {
        val tempDir = Files.createTempDirectory("prog_watch_test_").toFile()
        val videoFile = File(tempDir, "episode.mp4")
        val payload = ByteArray(256 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        videoFile.writeBytes(payload)

        val proxy = ProgressiveDownloadProxyServer()
        try {
            val hintedOffsets = CopyOnWriteArrayList<Long>()
            val url = proxy.registerSource(
                object : ProgressiveSourceProvider {
                    override val downloadId: String = "watch_dl_1"
                    override val fileName: String = "episode.mp4"
                    override val totalLength: Long = payload.size.toLong()
                    override fun resolveDiskFile(): File = videoFile
                    override fun isDownloadActive(): Boolean = false
                    override fun availableContiguousBytesAt(offset: Long): Long =
                        (payload.size.toLong() - offset).coerceAtLeast(0L)
                    override fun hintPlaybackOffset(offset: Long, seekGeneration: Long) {
                        hintedOffsets.add(offset)
                    }
                }
            )
            assertTrue(url.startsWith("http://127.0.0.1:"))

            val client = OkHttpClient()
            // 1) Head Range request: bytes=0-4095
            val headReq = okhttp3.Request.Builder()
                .url(url)
                .header("Range", "bytes=0-4095")
                .build()
            client.newCall(headReq).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("video/mp4", resp.header("Content-Type"))
                assertEquals("bytes 0-4095/${payload.size}", resp.header("Content-Range"))
                val body = resp.body?.bytes() ?: ByteArray(0)
                assertEquals(4096, body.size)
                assertTrue(body.contentEquals(payload.copyOfRange(0, 4096)))
            }

            // 2) Suffix Tail Range request (MP4 moov probe): bytes=-2048
            val tailReq = okhttp3.Request.Builder()
                .url(url)
                .header("Range", "bytes=-2048")
                .build()
            client.newCall(tailReq).execute().use { resp ->
                assertEquals(206, resp.code)
                val expectedStart = payload.size - 2048
                assertEquals("bytes $expectedStart-${payload.size - 1}/${payload.size}", resp.header("Content-Range"))
                val body = resp.body?.bytes() ?: ByteArray(0)
                assertEquals(2048, body.size)
                assertTrue(body.contentEquals(payload.copyOfRange(expectedStart, payload.size)))
            }

            assertTrue("Proxy should notify provider of playback offsets", hintedOffsets.contains(0L))
        } finally {
            proxy.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mpvArabicEmbeddedSubtitles_configUsesBundledFontProviderAndBilingualFallback() {
        assertEquals("none", StreamerMpvSurfaceView.SUB_FONT_PROVIDER_ANDROID)
        assertEquals("utf8:cp1256", StreamerMpvSurfaceView.SUB_CODEPAGE_ARABIC)
        assertEquals("Cairo", StreamerMpvSurfaceView.resolveSubFontName(0))
        assertEquals("Tajawal", StreamerMpvSurfaceView.resolveSubFontName(1))
        assertEquals("Almarai", StreamerMpvSurfaceView.resolveSubFontName(2))
        assertEquals("Noto Sans Arabic", StreamerMpvSurfaceView.resolveSubFontName(3))
        assertEquals("Amiri", StreamerMpvSurfaceView.resolveSubFontName(4))
        assertEquals(R.font.cairo, StreamerMpvSurfaceView.resolveSubfontFallbackResId(0))
        assertEquals(R.font.tajawal, StreamerMpvSurfaceView.resolveSubfontFallbackResId(1))
        assertEquals(R.font.almarai, StreamerMpvSurfaceView.resolveSubfontFallbackResId(2))
        assertEquals(R.font.noto_sans_arabic, StreamerMpvSurfaceView.resolveSubfontFallbackResId(3))
        assertEquals(R.font.amiri, StreamerMpvSurfaceView.resolveSubfontFallbackResId(4))

        // Verify ALL 5 bundled TTF files contain full Arabic + Latin + punctuation glyphs AND match resolveSubFontName!
        val fontDir = File("src/main/res/font")
        val arabicSample = "مرحبا بالعالم - اختبار 123."
        val expectedFonts = listOf(
            "cairo.ttf" to "Cairo",
            "tajawal.ttf" to "Tajawal",
            "almarai.ttf" to "Almarai",
            "noto_sans_arabic.ttf" to "Noto Sans Arabic",
            "amiri.ttf" to "Amiri"
        )
        expectedFonts.forEach { (fileName, expectedFamily) ->
            val f = File(fontDir, fileName)
            assertTrue("Missing font file ${f.absolutePath}", f.exists() && f.length() > 50_000L)
            val awtFont = java.awt.Font.createFont(java.awt.Font.TRUETYPE_FONT, f)
            assertEquals("TTF family mismatch for $fileName", expectedFamily, awtFont.family)
            assertTrue("Font $fileName must display Arabic letters", awtFont.canDisplay('\u0627') && awtFont.canDisplay('\u0645') && awtFont.canDisplay('\u0631'))
            assertTrue("Font $fileName must display Latin & punctuation", awtFont.canDisplay('A') && awtFont.canDisplay('-') && awtFont.canDisplay('.'))
            assertEquals("Font $fileName missed a glyph in '$arabicSample'", -1, awtFont.canDisplayUpTo(arabicSample))
        }
    }

    @Test
    fun multiTapSeekStateMachine_chainsTenConsecutiveRightAndLeftTapsWithoutMisfire() {
        val sm = MultiTapSeekStateMachine()
        val width = 1000f
        val slop = 96f
        val rightX = 860f
        val leftX = 140f
        val centerX = 500f

        // 10 consecutive right taps separated by 180ms -> Tap 1 arms, Taps 2..10 ALL emit SeekForward10s!
        var t = 1_000L
        val rightActions = mutableListOf<TapGestureAction>()
        repeat(10) {
            rightActions += sm.onTapUp(nowMs = t, xPx = rightX, yPx = 300f, surfaceWidthPx = width, doubleTapSlopPx = slop)
            t += 180L
        }
        assertEquals(TapGestureAction.ScheduleSingleTapToggle, rightActions.first())
        assertEquals(9, rightActions.drop(1).count { it == TapGestureAction.SeekForward10s })

        // Immediate switch to Left tap within chain window (400ms) seeks backward without toggling controls
        t += 220L
        assertEquals(
            TapGestureAction.SeekBackward10s,
            sm.onTapUp(nowMs = t, xPx = leftX, yPx = 300f, surfaceWidthPx = width, doubleTapSlopPx = slop)
        )

        // Waiting beyond SEEK_CHAIN_WINDOW_MS (680ms) exits the chain cleanly
        t += 900L
        assertEquals(
            TapGestureAction.ScheduleSingleTapToggle,
            sm.onTapUp(nowMs = t, xPx = centerX, yPx = 300f, surfaceWidthPx = width, doubleTapSlopPx = slop)
        )
        t += 160L
        assertEquals(
            TapGestureAction.TogglePlayPauseInstant,
            sm.onTapUp(nowMs = t, xPx = centerX, yPx = 300f, surfaceWidthPx = width, doubleTapSlopPx = slop)
        )
    }

    @Test
    fun relativeSeekAccumulator_chainsTenRapidTapsDespiteStaleLivePositionAndMidChainCommits() {
        val acc = RelativeSeekAccumulator(seekLockDurationMs = 1_350L, displayChainTimeoutMs = 1_050L)
        val staleLivePos = 100_000L
        val duration = 3_600_000L
        var now = 10_000L

        var latestTarget = 0L
        var latestDelta = 0L
        repeat(10) { idx ->
            val (target, delta) = acc.accumulateStep(
                stepMs = 10_000L,
                livePositionMs = staleLivePos, // player still reports stale pre-seek position while rebuffering!
                durationMs = duration,
                nowMs = now
            )
            latestTarget = target
            latestDelta = delta
            // Simulate a mid-chain commit (like local media immediate seek or debounce firing mid-burst)
            if (idx == 3) {
                val committed = acc.consumeCommitTarget(now + 200L)
                assertEquals(140_000L, committed)
            }
            now += 350L
        }

        assertEquals(200_000L, latestTarget)
        assertEquals(100_000L, latestDelta)
        assertTrue(acc.isLocked(now))
        assertEquals(200_000L, acc.consumeCommitTarget(now))

        // Verify preload head-start budget stays fast (<= 350ms)
        assertTrue(TorrentBackendRouter.PRELOAD_HEADSTART_MS in 150L..350L)
    }

    @Test
    fun libtorrentPieceMath_multiFileOffsetAndBoundaryClampingPreventCorruptReads() {
        val pieceLen = 4 * 1024 * 1024L // 4 MB pieces
        // Simulate Episode 2 inside a season pack starting at an UNALIGNED offset (2.5 MB inside piece 100)
        val fileOffsetInTorrent = 100L * pieceLen + 2_500_000L
        val firstPiece = 100
        val lastPiece = 400

        // Byte 0 of Episode 2 lies inside piece 100, with only (4MB - 2.5MB) remaining before piece 101!
        assertEquals(
            100,
            TorrentStreamingEngine.pieceIndexForFileByte(fileOffsetInTorrent, 0L, pieceLen, firstPiece, lastPiece)
        )
        assertEquals(
            pieceLen - 2_500_000L,
            TorrentStreamingEngine.bytesRemainingInPiece(fileOffsetInTorrent, 0L, pieceLen)
        )

        // Byte just before boundary stays in piece 100 with 1 byte remaining; next byte crosses cleanly to piece 101!
        val lastByteOfPiece100 = pieceLen - 2_500_000L - 1L
        assertEquals(
            100,
            TorrentStreamingEngine.pieceIndexForFileByte(fileOffsetInTorrent, lastByteOfPiece100, pieceLen, firstPiece, lastPiece)
        )
        assertEquals(
            1L,
            TorrentStreamingEngine.bytesRemainingInPiece(fileOffsetInTorrent, lastByteOfPiece100, pieceLen)
        )
        assertEquals(
            101,
            TorrentStreamingEngine.pieceIndexForFileByte(fileOffsetInTorrent, lastByteOfPiece100 + 1L, pieceLen, firstPiece, lastPiece)
        )
        assertEquals(
            pieceLen,
            TorrentStreamingEngine.bytesRemainingInPiece(fileOffsetInTorrent, lastByteOfPiece100 + 1L, pieceLen)
        )
    }

    @Test
    fun libtorrentStartupDeadlines_laserFocusesPiece0WithoutSpraying13Pieces() {
        // Large 4 MB MKV pieces -> ONLY firstPiece at 0ms (never sprays 13 pieces = 52 MB!)
        val mkvLarge = TorrentStreamingEngine.computeStartupDeadlines(
            firstPiece = 42,
            lastPiece = 500,
            pieceLengthBytes = 4 * 1024 * 1024,
            isMp4Family = false
        )
        assertEquals(listOf(42 to 0), mkvLarge)

        // Small 512 KB MKV pieces -> firstPiece at 0ms + second piece at 250ms
        val mkvSmall = TorrentStreamingEngine.computeStartupDeadlines(
            firstPiece = 0,
            lastPiece = 1000,
            pieceLengthBytes = 512 * 1024,
            isMp4Family = false
        )
        assertEquals(listOf(0 to 0, 1 to 250), mkvSmall)

        // Large 4 MB MP4 pieces -> firstPiece at 0ms + tail piece at 350ms (for moov atom)
        val mp4Large = TorrentStreamingEngine.computeStartupDeadlines(
            firstPiece = 10,
            lastPiece = 300,
            pieceLengthBytes = 4 * 1024 * 1024,
            isMp4Family = true
        )
        assertEquals(listOf(10 to 0, 300 to 350), mp4Large)
    }

    @Test
    fun libtorrentMetadataProbeDetection_protectsPiece0FromEofCuesAndSmallProbes() {
        val totalLen = 2_000_000_000L // 2 GB MKV

        // Tail MKV Cues / MP4 moov read (even an open-ended Range near EOF) must NOT wipe Piece-0 deadlines!
        assertTrue(
            TorrentStreamingEngine.isTailOrSmallMetadataProbe(
                startByte = totalLen - 2_000_000L,
                contentLen = 2_000_000L,
                totalLen = totalLen
            )
        )
        // Small bounded header probe (<= 512 KB) must NOT wipe Piece-0 deadlines
        assertTrue(
            TorrentStreamingEngine.isTailOrSmallMetadataProbe(
                startByte = 0L,
                contentLen = 131_072L,
                totalLen = totalLen
            )
        )
        // Genuine user mid-file seek (open-ended read at 500 MB) MUST trigger seek reprioritization
        assertFalse(
            TorrentStreamingEngine.isTailOrSmallMetadataProbe(
                startByte = 500_000_000L,
                contentLen = totalLen - 500_000_000L,
                totalLen = totalLen
            )
        )
    }

    @Test
    fun torrServerClient_allowAutoZeroSupportsEmbeddedAutoSelectWhileKeepingDefaultSafe() {
        val client = TorrServerClient(OkHttpClient())
        val hash = "0123456789abcdef0123456789abcdef01234567"

        // Default (external TorrServe safety): fileIndex1Based <= 0 coerces to 1
        val externalUrl = client.buildStreamUrl("http://127.0.0.1:8090", hash, fileIndex1Based = 0, fileName = "movie.mkv")
        assertTrue("Default buildStreamUrl should coerce 0 to index=1, got $externalUrl", externalUrl.contains("index=1&play"))

        // Embedded Webtor-Core auto-largest-video mode: allowAutoZero=true preserves index=0
        val embeddedAutoUrl = client.buildStreamUrl(
            "http://127.0.0.1:8095",
            hash,
            fileIndex1Based = 0,
            fileName = "movie.mkv",
            allowAutoZero = true
        )
        assertTrue("Embedded auto-select URL must preserve index=0&play, got $embeddedAutoUrl", embeddedAutoUrl.contains("index=0&play"))
    }

    @Test
    fun playerEngineBadge_displaysActiveTorrentEngineClearly() {
        assertEquals(
            "MPV • Webtor-Core",
            com.streamer.android.ui.screens.resolvePlayerEngineBadge(
                playerLabel = "MPV",
                isLocalOffline = false,
                isRouterNasStream = false,
                isTorrentMode = true,
                activeTorrentEngineId = TorrentBackendRouter.BACKEND_EMBEDDED_TORRSERVE,
                torrentTelemetry = null
            )
        )
        assertEquals(
            "Exo • libtorrent",
            com.streamer.android.ui.screens.resolvePlayerEngineBadge(
                playerLabel = "Exo",
                isLocalOffline = false,
                isRouterNasStream = false,
                isTorrentMode = true,
                activeTorrentEngineId = TorrentBackendRouter.BACKEND_LIBTORRENT,
                torrentTelemetry = null
            )
        )
        assertEquals(
            "MPV • LAN Direct",
            com.streamer.android.ui.screens.resolvePlayerEngineBadge(
                playerLabel = "MPV",
                isLocalOffline = false,
                isRouterNasStream = true,
                isTorrentMode = false,
                activeTorrentEngineId = TorrentBackendRouter.BACKEND_EMBEDDED_TORRSERVE,
                torrentTelemetry = null
            )
        )
    }

    @Test
    fun cacheAwareAutoRouting_prefersWebtorWhenCachedAndRasterbarWhenUncached() = runBlocking {
        assertEquals(
            TorrentBackendRouter.BACKEND_EMBEDDED_TORRSERVE,
            TorrentBackendRouter.resolveAutoPreferredEngine(hasCachedTorrent = true)
        )
        assertEquals(
            TorrentBackendRouter.BACKEND_LIBTORRENT,
            TorrentBackendRouter.resolveAutoPreferredEngine(hasCachedTorrent = false)
        )

        val builtin = FakeBuiltinBackend()
        val client = TorrServerClient(OkHttpClient())
        val router = TorrentBackendRouter(
            builtinBackend = builtin,
            torrServerClient = client,
            embeddedTorrServer = null,
            engineModeProvider = { TorrentEngineMode.AUTO },
            torrServeUrlProvider = { "http://127.0.0.1:8095" },
            torrServeAutoTuneProvider = { true },
            hasCachedTorrentProvider = { false }
        )

        router.startTorrentStream(
            infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            magnetUri = null,
            fileIdx = 0,
            displayName = "Cold Magnet Movie"
        )
        repeat(40) {
            if (router.state.value is TorrentStreamState.Ready) return@repeat
            delay(20L)
        }
        assertEquals(TorrentBackendRouter.BACKEND_LIBTORRENT, router.activeEngineId.value)
        assertEquals(1, builtin.startCount.get())
        router.stopAndCleanupSync()
    }

    @Test
    fun torrServerClient_downloadModeAppendsBulkReadaheadParam() {
        val client = TorrServerClient(OkHttpClient())
        val hash = "0123456789abcdef0123456789abcdef01234567"

        val playUrl = client.buildStreamUrl(
            rawBaseUrl = "http://127.0.0.1:8095",
            infoHashOrMagnet = hash,
            fileIndex1Based = 1,
            fileName = "movie.mkv"
        )
        assertFalse("Playback URL should not include download=1", playUrl.contains("download=1"))

        val dlUrl = client.buildStreamUrl(
            rawBaseUrl = "http://127.0.0.1:8095",
            infoHashOrMagnet = hash,
            fileIndex1Based = 1,
            fileName = "movie.mkv",
            downloadMode = true
        )
        assertTrue("Bulk download URL must include &download=1, got $dlUrl", dlUrl.endsWith("&play&download=1"))
    }

    @Test
    fun torrentResourceAutoTuner_scalesTiersAcrossRamAndDataSaver() {
        val low = com.streamer.android.data.torrent.TorrentResourceAutoTuner.resolveForRamGb(4.0, isTurboActive = true)
        val mid = com.streamer.android.data.torrent.TorrentResourceAutoTuner.resolveForRamGb(8.0, isTurboActive = true)
        val high = com.streamer.android.data.torrent.TorrentResourceAutoTuner.resolveForRamGb(12.0, isTurboActive = true)
        val saver = com.streamer.android.data.torrent.TorrentResourceAutoTuner.resolveForRamGb(8.0, isTurboActive = false, isMetered = true)

        assertEquals(96, low.webtorCacheMb)
        assertEquals(160, mid.webtorCacheMb)
        assertEquals(224, high.webtorCacheMb)
        assertTrue(low.rasterbarBulkConnections < mid.rasterbarBulkConnections)
        assertTrue(mid.rasterbarBulkConnections < high.rasterbarBulkConnections)
        assertTrue("Data saver should throttle connections vs turbo", saver.rasterbarStreamConnections < mid.rasterbarStreamConnections)
        assertTrue(mid.formatSummary(isArabic = true).contains("160MB"))
    }
}
