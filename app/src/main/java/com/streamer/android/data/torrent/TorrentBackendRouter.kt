package com.streamer.android.data.torrent

import android.util.Log
import com.streamer.android.data.model.TorrentPackFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streamer v4.2 Unified Instant-Start Torrent Backend Router:
 * - Zero-waste routing: caches offline external TorrServe probe results briefly (60s TTL) and
 *   skips dead-port probes in <1ms when embedded binary is unavailable.
 * - Deduplicates tap-time warmup (`beginPlaybackWarmup`) so PlayerScreen attaches seamlessly
 *   to an already-warming or ready stream without restarting it.
 * - Caps `file_stats` polling when `fileIdx` is already known and bounds `&preload` so playback
 *   starts as soon as head+tail bytes hit RAM.
 */
class TorrentBackendRouter(
    private val builtinBackend: TorrentEngineBackend,
    private val torrServerClient: TorrServerClient,
    private val embeddedTorrServer: EmbeddedTorrServerManager? = null,
    private val engineModeProvider: suspend () -> TorrentEngineMode,
    private val torrServeUrlProvider: suspend () -> String,
    private val torrServeAutoTuneProvider: suspend () -> Boolean
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
    val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    private val _activeEngineId = MutableStateFlow(BACKEND_EMBEDDED_TORRSERVE)
    val activeEngineId: StateFlow<String> = _activeEngineId.asStateFlow()

    private val _torrServerStatus = MutableStateFlow(
        TorrServerStatus(
            isAvailable = false,
            baseUrl = embeddedTorrServer?.baseUrl ?: TorrServerClient.DEFAULT_TORRSERVE_URL
        )
    )
    val torrServerStatus: StateFlow<TorrServerStatus> = _torrServerStatus.asStateFlow()

    @Volatile private var activeRouterJob: Job? = null
    @Volatile private var mirrorJob: Job? = null
    @Volatile private var activeTorrServeHash: String? = null
    @Volatile private var activeTorrServeUrl: String? = null
    @Volatile private var activeRequestKey: String? = null
    @Volatile private var lastExternalOfflineUrl: String? = null
    @Volatile private var lastExternalOfflineAtMs: Long = 0L
    private val externalTunedFlag = AtomicBoolean(false)

    private fun buildRequestKey(cleanHash: String, fileIdx: Int?): String =
        "$cleanHash:${fileIdx ?: -1}"

    fun isSameStreamActive(infoHash: String?, fileIdx: Int?): Boolean {
        val cleanHash = infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return false
        val expectedKey = buildRequestKey(cleanHash, fileIdx)
        val cur = _state.value
        val activeState = cur is TorrentStreamState.Connecting ||
            cur is TorrentStreamState.Buffering ||
            cur is TorrentStreamState.Ready
        return activeRequestKey == expectedKey && activeState
    }

    fun invalidateExternalProbeCache() {
        lastExternalOfflineUrl = null
        lastExternalOfflineAtMs = 0L
    }

    private fun isExternalCachedOffline(url: String): Boolean {
        val cachedUrl = lastExternalOfflineUrl ?: return false
        if (!cachedUrl.equals(url.trim().trimEnd('/'), ignoreCase = true)) return false
        return (System.currentTimeMillis() - lastExternalOfflineAtMs) < EXTERNAL_OFFLINE_CACHE_TTL_MS
    }

    private fun recordExternalProbeOutcome(url: String, isAvailable: Boolean) {
        val norm = url.trim().trimEnd('/')
        if (isAvailable) {
            if (lastExternalOfflineUrl.equals(norm, ignoreCase = true)) {
                lastExternalOfflineUrl = null
                lastExternalOfflineAtMs = 0L
            }
        } else {
            lastExternalOfflineUrl = norm
            lastExternalOfflineAtMs = System.currentTimeMillis()
        }
    }

    /**
     * Ensures Embedded TorrServer (default) or External TorrServe is ready and returns its live status.
     */
    suspend fun ensureEmbeddedOrExternalReady(applyAutoTune: Boolean = true): TorrServerStatus {
        val mode = runCatching { engineModeProvider() }.getOrDefault(TorrentEngineMode.EMBEDDED_TORRSERVE)
        if (mode == TorrentEngineMode.EXTERNAL_TORRSERVE) {
            val ext = refreshTorrServerAvailability(customUrl = null, applyAutoTune = applyAutoTune)
            if (ext.isAvailable) return ext
        }
        val embedded = embeddedTorrServer?.ensureRunning(applyAutoTune = applyAutoTune)
        if (embedded != null) {
            _torrServerStatus.value = embedded
            if (embedded.isAvailable) return embedded
        }
        return refreshTorrServerAvailability(customUrl = null, applyAutoTune = applyAutoTune)
    }

    suspend fun refreshTorrServerAvailability(
        customUrl: String? = null,
        applyAutoTune: Boolean = false
    ): TorrServerStatus {
        invalidateExternalProbeCache()
        val mode = runCatching { engineModeProvider() }.getOrDefault(TorrentEngineMode.EMBEDDED_TORRSERVE)
        if (customUrl.isNullOrBlank() && mode == TorrentEngineMode.EMBEDDED_TORRSERVE && embeddedTorrServer != null) {
            val emb = embeddedTorrServer.ensureRunning(applyAutoTune = applyAutoTune)
            _torrServerStatus.value = emb
            if (emb.isAvailable) return emb
            // Also check external TorrServe once on explicit refresh so its offline state is cached
            val extUrl = runCatching { torrServeUrlProvider() }.getOrDefault(TorrServerClient.DEFAULT_TORRSERVE_URL)
            val extProbe = torrServerClient.probeServer(extUrl)
            recordExternalProbeOutcome(extUrl, extProbe.isAvailable)
            if (extProbe.isAvailable) {
                var tuned = externalTunedFlag.get()
                if (applyAutoTune) {
                    val tuneRes = torrServerClient.applyFastStreamSettings(extProbe.baseUrl)
                    if (tuneRes.isSuccess) {
                        tuned = true
                        externalTunedFlag.set(true)
                    }
                }
                val finalExt = extProbe.copy(tunedForInstantStart = tuned)
                _torrServerStatus.value = finalExt
                return finalExt
            }
            return emb
        }

        val targetUrl = customUrl?.takeIf { it.isNotBlank() } ?: torrServeUrlProvider()
        val status = torrServerClient.probeServer(targetUrl)
        recordExternalProbeOutcome(targetUrl, status.isAvailable)
        var tuned = externalTunedFlag.get()
        if (status.isAvailable && applyAutoTune) {
            val tuneRes = torrServerClient.applyFastStreamSettings(status.baseUrl)
            if (tuneRes.isSuccess) {
                tuned = true
                externalTunedFlag.set(true)
            }
        }
        val finalStatus = status.copy(tunedForInstantStart = tuned)
        _torrServerStatus.value = finalStatus
        return finalStatus
    }

    fun startTorrentStream(
        infoHash: String,
        magnetUri: String?,
        fileIdx: Int? = null,
        extraSources: List<String> = emptyList(),
        displayName: String = "Video",
        forceRestart: Boolean = false,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)? = null
    ) {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        if (cleanHash.isBlank()) {
            _state.value = TorrentStreamState.Error("معرّف التورنت (InfoHash) غير صالح.")
            return
        }

        val reqKey = buildRequestKey(cleanHash, fileIdx)
        if (!forceRestart && activeRequestKey == reqKey) {
            val curState = _state.value
            val alreadyRunning = activeRouterJob?.isActive == true || curState is TorrentStreamState.Ready
            if (alreadyRunning && curState !is TorrentStreamState.Error && curState !is TorrentStreamState.Idle) {
                return
            }
        }

        activeRequestKey = reqKey
        val previousJob = activeRouterJob
        activeRouterJob = scope.launch {
            previousJob?.cancelAndJoin()
            stopActiveBackendInternal(clearRequestKey = false)

            val mode = runCatching { engineModeProvider() }.getOrDefault(TorrentEngineMode.EMBEDDED_TORRSERVE)
            val externalUrl = runCatching { torrServeUrlProvider() }.getOrDefault(TorrServerClient.DEFAULT_TORRSERVE_URL)
            val autoTune = runCatching { torrServeAutoTuneProvider() }.getOrDefault(true)

            when (mode) {
                TorrentEngineMode.EMBEDDED_TORRSERVE -> {
                    // 1) Primary: Bundled TorrServer MatriX inside Streamer (127.0.0.1:8095) — <1ms guard if binary absent
                    if (embeddedTorrServer != null) {
                        val embStatus = embeddedTorrServer.ensureRunning(applyAutoTune = autoTune)
                        _torrServerStatus.value = embStatus
                        if (embStatus.isAvailable) {
                            val embeddedBadge = if (embStatus.version.contains("Webtor", ignoreCase = true)) {
                                "Webtor-Core ⚡"
                            } else {
                                "TorrServer ⚡"
                            }
                            val ok = startViaTorrServe(
                                baseUrl = embStatus.baseUrl,
                                engineId = BACKEND_EMBEDDED_TORRSERVE,
                                badgeLabel = embeddedBadge,
                                autoTune = false, // already tuned by EmbeddedTorrServerManager
                                cleanHash = cleanHash,
                                magnetUri = magnetUri,
                                fileIdx = fileIdx,
                                extraSources = extraSources,
                                displayName = displayName,
                                onPackDiscovered = onPackDiscovered
                            )
                            if (ok) return@launch
                        }
                    }

                    // 2) Secondary: External TorrServe (skipped in 0ms when recently confirmed offline!)
                    if (!isExternalCachedOffline(externalUrl)) {
                        val extProbe = torrServerClient.probeServer(externalUrl)
                        recordExternalProbeOutcome(externalUrl, extProbe.isAvailable)
                        if (extProbe.isAvailable) {
                            _torrServerStatus.value = extProbe
                            val ok = startViaTorrServe(
                                baseUrl = extProbe.baseUrl,
                                engineId = BACKEND_TORRSERVE,
                                badgeLabel = "TorrServe ⚡",
                                autoTune = autoTune,
                                cleanHash = cleanHash,
                                magnetUri = magnetUri,
                                fileIdx = fileIdx,
                                extraSources = extraSources,
                                displayName = displayName,
                                onPackDiscovered = onPackDiscovered
                            )
                            if (ok) return@launch
                        }
                    }

                    // 3) Immediate zero-delay built-in libtorrent4j fallback
                    Log.i(TAG, "TorrServer unavailable; routing immediately to built-in libtorrent")
                    startViaBuiltinEngine(cleanHash, magnetUri, fileIdx, extraSources, displayName, onPackDiscovered)
                }

                TorrentEngineMode.EXTERNAL_TORRSERVE -> {
                    _state.value = TorrentStreamState.Connecting("جاري الاتصال بخادم TorrServe الخارجي...")
                    val extProbe = torrServerClient.probeServer(externalUrl)
                    recordExternalProbeOutcome(externalUrl, extProbe.isAvailable)
                    _torrServerStatus.value = extProbe
                    if (extProbe.isAvailable) {
                        val ok = startViaTorrServe(
                            baseUrl = extProbe.baseUrl,
                            engineId = BACKEND_TORRSERVE,
                            badgeLabel = "TorrServe ⚡",
                            autoTune = autoTune,
                            cleanHash = cleanHash,
                            magnetUri = magnetUri,
                            fileIdx = fileIdx,
                            extraSources = extraSources,
                            displayName = displayName,
                            onPackDiscovered = onPackDiscovered
                        )
                        if (ok) return@launch
                    }
                    // Fallback seamlessly to embedded TorrServer so playback never dead-ends!
                    if (embeddedTorrServer != null) {
                        val embStatus = embeddedTorrServer.ensureRunning(applyAutoTune = autoTune)
                        if (embStatus.isAvailable) {
                            _torrServerStatus.value = embStatus
                            val embeddedBadge = if (embStatus.version.contains("Webtor", ignoreCase = true)) {
                                "Webtor-Core ⚡"
                            } else {
                                "TorrServer ⚡"
                            }
                            val ok = startViaTorrServe(
                                baseUrl = embStatus.baseUrl,
                                engineId = BACKEND_EMBEDDED_TORRSERVE,
                                badgeLabel = embeddedBadge,
                                autoTune = false,
                                cleanHash = cleanHash,
                                magnetUri = magnetUri,
                                fileIdx = fileIdx,
                                extraSources = extraSources,
                                displayName = displayName,
                                onPackDiscovered = onPackDiscovered
                            )
                            if (ok) return@launch
                        }
                    }
                    activeRequestKey = null
                    _state.value = TorrentStreamState.Error(
                        "خادم TorrServe غير متصل على ${extProbe.baseUrl}. تأكد من العنوان أو استخدم TorrServer المدمج."
                    )
                }

                TorrentEngineMode.BUILTIN_ONLY -> {
                    startViaBuiltinEngine(cleanHash, magnetUri, fileIdx, extraSources, displayName, onPackDiscovered)
                }
            }
        }
    }

    private fun extractPackFiles(effectiveHash: String, files: List<TorrServerFileStat>): List<TorrentPackFile> {
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        return files.mapIndexedNotNull { idx, f ->
            val ext = f.path.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext !in videoExts) return@mapIndexedNotNull null
            val name = File(f.path).name
            val (parsedSeason, parsedEpisode) = EpisodeFilenameParser.parseSeasonEpisode(name, f.path)
            TorrentPackFile(
                infoHash = effectiveHash,
                fileIdx = (f.id - 1).coerceAtLeast(idx),
                fileName = name,
                relativePath = f.path,
                sizeBytes = f.length,
                parsedSeason = parsedSeason,
                parsedEpisode = parsedEpisode,
                isVideoFile = true
            )
        }
    }

    private suspend fun startViaTorrServe(
        baseUrl: String,
        engineId: String,
        badgeLabel: String,
        autoTune: Boolean,
        cleanHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String>,
        displayName: String,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)?
    ): Boolean {
        builtinBackend.stopStreamSync()
        _activeEngineId.value = engineId
        _state.value = TorrentStreamState.Connecting("$badgeLabel — جاري تجهيز البث المباشر...")

        if (autoTune && externalTunedFlag.compareAndSet(false, true)) {
            runCatching { torrServerClient.applyFastStreamSettings(baseUrl) }
                .onFailure { externalTunedFlag.set(false) }
        }

        val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
            infoHash = cleanHash,
            existingMagnet = magnetUri,
            displayName = displayName,
            extraSources = extraSources
        )

        val addResult = torrServerClient.addTorrent(
            rawBaseUrl = baseUrl,
            magnetOrHash = richMagnet,
            title = displayName
        )
        if (addResult.isFailure) {
            return false
        }

        val initialInfo = addResult.getOrThrow()
        val effectiveHash = initialInfo.hash.ifBlank { cleanHash }
        activeTorrServeHash = effectiveHash
        activeTorrServeUrl = baseUrl

        // Ultra-fast metadata poll: if fileIdx is already known, cap at 4 ticks (~280ms) instead of 2.4s!
        // Full pack metadata will still be discovered asynchronously in the background mirror loop.
        var latestInfo = initialInfo
        var waitTicks = 0
        val maxMetaTicks = if (fileIdx != null) 4 else 55
        while (latestInfo.files.isEmpty() && waitTicks < maxMetaTicks && scope.isActive) {
            delay(70L)
            torrServerClient.getTorrentStats(baseUrl, effectiveHash)?.let { latestInfo = it }
            waitTicks++
        }

        var packDispatched = false
        if (latestInfo.files.isNotEmpty() && onPackDiscovered != null) {
            val packFiles = extractPackFiles(effectiveHash, latestInfo.files)
            if (packFiles.isNotEmpty()) {
                packDispatched = true
                runCatching { onPackDiscovered(effectiveHash, packFiles) }
            }
        }

        val chosenFile = torrServerClient.selectBestVideoFile(latestInfo.files, fileIdx)
        val chosenOneBasedIdx = chosenFile?.id ?: ((fileIdx ?: 0) + 1)
        val chosenName = chosenFile?.path?.let { File(it).name } ?: "$displayName.mkv"
        val chosenLength = chosenFile?.length ?: latestInfo.torrentSize

        // Warm head + tail into TorrServer RAM cache concurrently, capped at 950ms so we never stall!
        _state.value = TorrentStreamState.Buffering(
            fileName = "$badgeLabel • $chosenName",
            bufferedPercent = computePreloadPercent(latestInfo).coerceIn(5, 95),
            downloadSpeedBps = latestInfo.downloadSpeedBps,
            seeds = latestInfo.connectedSeeders,
            peers = latestInfo.activePeers.coerceAtLeast(latestInfo.totalPeers)
        )
        val preloadDeferred = scope.async {
            torrServerClient.triggerPreload(
                rawBaseUrl = baseUrl,
                infoHashOrMagnet = effectiveHash,
                fileIndex1Based = chosenOneBasedIdx,
                fileName = chosenName
            )
        }
        withTimeoutOrNull(950L) {
            preloadDeferred.await()
        }
        torrServerClient.getTorrentStats(baseUrl, effectiveHash)?.let { latestInfo = it }

        val streamUrl = torrServerClient.buildStreamUrl(
            rawBaseUrl = baseUrl,
            infoHashOrMagnet = effectiveHash,
            fileIndex1Based = chosenOneBasedIdx,
            fileName = chosenName
        )

        _state.value = TorrentStreamState.Ready(
            localHttpUrl = streamUrl,
            fileName = "$badgeLabel • $chosenName",
            fileSizeBytes = chosenLength,
            downloadSpeedBps = latestInfo.downloadSpeedBps,
            seeds = latestInfo.connectedSeeders,
            peers = latestInfo.activePeers.coerceAtLeast(latestInfo.totalPeers),
            progressPercent = computePreloadPercent(latestInfo)
        )

        mirrorJob?.cancel()
        mirrorJob = scope.launch {
            while (isActive && activeTorrServeHash == effectiveHash) {
                delay(1_200L)
                val stat = torrServerClient.getTorrentStats(baseUrl, effectiveHash) ?: continue
                if (!packDispatched && onPackDiscovered != null && stat.files.isNotEmpty()) {
                    val packFiles = extractPackFiles(effectiveHash, stat.files)
                    if (packFiles.isNotEmpty()) {
                        packDispatched = true
                        runCatching { onPackDiscovered(effectiveHash, packFiles) }
                    }
                }
                _state.value = TorrentStreamState.Ready(
                    localHttpUrl = streamUrl,
                    fileName = "$badgeLabel • $chosenName",
                    fileSizeBytes = chosenLength.coerceAtLeast(stat.torrentSize),
                    downloadSpeedBps = stat.downloadSpeedBps,
                    seeds = stat.connectedSeeders,
                    peers = stat.activePeers.coerceAtLeast(stat.totalPeers),
                    progressPercent = computePreloadPercent(stat)
                )
            }
        }

        return true
    }

    private suspend fun startViaBuiltinEngine(
        cleanHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String>,
        displayName: String,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)?
    ) {
        dropTorrServeActiveIfAny()
        _activeEngineId.value = builtinBackend.id

        mirrorJob?.cancel()
        mirrorJob = scope.launch {
            builtinBackend.state.collect { builtinState ->
                _state.value = builtinState
            }
        }

        builtinBackend.startStream(
            infoHash = cleanHash,
            magnetUri = magnetUri,
            fileIdx = fileIdx,
            extraSources = extraSources,
            displayName = displayName,
            onPackDiscovered = onPackDiscovered
        )
    }

    fun stopAndCleanup() {
        activeRequestKey = null
        val jobToCancel = activeRouterJob
        activeRouterJob = null
        scope.launch {
            jobToCancel?.cancelAndJoin()
            stopActiveBackendInternal(clearRequestKey = true)
            _state.value = TorrentStreamState.Idle
        }
    }

    suspend fun stopAndCleanupSync() {
        activeRequestKey = null
        val jobToCancel = activeRouterJob
        activeRouterJob = null
        jobToCancel?.cancelAndJoin()
        stopActiveBackendInternal(clearRequestKey = true)
        _state.value = TorrentStreamState.Idle
    }

    private suspend fun stopActiveBackendInternal(clearRequestKey: Boolean) {
        if (clearRequestKey) activeRequestKey = null
        mirrorJob?.cancelAndJoin()
        mirrorJob = null
        dropTorrServeActiveIfAny()
        builtinBackend.stopStreamSync()
    }

    private suspend fun dropTorrServeActiveIfAny() {
        val hash = activeTorrServeHash
        val url = activeTorrServeUrl
        activeTorrServeHash = null
        activeTorrServeUrl = null
        if (!hash.isNullOrBlank() && !url.isNullOrBlank()) {
            torrServerClient.dropTorrent(url, hash)
        }
    }

    private fun computePreloadPercent(info: TorrServerTorrentInfo): Int {
        if (info.preloadSize > 0L) {
            return ((info.preloadedBytes * 100L) / info.preloadSize).toInt().coerceIn(0, 100)
        }
        return if (info.stat >= 3) 100 else 15
    }

    companion object {
        private const val TAG = "TorrentBackendRouter"
        private const val EXTERNAL_OFFLINE_CACHE_TTL_MS = 60_000L
        const val BACKEND_EMBEDDED_TORRSERVE = "embedded_torrserve"
        const val BACKEND_TORRSERVE = "torrserve"
        const val BACKEND_LIBTORRENT = "libtorrent"
    }
}
