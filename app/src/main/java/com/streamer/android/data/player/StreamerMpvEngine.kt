package com.streamer.android.data.player

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.streamer.android.R
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.AddonPresets
import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.MPVNode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

data class MpvTrackInfo(
    val id: Int,
    val type: String, // "audio" or "sub"
    val title: String,
    val lang: String,
    val codec: String,
    val isSelected: Boolean,
    val isExternal: Boolean
) {
    val displayLabel: String
        get() {
            val langName = lang.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
                ?.let { AddonPresets.subtitleLanguageDisplayName(it) }
                ?: ""
            val cleanTitle = title.trim()
            val codecBadge = codec.uppercase(Locale.US)
                .replace("SUBRIP", "SRT")
                .replace("HDMV_PGS_SUBTITLE", "PGS")
                .replace("DVD_SUBTITLE", "VobSub")
                .replace("EAC3", "EAC3")
                .takeIf { it.isNotBlank() }
            val parts = mutableListOf<String>()
            if (cleanTitle.isNotBlank()) parts.add(cleanTitle)
            if (langName.isNotBlank() && !cleanTitle.contains(langName, ignoreCase = true)) {
                parts.add(langName)
            }
            if (parts.isEmpty()) {
                parts.add(if (type == "audio") "Audio #$id" else "Subtitle #$id")
            }
            if (codecBadge != null) parts.add(codecBadge)
            return parts.joinToString(" • ")
        }
}

data class MpvEngineState(
    val isReady: Boolean = false,
    val isPlaying: Boolean = true,
    val isBuffering: Boolean = true,
    val isEnded: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val activeCodecInfo: ActiveCodecInfo = ActiveCodecInfo(),
    val hwdecCurrent: String = "",
    val audioTracks: List<MpvTrackInfo> = emptyList(),
    val subtitleTracks: List<MpvTrackInfo> = emptyList(),
    val selectedAudioId: Int? = null,
    val selectedSubId: Int? = null,
    val chapters: List<MediaChapter> = emptyList(),
    val errorMessage: String? = null
)

/**
 * REX-Player / mpvKt-inspired native libmpv + libass video playback engine.
 *
 * Capabilities:
 * - True native hardware/software decoding modes: Auto (auto-copy), SW (no), HW (mediacodec-copy), +HW (mediacodec)
 * - Instant live hwdec switching without reloading the stream
 * - Full native libass rendering with HarfBuzz + FriBidi Arabic shaping for ASS/SSA/PGS/VobSub/SRT
 * - Native Android content:// playback via fdclose:// ParcelFileDescriptor (zero copy, instant seek)
 * - Native MKV/MP4 chapter-list, track-list, external sub-add, live sub-delay & styling
 */
class StreamerMpvSurfaceView(
    context: Context
) : SurfaceView(context), SurfaceHolder.Callback, MPVLib.EventObserver {

    private val _state = MutableStateFlow(MpvEngineState())
    val state: StateFlow<MpvEngineState> = _state.asStateFlow()

    private val initialized = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)
    private var surfaceAttached = false
    private var pendingLoadPath: String? = null
    private var pendingStartSec: Double = 0.0
    private var currentLoadedSource: String? = null
    private var currentDecoderMode: DecoderMode = DecoderMode.AUTO
    private var lastSubtitlePrefs: UserPreferences? = null
    private var lastSubtitleDelayMs: Long = 0L
    @Volatile private var lastObservedTrackCount: Int = -1
    @Volatile private var lastObservedChapterCount: Int = -1
    @Volatile private var lastCodecTelemetryAtMs: Long = 0L

    init {
        holder.addCallback(this)
        keepScreenOn = false
    }

    fun initializeEngine(
        decoderMode: DecoderMode,
        prefs: UserPreferences,
        isLocalOffline: Boolean = false,
        isRouterNasStream: Boolean = false,
        isLoopbackStream: Boolean = false
    ): Boolean {
        if (destroyed.get()) return false
        if (initialized.get()) return true
        currentDecoderMode = decoderMode
        lastSubtitlePrefs = prefs

        return runCatching {
            val fontsDir = File(context.filesDir, "mpv_fonts")
            val shaderCacheDir = File(context.cacheDir, "mpv_shaders").apply { mkdirs() }
            val configDir = File(context.filesDir, "mpv_config").apply { mkdirs() }
            // Fast-path: if StreamerApp.onCreate() already extracted bundled fonts, skip all disk I/O in <1ms.
            // Otherwise kick off extraction off the UI thread so MpvPlayerScreen never ANRs copying 6.9 MB.
            if (isBundledFontsReadyFast(fontsDir) && isSubfontFallbackReadyFast(configDir, prefs.subtitleFontId)) {
                fontsExtractedOnce.set(true)
            } else {
                val appCtx = context.applicationContext
                val fontId = prefs.subtitleFontId
                Thread({
                    ensureBundledArabicFonts(appCtx)
                    syncMpvConfigFonts(appCtx, configDir, fontId)
                }, "mpv-font-sync").apply {
                    isDaemon = true
                    start()
                }
            }

            MPVLib.create(context.applicationContext)

            // Core rendering & audio pipeline (REX-Player / mpvKt battle-tested defaults + persistent shader cache)
            // Keep config=yes pointing to our clean app-private configDir (no user mpv.conf) so mpv's
            // mp_find_config_file("subfont.ttf") ALWAYS discovers our bundled Arabic+Latin subfont.ttf!
            MPVLib.setOptionString("config", "yes")
            MPVLib.setOptionString("config-dir", configDir.absolutePath)
            MPVLib.setOptionString("load-scripts", "no")
            MPVLib.setOptionString("load-auto-profiles", "no")
            MPVLib.setOptionString("ytdl", "no")
            MPVLib.setOptionString("audio-display", "no")
            MPVLib.setOptionString("vo", "gpu")
            MPVLib.setOptionString("gpu-context", "android")
            MPVLib.setOptionString("opengl-es", "yes")
            runCatching { MPVLib.setOptionString("gpu-shader-cache", "yes") }
            runCatching { MPVLib.setOptionString("gpu-shader-cache-dir", shaderCacheDir.absolutePath) }
            MPVLib.setOptionString("ao", "audiotrack,opensles")

            // True MPV hwdec modes: auto-copy / no / mediacodec-copy / mediacodec
            MPVLib.setOptionString("hwdec", decoderMode.techSubtitle)
            MPVLib.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
            MPVLib.setOptionString("vd-lavc-fast", "yes")
            MPVLib.setOptionString("vd-lavc-skiploopfilter", "nonkey")
            runCatching { MPVLib.setOptionString("vd-lavc-threads", "0") }

            // Ultra-Fast First-Frame RAM Streaming Pipeline:
            // - Keep demuxer cache 100% in RAM (zero flash I/O) with seekable back-cache
            // - Shrink FFmpeg probesize/analyzeduration to 128KB/0.25s + skip deep probe-info
            // - Disable MKV EOF duration/start-time probing so MPV never stalls seeking to 2GB tail
            // - NEVER set multiple_requests=1 (notoriously hangs 5-15s on local TorrServer/proxy sockets!)
            MPVLib.setOptionString("cache", "yes")
            runCatching { MPVLib.setOptionString("cache-on-disk", "no") }
            runCatching { MPVLib.setOptionString("cache-pause", "yes") }
            MPVLib.setOptionString("cache-pause-initial", "no")
            // Zero-Delay Instant-Start + Background Readahead Pipeline (ALL Sources):
            // - NEVER stall playback waiting for a 3-second buffer before Frame 1!
            // - Open & render Frame 1 the millisecond the first keyframe arrives (`cache-pause-initial=no`,
            //   tiny `cache-pause-wait` 0.1s..0.35s), while `demuxer-readahead-secs` + `demuxer-max-bytes`
            //   continuously download upcoming segments smoothly in the background!
            val isFastLoopback = isRouterNasStream || isLoopbackStream
            val isLoopbackTorrent = isLoopbackStream && !isLocalOffline && !isRouterNasStream
            val pauseWait = when {
                isLocalOffline || isRouterNasStream -> "0.1"
                isLoopbackTorrent -> "0.15"
                else -> "0.35"
            }
            val cacheSecs = when {
                isLocalOffline -> "2"
                isRouterNasStream -> "8"
                isLoopbackTorrent -> LOOPBACK_TORRENT_CACHE_SECS
                else -> "45"
            }
            val maxBytes = when {
                isLocalOffline -> "8MiB"
                isRouterNasStream -> "48MiB"
                isLoopbackTorrent -> LOOPBACK_TORRENT_MAX_BYTES
                else -> "96MiB"
            }
            val maxBackBytes = when {
                isLocalOffline -> "4MiB"
                isRouterNasStream -> "16MiB"
                isLoopbackTorrent -> LOOPBACK_TORRENT_MAX_BACK_BYTES
                else -> "32MiB"
            }
            val readaheadSecs = when {
                isLocalOffline -> "2"
                isRouterNasStream -> "10"
                isLoopbackTorrent -> LOOPBACK_TORRENT_READAHEAD_SECS
                else -> "45"
            }
            val probeSize = when {
                isLocalOffline || isRouterNasStream -> NAS_PROBESIZE_BYTES
                isLoopbackTorrent -> LOOPBACK_TORRENT_PROBESIZE_BYTES
                else -> FAST_PROBESIZE_BYTES
            }
            val analyzeDur = when {
                isLocalOffline || isRouterNasStream -> NAS_ANALYZE_DURATION_SEC
                isLoopbackTorrent -> LOOPBACK_TORRENT_ANALYZE_DURATION_SEC
                else -> FAST_ANALYZE_DURATION_SEC
            }
            // CRITICAL FOR BOTH libtorrent4j AND Webtor-Core:
            // MPV's native `demux_mkv` ignores `demuxer-lavf-*` and eagerly seeks to EOF `Cues`
            // on HTTP 206 streams BEFORE Frame 1, forcing a 2-16 MB tail download stall!
            // FFmpeg `lavf` parses MKV sequentially and loads Cues lazily on seek — matching ExoPlayer/Stremio!
            runCatching {
                MPVLib.setOptionString(
                    "demuxer",
                    if (isLoopbackTorrent) LOOPBACK_TORRENT_DEMUXER else DEFAULT_AUTO_DEMUXER
                )
            }
            runCatching { MPVLib.setOptionString("cache-pause-wait", pauseWait) }
            MPVLib.setOptionString("cache-secs", cacheSecs)
            MPVLib.setOptionString("demuxer-max-bytes", maxBytes)
            MPVLib.setOptionString("demuxer-max-back-bytes", maxBackBytes)
            MPVLib.setOptionString("demuxer-readahead-secs", readaheadSecs)
            runCatching { MPVLib.setOptionString("demuxer-seekable-cache", "yes") }
            runCatching { MPVLib.setOptionString("demuxer-lavf-probesize", probeSize.toString()) }
            runCatching { MPVLib.setOptionString("demuxer-lavf-analyzeduration", analyzeDur) }
            runCatching { MPVLib.setOptionString("demuxer-lavf-probe-info", "no") }
            runCatching { MPVLib.setOptionString("demuxer-mkv-probe-video-duration", "no") }
            runCatching { MPVLib.setOptionString("demuxer-mkv-probe-start-time", "no") }
            runCatching {
                MPVLib.setOptionString(
                    "demuxer-lavf-o",
                    if (isLoopbackTorrent) LOOPBACK_TORRENT_DEMUXER_LAVF_OPTIONS else "fflags=+fastseek"
                )
            }
            runCatching {
                MPVLib.setOptionString(
                    "stream-lavf-o",
                    when {
                        isRouterNasStream -> NAS_STREAM_LAVF_OPTIONS
                        isLoopbackTorrent -> LOOPBACK_TORRENT_LAVF_OPTIONS
                        else -> FAST_STREAM_LAVF_OPTIONS
                    }
                )
            }
            MPVLib.setOptionString("tls-verify", "no")
            MPVLib.setOptionString("network-timeout", if (isFastLoopback) "20" else "30")
            MPVLib.setOptionString("force-seekable", "yes")
            MPVLib.setOptionString("keep-open", "yes")
            MPVLib.setOptionString("save-position-on-quit", "no")

            // Native libass subtitle rendering (HarfBuzz + FriBidi Arabic shaping):
            // 1) Disable broken Android system font provider (which returns Latin-only Roboto -> tofu boxes!)
            // 2) Point libass to our bundled Arabic+Latin TTF directory + configDir/subfont.ttf fallback
            // 3) Support both UTF-8 and legacy Windows-1256 Arabic SRT/SSA tracks
            // 4) Keep sub-ass-override=no so anime ASS signs, colors & positioning stay 100% intact!
            MPVLib.setOptionString("sub-auto", "no")
            MPVLib.setOptionString("sub-codepage", SUB_CODEPAGE_ARABIC)
            MPVLib.setOptionString("sub-fix-timing", "yes")
            MPVLib.setOptionString("embeddedfonts", if (isLocalOffline) "yes" else "no")
            MPVLib.setOptionString("sub-font-provider", SUB_FONT_PROVIDER_ANDROID)
            MPVLib.setOptionString("sub-fonts-dir", fontsDir.absolutePath)
            runCatching { MPVLib.setOptionString("osd-fonts-dir", fontsDir.absolutePath) }
            val initialSubFont = resolveSubFontName(prefs.subtitleFontId)
            MPVLib.setOptionString("sub-font", initialSubFont)
            runCatching { MPVLib.setOptionString("osd-font", initialSubFont) }
            MPVLib.setOptionString("sub-use-margins", "yes")
            MPVLib.setOptionString("blend-subtitles", "no")
            MPVLib.setOptionString("sub-ass-force-margins", "yes")
            MPVLib.setOptionString("sub-ass-override", "no")
            // Auto-prefer Arabic audio/subtitle if available in container
            MPVLib.setOptionString("slang", "ara,ar,arabic,eng,en")
            MPVLib.setOptionString("alang", "jpn,ja,eng,en,ara,ar")

            // Disable built-in mpv OSD since Streamer renders its own sleek Compose HUD
            MPVLib.setOptionString("osc", "no")
            MPVLib.setOptionString("osd-level", "0")

            MPVLib.init()
            initialized.set(true)

            applySubtitleStyle(prefs, 0L)
            observeMpvProperties()
            MPVLib.addObserver(this)
            true
        }.onFailure { err ->
            Log.e(TAG, "Failed to initialize libmpv", err)
            _state.update {
                it.copy(
                    isBuffering = false,
                    errorMessage = err.localizedMessage ?: "Failed to initialize MPV engine"
                )
            }
        }.getOrDefault(false)
    }

    private fun observeMpvProperties() {
        MPVLib.observeProperty("time-pos", MPVLib.mpvFormat.MPV_FORMAT_INT64)
        MPVLib.observeProperty("duration", MPVLib.mpvFormat.MPV_FORMAT_DOUBLE)
        MPVLib.observeProperty("demuxer-cache-time", MPVLib.mpvFormat.MPV_FORMAT_INT64)
        MPVLib.observeProperty("pause", MPVLib.mpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("paused-for-cache", MPVLib.mpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("eof-reached", MPVLib.mpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("track-list/count", MPVLib.mpvFormat.MPV_FORMAT_INT64)
        MPVLib.observeProperty("chapter-list/count", MPVLib.mpvFormat.MPV_FORMAT_INT64)
        MPVLib.observeProperty("sid", MPVLib.mpvFormat.MPV_FORMAT_STRING)
        MPVLib.observeProperty("aid", MPVLib.mpvFormat.MPV_FORMAT_STRING)
        MPVLib.observeProperty("hwdec-current", MPVLib.mpvFormat.MPV_FORMAT_STRING)
        MPVLib.observeProperty("video-params/codec", MPVLib.mpvFormat.MPV_FORMAT_STRING)
    }

    fun loadMedia(
        streamUrl: String,
        startPositionMs: Long,
        headers: Map<String, String>
    ) {
        if (destroyed.get() || !initialized.get()) return
        currentLoadedSource = streamUrl

        // Configure HTTP User-Agent & custom headers for Debrid / proxy / P2P streams
        val ua = headers["User-Agent"]
            ?: headers["user-agent"]
            ?: "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        runCatching {
            MPVLib.setPropertyString("user-agent", ua)
            val extraHeaders = headers
                .filterKeys { !it.equals("User-Agent", ignoreCase = true) }
                .entries
                .joinToString(",") { (k, v) -> "$k: $v" }
            if (extraHeaders.isNotBlank()) {
                MPVLib.setPropertyString("http-header-fields", extraHeaders)
            }
        }

        val resolvedPath = resolvePlayableMpvPath(streamUrl)
        if (resolvedPath == null) {
            _state.update {
                it.copy(
                    isBuffering = false,
                    errorMessage = "تعذر فتح ملف الفيديو المحدد في التخزين."
                )
            }
            return
        }

        val startSec = (startPositionMs / 1000.0).coerceAtLeast(0.0)
        _state.update {
            it.copy(
                isReady = false,
                isBuffering = true,
                isEnded = false,
                errorMessage = null,
                positionMs = startPositionMs.coerceAtLeast(0L)
            )
        }

        if (!surfaceAttached) {
            pendingLoadPath = resolvedPath
            pendingStartSec = startSec
            return
        }

        executeLoadFile(resolvedPath, startSec)
    }

    private fun executeLoadFile(path: String, startSec: Double) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            val isLocalFile = isLocalPath(path)
            val isRouterNas = isRouterNasUrl(path)
            val isLoopbackTorrent = isLoopbackStreamUrl(path) && !isLocalFile && !isRouterNas
            // Enable embedded fonts only for local disk playback so 20-60MB MKV font attachments
            // never block Frame 1 over HTTP/TorrServer/P2P streams; bundled Arabic TTFs handle unstyled tracks.
            runCatching { MPVLib.setPropertyString("embeddedfonts", if (isLocalFile) "yes" else "no") }
            runCatching {
                MPVLib.setPropertyString(
                    "demuxer",
                    if (isLoopbackTorrent) LOOPBACK_TORRENT_DEMUXER else DEFAULT_AUTO_DEMUXER
                )
            }
            runCatching {
                MPVLib.setPropertyString(
                    "demuxer-lavf-o",
                    if (isLoopbackTorrent) LOOPBACK_TORRENT_DEMUXER_LAVF_OPTIONS else "fflags=+fastseek"
                )
            }
            runCatching { MPVLib.setPropertyString("cache-pause-initial", "no") }
            runCatching {
                MPVLib.setPropertyString(
                    "cache-pause-wait",
                    when {
                        isLocalFile || isRouterNas -> "0.1"
                        isLoopbackTorrent -> "0.15"
                        else -> "0.35"
                    }
                )
            }
            runCatching {
                MPVLib.setPropertyString(
                    "cache-secs",
                    when {
                        isLocalFile -> "2"
                        isRouterNas -> "8"
                        isLoopbackTorrent -> LOOPBACK_TORRENT_CACHE_SECS
                        else -> "45"
                    }
                )
            }
            runCatching {
                MPVLib.setPropertyString(
                    "demuxer-max-bytes",
                    when {
                        isLocalFile -> "8MiB"
                        isRouterNas -> "48MiB"
                        isLoopbackTorrent -> LOOPBACK_TORRENT_MAX_BYTES
                        else -> "96MiB"
                    }
                )
            }
            runCatching {
                MPVLib.setPropertyString(
                    "demuxer-max-back-bytes",
                    when {
                        isLocalFile -> "4MiB"
                        isRouterNas -> "16MiB"
                        isLoopbackTorrent -> LOOPBACK_TORRENT_MAX_BACK_BYTES
                        else -> "32MiB"
                    }
                )
            }
            runCatching {
                MPVLib.setPropertyString(
                    "demuxer-readahead-secs",
                    when {
                        isLocalFile -> "2"
                        isRouterNas -> "10"
                        isLoopbackTorrent -> LOOPBACK_TORRENT_READAHEAD_SECS
                        else -> "45"
                    }
                )
            }
            if (startSec > 1.0) {
                MPVLib.setOptionString("start", String.format(Locale.US, "+%.2f", startSec))
            } else {
                MPVLib.setOptionString("start", "none")
            }
            MPVLib.command("loadfile", path, "replace")
            MPVLib.setPropertyBoolean("pause", false)
        }.onFailure { err ->
            Log.e(TAG, "MPV loadfile failed", err)
            _state.update {
                it.copy(
                    isBuffering = false,
                    errorMessage = err.localizedMessage ?: "تعذر تحميل ملف الفيديو."
                )
            }
        }
    }

    /**
     * Converts Android `content://` URIs into native `fdclose://<fd>` descriptors
     * (the exact technique used by REX-Player & mpvKt for zero-copy SAF/MediaStore playback!).
     */
    private fun resolvePlayableMpvPath(rawUrl: String): String? {
        return when {
            rawUrl.startsWith("content://", ignoreCase = true) -> {
                runCatching {
                    val pfd = context.contentResolver.openFileDescriptor(Uri.parse(rawUrl), "r")
                        ?: return null
                    val fd = pfd.detachFd()
                    "fdclose://$fd"
                }.getOrNull()
            }
            rawUrl.startsWith("file://", ignoreCase = true) -> {
                Uri.parse(rawUrl).path
            }
            else -> rawUrl
        }
    }

    // -------------------------------------------------------------------------
    // LIVE PLAYBACK CONTROLS (ALL INSTANT — ZERO RELOAD)
    // -------------------------------------------------------------------------

    fun setPlaying(play: Boolean) {
        if (destroyed.get() || !initialized.get()) return
        runCatching { MPVLib.setPropertyBoolean("pause", !play) }
    }

    fun togglePlayPause() {
        setPlaying(!_state.value.isPlaying)
    }

    fun seekToMs(targetMs: Long, exact: Boolean = false) {
        if (destroyed.get() || !initialized.get()) return
        val dur = getDurationMs()
        val clamped = if (dur > 0L) targetMs.coerceIn(0L, dur) else targetMs.coerceAtLeast(0L)
        val secStr = String.format(Locale.US, "%.3f", clamped / 1000.0)
        // On network / loopback torrent streams, absolute+exact forces decoding 10-30MB of extra
        // frames before the seek timestamp; keyframe seeking lands 3-5x faster with zero extra stall!
        val allowExact = exact && currentLoadedSource?.let { isLocalPath(it) } == true
        val mode = if (allowExact) "absolute+exact" else "absolute+keyframes"
        runCatching {
            MPVLib.command("seek", secStr, mode)
            _state.update { it.copy(positionMs = clamped) }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyDouble("speed", speed.toDouble().coerceIn(0.25, 4.0))
        }
    }

    fun setDecoderModeLive(mode: DecoderMode) {
        currentDecoderMode = mode
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyString("hwdec", mode.techSubtitle)
            refreshCodecTelemetry()
        }
    }

    fun setAspectResizeMode(resizeMode: Int) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            when (resizeMode) {
                // RESIZE_MODE_ZOOM (crop to fill)
                4 -> {
                    MPVLib.setPropertyString("video-aspect-override", "-1")
                    MPVLib.setPropertyString("keepaspect", "yes")
                    MPVLib.setPropertyDouble("panscan", 1.0)
                }
                // RESIZE_MODE_FILL (stretch)
                3 -> {
                    MPVLib.setPropertyDouble("panscan", 0.0)
                    MPVLib.setPropertyString("keepaspect", "no")
                }
                // RESIZE_MODE_FIT (default aspect ratio)
                else -> {
                    MPVLib.setPropertyDouble("panscan", 0.0)
                    MPVLib.setPropertyString("keepaspect", "yes")
                    MPVLib.setPropertyString("video-aspect-override", "-1")
                }
            }
        }
    }

    fun selectAudioTrack(trackId: Int) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyInt("aid", trackId)
            applySelectedAudioInMemory(trackId)
        }
    }

    fun selectSubtitleTrack(trackId: Int) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyBoolean("sub-visibility", true)
            MPVLib.setPropertyInt("sid", trackId)
            applySelectedSubInMemory(trackId)
        }
    }

    fun disableSubtitles() {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyString("sid", "no")
            MPVLib.setPropertyBoolean("sub-visibility", false)
            applySelectedSubInMemory(null)
        }
    }

    /**
     * Adds an external subtitle file (SRT / ASS / VTT) directly into libmpv's libass engine
     * and selects it immediately with full Arabic HarfBuzz/FriBidi shaping and styling!
     */
    fun addAndSelectExternalSubtitleFile(
        localPath: String,
        title: String,
        langCode: String
    ) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyBoolean("sub-visibility", true)
            MPVLib.command("sub-add", localPath, "select", title, langCode.ifBlank { "ar" })
            lastSubtitlePrefs?.let { applySubtitleStyle(it, lastSubtitleDelayMs) }
            refreshTrackList(force = true)
        }.onFailure { err ->
            Log.w(TAG, "sub-add failed for $localPath: ${err.message}")
        }
    }

    fun setSubtitleDelayMs(delayMs: Long) {
        lastSubtitleDelayMs = delayMs
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyDouble("sub-delay", delayMs / 1000.0)
        }
    }

    fun applySubtitleStyle(prefs: UserPreferences, delayMs: Long = lastSubtitleDelayMs) {
        val prevFontId = lastSubtitlePrefs?.subtitleFontId
        lastSubtitlePrefs = prefs
        lastSubtitleDelayMs = delayMs
        if (destroyed.get() || !initialized.get()) return

        runCatching {
            val fontName = resolveSubFontName(prefs.subtitleFontId)
            if (prevFontId != null && prevFontId != prefs.subtitleFontId) {
                val appCtx = context.applicationContext
                val newFontId = prefs.subtitleFontId
                val configDir = File(appCtx.filesDir, "mpv_config")
                Thread({
                    syncMpvConfigFonts(appCtx, configDir, newFontId)
                }, "mpv-subfont-swap").apply {
                    isDaemon = true
                    start()
                }
            }
            val textColorHex = when (prefs.subtitleColorIndex) {
                1 -> "#FFFFE066"
                2 -> "#FF67E8F9"
                3 -> "#FF86EFAC"
                4 -> "#FFFCD34D"
                else -> "#FFFFFFFF"
            }
            val outlineColorHex = when (prefs.subtitleOutlineColorIndex) {
                1 -> "#FF0A1633"
                2 -> "#FF22262E"
                else -> "#FF000000"
            }
            val bgAlpha = (prefs.subtitleBgOpacity.coerceIn(0f, 0.92f) * 255f).roundToInt().coerceIn(0, 255)
            val bgColorHex = String.format(Locale.US, "#%02X05070D", bgAlpha)

            // Map bottomPaddingDp (8..220) to MPV sub-pos (100=bottom .. 55=higher)
            val posPercent = (100f - ((prefs.subtitleBottomPaddingDp - 8f) / 212f) * 42f)
                .roundToInt()
                .coerceIn(55, 100)

            // Map fontSizeSp (13..40) to MPV 720p virtual canvas font size (28..84)
            val mpvFontSize = (prefs.subtitleFontSizeSp * 2.15f).roundToInt().coerceIn(26, 86)
            val mpvBorderSize = (prefs.subtitleOutlineWidth * 0.95f).toDouble().coerceIn(0.0, 6.0)
            val mpvShadowOffset = (prefs.subtitleShadowBlur * 0.28f).toDouble().coerceIn(0.0, 4.0)

            MPVLib.setPropertyString("sub-font", fontName)
            MPVLib.setPropertyInt("sub-font-size", mpvFontSize)
            MPVLib.setPropertyBoolean("sub-bold", prefs.subtitleBold)
            MPVLib.setPropertyString("sub-color", textColorHex)
            MPVLib.setPropertyDouble("sub-border-size", mpvBorderSize)
            MPVLib.setPropertyString("sub-border-color", outlineColorHex)
            MPVLib.setPropertyString("sub-back-color", bgColorHex)
            MPVLib.setPropertyDouble("sub-shadow-offset", mpvShadowOffset)
            MPVLib.setPropertyInt("sub-pos", posPercent)
            MPVLib.setPropertyDouble("sub-delay", delayMs / 1000.0)
        }
    }

    fun getCurrentPositionMs(): Long {
        if (destroyed.get() || !initialized.get()) return _state.value.positionMs
        val sec = runCatching { MPVLib.getPropertyDouble("time-pos") }.getOrNull()
        return if (sec != null && sec >= 0.0) (sec * 1000.0).toLong() else _state.value.positionMs
    }

    fun getDurationMs(): Long {
        if (destroyed.get() || !initialized.get()) return _state.value.durationMs
        val sec = runCatching { MPVLib.getPropertyDouble("duration") }.getOrNull()
        return if (sec != null && sec > 0.0) (sec * 1000.0).toLong() else _state.value.durationMs
    }

    fun destroyEngine() {
        if (!destroyed.compareAndSet(false, true)) return
        keepScreenOn = false
        runCatching { holder.removeCallback(this) }
        if (initialized.compareAndSet(true, false)) {
            runCatching { MPVLib.removeObserver(this) }
            if (surfaceAttached) {
                surfaceAttached = false
                runCatching { MPVLib.setPropertyString("vo", "null") }
                runCatching { MPVLib.detachSurface() }
            }
            runCatching { MPVLib.destroy() }
        }
        // Clean up temporary external subtitle files written during this session
        runCatching {
            com.streamer.android.data.power.StorageCacheCleaner.sweepDirectoryContents(
                File(context.cacheDir, "mpv_subs")
            )
        }
    }

    // -------------------------------------------------------------------------
    // SURFACE HOLDER CALLBACKS
    // -------------------------------------------------------------------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.attachSurface(holder.surface)
            MPVLib.setOptionString("force-window", "yes")
            MPVLib.setPropertyString("vo", "gpu")
            surfaceAttached = true

            val queued = pendingLoadPath
            if (queued != null) {
                pendingLoadPath = null
                executeLoadFile(queued, pendingStartSec)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (destroyed.get() || !initialized.get() || width <= 0 || height <= 0) return
        runCatching {
            MPVLib.setPropertyString("android-surface-size", "${width}x${height}")
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (destroyed.get() || !initialized.get()) return
        surfaceAttached = false
        runCatching {
            MPVLib.setPropertyString("vo", "null")
            MPVLib.setOptionString("force-window", "no")
            MPVLib.detachSurface()
        }
    }

    // -------------------------------------------------------------------------
    // MPVLib.EventObserver CALLBACKS (CALLED ON NATIVE MPV THREAD)
    // -------------------------------------------------------------------------

    override fun eventProperty(property: String) {
        if (destroyed.get()) return
    }

    override fun eventProperty(property: String, value: Long) {
        if (destroyed.get()) return
        when (property) {
            "time-pos" -> {
                val ms = (value * 1000L).coerceAtLeast(0L)
                _state.update { it.copy(positionMs = ms, isReady = true) }
            }
            "duration" -> {
                val ms = (value * 1000L).coerceAtLeast(0L)
                _state.update { it.copy(durationMs = ms) }
            }
            "demuxer-cache-time" -> {
                val ms = (value * 1000L).coerceAtLeast(0L)
                _state.update { it.copy(bufferedMs = ms) }
            }
            "track-list/count" -> refreshTrackList(force = false)
            "chapter-list/count" -> refreshChapters(force = false)
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        if (destroyed.get()) return
        when (property) {
            "pause" -> _state.update { it.copy(isPlaying = !value) }
            "paused-for-cache" -> _state.update { it.copy(isBuffering = value) }
            "eof-reached" -> _state.update { it.copy(isEnded = value, isPlaying = if (value) false else it.isPlaying) }
        }
    }

    override fun eventProperty(property: String, value: String) {
        if (destroyed.get()) return
        when (property) {
            "sid" -> applySelectedSubInMemory(value.toIntOrNull())
            "aid" -> applySelectedAudioInMemory(value.toIntOrNull())
            "hwdec-current" -> {
                _state.update { it.copy(hwdecCurrent = value) }
                refreshCodecTelemetry(force = false)
            }
            "video-params/codec" -> refreshCodecTelemetry(force = false)
        }
    }

    override fun eventProperty(property: String, value: Double) {
        if (destroyed.get()) return
        when (property) {
            "duration" -> {
                if (value > 0.0) {
                    val ms = (value * 1000.0).toLong().coerceAtLeast(0L)
                    _state.update { it.copy(durationMs = ms) }
                }
            }
            "time-pos" -> {
                if (value >= 0.0) {
                    val ms = (value * 1000.0).toLong().coerceAtLeast(0L)
                    _state.update { it.copy(positionMs = ms, isReady = true) }
                }
            }
        }
    }

    override fun eventProperty(property: String, value: MPVNode) {
        if (destroyed.get()) return
    }

    override fun event(eventId: Int) {
        if (destroyed.get()) return
        when (eventId) {
            MPVLib.mpvEventId.MPV_EVENT_FILE_LOADED -> {
                lastObservedTrackCount = -1
                lastObservedChapterCount = -1
                val durMs = getDurationMs()
                _state.update {
                    it.copy(
                        isReady = true,
                        isBuffering = false,
                        durationMs = if (durMs > 0L) durMs else it.durationMs,
                        errorMessage = null
                    )
                }
                refreshTrackList(force = true)
                refreshChapters(force = true)
                refreshCodecTelemetry(force = true)
            }
            MPVLib.mpvEventId.MPV_EVENT_PLAYBACK_RESTART -> {
                val durMs = getDurationMs()
                _state.update {
                    it.copy(
                        isReady = true,
                        isBuffering = false,
                        durationMs = if (durMs > 0L) durMs else it.durationMs
                    )
                }
                refreshCodecTelemetry(force = false)
            }
            MPVLib.mpvEventId.MPV_EVENT_END_FILE -> {
                val dur = _state.value.durationMs
                val pos = _state.value.positionMs
                if (!_state.value.isReady && dur <= 0L) {
                    _state.update {
                        it.copy(
                            isBuffering = false,
                            errorMessage = "تعذر تشغيل هذا الملف أو الرابط في محرك MPV. يمكنك إعادة المحاولة أو التبديل إلى محرك ExoPlayer."
                        )
                    }
                } else if (dur > 0L && pos >= dur - 4_000L) {
                    _state.update { it.copy(isEnded = true, isPlaying = false, isBuffering = false) }
                }
            }
        }
    }

    private fun applySelectedAudioInMemory(audioId: Int?) {
        _state.update { cur ->
            val updated = if (cur.audioTracks.isEmpty()) {
                cur.audioTracks
            } else {
                cur.audioTracks.map { tr ->
                    val want = tr.id == audioId
                    if (tr.isSelected == want) tr else tr.copy(isSelected = want)
                }
            }
            cur.copy(audioTracks = updated, selectedAudioId = audioId)
        }
    }

    private fun applySelectedSubInMemory(subId: Int?) {
        _state.update { cur ->
            val updated = if (cur.subtitleTracks.isEmpty()) {
                cur.subtitleTracks
            } else {
                cur.subtitleTracks.map { tr ->
                    val want = tr.id == subId
                    if (tr.isSelected == want) tr else tr.copy(isSelected = want)
                }
            }
            cur.copy(subtitleTracks = updated, selectedSubId = subId)
        }
    }

    private fun refreshTrackList(force: Boolean = false) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            val count = MPVLib.getPropertyInt("track-list/count") ?: 0
            if (!force && count == lastObservedTrackCount) return
            lastObservedTrackCount = count
            val audios = mutableListOf<MpvTrackInfo>()
            val subs = mutableListOf<MpvTrackInfo>()
            var selAid: Int? = null
            var selSid: Int? = null

            for (i in 0 until count) {
                val type = MPVLib.getPropertyString("track-list/$i/type").orEmpty()
                if (type != "audio" && type != "sub") continue
                val id = MPVLib.getPropertyInt("track-list/$i/id") ?: continue
                val title = MPVLib.getPropertyString("track-list/$i/title").orEmpty()
                val lang = MPVLib.getPropertyString("track-list/$i/lang").orEmpty()
                val codec = MPVLib.getPropertyString("track-list/$i/codec").orEmpty()
                val selected = MPVLib.getPropertyBoolean("track-list/$i/selected") == true
                val external = MPVLib.getPropertyBoolean("track-list/$i/external") == true
                val info = MpvTrackInfo(
                    id = id,
                    type = type,
                    title = title,
                    lang = lang,
                    codec = codec,
                    isSelected = selected,
                    isExternal = external
                )
                if (type == "audio") {
                    audios.add(info)
                    if (selected) selAid = id
                } else {
                    subs.add(info)
                    if (selected) selSid = id
                }
            }

            _state.update {
                it.copy(
                    audioTracks = audios,
                    subtitleTracks = subs,
                    selectedAudioId = selAid,
                    selectedSubId = selSid
                )
            }
        }
    }

    private fun refreshChapters(force: Boolean = false) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            val count = MPVLib.getPropertyInt("chapter-list/count") ?: 0
            if (count <= 0) return
            if (!force && count == lastObservedChapterCount) return
            lastObservedChapterCount = count
            val list = mutableListOf<MediaChapter>()
            for (i in 0 until count) {
                val startSec = MPVLib.getPropertyDouble("chapter-list/$i/time") ?: continue
                val title = MPVLib.getPropertyString("chapter-list/$i/title")
                    ?.takeIf { it.isNotBlank() }
                    ?: "Chapter ${i + 1}"
                list.add(
                    MediaChapter(
                        index = i,
                        title = title,
                        startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L),
                        endMs = null
                    )
                )
            }
            if (list.isNotEmpty()) {
                _state.update { it.copy(chapters = MediaChapterParser.normalizeChapters(list)) }
            }
        }
    }

    private fun refreshCodecTelemetry(force: Boolean = false) {
        if (destroyed.get() || !initialized.get()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastCodecTelemetryAtMs < 200L) return
        lastCodecTelemetryAtMs = now
        runCatching {
            val vCodecRaw = MPVLib.getPropertyString("video-params/codec").orEmpty().lowercase(Locale.US)
            val pixFmt = MPVLib.getPropertyString("video-params/pixelformat").orEmpty().lowercase(Locale.US)
            val height = MPVLib.getPropertyInt("video-params/h") ?: 0
            val aCodecRaw = MPVLib.getPropertyString("audio-params/codec").orEmpty().lowercase(Locale.US)
            val channels = MPVLib.getPropertyInt("audio-params/channel-count") ?: 0
            val hwCur = MPVLib.getPropertyString("hwdec-current").orEmpty()

            val is10Bit = pixFmt.contains("10") || pixFmt.contains("p010")
            val vBase = when {
                vCodecRaw.contains("hevc") || vCodecRaw.contains("h265") -> "HEVC"
                vCodecRaw.contains("av1") -> "AV1"
                vCodecRaw.contains("h264") || vCodecRaw.contains("avc") -> "H.264"
                vCodecRaw.contains("vp9") -> "VP9"
                vCodecRaw.isNotBlank() -> vCodecRaw.uppercase(Locale.US)
                else -> ""
            }
            val vLabel = if (is10Bit && vBase.isNotBlank()) "$vBase 10-bit" else vBase
            val resLabel = when {
                height >= 2000 -> "4K"
                height >= 1400 -> "1440p"
                height >= 1000 -> "1080p"
                height >= 700 -> "720p"
                height > 0 -> "${height}p"
                else -> ""
            }
            val aBase = when {
                aCodecRaw.contains("truehd") -> "TrueHD"
                aCodecRaw.contains("dts") -> "DTS"
                aCodecRaw.contains("eac3") -> "EAC3"
                aCodecRaw.contains("ac3") -> "AC3"
                aCodecRaw.contains("opus") -> "Opus"
                aCodecRaw.contains("flac") -> "FLAC"
                aCodecRaw.contains("aac") -> "AAC"
                aCodecRaw.isNotBlank() -> aCodecRaw.uppercase(Locale.US)
                else -> ""
            }
            val chLabel = when (channels) {
                8 -> "7.1"
                6 -> "5.1"
                2 -> "2.0"
                else -> ""
            }
            val aLabel = listOf(aBase, chLabel).filter { it.isNotBlank() }.joinToString(" ")

            _state.update {
                it.copy(
                    hwdecCurrent = hwCur,
                    activeCodecInfo = ActiveCodecInfo(
                        videoCodecLabel = vLabel,
                        audioCodecLabel = aLabel,
                        resolutionLabel = resLabel,
                        isHardwareVideo = hwCur.isNotBlank() && hwCur != "no"
                    )
                )
            }
        }
    }

    companion object {
        private const val TAG = "StreamerMpvEngine"
        const val FAST_PROBESIZE_BYTES: Int = 131_072 // 128 KB ultra-fast container probe
        const val FAST_ANALYZE_DURATION_SEC: String = "0.25"
        const val NAS_PROBESIZE_BYTES: Int = 65_536   // 64 KB instant local loopback probe (VLC-speed start)
        const val NAS_ANALYZE_DURATION_SEC: String = "0.15"
        const val DEFAULT_AUTO_DEMUXER: String = "" // libmpv auto-detect MUST be empty string (NEVER "auto"!)
        const val LOOPBACK_TORRENT_DEMUXER: String = "lavf"
        const val LOOPBACK_TORRENT_PROBESIZE_BYTES: Int = 131_072
        const val LOOPBACK_TORRENT_ANALYZE_DURATION_SEC: String = "0.25"
        const val LOOPBACK_TORRENT_CACHE_SECS: String = "15"
        const val LOOPBACK_TORRENT_MAX_BYTES: String = "32MiB"
        const val LOOPBACK_TORRENT_MAX_BACK_BYTES: String = "8MiB"
        const val LOOPBACK_TORRENT_READAHEAD_SECS: String = "12"
        const val LOOPBACK_TORRENT_DEMUXER_LAVF_OPTIONS: String = "fflags=+fastseek+nobuffer"
        const val FAST_STREAM_LAVF_OPTIONS: String =
            "reconnect=1,reconnect_streamed=1,reconnect_delay_max=4,rw_timeout=45000000"
        const val NAS_STREAM_LAVF_OPTIONS: String = "rw_timeout=15000000"
        const val LOOPBACK_TORRENT_LAVF_OPTIONS: String =
            "reconnect=1,reconnect_streamed=1,reconnect_delay_max=2,rw_timeout=20000000"
        const val SUB_FONT_PROVIDER_ANDROID: String = "none"
        const val SUB_CODEPAGE_ARABIC: String = "utf8:cp1256"
        const val BUNDLED_FONTS_SCHEMA_VERSION: String = "v4_full_arabic_glyphs_24_fonts_2026"

        private val fontsExtractedOnce = AtomicBoolean(false)
        private val fontsExtractLock = Any()
        @Volatile private var lastSyncedSubfontId: Int = -1

        fun isLocalPath(path: String): Boolean {
            return path.startsWith("fdclose://", ignoreCase = true) ||
                path.startsWith("content://", ignoreCase = true) ||
                path.startsWith("file://", ignoreCase = true) ||
                path.startsWith("/")
        }

        fun isRouterNasUrl(path: String): Boolean {
            return path.startsWith("http://127.0.0.1:", ignoreCase = true) &&
                path.contains("/nas/", ignoreCase = true)
        }

        fun isLoopbackStreamUrl(path: String): Boolean {
            return path.startsWith("http://127.0.0.1:", ignoreCase = true) ||
                path.startsWith("http://localhost:", ignoreCase = true)
        }

        fun resolveSubFontName(fontId: Int): String =
            com.streamer.android.ui.theme.SubtitleFontCatalog.byId(fontId).mpvFontName

        /**
         * Selects a complete Arabic + Latin TrueType font for `<config-dir>/subfont.ttf` fallback.
         * All 24 bundled Arabic fonts include full Arabic + Latin + punctuation coverage.
         */
        fun resolveSubfontFallbackResId(fontId: Int): Int =
            com.streamer.android.ui.theme.SubtitleFontCatalog.byId(fontId).resId

        private val BUNDLED_FONT_RES: List<Pair<Int, String>>
            get() = com.streamer.android.ui.theme.SubtitleFontCatalog.all.map { it.resId to it.ttfFileName }

        private fun isFontSchemaUpToDate(dir: File): Boolean {
            val stamp = File(dir, ".fonts_schema_version")
            return stamp.exists() && runCatching { stamp.readText().trim() }.getOrNull() == BUNDLED_FONTS_SCHEMA_VERSION
        }

        private fun markFontSchemaUpToDate(dir: File) {
            runCatching { File(dir, ".fonts_schema_version").writeText(BUNDLED_FONTS_SCHEMA_VERSION) }
        }

        private fun isBundledFontsReadyFast(dir: File): Boolean {
            if (fontsExtractedOnce.get()) return true
            return isFontSchemaUpToDate(dir) &&
                File(dir, "cairo.ttf").length() > 0L &&
                File(dir, "noto_sans_arabic.ttf").length() > 0L
        }

        private fun isSubfontFallbackReadyFast(configDir: File, fontId: Int): Boolean {
            val targetResId = resolveSubfontFallbackResId(fontId)
            if (lastSyncedSubfontId == targetResId && File(configDir, "subfont.ttf").length() > 0L) {
                return true
            }
            val meta = File(configDir, ".subfont_meta")
            val expected = "$BUNDLED_FONTS_SCHEMA_VERSION:$targetResId"
            return File(configDir, "subfont.ttf").length() > 0L &&
                meta.exists() &&
                runCatching { meta.readText().trim() }.getOrNull() == expected
        }

        fun ensureBundledArabicFonts(context: Context): File {
            val dir = File(context.filesDir, "mpv_fonts")
            if (isBundledFontsReadyFast(dir)) {
                fontsExtractedOnce.set(true)
                return dir
            }
            synchronized(fontsExtractLock) {
                if (isBundledFontsReadyFast(dir)) {
                    fontsExtractedOnce.set(true)
                    return dir
                }
                dir.mkdirs()
                val forceOverwrite = !isFontSchemaUpToDate(dir)
                BUNDLED_FONT_RES.forEach { (resId, fileName) ->
                    val out = File(dir, fileName)
                    if (forceOverwrite || !out.exists() || out.length() == 0L) {
                        runCatching {
                            context.resources.openRawResource(resId).use { input ->
                                out.outputStream().use { output -> input.copyTo(output) }
                            }
                        }
                    }
                }
                markFontSchemaUpToDate(dir)
                fontsExtractedOnce.set(true)
            }
            return dir
        }

        /**
         * Syncs ONLY the single selected `<config-dir>/subfont.ttf` fallback (no longer duplicates
         * all 24 TTFs into `<config-dir>/fonts/`, since `sub-fonts-dir` points straight to `mpv_fonts/`).
         * Cleans up any legacy duplicate `<config-dir>/fonts/` directory left by older builds.
         */
        fun syncMpvConfigFonts(context: Context, configDir: File, fontId: Int) {
            configDir.mkdirs()
            val legacyDupDir = File(configDir, "fonts")
            if (legacyDupDir.exists()) {
                runCatching { legacyDupDir.deleteRecursively() }
            }
            if (isSubfontFallbackReadyFast(configDir, fontId)) {
                lastSyncedSubfontId = resolveSubfontFallbackResId(fontId)
                return
            }
            synchronized(fontsExtractLock) {
                val targetResId = resolveSubfontFallbackResId(fontId)
                val expectedMeta = "$BUNDLED_FONTS_SCHEMA_VERSION:$targetResId"
                val subfontFile = File(configDir, "subfont.ttf")
                val metaFile = File(configDir, ".subfont_meta")
                if (isSubfontFallbackReadyFast(configDir, fontId)) {
                    lastSyncedSubfontId = targetResId
                    return
                }
                runCatching {
                    context.resources.openRawResource(targetResId).use { input ->
                        subfontFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    metaFile.writeText(expectedMeta)
                    lastSyncedSubfontId = targetResId
                }
            }
        }

        /**
         * Copies a content:// URI or raw subtitle text into a clean local file so libmpv's `sub-add`
         * can load it directly with native libass rendering.
         */
        fun writeTempSubtitleFile(
            context: Context,
            contentBytes: ByteArray,
            extension: String = "srt"
        ): File {
            val dir = File(context.cacheDir, "mpv_subs").apply { mkdirs() }
            val ext = extension.lowercase(Locale.US).takeIf { it in setOf("srt", "ass", "ssa", "vtt") } ?: "srt"
            val file = File(dir, "sub_${System.currentTimeMillis()}.$ext")
            file.writeBytes(contentBytes)
            return file
        }
    }
}
