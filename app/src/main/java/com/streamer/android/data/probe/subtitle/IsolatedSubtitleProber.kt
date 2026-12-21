package com.streamer.android.data.probe.subtitle

import android.util.Log
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.power.putBounded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * UI state for embedded-subtitle header inspection (both single-card and batch Arabic filter).
 */
sealed interface SubtitleProbeUiState {
    data object Idle : SubtitleProbeUiState
    data class Loading(
        val stageLabelAr: String = "جاري فحص الترويسة...",
        val stageLabelEn: String = "Inspecting header...",
        val isRescueStage: Boolean = false,
        val connectedPeers: Int = 0,
        val connectedSeeds: Int = 0
    ) : SubtitleProbeUiState

    data class Loaded(
        val tracks: EmbeddedMediaTracks,
        val elapsedMs: Long,
        val fromCache: Boolean = false
    ) : SubtitleProbeUiState

    data class Error(
        val messageAr: String,
        val messageEn: String,
        val failureKind: NativeTorrentSubtitleProber.ProbeFailureKind = NativeTorrentSubtitleProber.ProbeFailureKind.UNKNOWN
    ) : SubtitleProbeUiState
}

/**
 * Primary native P2P header inspection engine (implemented by [NativeTorrentSubtitleProber]
 * using C++ `libtorrent4j` with uTP + DHT + MSE/PE + sub-piece 64 KB early sniffing).
 */
fun interface PrimaryP2pHeaderProber {
    suspend fun probeTorrent(
        infoHash: String,
        stream: ResolvedStream,
        targetSeason: Int?,
        targetEpisode: Int?,
        stopEarlyOnFullArabicSidecar: Boolean,
        onProgress: (NativeTorrentSubtitleProber.LiveProbeProgress) -> Unit
    ): NativeTorrentSubtitleProber.NativeProbeResult
}

/**
 * Fallback / hot-RAM rescue hook (implemented by [WebtorSubtitleRescueProvider]).
 */
fun interface TorrentHeaderRescueProvider {
    suspend fun rescueTorrentTracks(
        infoHash: String,
        stream: ResolvedStream,
        targetSeason: Int?,
        targetEpisode: Int?,
        onStageUpdate: (stageAr: String, stageEn: String) -> Unit
    ): EmbeddedMediaTracks?
}

/**
 * Persistent L2 Room cache bridge so verified embedded-subtitle track lists survive app restarts
 * and return in 0ms on repeat visits (7-day TTL).
 */
interface TrackCacheStore {
    suspend fun load(cacheKey: String): EmbeddedMediaTracks?
    suspend fun loadBatch(cacheKeys: List<String>): Map<String, EmbeddedMediaTracks>
    suspend fun save(cacheKey: String, tracks: EmbeddedMediaTracks)
}

/**
 * Native-First Embedded Subtitle Prober (v4.9.4):
 *
 * - **Persistent L1 + L2 Room Cache**:
 *   Instant 0ms badges on repeat visits across restarts (`stream_track_cache`).
 * - **Direct HTTP / Cached Debrid**:
 *   Independent OkHttpClient + unified multi-hop [ContainerTrackHeaderParser.parseContainerWithRangeReader]
 *   (MKV chained `SeekHead`, 2 MB font skip, MP4 Smart `trak` Box-Skipping) + post-302 CDN URL reuse.
 * - **Native P2P BitTorrent (`libtorrent4j` Primary)**:
 *   Routes directly to [primaryP2pProber] from millisecond 0 (full uTP + TCP + MSE/PE + Persistent DHT
 *   + PEX + IPv4/IPv6 + surgical piece isolation + 64 KB `BlockFinishedAlert` sub-piece early sniffing).
 *   Zero wasted raw-TCP timeout!
 * - **Hot-RAM & Seamless Fallback (`Webtor-Core`)**:
 *   Reuses already-active Webtor-Core RAM instantaneously (~20ms) and acts as an automatic fallback
 *   if native `libtorrent4j` is unavailable or on single-card retries.
 */
class IsolatedSubtitleProber(
    private val primaryP2pProber: PrimaryP2pHeaderProber? = null,
    private val rescueProvider: TorrentHeaderRescueProvider? = null,
    private val trackCacheStore: TrackCacheStore? = null,
    private val isHashHotInWebtor: (String) -> Boolean = { false },
    private val cachedCdnUrlProvider: (String) -> String? = { null },
    private val shutdownIdleNativeCallback: () -> Boolean = { false }
) {
    private sealed interface HttpProbeOutcome {
        data class Success(val tracks: EmbeddedMediaTracks) : HttpProbeOutcome
        data class Unsupported(val formatName: String) : HttpProbeOutcome
        data object Failed : HttpProbeOutcome
    }

    private val isolatedHttpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 40
            maxRequestsPerHost = 10
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 30, TimeUnit.SECONDS))
            .connectTimeout(4_000, TimeUnit.MILLISECONDS)
            .readTimeout(6_000, TimeUnit.MILLISECONDS)
            .writeTimeout(3_500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val resultCache = ConcurrentHashMap<String, EmbeddedMediaTracks>()

    fun getCachedResult(stream: ResolvedStream): EmbeddedMediaTracks? {
        return resultCache[stream.trackCacheKey]
    }

    /**
     * Batch-preloads L1 memory + L2 Room persisted subtitle results for [streams] in one query (0 network I/O).
     * Returns a map of `stream.id -> EmbeddedMediaTracks`.
     */
    suspend fun preloadCachedResults(streams: List<ResolvedStream>): Map<String, EmbeddedMediaTracks> =
        withContext(Dispatchers.IO) {
            if (streams.isEmpty()) return@withContext emptyMap()
            val found = LinkedHashMap<String, EmbeddedMediaTracks>(streams.size)
            val missingByKey = LinkedHashMap<String, MutableList<ResolvedStream>>()

            for (st in streams) {
                val key = st.trackCacheKey
                val l1 = resultCache[key]
                if (l1 != null) {
                    found[st.id] = l1
                } else {
                    missingByKey.getOrPut(key) { mutableListOf() }.add(st)
                }
            }

            if (missingByKey.isNotEmpty() && trackCacheStore != null) {
                val l2Map = runCatching {
                    trackCacheStore.loadBatch(missingByKey.keys.toList())
                }.getOrDefault(emptyMap())

                l2Map.forEach { (cacheKey, tracks) ->
                    resultCache.putBounded(cacheKey, tracks, MAX_L1_CACHE_SIZE)
                    missingByKey[cacheKey]?.forEach { st ->
                        found[st.id] = tracks
                    }
                }
            }
            found
        }

    fun shutdownIdleNativeSession(): Boolean = runCatching {
        shutdownIdleNativeCallback()
    }.getOrDefault(false)

    fun clearCaches() {
        resultCache.clear()
        runCatching { isolatedHttpClient.connectionPool.evictAll() }
    }

    /**
     * Inspects embedded subtitles (and sidecar `.srt`/`.ass` files in torrents) for a single [stream].
     */
    suspend fun inspectStreamSubtitles(
        stream: ResolvedStream,
        targetSeason: Int? = null,
        targetEpisode: Int? = null,
        forceRefresh: Boolean = false,
        allowTier2Rescue: Boolean = true,
        stopEarlyOnFullArabicSidecar: Boolean = false,
        onStageUpdate: (stageAr: String, stageEn: String) -> Unit = { _, _ -> },
        onProgress: (NativeTorrentSubtitleProber.LiveProbeProgress) -> Unit = {},
        onRescueStageChange: (Boolean) -> Unit = {}
    ): SubtitleProbeUiState = withContext(Dispatchers.IO) {
        val cacheKey = stream.trackCacheKey
        if (!forceRefresh) {
            resultCache[cacheKey]?.let { cached ->
                return@withContext SubtitleProbeUiState.Loaded(cached, elapsedMs = 0L, fromCache = true)
            }
            if (trackCacheStore != null) {
                val persisted = runCatching { trackCacheStore.load(cacheKey) }.getOrNull()
                if (persisted != null) {
                    resultCache.putBounded(cacheKey, persisted, MAX_L1_CACHE_SIZE)
                    return@withContext SubtitleProbeUiState.Loaded(persisted, elapsedMs = 0L, fromCache = true)
                }
            }
        }

        if (stream.isUncachedDebridDownload) {
            return@withContext SubtitleProbeUiState.Error(
                messageAr = "هذا الرابط غير مخزّن على Debrid بعد",
                messageEn = "Uncached Debrid link (not ready to inspect)"
            )
        }

        val startedAt = System.currentTimeMillis()
        try {
            val isDirectHttp = !stream.url.isNullOrBlank() &&
                (stream.url.startsWith("http://", true) || stream.url.startsWith("https://", true)) &&
                !stream.isWebEmbed

            if (isDirectHttp) {
                val stageAr = "قراءة ترويسة الرابط السريع..."
                val stageEn = "Reading direct stream header..."
                onStageUpdate(stageAr, stageEn)
                onProgress(NativeTorrentSubtitleProber.LiveProbeProgress(stageAr, stageEn))

                val initialUrl = cachedCdnUrlProvider(stream.url!!) ?: stream.url
                var outcome = probeDirectHttpStream(initialUrl, stream.proxyHeaders, stream.sizeBytes)
                if (outcome is HttpProbeOutcome.Failed && initialUrl != stream.url) {
                    outcome = probeDirectHttpStream(stream.url, stream.proxyHeaders, stream.sizeBytes)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                return@withContext when (outcome) {
                    is HttpProbeOutcome.Success -> {
                        saveToCaches(cacheKey, outcome.tracks)
                        SubtitleProbeUiState.Loaded(tracks = outcome.tracks, elapsedMs = elapsed, fromCache = false)
                    }
                    is HttpProbeOutcome.Unsupported -> {
                        SubtitleProbeUiState.Error(
                            messageAr = "صيغة الملف (${outcome.formatName}) لا تدعم فحص الترويسة السريع",
                            messageEn = "Format (${outcome.formatName}) does not support fast header inspection",
                            failureKind = NativeTorrentSubtitleProber.ProbeFailureKind.UNSUPPORTED_CONTAINER
                        )
                    }
                    HttpProbeOutcome.Failed -> {
                        SubtitleProbeUiState.Error(
                            messageAr = "تعذّر قراءة ترويسة الرابط (الخادم لم يستجب لطلب النطاق)",
                            messageEn = "Could not read HTTP container header (Range request failed)",
                            failureKind = NativeTorrentSubtitleProber.ProbeFailureKind.UNKNOWN
                        )
                    }
                }
            }

            // P2P BitTorrent Path
            val hash = stream.resolvedInfoHash
            if (hash.isNullOrBlank()) {
                return@withContext SubtitleProbeUiState.Error(
                    messageAr = "نوع هذا الرابط لا يدعم فحص الترويسة",
                    messageEn = "Stream type does not support header probing"
                )
            }

            probeTorrentStreamNativeFirst(
                infoHash = hash,
                cacheKey = cacheKey,
                stream = stream,
                targetSeason = targetSeason,
                targetEpisode = targetEpisode,
                allowFallback = allowTier2Rescue,
                stopEarlyOnFullArabicSidecar = stopEarlyOnFullArabicSidecar,
                startedAt = startedAt,
                onStageUpdate = onStageUpdate,
                onProgress = onProgress,
                onRescueStageChange = onRescueStageChange
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            Log.w(TAG, "Isolated subtitle probe failed: ${e.message}")
            SubtitleProbeUiState.Error(
                messageAr = "تعذّر الفحص السريع لهذا الرابط",
                messageEn = "Quick probe failed for this link",
                failureKind = NativeTorrentSubtitleProber.ProbeFailureKind.UNKNOWN
            )
        }
    }

    private suspend fun saveToCaches(cacheKey: String, tracks: EmbeddedMediaTracks) {
        resultCache.putBounded(cacheKey, tracks, MAX_L1_CACHE_SIZE)
        val store = trackCacheStore
        if (store != null && tracks.isVerifiedFromHeader) {
            runCatching { store.save(cacheKey, tracks) }
        }
    }

    // ==================== PATH 1: DIRECT HTTP / CACHED DEBRID ====================

    private suspend fun probeDirectHttpStream(
        url: String,
        extraHeaders: Map<String, String>,
        knownSizeBytes: Long
    ): HttpProbeOutcome = withTimeoutOrNull(HTTP_TOTAL_TIMEOUT_MS) {
        val activeUrlRef = AtomicReference(url)
        val discoveredSizeRef = AtomicReference(knownSizeBytes)

        // Probe leading 64 KB first so we resolve any 302 redirect and exact Content-Range total size
        val initialHead = fetchHttpRangeWithRetry(
            url = url,
            extraHeaders = extraHeaders,
            startOffset = 0L,
            length = 65_536
        ) ?: return@withTimeoutOrNull HttpProbeOutcome.Failed

        activeUrlRef.set(initialHead.finalUrl)
        val effectiveSize = if (initialHead.totalFileSize > 0L) initialHead.totalFileSize else knownSizeBytes
        discoveredSizeRef.set(effectiveSize)

        val readOutcome = ContainerTrackHeaderParser.parseContainerWithRangeReader(
            totalFileSize = discoveredSizeRef.get(),
            readRange = { offset, len ->
                if (offset == 0L && len <= initialHead.bytes.size) {
                    if (len == initialHead.bytes.size) initialHead.bytes else initialHead.bytes.copyOf(len)
                } else {
                    fetchHttpRangeWithRetry(
                        url = activeUrlRef.get(),
                        extraHeaders = extraHeaders,
                        startOffset = offset,
                        length = len
                    )?.bytes
                }
            }
        )

        when (readOutcome) {
            is ContainerTrackHeaderParser.ContainerReadOutcome.Success -> {
                HttpProbeOutcome.Success(readOutcome.tracks)
            }
            is ContainerTrackHeaderParser.ContainerReadOutcome.Unsupported -> {
                HttpProbeOutcome.Unsupported(readOutcome.formatName)
            }
            is ContainerTrackHeaderParser.ContainerReadOutcome.IoIncomplete -> {
                HttpProbeOutcome.Failed
            }
        }
    } ?: HttpProbeOutcome.Failed

    private data class HttpRangeResult(
        val bytes: ByteArray,
        val finalUrl: String,
        val totalFileSize: Long
    )

    private suspend fun fetchHttpRangeWithRetry(
        url: String,
        extraHeaders: Map<String, String>,
        startOffset: Long,
        length: Int
    ): HttpRangeResult? {
        fetchHttpRange(url, extraHeaders, startOffset, length)?.let { return it }
        delay(160L)
        return fetchHttpRange(url, extraHeaders, startOffset, length)
    }

    private fun fetchHttpRange(
        url: String,
        extraHeaders: Map<String, String>,
        startOffset: Long,
        length: Int
    ): HttpRangeResult? {
        val endOffset = startOffset + length - 1L
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Range", "bytes=$startOffset-$endOffset")
            .get()
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val call = isolatedHttpClient.newCall(reqBuilder.build())
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    call.cancel()
                    return null
                }
                val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                if ("text/html" in contentType || "application/json" in contentType) {
                    call.cancel()
                    return null
                }
                val totalSize = resp.header("Content-Range")
                    ?.substringAfter('/', "")
                    ?.trim()
                    ?.toLongOrNull()
                    ?: resp.header("Content-Length")?.toLongOrNull()
                    ?: -1L

                val bodyStream = resp.body?.byteStream() ?: return null
                val out = ByteArray(length)
                var readTotal = 0
                while (readTotal < length) {
                    val n = bodyStream.read(out, readTotal, length - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                if (resp.code == 200) {
                    // Server ignored Range header — cancel immediately so we never pull the whole movie!
                    call.cancel()
                }
                if (readTotal < 16) return null
                val exactBytes = if (readTotal == length) out else out.copyOf(readTotal)
                HttpRangeResult(exactBytes, resp.request.url.toString(), totalSize)
            }
        } catch (_: Throwable) {
            call.cancel()
            null
        }
    }

    // ==================== PATH 2: NATIVE-FIRST P2P BITTORRENT ====================

    private suspend fun probeTorrentStreamNativeFirst(
        infoHash: String,
        cacheKey: String,
        stream: ResolvedStream,
        targetSeason: Int?,
        targetEpisode: Int?,
        allowFallback: Boolean,
        stopEarlyOnFullArabicSidecar: Boolean,
        startedAt: Long,
        onStageUpdate: (String, String) -> Unit,
        onProgress: (NativeTorrentSubtitleProber.LiveProbeProgress) -> Unit,
        onRescueStageChange: (Boolean) -> Unit
    ): SubtitleProbeUiState {
        val cleanHash = infoHash.trim().lowercase(Locale.US)

        // 0) Instant ~20ms fast-path if this exact torrent is ALREADY hot in Webtor-Core RAM!
        if (rescueProvider != null && isHashHotInWebtor(cleanHash)) {
            val hotTracks = rescueProvider.rescueTorrentTracks(
                infoHash = cleanHash,
                stream = stream,
                targetSeason = targetSeason,
                targetEpisode = targetEpisode,
                onStageUpdate = { ar, en ->
                    onStageUpdate(ar, en)
                    onProgress(NativeTorrentSubtitleProber.LiveProbeProgress(ar, en))
                }
            )
            if (hotTracks != null) {
                saveToCaches(cacheKey, hotTracks)
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                return SubtitleProbeUiState.Loaded(tracks = hotTracks, elapsedMs = elapsed, fromCache = false)
            }
        }

        // 1) Primary Native C++ `libtorrent4j` Engine (uTP + TCP + MSE/PE + Persistent DHT + 64KB sub-piece sniff)
        var nativeFailureKind = NativeTorrentSubtitleProber.ProbeFailureKind.UNKNOWN
        var nativePeersSeen = 0
        var nativeSidecars = emptyList<com.streamer.android.data.model.EmbeddedTrackInfo>()
        var shouldTryFallback = false

        if (primaryP2pProber != null) {
            val nativeOutcome = primaryP2pProber.probeTorrent(
                infoHash = cleanHash,
                stream = stream,
                targetSeason = targetSeason,
                targetEpisode = targetEpisode,
                stopEarlyOnFullArabicSidecar = stopEarlyOnFullArabicSidecar,
                onProgress = { progress ->
                    onStageUpdate(progress.stageAr, progress.stageEn)
                    onProgress(progress)
                }
            )

            when (nativeOutcome) {
                is NativeTorrentSubtitleProber.NativeProbeResult.Success -> {
                    saveToCaches(cacheKey, nativeOutcome.tracks)
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    return SubtitleProbeUiState.Loaded(
                        tracks = nativeOutcome.tracks,
                        elapsedMs = elapsed,
                        fromCache = false
                    )
                }

                is NativeTorrentSubtitleProber.NativeProbeResult.UnsupportedContainer -> {
                    if (nativeOutcome.sidecars.isNotEmpty()) {
                        val sidecarTracks = EmbeddedMediaTracks(
                            containerFormat = nativeOutcome.formatName,
                            subtitleTracks = nativeOutcome.sidecars,
                            audioTracks = emptyList(),
                            isVerifiedFromHeader = false,
                            sidecarSubtitleCount = nativeOutcome.sidecars.size,
                            detectionSource = "SIDECAR"
                        )
                        val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                        return SubtitleProbeUiState.Loaded(
                            tracks = sidecarTracks,
                            elapsedMs = elapsed,
                            fromCache = false
                        )
                    }
                    return SubtitleProbeUiState.Error(
                        messageAr = "صيغة الملف (${nativeOutcome.formatName}) لا تدعم فحص الترويسة السريع",
                        messageEn = "Format (${nativeOutcome.formatName}) does not support quick header inspection",
                        failureKind = NativeTorrentSubtitleProber.ProbeFailureKind.UNSUPPORTED_CONTAINER
                    )
                }

                is NativeTorrentSubtitleProber.NativeProbeResult.EngineUnavailable -> {
                    shouldTryFallback = true
                }

                is NativeTorrentSubtitleProber.NativeProbeResult.Failed -> {
                    nativeFailureKind = nativeOutcome.failureKind
                    nativePeersSeen = nativeOutcome.peersSeen
                    nativeSidecars = nativeOutcome.sidecars
                    // Only attempt Webtor fallback on interactive probes when native failed on peers/choke
                    shouldTryFallback = allowFallback && (
                        nativeFailureKind == NativeTorrentSubtitleProber.ProbeFailureKind.NO_PEERS ||
                            nativeFailureKind == NativeTorrentSubtitleProber.ProbeFailureKind.PEERS_CHOKED_TIMEOUT ||
                            nativeFailureKind == NativeTorrentSubtitleProber.ProbeFailureKind.METADATA_TIMEOUT
                        )
                }
            }
        } else {
            // No native prober injected (e.g., fallback-only environment or unit test)
            shouldTryFallback = allowFallback
        }

        // 2) Seamless Fallback via Webtor-Core (only if native unavailable OR allowed on failure)
        if (shouldTryFallback && rescueProvider != null) {
            onRescueStageChange(true)
            val rescued = try {
                rescueProvider.rescueTorrentTracks(
                    infoHash = cleanHash,
                    stream = stream,
                    targetSeason = targetSeason,
                    targetEpisode = targetEpisode,
                    onStageUpdate = { ar, en ->
                        onStageUpdate(ar, en)
                        onProgress(
                            NativeTorrentSubtitleProber.LiveProbeProgress(
                                stageAr = ar,
                                stageEn = en,
                                isFallback = true
                            )
                        )
                    }
                )
            } finally {
                onRescueStageChange(false)
            }

            if (rescued != null) {
                val merged = if (nativeSidecars.isNotEmpty() && rescued.sidecarSubtitleCount == 0) {
                    rescued.copy(
                        subtitleTracks = rescued.subtitleTracks + nativeSidecars,
                        sidecarSubtitleCount = nativeSidecars.size
                    )
                } else {
                    rescued
                }
                saveToCaches(cacheKey, merged)
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                return SubtitleProbeUiState.Loaded(tracks = merged, elapsedMs = elapsed, fromCache = false)
            }
        }

        // 3) Sidecar-only result if `.torrent` metainfo contained `.srt`/`.ass` files even when peers timed out
        if (nativeSidecars.isNotEmpty()) {
            val sidecarTracks = EmbeddedMediaTracks(
                containerFormat = "TORRENT",
                subtitleTracks = nativeSidecars,
                audioTracks = emptyList(),
                isVerifiedFromHeader = false,
                sidecarSubtitleCount = nativeSidecars.size,
                detectionSource = "SIDECAR"
            )
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            return SubtitleProbeUiState.Loaded(tracks = sidecarTracks, elapsedMs = elapsed, fromCache = false)
        }

        // 4) Accurate, actionable failure diagnostics
        return buildAccurateErrorState(nativeFailureKind, nativePeersSeen)
    }

    private fun buildAccurateErrorState(
        kind: NativeTorrentSubtitleProber.ProbeFailureKind,
        peersSeen: Int
    ): SubtitleProbeUiState.Error {
        return when (kind) {
            NativeTorrentSubtitleProber.ProbeFailureKind.NO_PEERS -> SubtitleProbeUiState.Error(
                messageAr = "لا توجد مصادر (Seeders) نشطة لهذا التورنت حالياً",
                messageEn = "No active peers/seeders found for this torrent",
                failureKind = kind
            )
            NativeTorrentSubtitleProber.ProbeFailureKind.METADATA_TIMEOUT -> SubtitleProbeUiState.Error(
                messageAr = "تعذّر جلب فهرس التورنت (سرب ضعيف أو بطيء الاستجابة)",
                messageEn = "Timed out fetching torrent metadata (weak or slow swarm)",
                failureKind = kind
            )
            NativeTorrentSubtitleProber.ProbeFailureKind.PEERS_CHOKED_TIMEOUT -> SubtitleProbeUiState.Error(
                messageAr = if (peersSeen > 0) {
                    "تم الاتصال بـ $peersSeen أقران لكنهم لم يرسلوا الترويسة بعد — جرّب الإعادة"
                } else {
                    "الأقران متصلون لكنهم بطيئون في إرسال الترويسة — جرّب الإعادة"
                },
                messageEn = if (peersSeen > 0) {
                    "Connected to $peersSeen peers, still waiting for header blocks — tap Retry"
                } else {
                    "Peers connected but choked header transfer — tap Retry"
                },
                failureKind = kind
            )
            NativeTorrentSubtitleProber.ProbeFailureKind.UNSUPPORTED_CONTAINER -> SubtitleProbeUiState.Error(
                messageAr = "صيغة هذا الملف لا تدعم فحص الترويسة السريع",
                messageEn = "Unsupported container format for quick header inspection",
                failureKind = kind
            )
            NativeTorrentSubtitleProber.ProbeFailureKind.UNKNOWN -> SubtitleProbeUiState.Error(
                messageAr = "تعذّر فحص ترويسة هذا الرابط حالياً",
                messageEn = "Could not inspect container header right now",
                failureKind = kind
            )
        }
    }

    companion object {
        private const val TAG = "IsolatedSubProber"
        private const val HTTP_TOTAL_TIMEOUT_MS = 10_000L
        private const val MAX_L1_CACHE_SIZE = 300
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        fun canProbeStream(stream: ResolvedStream): Boolean {
            if (stream.isWebEmbed || stream.isUncachedDebridDownload) return false
            val hasDirectHttp = !stream.url.isNullOrBlank() &&
                (stream.url.startsWith("http://", ignoreCase = true) || stream.url.startsWith("https://", ignoreCase = true))
            return hasDirectHttp || !stream.resolvedInfoHash.isNullOrBlank()
        }
    }
}
