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
    private val torrServeAutoTuneProvider: suspend () -> Boolean,
    private val hasCachedTorrentProvider: (String) -> Boolean = { TorrentFileCacheStore.hasCachedTorrent(it) }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
    val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    private val _activeEngineId = MutableStateFlow(BACKEND_LIBTORRENT)
    val activeEngineId: StateFlow<String> = _activeEngineId.asStateFlow()

    private val _lastFallbackReason = MutableStateFlow<String?>(null)
    val lastFallbackReason: StateFlow<String?> = _lastFallbackReason.asStateFlow()

    private val _torrServerStatus = MutableStateFlow(
        TorrServerStatus(
            isAvailable = false,
            baseUrl = embeddedTorrServer?.baseUrl ?: TorrServerClient.DEFAULT_TORRSERVE_URL
        )
    )
    val torrServerStatus: StateFlow<TorrServerStatus> = _torrServerStatus.asStateFlow()

    @Volatile private var activeRouterJob: Job? = null
    @Volatile private var mirrorJob: Job? = null
    @Volatile private var idleCleanupJob: Job? = null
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

    fun isHashActive(infoHash: String?): Boolean {
        val cleanHash = infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return false
        val cur = _state.value
        val activeState = cur is TorrentStreamState.Connecting ||
            cur is TorrentStreamState.Buffering ||
            cur is TorrentStreamState.Ready
        if (!activeState) return false
        return activeTorrServeHash.equals(cleanHash, ignoreCase = true) ||
            activeRequestKey?.startsWith("$cleanHash:") == true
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
     * Ensures the appropriate torrent backend is ready while strictly honoring user mode locks:
     * - BUILTIN_ONLY: strictly prewarms libtorrent4j ONLY and stops Webtor-Core if running.
     * - EMBEDDED_TORRSERVE: strictly starts Webtor-Core ONLY and shuts down idle libtorrent4j.
     * - AUTO: prewarms ONLY the primary preferred backend (never boots both engines simultaneously!).
     */
    suspend fun ensureEmbeddedOrExternalReady(applyAutoTune: Boolean = true): TorrServerStatus {
        val mode = runCatching { engineModeProvider() }.getOrDefault(TorrentEngineMode.BUILTIN_ONLY)
        when (mode) {
            TorrentEngineMode.BUILTIN_ONLY -> {
                embeddedTorrServer?.let { emb ->
                    if (emb.isProcessAlive()) {
                        runCatching { emb.stopSafely() }
                    }
                }
                (builtinBackend as? TorrentStreamingEngine)?.prewarmSession()
                val lockedStatus = TorrServerStatus(
                    isAvailable = false,
                    baseUrl = embeddedTorrServer?.baseUrl ?: TorrServerClient.DEFAULT_TORRSERVE_URL,
                    errorMessage = "الوضع مقفل على محرك libtorrent RAM فقط."
                )
                _torrServerStatus.value = lockedStatus
                return lockedStatus
            }

            TorrentEngineMode.EMBEDDED_TORRSERVE -> {
                (builtinBackend as? TorrentStreamingEngine)?.shutdownIfIdle()
                val embedded = embeddedTorrServer?.ensureRunning(applyAutoTune = applyAutoTune)
                val status = embedded ?: TorrServerStatus(
                    isAvailable = false,
                    baseUrl = TorrServerClient.DEFAULT_TORRSERVE_URL,
                    errorMessage = "محرك Webtor-Core المدمج غير متوفر على هذا الجهاز."
                )
                _torrServerStatus.value = status
                return status
            }

            TorrentEngineMode.AUTO -> {
                // Single-engine prewarm: boot ONLY the primary default engine (libtorrent Rasterbar 2.0 for
                // cold magnets). Webtor-Core v3.0 starts lazily ONLY when a cached `.torrent` is played
                // or if Rasterbar is unavailable — eliminating dual-engine RAM/UDP boot!
                if (runCatching { builtinBackend.isAvailable() }.getOrDefault(true)) {
                    (builtinBackend as? TorrentStreamingEngine)?.prewarmSession()
                    val status = TorrServerStatus(
                        isAvailable = embeddedTorrServer?.isProcessAlive() == true,
                        baseUrl = embeddedTorrServer?.baseUrl ?: TorrServerClient.DEFAULT_TORRSERVE_URL,
                        errorMessage = "سيُستخدم محرك Rasterbar 2.0 تلقائياً (Webtor يعمل عند الحاجة)."
                    )
                    _torrServerStatus.value = status
                    return status
                }
                val embedded = embeddedTorrServer?.ensureRunning(applyAutoTune = applyAutoTune)
                if (embedded != null) {
                    _torrServerStatus.value = embedded
                    if (embedded.isAvailable) return embedded
                }
                return embedded ?: TorrServerStatus(
                    isAvailable = false,
                    baseUrl = TorrServerClient.DEFAULT_TORRSERVE_URL,
                    errorMessage = "سيُستخدم محرك Rasterbar 2.0 تلقائياً."
                )
            }
        }
    }

    /**
     * Immediately stops whichever engine is forbidden by the newly selected [mode]
     * and prepares the selected engine so switching modes in Settings takes instant effect.
     */
    suspend fun onEngineModeChanged(mode: TorrentEngineMode, applyAutoTune: Boolean = true): TorrServerStatus {
        return when (mode) {
            TorrentEngineMode.BUILTIN_ONLY -> {
                dropTorrServeActiveIfAny()
                embeddedTorrServer?.let { emb ->
                    if (emb.isProcessAlive()) {
                        runCatching { emb.stopSafely() }
                    }
                }
                _activeEngineId.value = builtinBackend.id
                _lastFallbackReason.value = null
                (builtinBackend as? TorrentStreamingEngine)?.prewarmSession()
                val status = TorrServerStatus(
                    isAvailable = false,
                    baseUrl = embeddedTorrServer?.baseUrl ?: TorrServerClient.DEFAULT_TORRSERVE_URL,
                    errorMessage = "الوضع مقفل على libtorrent RAM فقط."
                )
                _torrServerStatus.value = status
                status
            }

            TorrentEngineMode.EMBEDDED_TORRSERVE -> {
                builtinBackend.stopStreamSync()
                (builtinBackend as? TorrentStreamingEngine)?.shutdownIfIdle()
                _lastFallbackReason.value = null
                refreshTorrServerAvailability(customUrl = null, applyAutoTune = applyAutoTune)
            }

            TorrentEngineMode.AUTO -> {
                _lastFallbackReason.value = null
                refreshTorrServerAvailability(customUrl = null, applyAutoTune = applyAutoTune)
            }
        }
    }

    suspend fun refreshTorrServerAvailability(
        customUrl: String? = null,
        applyAutoTune: Boolean = false
    ): TorrServerStatus {
        invalidateExternalProbeCache()
        val mode = runCatching { engineModeProvider() }.getOrDefault(TorrentEngineMode.AUTO)

        // Strictly never start Webtor-Core when the user locked BUILTIN_ONLY!
        if (mode == TorrentEngineMode.BUILTIN_ONLY && customUrl.isNullOrBlank()) {
            embeddedTorrServer?.let { emb ->
                if (emb.isProcessAlive()) {
                    runCatching { emb.stopSafely() }
                }
            }
            val locked = TorrServerStatus(
                isAvailable = false,
                baseUrl = embeddedTorrServer?.baseUrl ?: TorrServerClient.DEFAULT_TORRSERVE_URL,
                errorMessage = "الوضع مقفل على محرك libtorrent RAM فقط."
            )
            _torrServerStatus.value = locked
            return locked
        }

        if (customUrl.isNullOrBlank() && embeddedTorrServer != null) {
            val emb = embeddedTorrServer.ensureRunning(applyAutoTune = applyAutoTune)
            _torrServerStatus.value = emb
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

            val mode = runCatching { engineModeProvider() }.getOrDefault(TorrentEngineMode.BUILTIN_ONLY)
            val autoTune = runCatching { torrServeAutoTuneProvider() }.getOrDefault(true)

            when (mode) {
                TorrentEngineMode.BUILTIN_ONLY -> {
                    // STRICT libtorrent RAM ONLY — never probe, start, or fall back to Webtor-Core!
                    _lastFallbackReason.value = null
                    startViaBuiltinEngine(cleanHash, magnetUri, fileIdx, extraSources, displayName, onPackDiscovered)
                }

                TorrentEngineMode.EMBEDDED_TORRSERVE -> {
                    // STRICT Webtor-Core ONLY — never start, redirect, or fall back to libtorrent4j!
                    _lastFallbackReason.value = null
                    builtinBackend.stopStreamSync()
                    (builtinBackend as? TorrentStreamingEngine)?.shutdownIfIdle()

                    val embStatus = embeddedTorrServer?.ensureRunning(applyAutoTune = autoTune)
                    if (embStatus != null) {
                        _torrServerStatus.value = embStatus
                        if (embStatus.isAvailable) {
                            val embeddedBadge = if (embStatus.version.contains("Webtor", ignoreCase = true)) {
                                "Webtor-Core v3.0 ⚡"
                            } else {
                                "TorrServer ⚡"
                            }
                            val ok = startViaTorrServe(
                                baseUrl = embStatus.baseUrl,
                                engineId = BACKEND_EMBEDDED_TORRSERVE,
                                badgeLabel = embeddedBadge,
                                serverVersion = embStatus.version,
                                autoTune = false,
                                cleanHash = cleanHash,
                                magnetUri = magnetUri,
                                fileIdx = fileIdx,
                                extraSources = extraSources,
                                displayName = displayName,
                                onPackDiscovered = onPackDiscovered
                            )
                            if (ok) return@launch
                            activeRequestKey = null
                            _state.value = TorrentStreamState.Error(
                                "تعذر إضافة التورنت إلى محرك Webtor-Core v3.0 المدمج. (الوضع مقفل على Webtor فقط — يمكنك تجربة الوضع التلقائي من الإعدادات)"
                            )
                            return@launch
                        }
                    }

                    activeRequestKey = null
                    val detail = embStatus?.errorMessage?.takeIf { it.isNotBlank() }
                        ?: "محرك Webtor-Core v3.0 المدمج غير متوفر حالياً."
                    _state.value = TorrentStreamState.Error(
                        "$detail (الوضع مقفل على Webtor فقط — لن يتم التحويل إلى libtorrent)"
                    )
                }

                TorrentEngineMode.AUTO -> {
                    // CACHE-AWARE SMART AUTO ROUTING:
                    // 1) If `.torrent` metadata is ALREADY cached locally -> Webtor-Core v3.0 FIRST
                    //    (0ms /torrent/upload, pure RAM LRU, zero disk writes), falling back to Rasterbar 2.0.
                    // 2) If cold uncached magnet -> libtorrent Rasterbar 2.0 FIRST
                    //    (fastest C++ DHT/tracker discovery + parallel HTTPS mirror race + saves `.torrent`
                    //    to shared cache so future plays hit Webtor-Core v3.0 in 0ms!), falling back to Webtor-Core.
                    val hasCachedTorrent = runCatching { hasCachedTorrentProvider(cleanHash) }.getOrDefault(false)
                    val preferWebtorFirst = resolveAutoPreferredEngine(hasCachedTorrent) == BACKEND_EMBEDDED_TORRSERVE

                    if (preferWebtorFirst) {
                        var embeddedFailReason: String? = null
                        if (embeddedTorrServer != null) {
                            val embStatus = embeddedTorrServer.ensureRunning(applyAutoTune = autoTune)
                            _torrServerStatus.value = embStatus
                            if (embStatus.isAvailable) {
                                _lastFallbackReason.value = null
                                val embeddedBadge = if (embStatus.version.contains("Webtor", ignoreCase = true)) {
                                    "Webtor-Core v3.0 ⚡"
                                } else {
                                    "TorrServer ⚡"
                                }
                                val ok = startViaTorrServe(
                                    baseUrl = embStatus.baseUrl,
                                    engineId = BACKEND_EMBEDDED_TORRSERVE,
                                    badgeLabel = embeddedBadge,
                                    serverVersion = embStatus.version,
                                    autoTune = false,
                                    cleanHash = cleanHash,
                                    magnetUri = magnetUri,
                                    fileIdx = fileIdx,
                                    extraSources = extraSources,
                                    displayName = displayName,
                                    onPackDiscovered = onPackDiscovered
                                )
                                if (ok) return@launch
                                embeddedFailReason = "تعذر بدء التورنت عبر Webtor-Core v3.0"
                            } else {
                                embeddedFailReason = embStatus.errorMessage
                            }
                        }

                        // Seamless zero-delay fallback to libtorrent Rasterbar 2.0
                        _lastFallbackReason.value = embeddedFailReason
                        Log.i(TAG, "AUTO (cached) falling back to Rasterbar 2.0 ($embeddedFailReason)")
                        startViaBuiltinEngine(cleanHash, magnetUri, fileIdx, extraSources, displayName, onPackDiscovered)
                    } else {
                        // Cold uncached magnet: Rasterbar 2.0 first for fastest C++ DHT/tracker resolution
                        if (runCatching { builtinBackend.isAvailable() }.getOrDefault(true)) {
                            _lastFallbackReason.value = null
                            Log.i(TAG, "AUTO (cold magnet) selecting libtorrent Rasterbar 2.0 first for $cleanHash")
                            startViaBuiltinEngine(cleanHash, magnetUri, fileIdx, extraSources, displayName, onPackDiscovered)
                            return@launch
                        }

                        // Fallback to Webtor-Core v3.0 if Rasterbar backend is unavailable
                        val embStatus = embeddedTorrServer?.ensureRunning(applyAutoTune = autoTune)
                        if (embStatus != null) {
                            _torrServerStatus.value = embStatus
                            if (embStatus.isAvailable) {
                                val ok = startViaTorrServe(
                                    baseUrl = embStatus.baseUrl,
                                    engineId = BACKEND_EMBEDDED_TORRSERVE,
                                    badgeLabel = "Webtor-Core v3.0 ⚡",
                                    serverVersion = embStatus.version,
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
                        _lastFallbackReason.value = "Rasterbar غير متوفر"
                        startViaBuiltinEngine(cleanHash, magnetUri, fileIdx, extraSources, displayName, onPackDiscovered)
                    }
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
        serverVersion: String,
        autoTune: Boolean,
        cleanHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String>,
        displayName: String,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)?
    ): Boolean {
        idleCleanupJob?.cancel()
        idleCleanupJob = null
        _activeEngineId.value = engineId

        val uploadUnsupported = torrServerClient.isUploadKnownUnsupported(baseUrl, serverVersion)
        // Tier 0 (0ms): Check persistent `.torrent` cache for full metainfo + trackers + exact file list!
        val cachedBytes = TorrentFileCacheStore.getCachedBytes(cleanHash)
        val cachedRecord = if (cachedBytes != null) TorrentFileCacheStore.getCachedSummary(cleanHash) else null

        _state.value = TorrentStreamState.Connecting(
            if (cachedBytes != null && !uploadUnsupported) {
                "$badgeLabel — ملف .torrent جاهز • بدء فوري للبث..."
            } else {
                "$badgeLabel — جاري تجهيز البث المباشر..."
            }
        )

        if (autoTune && externalTunedFlag.compareAndSet(false, true)) {
            runCatching { torrServerClient.applyFastStreamSettings(baseUrl) }
                .onFailure { externalTunedFlag.set(false) }
        }

        val enrichedSources = if (cachedRecord != null && cachedRecord.trackerUrls.isNotEmpty()) {
            extraSources + cachedRecord.trackerUrls.map { "tracker:$it" }
        } else {
            extraSources
        }

        val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
            infoHash = cleanHash,
            existingMagnet = magnetUri,
            displayName = displayName,
            extraSources = enrichedSources
        )

        // Upload verified `.torrent` directly via `/torrent/upload` only when server supports it;
        // skips wasted 404 round-trips on Webtor-Core v1.0/v2.0 immediately while keeping v3.0 upload active!
        val addResult = torrServerClient.addTorrentPreferringFileWithMode(
            rawBaseUrl = baseUrl,
            magnetOrHash = richMagnet,
            torrentBytes = if (uploadUnsupported) null else cachedBytes,
            title = displayName
        )
        if (addResult.isFailure) {
            return false
        }

        val added = addResult.getOrThrow()
        val initialInfo = added.info
        val effectiveHash = initialInfo.hash.ifBlank { cleanHash }
        activeTorrServeHash = effectiveHash
        activeTorrServeUrl = baseUrl

        val cachedTargetVideo = cachedRecord?.selectTargetVideo(
            preferredFileIdx = fileIdx,
            filenameHint = displayName
        )

        var latestInfo = initialInfo
        var waitTicks = 0
        // When metadata is already present (via /torrent/upload or disk cache), proceed in 0ms!
        // When resolving a pure magnet link, wait cleanly for DHT/tracker/HTTPS mirror metadata
        // while streaming live peer/seed counts to the UI (exits immediately the millisecond metadata arrives).
        val needsLiveMagnetMeta = latestInfo.files.isEmpty() && !(added.usedTorrentUpload && cachedTargetVideo != null)
        val maxMetaTicks = if (needsLiveMagnetMeta) 100 else 0 // 6*100ms + 94*250ms = ~24.1s max for pure magnets
        while (latestInfo.files.isEmpty() && waitTicks < maxMetaTicks && scope.isActive) {
            delay(if (waitTicks < 6) 100L else 250L)
            torrServerClient.getTorrentStats(baseUrl, effectiveHash)?.let { latestInfo = it }
            waitTicks++
            if (latestInfo.files.isEmpty() && (waitTicks == 2 || waitTicks % 3 == 0)) {
                val peers = latestInfo.activePeers.coerceAtLeast(latestInfo.totalPeers)
                val seeds = latestInfo.connectedSeeders
                _state.value = TorrentStreamState.Connecting(
                    "$badgeLabel — جاري جلب بيانات المغنت • البذور: $seeds • الأقران: $peers"
                )
            }
        }
        if (needsLiveMagnetMeta && latestInfo.files.isEmpty() && cachedTargetVideo == null) {
            Log.w(TAG, "Webtor-Core magnet metadata timed out for $effectiveHash (peers=${latestInfo.totalPeers})")
            return false
        }

        var packDispatched = false
        if (onPackDiscovered != null) {
            val packFiles = when {
                latestInfo.files.isNotEmpty() -> extractPackFiles(effectiveHash, latestInfo.files)
                cachedRecord != null -> extractPackFilesFromCached(effectiveHash, cachedRecord)
                else -> emptyList()
            }
            if (packFiles.isNotEmpty()) {
                packDispatched = true
                runCatching { onPackDiscovered(effectiveHash, packFiles) }
            }
        }

        val chosenFile = torrServerClient.selectBestVideoFile(latestInfo.files, fileIdx)
        val allowAutoZero = engineId == BACKEND_EMBEDDED_TORRSERVE &&
            fileIdx == null &&
            chosenFile == null &&
            cachedTargetVideo == null
        val chosenOneBasedIdx = chosenFile?.id
            ?: cachedTargetVideo?.let { it.fileIdx + 1 }
            ?: if (allowAutoZero) 0 else ((fileIdx ?: 0) + 1)
        val chosenName = chosenFile?.path?.let { File(it).name }
            ?: cachedTargetVideo?.fileName
            ?: "$displayName.mkv"
        val chosenLength = chosenFile?.length
            ?: cachedTargetVideo?.length
            ?: latestInfo.torrentSize

        // For external TorrServer MatriX only, trigger bounded head+tail RAM preload (max 280ms headstart)
        // and cancel explicitly on timeout so no orphan request races `&play`.
        // Skip completely on ALL embedded Webtor-Core versions (`1.0`/`2.0`/`3.0`+): Webtor-Core v3.0 already
        // auto-pins Piece 0 + Piece 1 + Tail on offset-0 `/stream` open (go-webtor-engine/engine.go:815-825).
        val isEmbeddedWebtor = engineId == BACKEND_EMBEDDED_TORRSERVE &&
            (uploadUnsupported || torrServerClient.isEmbeddedWebtorCore(serverVersion))
        val shouldTriggerPreload = !isEmbeddedWebtor
        if (shouldTriggerPreload) {
            val preloadDeferred = scope.async {
                runCatching {
                    torrServerClient.triggerPreload(
                        rawBaseUrl = baseUrl,
                        infoHashOrMagnet = effectiveHash,
                        fileIndex1Based = chosenOneBasedIdx,
                        fileName = chosenName,
                        allowAutoZero = allowAutoZero
                    )
                }
            }
            val finished = withTimeoutOrNull(PRELOAD_HEADSTART_MS) {
                preloadDeferred.await()
            }
            if (finished == null) {
                preloadDeferred.cancel()
            }
        }

        val streamUrl = torrServerClient.buildStreamUrl(
            rawBaseUrl = baseUrl,
            infoHashOrMagnet = effectiveHash,
            fileIndex1Based = chosenOneBasedIdx,
            fileName = chosenName,
            allowAutoZero = allowAutoZero
        )

        val initialReady = TorrentStreamState.Ready(
            localHttpUrl = streamUrl,
            fileName = "$badgeLabel • $chosenName",
            fileSizeBytes = chosenLength,
            downloadSpeedBps = latestInfo.downloadSpeedBps,
            seeds = latestInfo.connectedSeeders,
            peers = latestInfo.activePeers.coerceAtLeast(latestInfo.totalPeers),
            progressPercent = computePreloadPercent(latestInfo)
        )
        _state.value = initialReady

        // Release any idle libtorrent4j DHT/UDP session asynchronously AFTER emitting Ready
        // so synchronous DHT save + C++ teardown never delays stream startup!
        idleCleanupJob = scope.launch {
            if (_activeEngineId.value == engineId && activeTorrServeHash == effectiveHash) {
                (builtinBackend as? TorrentStreamingEngine)?.shutdownIfIdle()
            }
        }

        mirrorJob?.cancel()
        mirrorJob = scope.launch {
            var lastEmitted = initialReady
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
                val nextReady = TorrentStreamState.Ready(
                    localHttpUrl = streamUrl,
                    fileName = "$badgeLabel • $chosenName",
                    fileSizeBytes = chosenLength.coerceAtLeast(stat.torrentSize),
                    downloadSpeedBps = stat.downloadSpeedBps,
                    seeds = stat.connectedSeeders,
                    peers = stat.activePeers.coerceAtLeast(stat.totalPeers),
                    progressPercent = computePreloadPercent(stat)
                )
                if (nextReady != lastEmitted) {
                    lastEmitted = nextReady
                    _state.value = nextReady
                }
            }
        }

        return true
    }

    private fun extractPackFilesFromCached(
        effectiveHash: String,
        record: CachedTorrentRecord
    ): List<TorrentPackFile> {
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        return record.files.mapNotNull { entry ->
            val ext = entry.fileName.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext !in videoExts) return@mapNotNull null
            val (parsedSeason, parsedEpisode) = EpisodeFilenameParser.parseSeasonEpisode(entry.fileName, entry.path)
            TorrentPackFile(
                infoHash = effectiveHash,
                fileIdx = entry.fileIdx,
                fileName = entry.fileName,
                relativePath = entry.path,
                sizeBytes = entry.length,
                parsedSeason = parsedSeason,
                parsedEpisode = parsedEpisode,
                isVideoFile = true
            )
        }
    }

    private suspend fun startViaBuiltinEngine(
        cleanHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String>,
        displayName: String,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)?
    ) {
        idleCleanupJob?.cancel()
        idleCleanupJob = null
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

        // Release any idle embedded Webtor-Core JNI session asynchronously off the startup critical path
        // (stopActiveBackendInternal already dropped any active torrent hash).
        embeddedTorrServer?.let { emb ->
            idleCleanupJob = scope.launch {
                if (_activeEngineId.value == builtinBackend.id && activeTorrServeHash == null && emb.isProcessAlive()) {
                    runCatching { emb.stopSafely() }
                }
            }
        }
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
        idleCleanupJob?.cancel()
        idleCleanupJob = null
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
        const val PRELOAD_HEADSTART_MS: Long = 280L
        const val BACKEND_EMBEDDED_TORRSERVE = "embedded_torrserve"
        const val BACKEND_TORRSERVE = "torrserve"
        const val BACKEND_LIBTORRENT = "libtorrent"

        /**
         * Cache-aware AUTO routing decision:
         * - Cached `.torrent` file available -> Webtor-Core v3.0 (0ms `/torrent/upload`, pure RAM LRU)
         * - Cold uncached magnet -> libtorrent Rasterbar 2.0 (fastest C++ DHT/tracker discovery + cache save)
         */
        fun resolveAutoPreferredEngine(hasCachedTorrent: Boolean): String =
            if (hasCachedTorrent) BACKEND_EMBEDDED_TORRSERVE else BACKEND_LIBTORRENT
    }
}
