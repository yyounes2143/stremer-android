package com.streamer.android.data.player

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import java.util.ArrayList
import java.util.Locale

/**
 * Player Decoder Modes inspired by MPV / Next Player:
 * - AUTO    (auto-copy)       : Smart hardware decoding + FFmpeg audio + automatic software fallback
 * - SW      (no)              : Full software decoding (c2.android.* / dav1d / FFmpeg) for 10-bit HEVC, Hi10P, AV1 & DTS
 * - HW      (mediacodec-copy) : Hardware MediaCodec + TextureView compatibility mode (synchronous queueing)
 * - HW_PLUS (mediacodec)      : Direct zero-copy Hardware MediaCodec + SurfaceView + async queueing (peak 4K/HDR)
 */
enum class DecoderMode(
    val id: String,
    val badgeTag: String,
    val titleEn: String,
    val techSubtitle: String,
    val descAr: String,
    val descEn: String
) {
    AUTO(
        id = "AUTO",
        badgeTag = "AutoCopy",
        titleEn = "Auto",
        techSubtitle = "auto-copy",
        descAr = "اختيار ذكي تلقائي مع تحويل آمن للبرمجي عند الحاجة",
        descEn = "Smart auto selection with safe software fallback"
    ),
    SW(
        id = "SW",
        badgeTag = "SW",
        titleEn = "SW",
        techSubtitle = "no",
        descAr = "فك ترميز برمجي كامل (ممتاز لـ 10-bit HEVC وAV1 والأنمي)",
        descEn = "Full software decoding (best for 10-bit HEVC, AV1 & anime)"
    ),
    HW(
        id = "HW",
        badgeTag = "HW",
        titleEn = "HW",
        techSubtitle = "mediacodec-copy",
        descAr = "تسريع عتادي متوافق عبر TextureView لتفادي التقطيع والألوان",
        descEn = "Compatible hardware decoding via TextureView"
    ),
    HW_PLUS(
        id = "HW_PLUS",
        badgeTag = "+HW",
        titleEn = "+HW",
        techSubtitle = "mediacodec",
        descAr = "تسريع عتادي مباشر فائق السلاسة لـ 4K وHDR بأقل استهلاك بطارية",
        descEn = "Direct zero-copy hardware decoding for smooth 4K & HDR"
    );

    val usesTextureView: Boolean
        get() = this == HW

    companion object {
        fun fromId(raw: String?): DecoderMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: AUTO
    }
}

data class ActiveCodecInfo(
    val videoCodecLabel: String = "",
    val audioCodecLabel: String = "",
    val resolutionLabel: String = "",
    val isHardwareVideo: Boolean = true
) {
    val summaryLine: String
        get() = listOf(videoCodecLabel, resolutionLabel, audioCodecLabel)
            .filter { it.isNotBlank() }
            .joinToString(" • ")
}

@OptIn(UnstableApi::class)
object PlayerDecoderFactory {

    /**
     * Builds a Media3 [DefaultRenderersFactory] tailored to the selected [DecoderMode].
     * Always enables Jellyfin's FFmpeg audio renderer for DTS, TrueHD, AC3, EAC3, Opus & FLAC.
     */
    fun createRenderersFactory(
        context: Context,
        mode: DecoderMode,
        skipDecoderName: String? = null,
        forceCompatFallback: Boolean = false
    ): DefaultRenderersFactory {
        val effectiveMode = if (forceCompatFallback && mode == DecoderMode.HW_PLUS) DecoderMode.HW else mode

        val selector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            val baseList = if (!skipDecoderName.isNullOrBlank() && all.size > 1) {
                all.filterNot { it.name.equals(skipDecoderName, ignoreCase = true) }.ifEmpty { all }
            } else {
                all
            }

            if (!MimeTypes.isVideo(mimeType)) {
                return@MediaCodecSelector baseList
            }

            when (effectiveMode) {
                DecoderMode.SW -> {
                    // Prioritize software-only codecs (c2.android.hevc.decoder, c2.android.av1-dav1d, OMX.google.*)
                    val sw = baseList.filter { isSoftwareCodec(it) }
                    val hw = baseList.filterNot { isSoftwareCodec(it) }
                    sw + hw
                }
                DecoderMode.HW_PLUS, DecoderMode.HW -> {
                    // Prioritize true hardware codecs, keeping software as emergency fallback
                    val hw = baseList.filterNot { isSoftwareCodec(it) }
                    val sw = baseList.filter { isSoftwareCodec(it) }
                    hw + sw
                }
                DecoderMode.AUTO -> {
                    // Hardware first, software right behind for seamless decoder fallback
                    val hw = baseList.filterNot { isSoftwareCodec(it) }
                    val sw = baseList.filter { isSoftwareCodec(it) }
                    hw + sw
                }
            }
        }

        val extensionMode = when {
            effectiveMode == DecoderMode.SW || forceCompatFallback ->
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            // EXTENSION_RENDERER_MODE_ON keeps rock-solid native Android MediaCodecAudioRenderer
            // for standard AAC/Opus/MP3/FLAC (e.g. anime MKVs) while automatically activating
            // Jellyfin's FfmpegAudioRenderer for DTS, TrueHD, AC3, EAC3, Vorbis & ALAC!
            else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        }

        return object : DefaultRenderersFactory(context) {
            @Suppress("DEPRECATION")
            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>
            ) {
                val renderer = TextRenderer(output, outputLooper)
                renderer.experimentalSetLegacyDecodingEnabled(true)
                out.add(renderer)
            }
        }
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(extensionMode)
            .setMediaCodecSelector(selector)
            .apply {
                // HW (mediacodec-copy) and fallback mode disable async queueing for chipset stability
                if (effectiveMode == DecoderMode.HW || forceCompatFallback) {
                    forceDisableMediaCodecAsynchronousQueueing()
                }
            }
    }

    private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
        if (info.softwareOnly) return true
        val lower = info.name.lowercase(Locale.US)
        return lower.startsWith("c2.android.") ||
            lower.startsWith("omx.google.") ||
            lower.contains("sw") ||
            lower.contains("dav1d") ||
            lower.contains("ffmpeg")
    }

    fun describeFormats(videoFormat: Format?, audioFormat: Format?, mode: DecoderMode): ActiveCodecInfo {
        val vCodec = videoFormat?.let { fmt ->
            val mime = fmt.sampleMimeType.orEmpty().lowercase(Locale.US)
            val codecs = fmt.codecs.orEmpty().lowercase(Locale.US)
            val is10Bit = codecs.contains("hvc1.2") ||
                codecs.contains("hev1.2") ||
                codecs.contains("av01.0.08m.10") ||
                codecs.contains("av01.0.12m.10") ||
                fmt.colorInfo?.lumaBitdepth == 10
            val base = when {
                mime.contains("dolby") || codecs.startsWith("dvhe") || codecs.startsWith("dvh1") -> "Dolby Vision"
                mime.contains("hevc") -> "HEVC"
                mime.contains("av01") || mime.contains("av1") -> "AV1"
                mime.contains("avc") -> "H.264"
                mime.contains("vp9") -> "VP9"
                mime.contains("vp8") -> "VP8"
                mime.isNotBlank() -> mime.substringAfter("video/").uppercase(Locale.US)
                else -> ""
            }
            if (is10Bit && base.isNotBlank() && !base.contains("10")) "$base 10-bit" else base
        }.orEmpty()

        val res = videoFormat?.let { fmt ->
            val h = fmt.height
            when {
                h >= 2000 -> "4K"
                h >= 1400 -> "1440p"
                h >= 1000 -> "1080p"
                h >= 700 -> "720p"
                h > 0 -> "${h}p"
                else -> ""
            }
        }.orEmpty()

        val aCodec = audioFormat?.let { fmt ->
            val mime = fmt.sampleMimeType.orEmpty().lowercase(Locale.US)
            val base = when {
                mime.contains("truehd") -> "TrueHD"
                mime.contains("dts") -> "DTS"
                mime.contains("eac3-joc") -> "Atmos"
                mime.contains("eac3") -> "EAC3"
                mime.contains("ac3") -> "AC3"
                mime.contains("opus") -> "Opus"
                mime.contains("flac") -> "FLAC"
                mime.contains("mp4a") || mime.contains("aac") -> "AAC"
                mime.isNotBlank() -> mime.substringAfter("audio/").uppercase(Locale.US)
                else -> ""
            }
            val ch = when (fmt.channelCount) {
                8 -> "7.1"
                6 -> "5.1"
                2 -> "2.0"
                else -> ""
            }
            listOf(base, ch).filter { it.isNotBlank() }.joinToString(" ")
        }.orEmpty()

        return ActiveCodecInfo(
            videoCodecLabel = vCodec,
            audioCodecLabel = aCodec,
            resolutionLabel = res,
            isHardwareVideo = mode != DecoderMode.SW
        )
    }
}
