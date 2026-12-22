package com.streamer.android.data.download

import android.util.Log
import com.streamer.android.data.nas.FtpResumeMismatchException
import com.streamer.android.data.nas.RemoteRangeSerializer
import com.streamer.android.data.nas.RouterDownloadPathBuilder
import com.streamer.android.data.nas.RouterRemoteWriteTarget
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class RouterTransferProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val seeds: Int = 0,
    val peers: Int = 0,
    val activeConnections: Int = 1,
    val isWaitingForNetwork: Boolean = false
)

data class RouterTransferResult(
    val totalBytes: Long,
    val finalRelativePath: String,
    val resolvedFileName: String
)

/**
 * Zero-Phone-Storage Direct-to-HDD Transfer Engine.
 *
 * Streams HTTP direct links, Debrid links, and BitTorrent files (via RAM-only Webtor-Core/TorrServer)
 * directly through a strictly bounded RAM pipeline (<= 12 MB RAM, 0 bytes written to phone disk)
 * straight into the user's Router HDD over SMB 2/3 or FTP/FTPS.
 *
 * Acceleration modes:
 * 1. HTTP / Debrid -> SMB 2/3: Parallel multi-connection HTTP workers (up to 5x) feeding a
 *    bounded RAM channel drained by a dedicated single SMB2/3 positional writer, with Room-backed
 *    interval resume (`RemoteRangeSerializer`).
 * 2. HTTP / Debrid -> FTP / FTPS: Ordered 4-chunk parallel HTTP prefetcher (8 MB bounded RAM)
 *    piped in strict byte order straight into FTP `STOR`/`APPE` sequential upload.
 * 3. Torrent -> SMB 2/3 or FTP / FTPS: RAM-only Webtor-Core/TorrServer HTTP Range stream piped
 *    through a bounded 8 MB RAM producer-consumer channel directly to the Router HDD, with
 *    guaranteed `dropTorrent()` RAM cleanup on finish, pause, or cancel.
 */
class RouterDirectDownloadEngine(
    private val okHttpClient: OkHttpClient,
    private val torrServerClient: TorrServerClient
) {
    private val transferClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private data class HttpProbeInfo(
        val finalUrl: String,
        val totalBytes: Long,
        val supportsRange: Boolean
    )

    private data class RamWriteSlice(
        val offset: Long,
        val data: ByteArray,
        val length: Int
    )

    private data class RamSequentialChunk(
        val data: ByteArray,
        val length: Int
    )

    suspend fun downloadHttpDirectToRouter(
        initialUrl: String,
        target: RouterRemoteWriteTarget,
        existingRangesJson: String?,
        desiredConnections: Int = DEFAULT_SMB_WORKERS,
        isNetworkAvailable: () -> Boolean,
        onRefreshUrl: (suspend () -> String?)? = null,
        onRangesUpdated: (suspend (rangesJson: String?, downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
        onProgress: suspend (RouterTransferProgress) -> Unit
    ): RouterTransferResult = withContext(Dispatchers.IO) {
        val probe = probeHttpSource(initialUrl)
        target.ensureParentDirs()

        val totalBytes = probe.totalBytes
        val useSmbMulti = target.supportsPositionalWrite &&
            probe.supportsRange &&
            totalBytes >= MULTI_SEGMENT_MIN_BYTES &&
            desiredConnections > 1

        val useFtpPrefetch = !target.supportsPositionalWrite &&
            probe.supportsRange &&
            totalBytes >= MULTI_SEGMENT_MIN_BYTES

        val finalSize = when {
            useSmbMulti -> runSmbMultiConnectionHttp(
                initialUrl = probe.finalUrl,
                totalBytes = totalBytes,
                target = target,
                existingRangesJson = existingRangesJson,
                workerCount = desiredConnections.coerceIn(2, MAX_SMB_WORKERS),
                isNetworkAvailable = isNetworkAvailable,
                onRefreshUrl = onRefreshUrl,
                onRangesUpdated = onRangesUpdated,
                onProgress = onProgress
            )
            useFtpPrefetch -> runFtpOrderedPrefetchHttp(
                initialUrl = probe.finalUrl,
                totalBytes = totalBytes,
                target = target,
                isNetworkAvailable = isNetworkAvailable,
                onRefreshUrl = onRefreshUrl,
                onProgress = onProgress
            )
            else -> runSequentialPipedHttp(
                initialUrl = probe.finalUrl,
                hintedTotalBytes = totalBytes,
                supportsRange = probe.supportsRange,
                target = target,
                isNetworkAvailable = isNetworkAvailable,
                onRefreshUrl = onRefreshUrl,
                onProgress = onProgress
            )
        }

        target.commitAtomicRename()
        RouterTransferResult(
            totalBytes = finalSize,
            finalRelativePath = target.finalRelativePath,
            resolvedFileName = target.finalRelativePath.substringAfterLast('/')
        )
    }

    /**
     * Streams a torrent file (movie, episode, or specific file inside a season pack)
     * directly from RAM-only Webtor-Core / TorrServer into the Router HDD with 0 bytes on phone storage.
     */
    suspend fun downloadTorrentDirectToRouter(
        torrServerBaseUrl: String,
        infoHash: String,
        magnetUrl: String?,
        extraSources: List<String>,
        requestedFileIdx: Int?,
        displayName: String,
        isNetworkAvailable: () -> Boolean,
        targetFactory: suspend (resolvedFileName: String, totalBytes: Long) -> RouterRemoteWriteTarget,
        onProgress: suspend (RouterTransferProgress) -> Unit
    ): RouterTransferResult = withContext(Dispatchers.IO) {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        val cachedBytes = com.streamer.android.data.torrent.TorrentFileCacheStore.getCachedBytes(cleanHash)
        val cachedRecord = if (cachedBytes != null) {
            com.streamer.android.data.torrent.TorrentFileCacheStore.getCachedSummary(cleanHash)
        } else null

        val enrichedSources = if (cachedRecord != null && cachedRecord.trackerUrls.isNotEmpty()) {
            extraSources + cachedRecord.trackerUrls.map { "tracker:$it" }
        } else {
            extraSources
        }
        val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
            infoHash = cleanHash,
            existingMagnet = magnetUrl,
            displayName = displayName,
            extraSources = enrichedSources
        )

        val added = torrServerClient.addTorrentPreferringFile(
            rawBaseUrl = torrServerBaseUrl,
            magnetOrHash = richMagnet,
            torrentBytes = cachedBytes,
            title = displayName
        ).getOrThrow()

        val effectiveHash = added.hash.ifBlank { cleanHash }
        try {
            val cachedTargetVideo = cachedRecord?.selectTargetVideo(
                preferredFileIdx = requestedFileIdx,
                filenameHint = displayName
            )
            var info = added
            var ticks = 0
            val maxTicks = if (cachedTargetVideo != null) 4 else 350
            while (info.files.isEmpty() && ticks < maxTicks && isActive) {
                delay(100L)
                torrServerClient.getTorrentStats(torrServerBaseUrl, effectiveHash)?.let { info = it }
                ticks++
            }
            val chosenFile = torrServerClient.selectBestVideoFile(info.files, requestedFileIdx)
            if (chosenFile == null && cachedTargetVideo == null) {
                error("تعذر جلب قائمة ملفات التورنت (لم تتصل مصادر كافية بعد).")
            }

            val chosenOneBasedIdx = chosenFile?.id ?: (cachedTargetVideo!!.fileIdx + 1)
            val resolvedFileName = chosenFile?.path?.let { File(it).name }?.takeIf { it.isNotBlank() }
                ?: cachedTargetVideo?.fileName?.takeIf { it.isNotBlank() }
                ?: "$displayName.mkv"
            val totalLength = (chosenFile?.length ?: cachedTargetVideo?.length ?: 0L).coerceAtLeast(0L)
            val streamUrl = torrServerClient.buildStreamUrl(
                rawBaseUrl = torrServerBaseUrl,
                infoHashOrMagnet = effectiveHash,
                fileIndex1Based = chosenOneBasedIdx,
                fileName = resolvedFileName,
                downloadMode = true
            )

            val target = targetFactory(resolvedFileName, totalLength)
            target.ensureParentDirs()

            val latestSeeds = AtomicInteger(info.connectedSeeders)
            val latestPeers = AtomicInteger(info.activePeers.coerceAtLeast(info.totalPeers))

            var finalBytes = 0L
            coroutineScope {
                val statsJob = launch {
                    while (isActive) {
                        delay(1_200L)
                        torrServerClient.getTorrentStats(torrServerBaseUrl, effectiveHash)?.let { st ->
                            latestSeeds.set(st.connectedSeeders)
                            latestPeers.set(st.activePeers.coerceAtLeast(st.totalPeers))
                        }
                    }
                }
                try {
                    finalBytes = streamSequentialToTarget(
                        streamUrlProvider = { streamUrl },
                        hintedTotalBytes = totalLength,
                        supportsRange = true,
                        target = target,
                        isNetworkAvailable = isNetworkAvailable,
                        onRefreshUrl = null,
                        seedsProvider = { latestSeeds.get() },
                        peersProvider = { latestPeers.get() },
                        onProgress = onProgress
                    )
                } finally {
                    statsJob.cancel()
                }
            }

            target.commitAtomicRename()
            RouterTransferResult(
                totalBytes = finalBytes.coerceAtLeast(totalLength),
                finalRelativePath = target.finalRelativePath,
                resolvedFileName = target.finalRelativePath.substringAfterLast('/')
            )
        } finally {
            withContext(NonCancellable) {
                runCatching { torrServerClient.dropTorrent(torrServerBaseUrl, effectiveHash) }
            }
        }
    }

    private fun probeHttpSource(url: String): HttpProbeInfo {
        // Lightweight GET bytes=0-0 probe avoids HEAD 405 rejections and resolves final CDN URL
        val rangeReq = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-0")
            .get()
            .build()

        runCatching {
            transferClient.newCall(rangeReq).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                if (resp.code == 206) {
                    val contentRange = resp.header("Content-Range").orEmpty()
                    val total = contentRange.substringAfter('/', "").trim().toLongOrNull() ?: 0L
                    return HttpProbeInfo(
                        finalUrl = finalUrl,
                        totalBytes = total.coerceAtLeast(0L),
                        supportsRange = total > 0L
                    )
                }
                if (resp.isSuccessful) {
                    val total = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                    val acceptsRanges = resp.header("Accept-Ranges")
                        ?.contains("bytes", ignoreCase = true) == true
                    return HttpProbeInfo(
                        finalUrl = finalUrl,
                        totalBytes = total.coerceAtLeast(0L),
                        supportsRange = acceptsRanges && total > 0L
                    )
                }
            }
        }

        // Fallback HEAD probe
        val headReq = Request.Builder().url(url).head().build()
        return runCatching {
            transferClient.newCall(headReq).execute().use { resp ->
                val total = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                val acceptsRanges = resp.header("Accept-Ranges")
                    ?.contains("bytes", ignoreCase = true) == true
                HttpProbeInfo(
                    finalUrl = resp.request.url.toString(),
                    totalBytes = total.coerceAtLeast(0L),
                    supportsRange = acceptsRanges && total > 0L
                )
            }
        }.getOrDefault(HttpProbeInfo(finalUrl = url, totalBytes = 0L, supportsRange = false))
    }

    /**
     * Mode 1: Parallel multi-connection HTTP workers feeding a bounded RAM channel
     * drained by a single SMB 2/3 positional writer coroutine (0 MB phone storage).
     */
    private suspend fun runSmbMultiConnectionHttp(
        initialUrl: String,
        totalBytes: Long,
        target: RouterRemoteWriteTarget,
        existingRangesJson: String?,
        workerCount: Int,
        isNetworkAvailable: () -> Boolean,
        onRefreshUrl: (suspend () -> String?)?,
        onRangesUpdated: (suspend (rangesJson: String?, downloadedBytes: Long, totalBytes: Long) -> Unit)?,
        onProgress: suspend (RouterTransferProgress) -> Unit
    ): Long {
        val existingPartSize = target.getExistingPartSize()
        val initialCompleted = if (existingPartSize > 0L) {
            RemoteRangeSerializer.decode(existingRangesJson)
        } else {
            emptyList()
        }

        val missing = RemoteRangeSerializer.missingRanges(initialCompleted, totalBytes)
        if (missing.isEmpty()) {
            onProgress(
                RouterTransferProgress(
                    downloadedBytes = totalBytes,
                    totalBytes = totalBytes,
                    speedBps = 0L,
                    activeConnections = 0
                )
            )
            return totalBytes
        }

        val sliceSize = if (totalBytes >= 256L * 1024L * 1024L) {
            SMB_LARGE_SLICE_BYTES
        } else {
            SMB_STANDARD_SLICE_BYTES
        }

        val sliceList = ArrayList<RemoteRangeSerializer.ByteRange>()
        for (gap in missing) {
            var cur = gap.start
            while (cur < gap.endExclusive) {
                val end = minOf(cur + sliceSize, gap.endExclusive)
                sliceList.add(RemoteRangeSerializer.ByteRange(cur, end))
                cur = end
            }
        }

        val activeUrl = AtomicReference(initialUrl)
        val refreshMutex = Mutex()
        val completedRanges = initialCompleted.toMutableList()
        val writtenBytes = AtomicLong(RemoteRangeSerializer.totalCoveredBytes(completedRanges))

        val taskChannel = Channel<RemoteRangeSerializer.ByteRange>(capacity = Channel.UNLIMITED)
        sliceList.forEach { taskChannel.trySend(it) }
        taskChannel.close()

        // Strictly bounded RAM queue: max 6 slices * 1-2 MB = 6-12 MB RAM ceiling
        val writeChannel = Channel<RamWriteSlice>(capacity = SMB_RAM_QUEUE_CAPACITY)
        val sliceBufferPool = Channel<ByteArray>(capacity = SMB_RAM_QUEUE_CAPACITY)

        try {
            coroutineScope {
                val writerJob = launch(Dispatchers.IO) {
                    var lastEmitMs = System.currentTimeMillis()
                    var lastPersistMs = lastEmitMs
                    var bytesSinceEmit = 0L

                    target.openPositionalWriter().use { writer ->
                        try {
                            for (slice in writeChannel) {
                                writer.writeAt(slice.offset, slice.data, 0, slice.length)
                                sliceBufferPool.trySend(slice.data)
                                completedRanges.add(
                                    RemoteRangeSerializer.ByteRange(
                                        slice.offset,
                                        slice.offset + slice.length
                                    )
                                )
                                val merged = RemoteRangeSerializer.merge(completedRanges)
                                completedRanges.clear()
                                completedRanges.addAll(merged)

                                val totalDone = merged.sumOf { it.length }
                                writtenBytes.set(totalDone)
                                bytesSinceEmit += slice.length

                                val now = System.currentTimeMillis()
                                val dt = now - lastEmitMs
                                if (dt >= 450L) {
                                    val speed = (bytesSinceEmit * 1000L) / dt.coerceAtLeast(1L)
                                    onProgress(
                                        RouterTransferProgress(
                                            downloadedBytes = totalDone.coerceAtMost(totalBytes),
                                            totalBytes = totalBytes,
                                            speedBps = speed,
                                            activeConnections = workerCount
                                        )
                                    )
                                    lastEmitMs = now
                                    bytesSinceEmit = 0L
                                }
                                if (now - lastPersistMs >= 2_000L) {
                                    onRangesUpdated?.invoke(
                                        RemoteRangeSerializer.encode(completedRanges),
                                        totalDone.coerceAtMost(totalBytes),
                                        totalBytes
                                    )
                                    lastPersistMs = now
                                }
                            }
                            writer.flush()
                        } finally {
                            withContext(NonCancellable) {
                                val done = completedRanges.sumOf { it.length }
                                onRangesUpdated?.invoke(
                                    RemoteRangeSerializer.encode(completedRanges),
                                    done.coerceAtMost(totalBytes),
                                    totalBytes
                                )
                            }
                        }
                    }
                }

                val workers = List(workerCount.coerceAtMost(sliceList.size.coerceAtLeast(1))) {
                    launch(Dispatchers.IO) {
                        for (range in taskChannel) {
                            val bytes = fetchExactRangeWithRetry(
                                urlRef = activeUrl,
                                start = range.start,
                                endExclusive = range.endExclusive,
                                isNetworkAvailable = isNetworkAvailable,
                                refreshMutex = refreshMutex,
                                onRefreshUrl = onRefreshUrl,
                                bufferPool = sliceBufferPool,
                                onWaitingNetwork = {
                                    onProgress(
                                        RouterTransferProgress(
                                            downloadedBytes = writtenBytes.get().coerceAtMost(totalBytes),
                                            totalBytes = totalBytes,
                                            speedBps = 0L,
                                            activeConnections = 0,
                                            isWaitingForNetwork = true
                                        )
                                    )
                                }
                            )
                            writeChannel.send(RamWriteSlice(range.start, bytes, bytes.size))
                        }
                    }
                }

                workers.forEach { it.join() }
                writeChannel.close()
                writerJob.join()
            }
        } catch (t: Throwable) {
            writeChannel.close(t)
            throw t
        } finally {
            sliceBufferPool.close()
        }

        val verified = completedRanges.sumOf { it.length }
        if (verified < totalBytes) {
            throw IOException("لم تكتمل جميع الأجزاء على القرص ($verified / $totalBytes بايت).")
        }

        onProgress(
            RouterTransferProgress(
                downloadedBytes = totalBytes,
                totalBytes = totalBytes,
                speedBps = 0L,
                activeConnections = 0
            )
        )
        return totalBytes
    }

    /**
     * Mode 2: Ordered multi-connection HTTP prefetcher (strictly bounded <= 8 MB RAM)
     * piped in exact sequential order into an FTP/FTPS `STOR`/`APPE` stream.
     */
    private suspend fun runFtpOrderedPrefetchHttp(
        initialUrl: String,
        totalBytes: Long,
        target: RouterRemoteWriteTarget,
        isNetworkAvailable: () -> Boolean,
        onRefreshUrl: (suspend () -> String?)?,
        onProgress: suspend (RouterTransferProgress) -> Unit
    ): Long {
        val activeUrl = AtomicReference(initialUrl)
        val refreshMutex = Mutex()
        var resumeOffset = target.getExistingPartSize().coerceAtLeast(0L)
        if (resumeOffset > totalBytes) {
            runCatching { target.deletePartFile() }
            resumeOffset = 0L
        }
        if (resumeOffset == totalBytes && totalBytes > 0L) {
            onProgress(RouterTransferProgress(totalBytes, totalBytes, 0L, activeConnections = 0))
            return totalBytes
        }

        var attempts = 0
        val maxAttempts = 8
        while (resumeOffset < totalBytes) {
            while (!isNetworkAvailable()) {
                onProgress(
                    RouterTransferProgress(
                        downloadedBytes = resumeOffset,
                        totalBytes = totalBytes,
                        speedBps = 0L,
                        activeConnections = 0,
                        isWaitingForNetwork = true
                    )
                )
                delay(1_200L)
            }

            val attemptErr = runCatching {
                val outStream = try {
                    target.openSequentialWriter(resumeOffset)
                } catch (_: FtpResumeMismatchException) {
                    resumeOffset = 0L
                    target.openSequentialWriter(0L)
                }

                outStream.use { out ->
                    val ftpBufferPool = Channel<ByteArray>(capacity = FTP_PREFETCH_WINDOW)
                    try {
                        coroutineScope {
                            val window = ArrayDeque<Deferred<ByteArray>>(FTP_PREFETCH_WINDOW)
                            var nextFetch = resumeOffset
                            var lastEmitMs = System.currentTimeMillis()
                            var bytesSinceEmit = 0L

                            fun scheduleNextIfAvailable() {
                                while (window.size < FTP_PREFETCH_WINDOW && nextFetch < totalBytes) {
                                    val sliceStart = nextFetch
                                    val sliceEnd = minOf(sliceStart + FTP_PREFETCH_SLICE_BYTES, totalBytes)
                                    nextFetch = sliceEnd
                                    val job = async(Dispatchers.IO) {
                                        fetchExactRangeWithRetry(
                                            urlRef = activeUrl,
                                            start = sliceStart,
                                            endExclusive = sliceEnd,
                                            isNetworkAvailable = isNetworkAvailable,
                                            refreshMutex = refreshMutex,
                                            onRefreshUrl = onRefreshUrl,
                                            bufferPool = ftpBufferPool,
                                            onWaitingNetwork = {
                                                onProgress(
                                                    RouterTransferProgress(
                                                        downloadedBytes = resumeOffset,
                                                        totalBytes = totalBytes,
                                                        speedBps = 0L,
                                                        activeConnections = 0,
                                                        isWaitingForNetwork = true
                                                    )
                                                )
                                            }
                                        )
                                    }
                                    window.addLast(job)
                                }
                            }

                            scheduleNextIfAvailable()
                            while (window.isNotEmpty() && isActive) {
                                val chunk = window.removeFirst().await()
                                scheduleNextIfAvailable()
                                out.write(chunk)
                                ftpBufferPool.trySend(chunk)
                                resumeOffset += chunk.size
                                bytesSinceEmit += chunk.size
                                val now = System.currentTimeMillis()
                                val dt = now - lastEmitMs
                                if (dt >= 450L) {
                                    val speed = (bytesSinceEmit * 1000L) / dt.coerceAtLeast(1L)
                                    onProgress(
                                        RouterTransferProgress(
                                            downloadedBytes = resumeOffset.coerceAtMost(totalBytes),
                                            totalBytes = totalBytes,
                                            speedBps = speed,
                                            activeConnections = FTP_PREFETCH_WINDOW
                                        )
                                    )
                                    lastEmitMs = now
                                    bytesSinceEmit = 0L
                                }
                            }
                            out.flush()
                        }
                    } finally {
                        ftpBufferPool.close()
                    }
                }
            }.exceptionOrNull()

            if (attemptErr == null) {
                break
            }
            if (attemptErr is CancellationException) throw attemptErr
            // Fatal errors like FAT32 4GB limit or permission denied shouldn't spin retries
            val msg = attemptErr.message.orEmpty()
            if (msg.contains("FAT32") || msg.contains("للقراءة فقط") || msg.contains("مساحة كافية")) {
                throw attemptErr
            }
            attempts++
            Log.w(TAG, "FTP ordered prefetch retry $attempts/$maxAttempts at $resumeOffset: $msg")
            if (attempts >= maxAttempts) throw attemptErr
            delay(1_200L * attempts.coerceAtMost(4))
            // Sync exact persisted size on router HDD before resuming via APPE
            resumeOffset = target.getExistingPartSize().coerceIn(0L, totalBytes)
        }

        onProgress(RouterTransferProgress(totalBytes, totalBytes, 0L, activeConnections = 0))
        return totalBytes
    }

    /**
     * Mode 3 / Fallback: Single-stream producer-consumer bounded RAM pipe directly to Router HDD.
     * Used for Torrent streams (via Webtor-Core/TorrServer) and non-Range HTTP servers.
     */
    private suspend fun runSequentialPipedHttp(
        initialUrl: String,
        hintedTotalBytes: Long,
        supportsRange: Boolean,
        target: RouterRemoteWriteTarget,
        isNetworkAvailable: () -> Boolean,
        onRefreshUrl: (suspend () -> String?)?,
        onProgress: suspend (RouterTransferProgress) -> Unit
    ): Long {
        val activeUrl = AtomicReference(initialUrl)
        return streamSequentialToTarget(
            streamUrlProvider = { activeUrl.get() },
            hintedTotalBytes = hintedTotalBytes,
            supportsRange = supportsRange,
            target = target,
            isNetworkAvailable = isNetworkAvailable,
            onRefreshUrl = {
                val refreshed = onRefreshUrl?.invoke()
                if (!refreshed.isNullOrBlank()) {
                    activeUrl.set(refreshed)
                    refreshed
                } else null
            },
            seedsProvider = { 0 },
            peersProvider = { 0 },
            onProgress = onProgress
        )
    }

    private suspend fun streamSequentialToTarget(
        streamUrlProvider: () -> String,
        hintedTotalBytes: Long,
        supportsRange: Boolean,
        target: RouterRemoteWriteTarget,
        isNetworkAvailable: () -> Boolean,
        onRefreshUrl: (suspend () -> String?)?,
        seedsProvider: () -> Int,
        peersProvider: () -> Int,
        onProgress: suspend (RouterTransferProgress) -> Unit
    ): Long {
        var totalLength = hintedTotalBytes.coerceAtLeast(0L)
        var downloaded = if (supportsRange) target.getExistingPartSize().coerceAtLeast(0L) else 0L
        if (totalLength > 0L && downloaded > totalLength) {
            runCatching { target.deletePartFile() }
            downloaded = 0L
        }
        if (totalLength > 0L && downloaded == totalLength) {
            onProgress(
                RouterTransferProgress(
                    downloadedBytes = totalLength,
                    totalBytes = totalLength,
                    speedBps = 0L,
                    seeds = seedsProvider(),
                    peers = peersProvider(),
                    activeConnections = 0
                )
            )
            return totalLength
        }

        var attempts = 0
        val maxAttempts = 10
        while (totalLength <= 0L || downloaded < totalLength) {
            while (!isNetworkAvailable()) {
                onProgress(
                    RouterTransferProgress(
                        downloadedBytes = downloaded,
                        totalBytes = totalLength,
                        speedBps = 0L,
                        seeds = seedsProvider(),
                        peers = peersProvider(),
                        activeConnections = 0,
                        isWaitingForNetwork = true
                    )
                )
                delay(1_200L)
            }

            val reqBuilder = Request.Builder()
                .url(streamUrlProvider())
                .get()
            if (supportsRange && downloaded > 0L) {
                reqBuilder.header("Range", "bytes=$downloaded-")
            }

            val attemptResult = runCatching {
                transferClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416 && totalLength > 0L && downloaded >= totalLength) {
                        return@use true
                    }
                    if (resp.code in listOf(401, 403, 410) && onRefreshUrl != null) {
                        val refreshed = onRefreshUrl()
                        if (!refreshed.isNullOrBlank()) {
                            return@use false
                        }
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    val appendMode = resp.code == 206 && downloaded > 0L
                    if (!appendMode) {
                        downloaded = 0L
                    }
                    val effectiveTotal = if (totalLength > 0L) {
                        totalLength
                    } else {
                        resp.header("Content-Length")?.toLongOrNull()?.let { downloaded + it } ?: 0L
                    }
                    if (effectiveTotal > totalLength) {
                        totalLength = effectiveTotal
                    }

                    val bodyStream = resp.body?.byteStream() ?: throw IOException("استجابة فارغة من المصدر")
                    val writerStream = try {
                        target.openSequentialWriter(if (appendMode) downloaded else 0L)
                    } catch (_: FtpResumeMismatchException) {
                        downloaded = 0L
                        return@use false
                    }

                    // Bounded 8 MB RAM producer-consumer queue so network read & router write overlap
                    val pipe = Channel<RamSequentialChunk>(capacity = PIPE_CHANNEL_CAPACITY)
                    val recyclePool = Channel<ByteArray>(capacity = PIPE_CHANNEL_CAPACITY)
                    var lastEmitMs = System.currentTimeMillis()
                    var bytesSinceEmit = 0L

                    writerStream.use { out ->
                        try {
                            coroutineScope {
                                val producer = launch(Dispatchers.IO) {
                                    try {
                                        while (isActive) {
                                            val buf = recyclePool.tryReceive().getOrNull() ?: ByteArray(PIPE_CHUNK_BYTES)
                                            var filled = 0
                                            while (filled < buf.size) {
                                                val n = bodyStream.read(buf, filled, buf.size - filled)
                                                if (n == -1) break
                                                if (n > 0) filled += n
                                            }
                                            if (filled > 0) {
                                                pipe.send(RamSequentialChunk(buf, filled))
                                            } else {
                                                recyclePool.trySend(buf)
                                            }
                                            if (filled < buf.size) break
                                        }
                                        pipe.close()
                                    } catch (t: Throwable) {
                                        pipe.close(t)
                                        throw t
                                    }
                                }

                                try {
                                    for (chunk in pipe) {
                                        out.write(chunk.data, 0, chunk.length)
                                        recyclePool.trySend(chunk.data)
                                        downloaded += chunk.length
                                        bytesSinceEmit += chunk.length
                                        val now = System.currentTimeMillis()
                                        val dt = now - lastEmitMs
                                        if (dt >= 450L) {
                                            val speed = (bytesSinceEmit * 1000L) / dt.coerceAtLeast(1L)
                                            onProgress(
                                                RouterTransferProgress(
                                                    downloadedBytes = downloaded,
                                                    totalBytes = totalLength.coerceAtLeast(downloaded),
                                                    speedBps = speed,
                                                    seeds = seedsProvider(),
                                                    peers = peersProvider(),
                                                    activeConnections = 1
                                                )
                                            )
                                            lastEmitMs = now
                                            bytesSinceEmit = 0L
                                        }
                                    }
                                    out.flush()
                                    producer.join()
                                } catch (t: Throwable) {
                                    producer.cancel()
                                    throw t
                                }
                            }
                        } finally {
                            recyclePool.close()
                        }
                    }

                    totalLength <= 0L || downloaded >= totalLength
                }
            }

            if (attemptResult.isSuccess) {
                if (attemptResult.getOrThrow()) break
            } else {
                val err = attemptResult.exceptionOrNull()
                if (err is CancellationException) throw err
                val msg = err?.message.orEmpty()
                if (msg.contains("FAT32") || msg.contains("للقراءة فقط") || msg.contains("مساحة كافية")) {
                    throw err ?: IOException(msg)
                }
                attempts++
                Log.w(TAG, "Sequential Router HDD pipe retry $attempts/$maxAttempts: $msg")
                if (attempts >= maxAttempts) {
                    throw err ?: IOException("تعذر إكمال البث المباشر إلى قرص الراوتر HDD.")
                }
                delay(1_200L * attempts.coerceAtMost(4))
                if (supportsRange) {
                    downloaded = target.getExistingPartSize().coerceAtLeast(0L)
                } else {
                    downloaded = 0L
                }
            }
        }

        val finalTotal = totalLength.coerceAtLeast(downloaded)
        onProgress(
            RouterTransferProgress(
                downloadedBytes = finalTotal,
                totalBytes = finalTotal,
                speedBps = 0L,
                seeds = seedsProvider(),
                peers = peersProvider(),
                activeConnections = 0
            )
        )
        return finalTotal
    }

    private suspend fun fetchExactRangeWithRetry(
        urlRef: AtomicReference<String>,
        start: Long,
        endExclusive: Long,
        isNetworkAvailable: () -> Boolean,
        refreshMutex: Mutex,
        onRefreshUrl: (suspend () -> String?)?,
        bufferPool: Channel<ByteArray>? = null,
        onWaitingNetwork: suspend () -> Unit
    ): ByteArray {
        val expectedSize = (endExclusive - start).toInt()
        val endInclusive = endExclusive - 1L
        var attempt = 0
        val maxAttempts = 6
        var lastError: Throwable? = null
        var reusableOut: ByteArray? = null

        try {
            while (attempt < maxAttempts) {
                attempt++
                while (!isNetworkAvailable()) {
                    onWaitingNetwork()
                    delay(1_200L)
                }
                val currentUrl = urlRef.get()
                val req = Request.Builder()
                    .url(currentUrl)
                    .header("Range", "bytes=$start-$endInclusive")
                    .get()
                    .build()

                try {
                    transferClient.newCall(req).execute().use { resp ->
                        if (resp.code in listOf(401, 403, 410) && onRefreshUrl != null) {
                            val refreshed = refreshMutex.withLock {
                                if (urlRef.get() == currentUrl) {
                                    onRefreshUrl()?.also { if (it.isNotBlank()) urlRef.set(it) }
                                } else {
                                    urlRef.get()
                                }
                            }
                            if (!refreshed.isNullOrBlank()) {
                                continue
                            }
                        }
                        if (resp.code != 206 && !resp.isSuccessful) {
                            throw IOException("HTTP ${resp.code} for range $start-$endInclusive")
                        }
                        val stream = resp.body?.byteStream() ?: throw IOException("Empty HTTP body")
                        val out = reusableOut
                            ?: bufferPool?.tryReceive()?.getOrNull()?.takeIf { it.size == expectedSize }
                            ?: ByteArray(expectedSize)
                        reusableOut = out
                        var readTotal = 0
                        while (readTotal < expectedSize) {
                            val n = stream.read(out, readTotal, expectedSize - readTotal)
                            if (n == -1) break
                            if (n > 0) readTotal += n
                        }
                        if (readTotal != expectedSize) {
                            throw IOException("Incomplete HTTP slice ($readTotal / $expectedSize bytes)")
                        }
                        reusableOut = null
                        return out
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    lastError = t
                    if (attempt >= maxAttempts) break
                    delay(800L * attempt.coerceAtMost(4))
                }
            }
        } finally {
            reusableOut?.let { buf -> bufferPool?.trySend(buf) }
        }
        throw lastError ?: IOException("تعذر تنزيل الجزء [$start..$endExclusive]")
    }

    companion object {
        private const val TAG = "RouterDirectDlEngine"
        private const val MULTI_SEGMENT_MIN_BYTES = 4L * 1024L * 1024L // 4 MB
        private const val DEFAULT_SMB_WORKERS = 5
        private const val MAX_SMB_WORKERS = 6
        private const val SMB_STANDARD_SLICE_BYTES = 1024 * 1024 // 1 MB
        private const val SMB_LARGE_SLICE_BYTES = 2 * 1024 * 1024 // 2 MB
        private const val SMB_RAM_QUEUE_CAPACITY = 6 // max 6-12 MB RAM in-flight
        private const val FTP_PREFETCH_WINDOW = 4 // max 4 * 2 MB = 8 MB RAM in-flight
        private const val FTP_PREFETCH_SLICE_BYTES = 2 * 1024 * 1024 // 2 MB
        private const val PIPE_CHUNK_BYTES = 512 * 1024 // 512 KB
        private const val PIPE_CHANNEL_CAPACITY = 16 // max 8 MB RAM in-flight
    }
}
