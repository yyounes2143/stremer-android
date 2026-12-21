package com.streamer.android

import com.streamer.android.data.download.SegmentedHttpDownloader
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GhostDownloaderHttpBenchmarkTest {

    private class LocalRangeBenchmarkServer(
        private val payload: ByteArray,
        private val throttleFirstRangeRequest: Boolean = false,
        private val stallFirstRangeRequestMs: Long = 0L,
        private val expirePath: String? = null
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val executor = Executors.newCachedThreadPool()
        private val rangeRequestCounter = AtomicInteger(0)
        val totalServedRequests = AtomicInteger(0)

        val port: Int get() = serverSocket.localPort
        fun urlFor(path: String): String = "http://127.0.0.1:$port$path"

        init {
            executor.submit {
                while (running.get()) {
                    val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    executor.submit {
                        socket.use { s ->
                            s.soTimeout = 10_000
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
                            val headerText = headerBytes.toString(StandardCharsets.US_ASCII.name())
                            val lines = headerText.split("\r\n")
                            val path = lines.firstOrNull().orEmpty().split(" ").getOrNull(1).orEmpty()
                            val rangeHeader = lines
                                .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                                ?.substringAfter(":")?.trim()

                            totalServedRequests.incrementAndGet()
                            val out = s.getOutputStream()

                            // Simulate mid-transfer CDN link expiration (HTTP 403)
                            if (expirePath != null && path == expirePath) {
                                val resp = "HTTP/1.1 403 Forbidden\r\nContent-Length: 7\r\nConnection: close\r\n\r\nExpired"
                                out.write(resp.toByteArray(StandardCharsets.US_ASCII))
                                out.flush()
                                return@use
                            }

                            var start = 0
                            var end = payload.size - 1
                            var isPartial = false
                            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                val spec = rangeHeader.removePrefix("bytes=").split("-")
                                start = spec.getOrNull(0)?.toIntOrNull()?.coerceIn(0, payload.size - 1) ?: 0
                                end = spec.getOrNull(1)?.toIntOrNull()?.coerceIn(start, payload.size - 1) ?: (payload.size - 1)
                                isPartial = true
                            }

                            val length = end - start + 1
                            val reqIdx = rangeRequestCounter.getAndIncrement()
                            val shouldThrottle = throttleFirstRangeRequest && reqIdx == 0

                            val respHeaders = buildString {
                                if (isPartial) {
                                    append("HTTP/1.1 206 Partial Content\r\n")
                                    append("Content-Range: bytes $start-$end/${payload.size}\r\n")
                                } else {
                                    append("HTTP/1.1 200 OK\r\n")
                                }
                                append("Accept-Ranges: bytes\r\n")
                                append("Content-Length: $length\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(respHeaders.toByteArray(StandardCharsets.US_ASCII))

                            if (stallFirstRangeRequestMs > 0L && reqIdx == 0) {
                                // Simulate a dead TCP peer that opens 206 headers then stalls silently!
                                runCatching { out.flush() }
                                runCatching { Thread.sleep(stallFirstRangeRequestMs) }
                                return@use
                            }
                            if (shouldThrottle) {
                                // Intentionally throttle the very first range worker (~200 KB/s)
                                // so Ghost-Downloader-3 dynamic work-stealing steals its upper half!
                                var cursor = start
                                while (cursor <= end && running.get()) {
                                    val chunk = minOf(16 * 1024, end - cursor + 1)
                                    runCatching {
                                        out.write(payload, cursor, chunk)
                                        out.flush()
                                    }.onFailure { return@use }
                                    cursor += chunk
                                    Thread.sleep(75L)
                                }
                            } else {
                                // Fast wire speed
                                var cursor = start
                                while (cursor <= end && running.get()) {
                                    val chunk = minOf(64 * 1024, end - cursor + 1)
                                    runCatching {
                                        out.write(payload, cursor, chunk)
                                    }.onFailure { return@use }
                                    cursor += chunk
                                }
                                runCatching { out.flush() }
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    private fun buildDeterministicPayload(sizeBytes: Int): ByteArray {
        val data = ByteArray(sizeBytes)
        var state = 0x5A17C3E9
        for (i in data.indices) {
            state = state * 1664525 + 1013904223
            data[i] = ((state ushr 16) xor i).toByte()
        }
        return data
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256Hex(file: File): String = sha256Hex(file.readBytes())

    private fun testOkHttp(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    @Test
    fun ghostDownloader_zeroMergeDynamicWorkStealingAndSha256Integrity() = runBlocking {
        val totalSize = 6 * 1024 * 1024 // 6 MB deterministic payload
        val payload = buildDeterministicPayload(totalSize)
        val expectedHash = sha256Hex(payload)

        val tempDir = Files.createTempDirectory("ghost_bench_").toFile()
        val stagingFile = File(tempDir, "episode.mkv.part")
        val sidecarFile = File(tempDir, "episode.mkv.ranges")

        try {
            LocalRangeBenchmarkServer(payload = payload, throttleFirstRangeRequest = true).use { server ->
                val downloader = SegmentedHttpDownloader(testOkHttp(), "Streamer-Test/3.2.0")
                var peakSegments = 0
                val t0 = System.nanoTime()

                downloader.downloadMultiSegment(
                    url = server.urlFor("/episode.mkv"),
                    stagingFile = stagingFile,
                    sidecarFile = sidecarFile,
                    totalBytes = totalSize.toLong(),
                    requestedSegments = 8,
                    isNetworkAvailable = { true },
                    onProgress = { snap ->
                        if (snap.totalSegments > peakSegments) peakSegments = snap.totalSegments
                    }
                )

                val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val throughputMbps = (totalSize.toDouble() / (1024.0 * 1024.0)) / (elapsedMs / 1000.0)
                println("GHOST_BENCHMARK_RESULT: 6MB completed in ${elapsedMs}ms (${String.format("%.1f", throughputMbps)} MB/s), peakSegments=$peakSegments, requests=${server.totalServedRequests.get()}")

                assertEquals("Staging file length must match exact payload size", totalSize.toLong(), stagingFile.length())
                assertEquals("Zero-merge positional FileChannel output must match SHA-256 byte-for-byte", expectedHash, sha256Hex(stagingFile))
                assertTrue("Sidecar must mark staging as complete", downloader.isStagingAlreadyComplete(stagingFile, sidecarFile, totalSize.toLong()))
                assertTrue("Work-stealing must split slowed worker segment (>4 requests)", server.totalServedRequests.get() > 4)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ghostDownloader_midTransferUrlHotSwapRecoversFrom403WithoutDataLoss() = runBlocking {
        val totalSize = 3 * 1024 * 1024 // 3 MB
        val payload = buildDeterministicPayload(totalSize)
        val expectedHash = sha256Hex(payload)

        val tempDir = Files.createTempDirectory("ghost_hotswap_").toFile()
        val stagingFile = File(tempDir, "hotswap.mkv.part")
        val sidecarFile = File(tempDir, "hotswap.mkv.ranges")
        val refreshCalls = AtomicInteger(0)

        try {
            LocalRangeBenchmarkServer(payload = payload, expirePath = "/expired.mkv").use { server ->
                val downloader = SegmentedHttpDownloader(testOkHttp(), "Streamer-Test/3.2.0")

                downloader.downloadMultiSegment(
                    url = server.urlFor("/expired.mkv"),
                    stagingFile = stagingFile,
                    sidecarFile = sidecarFile,
                    totalBytes = totalSize.toLong(),
                    requestedSegments = 4,
                    isNetworkAvailable = { true },
                    onRefreshUrl = {
                        refreshCalls.incrementAndGet()
                        server.urlFor("/fresh.mkv")
                    },
                    onProgress = {}
                )

                assertTrue("Expected onRefreshUrl hot-swap to be triggered on HTTP 403", refreshCalls.get() >= 1)
                assertEquals(totalSize.toLong(), stagingFile.length())
                assertEquals("Hot-swapped download must match exact SHA-256", expectedHash, sha256Hex(stagingFile))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ghostDownloader_pauseAndResumeFromV2SidecarMatchesSha256() = runBlocking {
        val totalSize = 4 * 1024 * 1024 // 4 MB
        val payload = buildDeterministicPayload(totalSize)
        val expectedHash = sha256Hex(payload)

        val tempDir = Files.createTempDirectory("ghost_resume_").toFile()
        val stagingFile = File(tempDir, "resume.mkv.part")
        val sidecarFile = File(tempDir, "resume.mkv.ranges")

        try {
            // Simulate a paused download where the first half of each of 4 segments is already written
            val segLen = totalSize / 4
            val partial = ByteArray(totalSize)
            val sidecarEntries = mutableListOf<String>()
            for (i in 0 until 4) {
                val start = i * segLen
                val end = if (i == 3) totalSize - 1 else ((i + 1) * segLen) - 1
                val cursor = start + (segLen / 2)
                System.arraycopy(payload, start, partial, start, cursor - start)
                sidecarEntries.add("$start:$cursor:$end")
            }
            stagingFile.writeBytes(partial)
            sidecarFile.writeText("v2|$totalSize|${sidecarEntries.joinToString(";")}")

            LocalRangeBenchmarkServer(payload = payload).use { server ->
                val downloader = SegmentedHttpDownloader(testOkHttp(), "Streamer-Test/3.2.0")

                downloader.downloadMultiSegment(
                    url = server.urlFor("/resume.mkv"),
                    stagingFile = stagingFile,
                    sidecarFile = sidecarFile,
                    totalBytes = totalSize.toLong(),
                    requestedSegments = 6,
                    isNetworkAvailable = { true },
                    onProgress = {}
                )

                assertEquals(totalSize.toLong(), stagingFile.length())
                assertEquals("Resumed v2 sidecar download must match exact SHA-256", expectedHash, sha256Hex(stagingFile))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ghostDownloader_evictsHardStalledSocketAndCompletesWithExactSha256() = runBlocking {
        val totalSize = 3 * 1024 * 1024 // 3 MB (tests 256KB write coalescing + atomic sidecar + stall eviction)
        val payload = buildDeterministicPayload(totalSize)
        val expectedHash = sha256Hex(payload)

        val tempDir = Files.createTempDirectory("ghost_stall_evict_").toFile()
        val stagingFile = File(tempDir, "stalled.mkv.part")
        val sidecarFile = File(tempDir, "stalled.mkv.ranges")

        try {
            // Request #0 hangs for 20s (much longer than STALL_EVICT_MS = 6.5s) while readTimeout is 30s
            LocalRangeBenchmarkServer(payload = payload, stallFirstRangeRequestMs = 20_000L).use { server ->
                val client = OkHttpClient.Builder()
                    .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
                val downloader = SegmentedHttpDownloader(client, "Streamer-Test/4.9.2")
                val t0 = System.nanoTime()

                downloader.downloadMultiSegment(
                    url = server.urlFor("/stalled.mkv"),
                    stagingFile = stagingFile,
                    sidecarFile = sidecarFile,
                    totalBytes = totalSize.toLong(),
                    requestedSegments = 6,
                    isNetworkAvailable = { true },
                    onProgress = {}
                )

                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                assertTrue(
                    "Stall watchdog must evict hanging socket well before 20s server stall (took ${elapsedMs}ms)",
                    elapsedMs < 16_000L
                )
                assertEquals(totalSize.toLong(), stagingFile.length())
                assertEquals("Write-coalesced + stall-evicted output must match exact SHA-256", expectedHash, sha256Hex(stagingFile))
                assertTrue(downloader.isStagingAlreadyComplete(stagingFile, sidecarFile, totalSize.toLong()))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
