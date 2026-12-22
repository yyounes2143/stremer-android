package com.streamer.android.data.nas

import android.util.Log
import com.streamer.android.data.model.SubtitleTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class RegisteredRouterStream(
    val streamUrl: String,
    val sidecarSubtitles: List<SubtitleTrack>,
    val fileSize: Long
)

/**
 * High-Speed Local Loopback HTTP/1.1 Range Streaming Server (`127.0.0.1`).
 *
 * Bridges SMB2/3 & FTP files on the ASUS router HDD directly to libmpv, Media3 ExoPlayer,
 * and sidecar subtitle parsers with:
 * - Strict loopback-only binding (`127.0.0.1`) + 128-bit random per-session token (constant-time verified)
 * - Full HTTP `206 Partial Content` byte-range seeking + `HEAD` support
 * - 12–32 MB heap-bounded RAM sliding ring-buffer prefetch via [BufferedPrefetchRingReader]
 * - Automatic serving of sidecar `.srt` / `.ass` / `.vtt` subtitles from the same HDD folder
 */
class RouterMediaStreamServer(
    private val storageClient: RouterStorageClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workerPool = ThreadPoolExecutor(
        2,
        16,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { r -> Thread(r, "NAS-HTTP-Worker").apply { isDaemon = true } }
    )
    private val secureRandom = SecureRandom()

    private val serverLock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val running = AtomicBoolean(false)
    @Volatile
    private var boundPort: Int = -1

    private class ActiveMediaSession(
        val tokenBytes: ByteArray,
        val reader: BufferedPrefetchRingReader,
        val config: RouterStorageConfig,
        val sidecarFiles: List<RouterFileItem>,
        val subtitleByteCache: ConcurrentHashMap<Int, ByteArray> = ConcurrentHashMap()
    )

    @Volatile
    private var activeSession: ActiveMediaSession? = null
    private var telemetryJob: Job? = null

    private val _streamStats = MutableStateFlow(RouterStreamStats())
    val streamStats: StateFlow<RouterStreamStats> = _streamStats.asStateFlow()

    private fun ensureServerStarted(): Int {
        synchronized(serverLock) {
            if (running.get() && boundPort > 0 && serverSocket?.isClosed == false) {
                return boundPort
            }
            val loopback = InetAddress.getByName("127.0.0.1")
            val ss = ServerSocket(0, 24, loopback)
            serverSocket = ss
            boundPort = ss.localPort
            running.set(true)
            acceptThread = Thread({ acceptLoop(ss) }, "NAS-HTTP-Accept").apply {
                isDaemon = true
                start()
            }
            return boundPort
        }
    }

    suspend fun startMediaStream(
        config: RouterStorageConfig,
        videoItem: RouterFileItem,
        sidecarSubtitleItems: List<RouterFileItem> = emptyList()
    ): Result<RegisteredRouterStream> = withContext(Dispatchers.IO) {
        runCatching {
            val port = ensureServerStarted()
            val randomAccess = storageClient.openRandomAccessFile(config, videoItem)
            // Release old ring buffer BEFORE allocating the new 12-32 MB array to prevent 2x heap spikes
            telemetryJob?.cancel()
            telemetryJob = null
            val previous = activeSession
            activeSession = null
            previous?.subtitleByteCache?.clear()
            previous?.reader?.close()

            val ringReader = try {
                BufferedPrefetchRingReader(
                    source = randomAccess,
                    bufferSizeMb = config.bufferSizeMb,
                    turboPrefetch = config.turboPrefetch
                )
            } catch (t: Throwable) {
                runCatching { randomAccess.close() }
                throw t
            }

            val tokenHex = generateRandomTokenHex()
            val newSession = ActiveMediaSession(
                tokenBytes = tokenHex.toByteArray(Charsets.US_ASCII),
                reader = ringReader,
                config = config,
                sidecarFiles = sidecarSubtitleItems
            )

            activeSession = newSession

            startTelemetryPolling(ringReader)

            val encodedName = URLEncoder.encode(videoItem.name, "UTF-8").replace("+", "%20")
            val videoUrl = "http://127.0.0.1:$port/nas/$tokenHex/video/$encodedName"

            val subtitleTracks = sidecarSubtitleItems.mapIndexed { idx, subItem ->
                val encodedSub = URLEncoder.encode(subItem.name, "UTF-8").replace("+", "%20")
                val subUrl = "http://127.0.0.1:$port/nas/$tokenHex/sub/$idx/$encodedSub"
                val lower = subItem.name.lowercase(Locale.US)
                val isArabic = lower.contains(".ar.") || lower.contains(".ara.") ||
                    lower.contains("arabic") || lower.contains("عرب") ||
                    subItem.name.any { it in '\u0600'..'\u06FF' }
                val langCode = when {
                    isArabic -> "ara"
                    lower.contains(".en.") || lower.contains(".eng.") || lower.contains("english") -> "eng"
                    lower.contains(".fr.") || lower.contains(".fre.") || lower.contains("french") -> "fre"
                    else -> "und"
                }
                val langName = when (langCode) {
                    "ara" -> "العربية • ${subItem.extension.uppercase(Locale.US)}"
                    "eng" -> "English • ${subItem.extension.uppercase(Locale.US)}"
                    "fre" -> "Français • ${subItem.extension.uppercase(Locale.US)}"
                    else -> subItem.name.take(36)
                }
                SubtitleTrack(
                    id = "nas_sub_${tokenHex.take(8)}_$idx",
                    languageCode = langCode,
                    languageName = langName,
                    url = subUrl,
                    providerName = "ASUS HDD (${config.protocol.key})",
                    isArabic = isArabic,
                    isLocalFile = false
                )
            }

            RegisteredRouterStream(
                streamUrl = videoUrl,
                sidecarSubtitles = subtitleTracks,
                fileSize = ringReader.fileSize
            )
        }
    }

    fun stopActiveMedia() {
        telemetryJob?.cancel()
        telemetryJob = null
        val prev = activeSession
        activeSession = null
        runCatching { prev?.reader?.close() }
        _streamStats.value = RouterStreamStats(isActive = false)
    }

    fun shutdown() {
        stopActiveMedia()
        synchronized(serverLock) {
            running.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
            boundPort = -1
        }
    }

    private fun startTelemetryPolling(reader: BufferedPrefetchRingReader) {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (isActive) {
                val stats = reader.snapshotStats()
                _streamStats.value = stats
                if (!stats.isActive) break
                delay(450L)
            }
        }
    }

    private fun generateRandomTokenHex(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { b -> "%02x".format(b) }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            try {
                val client = ss.accept()
                runCatching {
                    client.tcpNoDelay = true
                    client.sendBufferSize = 1024 * 1024
                    client.soTimeout = 30_000
                }
                try {
                    workerPool.execute { handleClientSocket(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { writeSimpleError(client.getOutputStream(), 503, "Server Busy") }
                    runCatching { client.close() }
                }
            } catch (e: IOException) {
                if (running.get()) {
                    Log.w(TAG, "Accept error: ${e.message}")
                }
                break
            }
        }
    }

    private fun handleClientSocket(socket: Socket) {
        socket.use { sock ->
            val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
            // Write directly to the loopback socket OutputStream (NO 256 KB BufferedOutputStream!)
            // so every 64 KB initial probe/header chunk reaches libmpv/ExoPlayer with < 1 ms latency.
            val output = sock.getOutputStream()

            while (running.get() && !sock.isClosed) {
                val requestLine = try {
                    readHttpLine(input)
                } catch (_: IOException) {
                    null
                } ?: return

                if (requestLine.isEmpty()) continue
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimpleError(output, 400, "Bad Request")
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                val rawPath = parts[1].substringBefore('?')

                val headers = HashMap<String, String>()
                while (true) {
                    val line = try {
                        readHttpLine(input)
                    } catch (_: IOException) {
                        null
                    } ?: return
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                            line.substring(colon + 1).trim()
                    }
                }

                val clientWantsClose = headers["connection"]?.equals("close", ignoreCase = true) == true

                if (method != "GET" && method != "HEAD") {
                    writeSimpleError(output, 405, "Method Not Allowed")
                    return
                }

                // Expected path: /nas/<token>/video/<name> OR /nas/<token>/sub/<idx>/<name>
                val segments = rawPath.split('/').filter { it.isNotEmpty() }
                if (segments.size < 4 || segments[0] != "nas") {
                    writeSimpleError(output, 404, "Not Found")
                    return
                }

                val session = activeSession
                if (session == null) {
                    writeSimpleError(output, 404, "No Active Stream")
                    return
                }

                val providedToken = segments[1].toByteArray(Charsets.US_ASCII)
                if (!MessageDigest.isEqual(session.tokenBytes, providedToken)) {
                    writeSimpleError(output, 403, "Forbidden")
                    return
                }

                val keepAliveOk = when (segments[2]) {
                    "video" -> serveVideoRequest(session, method, headers["range"], output, !clientWantsClose)
                    "sub" -> {
                        val idx = segments[3].toIntOrNull()
                        if (idx == null || idx !in session.sidecarFiles.indices) {
                            writeSimpleError(output, 404, "Subtitle Not Found")
                            false
                        } else {
                            serveSubtitleRequest(session, idx, method, output, !clientWantsClose)
                        }
                    }
                    else -> {
                        writeSimpleError(output, 404, "Not Found")
                        false
                    }
                }

                if (!keepAliveOk || clientWantsClose) return
            }
        }
    }

    private fun serveVideoRequest(
        session: ActiveMediaSession,
        method: String,
        rangeHeader: String?,
        output: OutputStream,
        allowKeepAlive: Boolean
    ): Boolean {
        val reader = session.reader
        val totalSize = reader.fileSize
        if (totalSize <= 0L) {
            writeSimpleError(output, 500, "Unknown File Size")
            return false
        }

        val mimeType = RouterPathUtils.guessMimeType(reader.fileName)
        var rangeStart = 0L
        var rangeEnd = totalSize - 1L
        var isPartial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            val spec = rangeHeader.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startPart = spec.substring(0, dash).trim()
                val endPart = spec.substring(dash + 1).trim()
                if (startPart.isEmpty() && endPart.isNotEmpty()) {
                    val suffix = endPart.toLongOrNull() ?: 0L
                    rangeStart = (totalSize - suffix).coerceAtLeast(0L)
                    rangeEnd = totalSize - 1L
                } else {
                    rangeStart = startPart.toLongOrNull() ?: 0L
                    rangeEnd = if (endPart.isNotEmpty()) {
                        (endPart.toLongOrNull() ?: (totalSize - 1L)).coerceAtMost(totalSize - 1L)
                    } else {
                        totalSize - 1L
                    }
                }
                isPartial = true
            }
        }

        if (rangeStart < 0L || rangeStart >= totalSize || rangeEnd < rangeStart) {
            val resp = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                append("Content-Range: bytes */$totalSize\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.flush()
            return false
        }

        val contentLength = (rangeEnd - rangeStart) + 1L
        val connectionHeader = if (allowKeepAlive) "keep-alive" else "close"
        val headerBuilder = StringBuilder(288)
        if (isPartial) {
            headerBuilder.append("HTTP/1.1 206 Partial Content\r\n")
            headerBuilder.append("Content-Range: bytes $rangeStart-$rangeEnd/$totalSize\r\n")
        } else {
            headerBuilder.append("HTTP/1.1 200 OK\r\n")
        }
        headerBuilder.append("Content-Type: $mimeType\r\n")
        headerBuilder.append("Accept-Ranges: bytes\r\n")
        headerBuilder.append("Content-Length: $contentLength\r\n")
        headerBuilder.append("Cache-Control: no-store\r\n")
        headerBuilder.append("Connection: $connectionHeader\r\n")
        if (allowKeepAlive) {
            headerBuilder.append("Keep-Alive: timeout=30, max=200\r\n")
        }
        headerBuilder.append("\r\n")

        output.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
        output.flush()

        if (method == "HEAD") return allowKeepAlive

        val sendBuf = ByteArray(STREAM_WRITE_CHUNK_BYTES)
        var cursor = rangeStart
        var remaining = contentLength
        var sentInResponse = 0L
        return try {
            while (remaining > 0L) {
                val maxChunk = if (sentInResponse < INITIAL_FAST_FLUSH_WINDOW_BYTES) {
                    INITIAL_WRITE_CHUNK_BYTES
                } else {
                    sendBuf.size
                }
                val toRead = minOf(maxChunk.toLong(), remaining).toInt()
                val read = reader.read(cursor, sendBuf, 0, toRead)
                if (read <= 0) break
                output.write(sendBuf, 0, read)
                output.flush()
                cursor += read
                remaining -= read
                sentInResponse += read
            }
            allowKeepAlive && remaining == 0L
        } catch (_: IOException) {
            // Expected when MPV/ExoPlayer closes an old Range socket upon seeking
            false
        }
    }

    private fun serveSubtitleRequest(
        session: ActiveMediaSession,
        subIdx: Int,
        method: String,
        output: OutputStream,
        allowKeepAlive: Boolean
    ): Boolean {
        val subItem = session.sidecarFiles[subIdx]
        val bytes = session.subtitleByteCache[subIdx] ?: run {
            val fetched = kotlinx.coroutines.runBlocking {
                storageClient.readSmallFileBytes(
                    config = session.config,
                    relativePath = subItem.fullPath,
                    shareNameOverride = subItem.shareName
                ).getOrNull()
            }
            if (fetched != null) {
                session.subtitleByteCache[subIdx] = fetched
            }
            fetched
        }

        if (bytes == null) {
            writeSimpleError(output, 502, "Failed to read subtitle from router")
            return false
        }

        val mime = RouterPathUtils.guessMimeType(subItem.name)
        val connectionHeader = if (allowKeepAlive) "keep-alive" else "close"
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: $connectionHeader\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        if (method != "HEAD") {
            output.write(bytes)
        }
        output.flush()
        return allowKeepAlive
    }

    private fun writeSimpleError(output: OutputStream, code: Int, message: String) {
        runCatching {
            val body = message.toByteArray(Charsets.UTF_8)
            val resp = "HTTP/1.1 $code $message\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }

    private fun readHttpLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(128)
        while (sb.length < 4096) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    companion object {
        private const val TAG = "RouterMediaStreamServer"
        private const val INITIAL_WRITE_CHUNK_BYTES = 64 * 1024
        private const val INITIAL_FAST_FLUSH_WINDOW_BYTES = 256L * 1024L
        private const val STREAM_WRITE_CHUNK_BYTES = 256 * 1024
    }
}
