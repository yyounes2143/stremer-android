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

    init {
        holder.addCallback(this)
        keepScreenOn = true
    }

    fun initializeEngine(
        decoderMode: DecoderMode,
        prefs: UserPreferences
    ): Boolean {
        if (destroyed.get()) return false
        if (initialized.get()) return true
        currentDecoderMode = decoderMode
        lastSubtitlePrefs = prefs

        return runCatching {
            val fontsDir = ensureBundledArabicFonts(context)
            val shaderCacheDir = File(context.cacheDir, "mpv_shaders").apply { mkdirs() }
            val configDir = File(context.filesDir, "mpv_config").apply { mkdirs() }

            MPVLib.create(context.applicationContext)

            // Core rendering & audio pipeline (REX-Player / mpvKt battle-tested defaults + persistent shader cache)
            MPVLib.setOptionString("config", "no")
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
            runCatching { MPVLib.setOptionString("cache-pause-wait", "0.25") }
            MPVLib.setOptionString("cache-secs", "12")
            MPVLib.setOptionString("demuxer-max-bytes", "64MiB")
            MPVLib.setOptionString("demuxer-max-back-bytes", "24MiB")
            MPVLib.setOptionString("demuxer-readahead-secs", "10")
            runCatching { MPVLib.setOptionString("demuxer-seekable-cache", "yes") }
            runCatching { MPVLib.setOptionString("demuxer-lavf-probesize", FAST_PROBESIZE_BYTES.toString()) }
            runCatching { MPVLib.setOptionString("demuxer-lavf-analyzeduration", FAST_ANALYZE_DURATION_SEC) }
            runCatching { MPVLib.setOptionString("demuxer-lavf-probe-info", "no") }
            runCatching { MPVLib.setOptionString("demuxer-mkv-probe-video-duration", "no") }
            runCatching { MPVLib.setOptionString("demuxer-mkv-probe-start-time", "no") }
            runCatching { MPVLib.setOptionString("demuxer-lavf-o", "fflags=+fastseek") }
            runCatching {
                MPVLib.setOptionString(
                    "stream-lavf-o",
                    FAST_STREAM_LAVF_OPTIONS
                )
            }
            MPVLib.setOptionString("tls-verify", "no")
            MPVLib.setOptionString("network-timeout", "15")
            MPVLib.setOptionString("force-seekable", "yes")
            MPVLib.setOptionString("keep-open", "yes")
            MPVLib.setOptionString("save-position-on-quit", "no")

            // Native libass subtitle rendering (HarfBuzz + FriBidi Arabic shaping).
            // Default embeddedfonts=no for network streams so 20-60MB anime font attachments
            // NEVER block frame 1 or duration detection; re-enabled dynamically for local files!
            MPVLib.setOptionString("sub-auto", "no")
            MPVLib.setOptionString("sub-codepage", "UTF-8")
            MPVLib.setOptionString("sub-fix-timing", "yes")
            MPVLib.setOptionString("embeddedfonts", "no")
            MPVLib.setOptionString("sub-fonts-dir", fontsDir.absolutePath)
            MPVLib.setOptionString("sub-use-margins", "yes")
            MPVLib.setOptionString("blend-subtitles", "no")
            MPVLib.setOptionString("sub-ass-force-margins", "yes")
            // Keep anime ASS typesetting/signs intact while allowing clean scaling & positioning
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
            // Keep embedded fonts enabled for instant local disk playback, but disabled for
            // network/TorrServer/P2P streams so 20-60MB MKV font attachments never block Frame 1!
            runCatching { MPVLib.setPropertyString("embeddedfonts", if (isLocalFile) "yes" else "no") }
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
        val clamped = targetMs.coerceAtLeast(0L)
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
            refreshTrackList()
        }
    }

    fun selectSubtitleTrack(trackId: Int) {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyBoolean("sub-visibility", true)
            MPVLib.setPropertyInt("sid", trackId)
            refreshTrackList()
        }
    }

    fun disableSubtitles() {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            MPVLib.setPropertyString("sid", "no")
            MPVLib.setPropertyBoolean("sub-visibility", false)
            _state.update { it.copy(selectedSubId = null) }
            refreshTrackList()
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
            refreshTrackList()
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
        lastSubtitlePrefs = prefs
        lastSubtitleDelayMs = delayMs
        if (destroyed.get() || !initialized.get()) return

        runCatching {
            val fontName = when (prefs.subtitleFontId) {
                1 -> "Tajawal"
                2 -> "Almarai"
                3 -> "Noto Sans Arabic"
                4 -> "Amiri"
                else -> "Cairo"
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
            "track-list/count" -> refreshTrackList()
            "chapter-list/count" -> refreshChapters()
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
            "sid" -> {
                val id = value.toIntOrNull()
                _state.update { it.copy(selectedSubId = id) }
                refreshTrackList()
            }
            "aid" -> {
                val id = value.toIntOrNull()
                _state.update { it.copy(selectedAudioId = id) }
                refreshTrackList()
            }
            "hwdec-current" -> {
                _state.update { it.copy(hwdecCurrent = value) }
                refreshCodecTelemetry()
            }
            "video-params/codec" -> refreshCodecTelemetry()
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
                val durMs = getDurationMs()
                _state.update {
                    it.copy(
                        isReady = true,
                        isBuffering = false,
                        durationMs = if (durMs > 0L) durMs else it.durationMs,
                        errorMessage = null
                    )
                }
                refreshTrackList()
                refreshChapters()
                refreshCodecTelemetry()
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
                refreshCodecTelemetry()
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

    private fun refreshTrackList() {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            val count = MPVLib.getPropertyInt("track-list/count") ?: 0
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

    private fun refreshChapters() {
        if (destroyed.get() || !initialized.get()) return
        runCatching {
            val count = MPVLib.getPropertyInt("chapter-list/count") ?: 0
            if (count <= 0) return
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

    private fun refreshCodecTelemetry() {
        if (destroyed.get() || !initialized.get()) return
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
        const val FAST_STREAM_LAVF_OPTIONS: String =
            "reconnect=1,reconnect_streamed=1,reconnect_delay_max=2,rw_timeout=15000000"

        private val fontsExtractedOnce = AtomicBoolean(false)

        fun isLocalPath(path: String): Boolean {
            return path.startsWith("fdclose://", ignoreCase = true) ||
                path.startsWith("content://", ignoreCase = true) ||
                path.startsWith("file://", ignoreCase = true) ||
                path.startsWith("/")
        }

        private val BUNDLED_FONT_RES = listOf(
            R.font.cairo to "Cairo.ttf",
            R.font.tajawal to "Tajawal.ttf",
            R.font.almarai to "Almarai.ttf",
            R.font.noto_sans_arabic to "NotoSansArabic.ttf",
            R.font.amiri to "Amiri.ttf"
        )

        fun ensureBundledArabicFonts(context: Context): File {
            val dir = File(context.filesDir, "mpv_fonts")
            if (fontsExtractedOnce.get() && dir.exists()) {
                return dir
            }
            dir.mkdirs()
            BUNDLED_FONT_RES.forEach { (resId, fileName) ->
                val out = File(dir, fileName)
                if (!out.exists() || out.length() == 0L) {
                    runCatching {
                        context.resources.openRawResource(resId).use { input ->
                            out.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                }
            }
            fontsExtractedOnce.set(true)
            return dir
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
