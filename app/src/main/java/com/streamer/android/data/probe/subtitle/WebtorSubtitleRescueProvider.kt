package com.streamer.android.data.probe.subtitle

import android.util.Log
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.data.torrent.TorrServerFileStat
import com.streamer.android.data.torrent.TorrServerStatus
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Fallback / Hot-RAM Rescue Provider for [IsolatedSubtitleProber] (v4.9.4).
 *
 * Activated ONLY when:
 * 1. The target infoHash is ALREADY hot in Webtor-Core RAM (instant ~20ms loopback read, zero drop), OR
 * 2. Primary native `libtorrent4j` engine is unavailable on the device, OR
 * 3. Single-card interactive fallback when native probing saw 0 peers or choked peers.
 *
 * Uses the in-process Webtor-Core (`anacrolix/torrent`) on loopback with unified multi-hop
 * [ContainerTrackHeaderParser.parseContainerWithRangeReader] (MKV chained SeekHead + 2 MB font skip +
 * MP4 Smart `trak` Box-Skipping), then executes `/torrents` `drop` inside `NonCancellable` unless the
 * torrent was already active in playback or downloads.
 */
class WebtorSubtitleRescueProvider(
    private val torrServerClient: TorrServerClient,
    private val ensureServerReady: suspend () -> TorrServerStatus,
    private val isHashInActiveUse: (infoHash: String) -> Boolean,
    maxConcurrentRescues: Int = 2,
    private val rescueTimeoutMs: Long = DEFAULT_RESCUE_TIMEOUT_MS
) : TorrentHeaderRescueProvider {

    private val rescueSemaphore = Semaphore(maxConcurrentRescues.coerceAtLeast(1))

    private val loopbackHttpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 8
            maxRequestsPerHost = 8
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(4, 15, TimeUnit.SECONDS))
            .connectTimeout(2_500, TimeUnit.MILLISECONDS)
            .readTimeout(13_000, TimeUnit.MILLISECONDS)
            .writeTimeout(2_500, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    override suspend fun rescueTorrentTracks(
        infoHash: String,
        stream: ResolvedStream,
        targetSeason: Int?,
        targetEpisode: Int?,
        onStageUpdate: (stageAr: String, stageEn: String) -> Unit
    ): EmbeddedMediaTracks? = withContext(Dispatchers.IO) {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        if (cleanHash.isBlank()) return@withContext null

        rescueSemaphore.withPermit {
            withTimeoutOrNull(rescueTimeoutMs) {
                onStageUpdate(
                    "محاولة بديلة عبر المحرك الاحتياطي...",
                    "Trying fallback torrent engine..."
                )

                val serverStatus = runCatching { ensureServerReady() }.getOrNull()
                if (serverStatus == null || !serverStatus.isAvailable) {
                    return@withTimeoutOrNull null
                }

                val wasAlreadyActive = isHashInActiveUse(cleanHash)
                val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
                    infoHash = cleanHash,
                    existingMagnet = stream.magnetUrl,
                    displayName = stream.filename ?: stream.title.lineSequence().firstOrNull() ?: cleanHash,
                    extraSources = stream.sources
                )

                val addRes = torrServerClient.addTorrent(
                    rawBaseUrl = serverStatus.baseUrl,
                    magnetOrHash = richMagnet,
                    title = stream.filename ?: cleanHash
                )
                if (addRes.isFailure) return@withTimeoutOrNull null

                var latestInfo = addRes.getOrThrow()
                val effectiveHash = latestInfo.hash.ifBlank { cleanHash }

                try {
                    // Wait up to ~6s for Webtor-Core (DHT + HTTPS mirrors + uTP ut_metadata) to populate files
                    var ticks = 0
                    while (latestInfo.files.isEmpty() && ticks < 55) {
                        delay(110L)
                        torrServerClient.getTorrentStats(serverStatus.baseUrl, effectiveHash)?.let {
                            latestInfo = it
                        }
                        ticks++
                    }

                    val chosenFile = selectTargetFileFromStats(
                        files = latestInfo.files,
                        preferredFileIdx = stream.fileIdx,
                        filenameHint = stream.filename,
                        targetSeason = targetSeason,
                        targetEpisode = targetEpisode
                    )
                    val sidecars = extractSidecarsFromStats(latestInfo.files, chosenFile)

                    val chosenOneBasedId = chosenFile?.id ?: ((stream.fileIdx ?: 0) + 1)
                    val chosenName = chosenFile?.path?.let { File(it).name }
                        ?: stream.filename
                        ?: "video.mkv"
                    val chosenLength = chosenFile?.length ?: latestInfo.torrentSize.coerceAtLeast(stream.sizeBytes)

                    val streamUrl = torrServerClient.buildStreamUrl(
                        rawBaseUrl = serverStatus.baseUrl,
                        infoHashOrMagnet = effectiveHash,
                        fileIndex1Based = chosenOneBasedId,
                        fileName = chosenName
                    )

                    onStageUpdate(
                        "قراءة الترويسة عبر المحرك الاحتياطي...",
                        "Reading container header via fallback..."
                    )

                    val readOutcome = ContainerTrackHeaderParser.parseContainerWithRangeReader(
                        totalFileSize = chosenLength,
                        readRange = { offset, len ->
                            fetchLoopbackRange(streamUrl, startOffset = offset, length = len)
                        }
                    )

                    val parsedTracks: EmbeddedMediaTracks? = when (readOutcome) {
                        is ContainerTrackHeaderParser.ContainerReadOutcome.Success -> {
                            readOutcome.tracks.copy(
                                detectionSource = if (wasAlreadyActive) "WEBTOR_HOT_RAM" else "WEBTOR_FALLBACK"
                            )
                        }
                        is ContainerTrackHeaderParser.ContainerReadOutcome.Unsupported,
                        is ContainerTrackHeaderParser.ContainerReadOutcome.IoIncomplete -> null
                    }

                    when {
                        parsedTracks != null && sidecars.isNotEmpty() -> {
                            parsedTracks.copy(
                                subtitleTracks = parsedTracks.subtitleTracks + sidecars,
                                sidecarSubtitleCount = sidecars.size
                            )
                        }
                        parsedTracks != null -> parsedTracks
                        sidecars.isNotEmpty() -> EmbeddedMediaTracks(
                            containerFormat = "TORRENT",
                            subtitleTracks = sidecars,
                            audioTracks = emptyList(),
                            isVerifiedFromHeader = false,
                            sidecarSubtitleCount = sidecars.size,
                            detectionSource = "SIDECAR"
                        )
                        else -> null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Log.d(TAG, "Webtor fallback failed for $effectiveHash: ${e.message}")
                    null
                } finally {
                    // Always drop temporary fallback torrent in NonCancellable unless actively playing/downloading!
                    withContext(NonCancellable) {
                        if (!wasAlreadyActive && !isHashInActiveUse(effectiveHash)) {
                            runCatching {
                                torrServerClient.dropTorrent(serverStatus.baseUrl, effectiveHash)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun fetchLoopbackRange(
        url: String,
        startOffset: Long,
        length: Int
    ): ByteArray? {
        val endOffset = startOffset + length - 1L
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=$startOffset-$endOffset")
            .get()
            .build()
        val call = loopbackHttpClient.newCall(req)
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    call.cancel()
                    return null
                }
                val stream = resp.body?.byteStream() ?: return null
                val out = ByteArray(length)
                var totalRead = 0
                while (totalRead < length) {
                    val n = stream.read(out, totalRead, length - totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
                // Always cancel after reading our tiny header slice so Webtor-Core stops buffering immediately!
                call.cancel()
                if (totalRead < 16) null
                else if (totalRead == length) out
                else out.copyOf(totalRead)
            }
        } catch (_: Throwable) {
            call.cancel()
            null
        }
    }

    internal fun selectTargetFileFromStats(
        files: List<TorrServerFileStat>,
        preferredFileIdx: Int?,
        filenameHint: String?,
        targetSeason: Int?,
        targetEpisode: Int?
    ): TorrServerFileStat? {
        if (files.isEmpty()) return null
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        val videos = files.filter { f ->
            val low = f.path.lowercase(Locale.US)
            val ext = low.substringAfterLast('.', "")
            val isSample = "sample" in low && f.length < 100L * 1024L * 1024L
            ext in videoExts && !isSample
        }
        val pool = videos.ifEmpty { files }

        if (preferredFileIdx != null) {
            val expectedId = preferredFileIdx + 1
            pool.firstOrNull { it.id == expectedId }?.let { return it }
            files.firstOrNull { it.id == expectedId }?.let { return it }
        }
        if (!filenameHint.isNullOrBlank()) {
            val cleanHint = File(filenameHint).name.lowercase(Locale.US)
            pool.firstOrNull { File(it.path).name.equals(cleanHint, ignoreCase = true) }?.let { return it }
        }
        if (targetSeason != null && targetEpisode != null) {
            pool.firstOrNull { f ->
                val (s, e) = EpisodeFilenameParser.parseSeasonEpisode(File(f.path).name, f.path)
                s == targetSeason && e == targetEpisode
            }?.let { return it }
        }
        return pool.maxByOrNull { it.length }
    }

    private fun extractSidecarsFromStats(
        files: List<TorrServerFileStat>,
        targetVideo: TorrServerFileStat?
    ): List<EmbeddedTrackInfo> {
        val subExts = setOf("srt", "ass", "ssa", "vtt", "sub")
        val targetBase = targetVideo?.path
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.substringBeforeLast('.')
            ?.lowercase(Locale.US)
        val (targetS, targetE) = if (targetVideo != null) {
            EpisodeFilenameParser.parseSeasonEpisode(File(targetVideo.path).name, targetVideo.path)
        } else null to null

        return files.mapNotNull { f ->
            val ext = f.path.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext !in subExts) return@mapNotNull null
            if (targetS != null && targetE != null) {
                val (s, e) = EpisodeFilenameParser.parseSeasonEpisode(File(f.path).name, f.path)
                if (s != null && e != null && (s != targetS || e != targetE)) {
                    return@mapNotNull null
                }
            }
            val fileName = File(f.path).name
            val lowPath = f.path.lowercase(Locale.US)
            val langCode = ContainerTrackHeaderParser.inferLanguageFromText(lowPath)
            val isForced = "forced" in lowPath || "signs" in lowPath
            val matchesName = targetBase != null && fileName.lowercase(Locale.US).contains(targetBase)
            ContainerTrackHeaderParser.buildTrackInfo(
                rawLangCode = langCode,
                trackName = if (matchesName) fileName else f.path,
                codec = ext.uppercase(Locale.US),
                isForced = isForced,
                isLanguageExplicit = langCode != "und",
                isSidecarFile = true
            )
        }
    }

    companion object {
        private const val TAG = "WebtorSubRescue"
        const val DEFAULT_RESCUE_TIMEOUT_MS = 16_000L
    }
}
