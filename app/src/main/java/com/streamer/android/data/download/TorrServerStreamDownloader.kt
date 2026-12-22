package com.streamer.android.data.download

import android.util.Log
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class TorrServerDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val seeds: Int,
    val peers: Int,
    val resolvedFileName: String
)

/**
 * Mode B Torrent Downloader (`TORRSERVE_HTTP`):
 * Adds the magnet to Streamer's Embedded (or External) TorrServer, resolves the target file index
 * & exact byte length, and streams directly from `/stream/<file>?link=...&index=...&play` to disk
 * with automatic HTTP Range resume, live speed/peer telemetry, and RAM cleanup (`dropTorrent`) on finish/cancel.
 */
class TorrServerStreamDownloader(
    private val okHttpClient: OkHttpClient,
    private val torrServerClient: TorrServerClient
) {
    private val streamClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun downloadTorrentFileViaTorrServer(
        baseUrl: String,
        infoHash: String,
        magnetUrl: String?,
        extraSources: List<String>,
        requestedFileIdx: Int?,
        displayName: String,
        stagingFile: File,
        isNetworkAvailable: () -> Boolean,
        onProgress: suspend (TorrServerDownloadProgress) -> Unit
    ): Pair<File, String> = withContext(Dispatchers.IO) {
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
            rawBaseUrl = baseUrl,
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
            // Fast-poll (80ms ticks) only if metadata isn't already resolved from cached `.torrent`!
            var info = added
            var ticks = 0
            val maxTicks = if (cachedTargetVideo != null) 4 else 250
            while (info.files.isEmpty() && ticks < maxTicks && isActive) {
                delay(80L)
                torrServerClient.getTorrentStats(baseUrl, effectiveHash)?.let { info = it }
                ticks++
            }
            val chosenFile = torrServerClient.selectBestVideoFile(info.files, requestedFileIdx)
            if (chosenFile == null && cachedTargetVideo == null) {
                error("تعذر جلب قائمة ملفات التورنت عبر TorrServer (لا توجد مصادر كافية).")
            }

            val chosenOneBasedIdx = chosenFile?.id ?: (cachedTargetVideo!!.fileIdx + 1)
            val fileName = chosenFile?.path?.let { File(it).name }?.takeIf { it.isNotBlank() }
                ?: cachedTargetVideo?.fileName?.takeIf { it.isNotBlank() }
                ?: "$displayName.mkv"
            val totalLength = (chosenFile?.length ?: cachedTargetVideo?.length ?: 0L).coerceAtLeast(0L)
            val streamUrl = torrServerClient.buildStreamUrl(
                rawBaseUrl = baseUrl,
                infoHashOrMagnet = effectiveHash,
                fileIndex1Based = chosenOneBasedIdx,
                fileName = fileName,
                downloadMode = true
            )

            stagingFile.parentFile?.mkdirs()

            val latestSeeds = AtomicInteger(info.connectedSeeders)
            val latestPeers = AtomicInteger(info.activePeers.coerceAtLeast(info.totalPeers))

            val statsJob = launch {
                while (isActive) {
                    delay(1_200L)
                    torrServerClient.getTorrentStats(baseUrl, effectiveHash)?.let { st ->
                        latestSeeds.set(st.connectedSeeders)
                        latestPeers.set(st.activePeers.coerceAtLeast(st.totalPeers))
                    }
                }
            }

            try {
                var downloaded = if (stagingFile.exists()) stagingFile.length().coerceAtLeast(0L) else 0L
                if (totalLength > 0L && downloaded > totalLength) {
                    stagingFile.delete()
                    downloaded = 0L
                }

                var attempts = 0
                val maxAttempts = 8
                while (isActive && (totalLength <= 0L || downloaded < totalLength)) {
                    while (!isNetworkAvailable() && isActive) {
                        onProgress(
                            TorrServerDownloadProgress(
                                downloadedBytes = downloaded,
                                totalBytes = totalLength,
                                speedBps = 0L,
                                seeds = 0,
                                peers = 0,
                                resolvedFileName = fileName
                            )
                        )
                        delay(1_200L)
                    }

                    val reqBuilder = Request.Builder()
                        .url(streamUrl)
                        .get()
                    if (downloaded > 0L) {
                        reqBuilder.header("Range", "bytes=$downloaded-")
                    }

                    val chunkResult = runCatching {
                        streamClient.newCall(reqBuilder.build()).execute().use { resp ->
                            if (resp.code == 416 && totalLength > 0L && downloaded >= totalLength) {
                                return@use true
                            }
                            if (!resp.isSuccessful && resp.code != 206) {
                                error("TorrServer HTTP ${resp.code}")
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

                            val bodyStream = resp.body?.byteStream() ?: error("استجابة فارغة من TorrServer")
                            FileOutputStream(stagingFile, appendMode).use { fos ->
                                BufferedOutputStream(fos, 1024 * 1024).use { bos ->
                                    val buf = ByteArray(256 * 1024)
                                    var lastEmitMs = System.currentTimeMillis()
                                    var bytesSinceEmit = 0L
                                    while (isActive) {
                                        val n = bodyStream.read(buf)
                                        if (n == -1) break
                                        if (n > 0) {
                                            bos.write(buf, 0, n)
                                            downloaded += n
                                            bytesSinceEmit += n
                                            val now = System.currentTimeMillis()
                                            val dt = now - lastEmitMs
                                            if (dt >= 500L) {
                                                val speed = (bytesSinceEmit * 1000L) / dt.coerceAtLeast(1L)
                                                onProgress(
                                                    TorrServerDownloadProgress(
                                                        downloadedBytes = downloaded,
                                                        totalBytes = effectiveTotal.coerceAtLeast(downloaded),
                                                        speedBps = speed,
                                                        seeds = latestSeeds.get(),
                                                        peers = latestPeers.get(),
                                                        resolvedFileName = fileName
                                                    )
                                                )
                                                lastEmitMs = now
                                                bytesSinceEmit = 0L
                                            }
                                        }
                                    }
                                    bos.flush()
                                }
                                val isDone = effectiveTotal <= 0L || downloaded >= effectiveTotal
                                if (isDone && isActive) {
                                    fos.fd.sync()
                                }
                            }
                            effectiveTotal <= 0L || downloaded >= effectiveTotal
                        }
                    }

                    if (chunkResult.isSuccess) {
                        if (chunkResult.getOrThrow()) break
                    } else {
                        val err = chunkResult.exceptionOrNull()
                        if (err is CancellationException) throw err
                        attempts++
                        Log.w(TAG, "TorrServer HTTP stream retry $attempts/$maxAttempts: ${err?.message}")
                        if (attempts >= maxAttempts) {
                            throw err ?: IllegalStateException("تعذر إكمال التنزيل عبر TorrServer.")
                        }
                        delay(1_200L * attempts.coerceAtMost(4))
                    }
                }

                onProgress(
                    TorrServerDownloadProgress(
                        downloadedBytes = downloaded,
                        totalBytes = totalLength.coerceAtLeast(downloaded),
                        speedBps = 0L,
                        seeds = latestSeeds.get(),
                        peers = latestPeers.get(),
                        resolvedFileName = fileName
                    )
                )
            } finally {
                statsJob.cancel()
            }

            stagingFile to fileName
        } finally {
            withContext(NonCancellable) {
                torrServerClient.dropTorrent(baseUrl, effectiveHash)
            }
        }
    }

    companion object {
        private const val TAG = "TorrServerStreamDl"
    }
}
