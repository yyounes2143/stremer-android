package com.streamer.android.data.download

import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Provides live byte availability and priority hints for an actively downloading file
 * so [ProgressiveDownloadProxyServer] can stream already-downloaded bytes immediately
 * and smoothly wait for upcoming bytes without crashing on sparse/unwritten holes.
 */
interface ProgressiveSourceProvider {
    val downloadId: String
    val fileName: String
    val totalLength: Long

    /** Current backing disk file on staging storage (may appear shortly after start). */
    fun resolveDiskFile(): File?

    /** Returns true while the underlying download worker is still actively making progress. */
    fun isDownloadActive(): Boolean

    /**
     * Checks how many contiguous bytes starting at [offset] are safely written on disk and ready
     * to read right now. Returns `0` if [offset] is not downloaded yet.
     */
    fun availableContiguousBytesAt(offset: Long): Long

    /**
     * Signals the underlying download engine (e.g. libtorrent sliding piece deadline) that the
     * player is currently reading/seeking at [offset] so upcoming bytes are prioritized immediately.
     */
    fun hintPlaybackOffset(offset: Long, seekGeneration: Long)
}

/**
 * Lightweight local loopback HTTP/1.1 Range proxy (`127.0.0.1:<ephemeralPort>`) dedicated to
 * **Watch While Downloading** across all 3 download backends:
 * - Ghost-BT (`libtorrent4j`) — checks `havePiece(p)` & drives sliding `setPieceDeadline` on the live handle
 * - Segmented Multi-Part HTTP — tracks live written `[start, cursor)` intervals to skip sparse zeros
 * - Sequential `.part` files (`TorrServerStreamDownloader`) — streams seamlessly as file grows
 *
 * Includes zombie seek-thread cancellation via [seekGenByDownload] so scrubbing inside a partially
 * downloaded video immediately cancels old readers and redirects priority to the new position.
 */
class ProgressiveDownloadProxyServer {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val executor = ThreadPoolExecutor(
        2,
        12,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { r -> Thread(r, "ProgWatchProxy").apply { isDaemon = true } }
    )
    private val sources = ConcurrentHashMap<String, ProgressiveSourceProvider>()
    private val seekGenByDownload = ConcurrentHashMap<String, AtomicLong>()
    private val lock = Any()

    @Volatile
    var port: Int = 0
        private set

    fun registerSource(provider: ProgressiveSourceProvider): String {
        ensureStarted()
        sources[provider.downloadId] = provider
        seekGenByDownload.putIfAbsent(provider.downloadId, AtomicLong(0L))
        val safeName = provider.fileName
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "video.mkv" }
        return "http://127.0.0.1:$port/watch/${provider.downloadId}/$safeName"
    }

    fun unregisterSource(downloadId: String) {
        sources.remove(downloadId)
        seekGenByDownload.remove(downloadId)
    }

    fun ensureStarted() {
        synchronized(lock) {
            if (running.get() && serverSocket?.isClosed == false) return
            val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            acceptThread = Thread({ acceptLoop(ss) }, "ProgWatchProxy-Accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "ProgressiveDownloadProxyServer listening on 127.0.0.1:$port")
        }
    }

    fun shutdown() {
        synchronized(lock) {
            running.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
            acceptThread = null
            sources.clear()
            seekGenByDownload.clear()
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: SocketException) {
                break
            } catch (t: Throwable) {
                if (running.get()) Log.w(TAG, "Accept error: ${t.message}")
                continue
            }
            try {
                executor.execute { handleClient(client) }
            } catch (_: RejectedExecutionException) {
                runCatching {
                    writeSimpleError(client.getOutputStream(), 503, "Proxy Busy")
                }
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.tcpNoDelay = true
                s.soTimeout = 30_000
                s.sendBufferSize = 256 * 1024
            }
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1), 8192)
            val out = s.getOutputStream()

            while (running.get() && !s.isClosed) {
                val lines = readHttpRequestLines(reader) ?: break
                val reqLine = lines.firstOrNull().orEmpty().split(" ")
                val method = reqLine.getOrNull(0).orEmpty().uppercase(Locale.US)
                val rawPath = reqLine.getOrNull(1).orEmpty().substringBefore('?')

                if (method != "GET" && method != "HEAD") {
                    writeSimpleError(out, 405, "Method Not Allowed")
                    break
                }

                // Route: /watch/<downloadId>/<filename>
                val parts = rawPath.trimStart('/').split("/")
                val downloadId = if (parts.size >= 2 && parts[0] == "watch") parts[1] else ""
                val provider = sources[downloadId]
                if (provider == null) {
                    writeSimpleError(out, 404, "Download stream not found")
                    break
                }

                val connectionHeader = lines.firstOrNull { it.startsWith("Connection:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim().orEmpty()
                val keepAlive = !connectionHeader.equals("close", ignoreCase = true)

                val rangeHeader = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()

                // Wait briefly (up to 4s) if totalLength or disk file is just initializing
                var totalLen = provider.totalLength
                var diskFile = provider.resolveDiskFile()
                var initWaits = 0
                while ((totalLen <= 0L || diskFile == null || !diskFile.exists()) &&
                    provider.isDownloadActive() && initWaits < 80
                ) {
                    Thread.sleep(50L)
                    totalLen = provider.totalLength
                    diskFile = provider.resolveDiskFile()
                    initWaits++
                }

                if (totalLen <= 0L && diskFile != null && diskFile.exists()) {
                    totalLen = diskFile.length()
                }
                if (totalLen <= 0L || diskFile == null || !diskFile.exists()) {
                    writeSimpleError(out, 503, "Download data not ready yet")
                    break
                }

                val (start, end, isPartial) = parseHttpRange(rangeHeader, totalLen)
                if (start < 0L || start >= totalLen || end < start) {
                    val hdr = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$totalLen\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                    out.flush()
                    break
                }

                val contentLength = end - start + 1L
                val mime = mimeTypeForFileName(provider.fileName)
                val headers = buildString {
                    if (isPartial) {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Range: bytes $start-$end/$totalLen\r\n")
                    } else {
                        append("HTTP/1.1 200 OK\r\n")
                    }
                    append("Content-Type: $mime\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $contentLength\r\n")
                    append("Cache-Control: no-store\r\n")
                    append(if (keepAlive) "Connection: keep-alive\r\n\r\n" else "Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                if (method == "HEAD") {
                    if (!keepAlive) break
                    continue
                }

                // Assign a fresh seek generation for substantial Range requests (not tiny <512KB EOF metadata probes)
                val genCounter = seekGenByDownload.computeIfAbsent(downloadId) { AtomicLong(0L) }
                val isSmallTailProbe = isPartial && contentLength <= 512L * 1024L && start > (totalLen * 85L / 100L)
                val myGen = if (isSmallTailProbe) genCounter.get() else genCounter.incrementAndGet()

                provider.hintPlaybackOffset(start, myGen)

                val completedCleanly = streamRangeFromLiveFile(
                    socket = s,
                    out = out,
                    diskFile = diskFile,
                    provider = provider,
                    start = start,
                    end = end,
                    myGen = myGen,
                    genCounter = genCounter,
                    isSmallTailProbe = isSmallTailProbe
                )
                if (!completedCleanly || !keepAlive) break
            }
        }
    }

    private fun streamRangeFromLiveFile(
        socket: Socket,
        out: java.io.OutputStream,
        diskFile: File,
        provider: ProgressiveSourceProvider,
        start: Long,
        end: Long,
        myGen: Long,
        genCounter: AtomicLong,
        isSmallTailProbe: Boolean
    ): Boolean {
        val buf = ByteArray(128 * 1024)
        var pos = start
        var lastHintPos = start

        return try {
            RandomAccessFile(diskFile, "r").use { raf ->
                while (pos <= end && running.get() && !socket.isClosed) {
                    if (!isSmallTailProbe && genCounter.get() != myGen) {
                        // A newer seek superseded this stream — exit immediately!
                        return false
                    }

                    // Periodically push playback cursor forward so torrent piece deadlines track playback
                    if (pos - lastHintPos >= 256L * 1024L) {
                        lastHintPos = pos
                        provider.hintPlaybackOffset(pos, myGen)
                    }

                    var avail = provider.availableContiguousBytesAt(pos)
                    if (avail <= 0L) {
                        provider.hintPlaybackOffset(pos, myGen)
                        val waitStart = System.currentTimeMillis()
                        while (avail <= 0L && running.get() && !socket.isClosed) {
                            if (!isSmallTailProbe && genCounter.get() != myGen) return false
                            if (!provider.isDownloadActive()) {
                                // Download paused/stopped — check once more then end stream gracefully
                                avail = provider.availableContiguousBytesAt(pos)
                                break
                            }
                            if (System.currentTimeMillis() - waitStart > MAX_PIECE_WAIT_MS) {
                                return false
                            }
                            Thread.sleep(45L)
                            avail = provider.availableContiguousBytesAt(pos)
                        }
                        if (avail <= 0L) {
                            // End of currently downloaded bytes while download is paused
                            return false
                        }
                    }

                    val toRead = minOf(buf.size.toLong(), end - pos + 1L, avail).toInt()
                    if (toRead <= 0) break

                    raf.seek(pos)
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 0) {
                        if (!provider.isDownloadActive()) return false
                        Thread.sleep(40L)
                        continue
                    }

                    out.write(buf, 0, read)
                    pos += read
                }
                out.flush()
            }
            pos > end
        } catch (_: SocketException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun readHttpRequestLines(reader: BufferedReader): List<String>? {
        val lines = ArrayList<String>(12)
        var totalChars = 0
        while (totalChars < 16_384 && lines.size < 128) {
            val line = try {
                reader.readLine()
            } catch (_: Throwable) {
                return null
            } ?: return null
            if (line.isEmpty()) {
                return if (lines.isEmpty()) null else lines
            }
            lines.add(line)
            totalChars += line.length + 2
        }
        return null
    }

    private fun writeSimpleError(out: java.io.OutputStream, code: Int, reason: String) {
        runCatching {
            val body = reason.toByteArray(StandardCharsets.UTF_8)
            val hdr = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
            out.write(body)
            out.flush()
        }
    }

    companion object {
        private const val TAG = "ProgWatchProxy"
        private const val MAX_PIECE_WAIT_MS = 25_000L

        internal fun parseHttpRange(rangeHeader: String?, totalLength: Long): Triple<Long, Long, Boolean> {
            if (rangeHeader.isNullOrBlank() || !rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                return Triple(0L, (totalLength - 1L).coerceAtLeast(0L), false)
            }
            val spec = rangeHeader.substringAfter("bytes=").substringBefore(',').trim()
            if (spec.startsWith("-")) {
                val suffix = spec.removePrefix("-").toLongOrNull() ?: return Triple(0L, totalLength - 1L, false)
                val start = (totalLength - suffix).coerceAtLeast(0L)
                return Triple(start, totalLength - 1L, true)
            }
            val parts = spec.split("-")
            val start = parts.getOrNull(0)?.toLongOrNull() ?: 0L
            val end = parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.toLongOrNull()
                ?.coerceAtMost(totalLength - 1L)
                ?: (totalLength - 1L)
            return Triple(start, end, true)
        }

        internal fun mimeTypeForFileName(fileName: String): String {
            return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "avi" -> "video/x-msvideo"
                "ts", "m2ts" -> "video/mp2t"
                "mov" -> "video/quicktime"
                else -> "application/octet-stream"
            }
        }
    }
}
