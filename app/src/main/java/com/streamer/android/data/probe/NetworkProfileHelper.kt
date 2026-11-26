package com.streamer.android.data.probe

import android.content.Context
import android.net.ConnectivityManager
import com.streamer.android.data.model.TurboNetworkMode

data class AdaptiveNetworkProfile(
    val isMetered: Boolean,
    val isTurboActive: Boolean,
    val autoProbeTopCount: Int,
    val httpProbeBytes: Int,
    val httpWarmupDiscardBytes: Int,
    val streamingMaxConnections: Int,
    val streamingConnectionSpeed: Int,
    val bulkDownloadMaxConnections: Int,
    val bulkDownloadConnectionSpeed: Int,
    val maxHttpSegmentsCap: Int
) {
    fun effectiveHttpSegments(userPreferred: Int): Int =
        userPreferred.coerceIn(2, maxHttpSegmentsCap)
}

/**
 * Dynamically inspects Android's active network metered state (`ConnectivityManager.isActiveNetworkMetered`)
 * and combines it with the user's [TurboNetworkMode] preference:
 * - ADAPTIVE (default): Full Turbo on unmetered Wi-Fi, automatic battery & quota protection on metered cellular.
 * - ALWAYS_TURBO: Full Turbo on both Wi-Fi and cellular.
 * - DATA_SAVER: Conservative profile on all networks.
 */
object NetworkProfileHelper {

    fun isNetworkMetered(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.isActiveNetworkMetered ?: false
        }.getOrDefault(false)
    }

    fun resolveProfile(context: Context, modeKey: String?): AdaptiveNetworkProfile {
        val mode = TurboNetworkMode.fromKey(modeKey)
        val metered = isNetworkMetered(context)
        val turbo = when (mode) {
            TurboNetworkMode.ALWAYS_TURBO -> true
            TurboNetworkMode.DATA_SAVER -> false
            TurboNetworkMode.ADAPTIVE -> !metered
        }

        return if (turbo) {
            AdaptiveNetworkProfile(
                isMetered = metered,
                isTurboActive = true,
                autoProbeTopCount = 5,
                httpProbeBytes = 1_048_576, // 1 MB single-request joint probe (256 KB warmup + 768 KB tail goodput)
                httpWarmupDiscardBytes = 262_144, // Discard first 256 KB TCP Slow Start
                streamingMaxConnections = 360,
                streamingConnectionSpeed = 120,
                bulkDownloadMaxConnections = 500,
                bulkDownloadConnectionSpeed = 160,
                maxHttpSegmentsCap = 16
            )
        } else {
            val isStrictSaver = mode == TurboNetworkMode.DATA_SAVER
            AdaptiveNetworkProfile(
                isMetered = metered,
                isTurboActive = false,
                autoProbeTopCount = if (isStrictSaver) 2 else 3,
                httpProbeBytes = 524_288, // 512 KB probe on mobile/saver
                httpWarmupDiscardBytes = 131_072, // Discard first 128 KB Slow Start
                streamingMaxConnections = if (isStrictSaver) 100 else 140,
                streamingConnectionSpeed = if (isStrictSaver) 35 else 50,
                bulkDownloadMaxConnections = if (isStrictSaver) 110 else 150,
                bulkDownloadConnectionSpeed = if (isStrictSaver) 40 else 55,
                maxHttpSegmentsCap = if (isStrictSaver) 4 else 6
            )
        }
    }
}
