package com.streamer.android.data.torrent

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed interface TorrentStreamState {
    data object Idle : TorrentStreamState
    data class Connecting(
        val message: String = "Connecting to BitTorrent swarm..."
    ) : TorrentStreamState

    data class Buffering(
        val fileName: String,
        val bufferedPercent: Int,
        val downloadSpeedBps: Long,
        val seeds: Int,
        val peers: Int
    ) : TorrentStreamState

    data class Ready(
        val localHttpUrl: String,
        val fileName: String,
        val fileSizeBytes: Long,
        val downloadSpeedBps: Long,
        val seeds: Int,
        val peers: Int,
        val progressPercent: Int
    ) : TorrentStreamState

    data class Error(val message: String) : TorrentStreamState
}

/**
 * Embedded P2P BitTorrent sequential streaming engine powered by libtorrent4j
 * paired with an in-process HTTP/1.1 206 Partial Content server on 127.0.0.1
 * so Media3 ExoPlayer plays real Torrentio/Comet/MediaFusion torrents smoothly
 * with instant seeking and automatic cache cleanup.
 */
class TorrentStreamingEngine(
    private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpExecutor = Executors.newCachedThreadPool()

    private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
    val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    private val sessionLock = Any()
    private var sessionManager: SessionManager? = null
    private var activeHandle: TorrentHandle? = null
    private var activeTorrentInfo: TorrentInfo? = null
    private var activeVideoFile: File? = null
    private var activeFileOffset: Long = 0L
    private var activeFileLength: Long = 0L
    private var activeFirstPiece: Int = 0
    private var activeLastPiece: Int = 0
    private var activePieceLength: Long = 1L

    private var serverSocket: ServerSocket? = null
    private var serverPort: Int = 0
    private val serverRunning = AtomicBoolean(false)
    private val currentReadOffset = AtomicLong(0L)
    private var streamJob: Job? = null

    private val cacheRoot: File
        get() = File(context.cacheDir, "torrent_stream").apply { mkdirs() }

    fun startTorrentStream(
        infoHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String> = emptyList(),
        displayName: String = "video"
    ) {
        scope.launch {
            stopInternal()
            _state.value = TorrentStreamState.Connecting("جاري الاتصال بشبكة التورنت وجلب البيانات...")

            streamJob = launch {
                try {
                    val sm = ensureSessionStarted()
                    val fullMagnet = buildRichMagnet(infoHash, magnetUri, displayName, extraSources)
                    val workDir = File(cacheRoot, infoHash.lowercase(Locale.US).take(16)).apply {
                        mkdirs()
                    }

                    // Fetch torrent metadata from DHT + Trackers (up to 35s timeout)
                    val metadataBytes = sm.fetchMagnet(fullMagnet, 35, workDir)
                    if (!isActive) return@launch
                    if (metadataBytes == null || metadataBytes.isEmpty()) {
                        _state.value = TorrentStreamState.Error(
                            "لم يتم العثور على مصادر كافية (Peers/Seeds) لهذا الرابط. جرّب رابطاً آخر بعدد سيدرز أعلى."
                        )
                        return@launch
                    }

                    val ti = TorrentInfo.bdecode(metadataBytes)
                    val files = ti.files()
                    val numFiles = files.numFiles()
                    if (numFiles <= 0) {
                        _state.value = TorrentStreamState.Error("ملف التورنت لا يحتوي على ملفات فيديو صالحة.")
                        return@launch
                    }

                    // Select exact fileIdx from Stremio (for TV season packs) or largest video file
                    val chosenIdx = pickTargetVideoFileIndex(ti, fileIdx)
                    val filePath = files.filePath(chosenIdx)
                    val fileOffset = files.fileOffset(chosenIdx)
                    val fileSize = files.fileSize(chosenIdx)
                    val pieceLen = ti.pieceLength().toLong().coerceAtLeast(16_384L)
                    val firstPiece = (fileOffset / pieceLen).toInt().coerceIn(0, ti.numPieces() - 1)
                    val lastPiece = (((fileOffset + fileSize - 1L).coerceAtLeast(fileOffset)) / pieceLen)
                        .toInt()
                        .coerceIn(firstPiece, ti.numPieces() - 1)

                    // Download torrent into workDir
                    sm.download(ti, workDir)

                    // Wait briefly for handle registration
                    var handle: TorrentHandle? = null
                    repeat(25) {
                        handle = sm.find(ti.infoHash())
                        if (handle != null && handle!!.isValid) return@repeat
                        delay(100L)
                    }
                    val validHandle = handle ?: error("Failed to initialize torrent handle")

                    // Inject high-availability public trackers + Stremio sources trackers
                    getAllTrackers(extraSources).forEach { tracker ->
                        runCatching { validHandle.addTracker(AnnounceEntry(tracker)) }
                    }

                    // Set IGNORE on all files except the chosen movie/episode file
                    val filePriorities = Array(numFiles) { idx ->
                        if (idx == chosenIdx) Priority.DEFAULT else Priority.IGNORE
                    }
                    validHandle.prioritizeFiles(filePriorities)

                    activeTorrentInfo = ti
                    activeHandle = validHandle
                    activeVideoFile = File(workDir, filePath)
                    activeFileOffset = fileOffset
                    activeFileLength = fileSize
                    activeFirstPiece = firstPiece
                    activeLastPiece = lastPiece
                    activePieceLength = pieceLen
                    currentReadOffset.set(0L)

                    // Immediately prioritize header pieces + tail pieces (moov atom / MKV cues)
                    prioritizeWindow(validHandle, readByteOffset = 0L)

                    // Start local HTTP 206 Range server
                    val port = ensureHttpServerRunning()
                    val ext = filePath.substringAfterLast('.', "mkv").lowercase(Locale.US)
                    val localUrl = "http://127.0.0.1:$port/stream.$ext"
                    val cleanFileName = File(filePath).name

                    // Wait until initial header + tail (if small) + ~4MB lookahead are ready
                    val headerPiecesNeeded = ((4L * 1024L * 1024L) / pieceLen).toInt().coerceIn(2, 10)
                    val initialEndPiece = (firstPiece + headerPiecesNeeded).coerceAtMost(lastPiece)
                    val totalInitialPieces = (initialEndPiece - firstPiece + 1).coerceAtLeast(1)

                    var readyEmitted = false
                    while (isActive && validHandle.isValid) {
                        val status = validHandle.status()
                        val speedBps = status.downloadPayloadRate().toLong().coerceAtLeast(0L)
                        val seeds = status.numSeeds().coerceAtLeast(0)
                        val peers = status.numPeers().coerceAtLeast(0)
                        val overallPercent = (status.progress() * 100f).toInt().coerceIn(0, 100)

                        prioritizeWindow(validHandle, currentReadOffset.get())

                        if (!readyEmitted) {
                            var haveCount = 0
                            for (p in firstPiece..initialEndPiece) {
                                if (validHandle.havePiece(p)) haveCount++
                            }
                            val haveFirst = validHandle.havePiece(firstPiece)
                            val pct = ((haveCount * 100) / totalInitialPieces).coerceIn(0, 99)

                            if (haveFirst && haveCount >= totalInitialPieces.coerceAtMost(3) &&
                                activeVideoFile?.exists() == true
                            ) {
                                readyEmitted = true
                                _state.value = TorrentStreamState.Ready(
                                    localHttpUrl = localUrl,
                                    fileName = cleanFileName,
                                    fileSizeBytes = fileSize,
                                    downloadSpeedBps = speedBps,
                                    seeds = seeds,
                                    peers = peers,
                                    progressPercent = overallPercent
                                )
                            } else {
                                _state.value = TorrentStreamState.Buffering(
                                    fileName = cleanFileName,
                                    bufferedPercent = pct,
                                    downloadSpeedBps = speedBps,
                                    seeds = seeds,
                                    peers = peers
                                )
                            }
                        } else {
                            _state.value = TorrentStreamState.Ready(
                                localHttpUrl = localUrl,
                                fileName = cleanFileName,
                                fileSizeBytes = fileSize,
                                downloadSpeedBps = speedBps,
                                seeds = seeds,
                                peers = peers,
                                progressPercent = overallPercent
                            )
                        }
                        delay(700L)
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.e(TAG, "Torrent streaming failed", e)
                        _state.value = TorrentStreamState.Error(
                            e.localizedMessage ?: "تعذر تشغيل رابط التورنت. جرّب رابطاً آخر."
                        )
                    }
                }
            }
        }
    }

    fun stopAndCleanup() {
        scope.launch {
            stopInternal()
            _state.value = TorrentStreamState.Idle
        }
    }

    private suspend fun stopInternal() {
        streamJob?.cancelAndJoin()
        streamJob = null
        stopHttpServer()

        val handle = activeHandle
        activeHandle = null
        activeTorrentInfo = null
        activeVideoFile = null

        synchronized(sessionLock) {
            if (handle != null && handle.isValid) {
                runCatching { sessionManager?.remove(handle) }
            }
        }
        cleanupOldCacheDirs()
    }

    private fun ensureSessionStarted(): SessionManager {
        synchronized(sessionLock) {
            val existing = sessionManager
            if (existing != null && existing.isRunning) return existing
            val sm = SessionManager()
            sm.start()
            sessionManager = sm
            return sm
        }
    }

    private fun prioritizeWindow(handle: TorrentHandle, readByteOffset: Long) {
        if (!handle.isValid) return
        val pieceLen = activePieceLength.coerceAtLeast(16_384L)
        val absPos = activeFileOffset + readByteOffset.coerceIn(0L, activeFileLength)
        val currentPiece = (absPos / pieceLen).toInt().coerceIn(activeFirstPiece, activeLastPiece)

        // Prioritize the final 2 pieces for MP4 moov atom / MKV seek cues
        val tailStart = (activeLastPiece - 1).coerceAtLeast(activeFirstPiece)
        for (p in tailStart..activeLastPiece) {
            if (!handle.havePiece(p)) {
                runCatching {
                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                    handle.setPieceDeadline(p, 500)
                }
            }
        }

        // Sliding 32MB lookahead window ahead of playback position
        val lookaheadPieces = ((32L * 1024L * 1024L) / pieceLen).toInt().coerceIn(8, 48)
        val endPiece = (currentPiece + lookaheadPieces).coerceAtMost(activeLastPiece)
        for (p in currentPiece..endPiece) {
            if (handle.havePiece(p)) continue
            val delta = p - currentPiece
            val prio = when {
                delta <= 3 -> Priority.TOP_PRIORITY
                delta <= 10 -> Priority.SIX
                delta <= 22 -> Priority.FIVE
                else -> Priority.DEFAULT
            }
            runCatching {
                handle.piecePriority(p, prio)
                if (delta <= 5) {
                    handle.setPieceDeadline(p, delta * 150)
                }
            }
        }
    }

    private fun ensureHttpServerRunning(): Int {
        if (serverRunning.get() && serverSocket?.isClosed == false && serverPort > 0) {
            return serverPort
        }
        stopHttpServer()
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        serverPort = ss.localPort
        serverRunning.set(true)

        httpExecutor.execute {
            while (serverRunning.get() && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    httpExecutor.execute { handleHttpClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "HTTP accept error", e)
                }
            }
        }
        return serverPort
    }

    private fun stopHttpServer() {
        serverRunning.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverPort = 0
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 30_000
                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                val method = parts.firstOrNull()?.uppercase(Locale.US) ?: "GET"

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }

                val file = activeVideoFile
                val totalLength = activeFileLength
                if (file == null || totalLength <= 0L) {
                    val err = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().write(err.toByteArray())
                    return
                }

                var start = 0L
                var end = totalLength - 1L
                var isPartial = false

                if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                    isPartial = true
                    val spec = rangeHeader.removePrefix("bytes=").substringBefore(",")
                    val dashParts = spec.split("-")
                    val startVal = dashParts.getOrNull(0)?.trim()?.toLongOrNull()
                    val endVal = dashParts.getOrNull(1)?.trim()?.toLongOrNull()
                    if (startVal != null) {
                        start = startVal.coerceIn(0L, totalLength - 1L)
                        end = (endVal ?: (totalLength - 1L)).coerceIn(start, totalLength - 1L)
                    } else if (endVal != null) {
                        start = (totalLength - endVal).coerceIn(0L, totalLength - 1L)
                        end = totalLength - 1L
                    }
                }

                val contentLength = (end - start + 1L).coerceAtLeast(0L)
                val mime = detectVideoMime(file.name)
                val out = client.getOutputStream()

                val headers = buildString {
                    if (isPartial) {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Range: bytes $start-$end/$totalLength\r\n")
                    } else {
                        append("HTTP/1.1 200 OK\r\n")
                    }
                    append("Content-Type: $mime\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $contentLength\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray())
                out.flush()

                if (method == "HEAD") return

                streamByteRangeToOutput(file, start, end, out)
            } catch (_: SocketException) {
                // Client (ExoPlayer) closed connection on seek or stop — expected
            } catch (e: Exception) {
                Log.w(TAG, "Local HTTP stream client error: ${e.message}")
            }
        }
    }

    private fun streamByteRangeToOutput(
        file: File,
        startOffset: Long,
        endOffset: Long,
        out: OutputStream
    ) {
        val handle = activeHandle ?: return
        var pos = startOffset
        currentReadOffset.set(pos)
        prioritizeWindow(handle, pos)

        // Wait up to 15s for disk file to materialize
        var waitTicks = 0
        while (!file.exists() && serverRunning.get() && waitTicks < 150) {
            Thread.sleep(100)
            waitTicks++
        }
        if (!file.exists()) return

        val buffer = ByteArray(64 * 1024)
        RandomAccessFile(file, "r").use { raf ->
            while (pos <= endOffset && serverRunning.get() && handle.isValid) {
                val pieceIdx = ((activeFileOffset + pos) / activePieceLength)
                    .toInt()
                    .coerceIn(activeFirstPiece, activeLastPiece)

                if (!handle.havePiece(pieceIdx)) {
                    currentReadOffset.set(pos)
                    prioritizeWindow(handle, pos)
                    runCatching {
                        handle.piecePriority(pieceIdx, Priority.TOP_PRIORITY)
                        handle.setPieceDeadline(pieceIdx, 0)
                    }
                    var pieceWaits = 0
                    while (!handle.havePiece(pieceIdx) && serverRunning.get() && handle.isValid && pieceWaits < 450) {
                        Thread.sleep(100)
                        pieceWaits++
                    }
                    if (!handle.havePiece(pieceIdx)) return
                }

                // Read up to end of current piece or endOffset
                val pieceEndInFile = ((pieceIdx + 1L) * activePieceLength) - activeFileOffset - 1L
                val safeEnd = minOf(endOffset, pieceEndInFile)
                val toRead = minOf(buffer.size.toLong(), (safeEnd - pos + 1L).coerceAtLeast(1L)).toInt()

                if (raf.length() <= pos) {
                    Thread.sleep(60)
                    continue
                }
                raf.seek(pos)
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) {
                    Thread.sleep(60)
                    continue
                }
                out.write(buffer, 0, read)
                pos += read
                currentReadOffset.set(pos)
            }
            out.flush()
        }
    }

    private fun pickTargetVideoFileIndex(ti: TorrentInfo, requestedFileIdx: Int?): Int {
        val files = ti.files()
        val count = files.numFiles()
        if (requestedFileIdx != null && requestedFileIdx in 0 until count) {
            return requestedFileIdx
        }
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        var bestIdx = 0
        var bestSize = -1L
        for (i in 0 until count) {
            val path = files.filePath(i).lowercase(Locale.US)
            val ext = path.substringAfterLast('.', "")
            val isSample = path.contains("sample") && files.fileSize(i) < 100L * 1024L * 1024L
            val size = files.fileSize(i)
            if (ext in videoExts && !isSample && size > bestSize) {
                bestSize = size
                bestIdx = i
            }
        }
        if (bestSize > 0L) return bestIdx
        // Fallback: largest file overall
        return (0 until count).maxByOrNull { files.fileSize(it) } ?: 0
    }

    private fun cleanupOldCacheDirs() {
        runCatching {
            val root = cacheRoot
            val children = root.listFiles() ?: return
            if (children.size > 2) {
                children.sortedBy { it.lastModified() }
                    .dropLast(1)
                    .forEach { it.deleteRecursively() }
            }
        }
    }

    private fun buildRichMagnet(
        infoHash: String,
        existingMagnet: String?,
        displayName: String,
        extraSources: List<String>
    ): String {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        val encodedName = URLEncoder.encode(displayName.take(80), "UTF-8")
        val trackers = getAllTrackers(extraSources)
        val trackerParams = trackers.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
        return if (!existingMagnet.isNullOrBlank() && existingMagnet.startsWith("magnet:", ignoreCase = true)) {
            if (existingMagnet.contains("&tr=")) existingMagnet else "$existingMagnet$trackerParams"
        } else {
            "magnet:?xt=urn:btih:$cleanHash&dn=$encodedName$trackerParams"
        }
    }

    private fun getAllTrackers(extraSources: List<String>): List<String> {
        val fromSources = extraSources
            .filter { it.startsWith("tracker:", ignoreCase = true) }
            .map { it.substringAfter("tracker:") }
        return (fromSources + PUBLIC_TRACKERS).distinct()
    }

    private fun detectVideoMime(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "ts" -> "video/mp2t"
            else -> "application/octet-stream"
        }
    }

    companion object {
        private const val TAG = "TorrentStreamingEngine"

        private val PUBLIC_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker1.bt.moack.co.kr:80/announce",
            "udp://tracker.tiny-vps.com:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "http://tracker.openbittorrent.com:80/announce",
            "https://tracker.tamersunion.org:443/announce"
        )
    }
}
