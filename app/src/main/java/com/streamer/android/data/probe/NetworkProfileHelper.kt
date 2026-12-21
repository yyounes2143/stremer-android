package com.streamer.android.data.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
 * Dynamically inspects Android's active network metered state & downstream bandwidth capabilities
 * (`ConnectivityManager.isActiveNetworkMetered` + `NetworkCapabilities.linkDownstreamBandwidthKbps`)
 * and combines them with the user's [TurboNetworkMode] preference:
 * - ADAPTIVE (default): Full Turbo on unmetered Wi-Fi, high-speed 12-segment tier on fast 5G/LTE-A,
 *   and conservative battery/quota protection on slower cellular links.
 * - ALWAYS_TURBO: Full Turbo on both Wi-Fi and cellular.
 * - DATA_SAVER: Conservative profile on all networks.
 */
object NetworkProfileHelper {

    private const val FAST_CELLULAR_DOWNSTREAM_KBPS = 45_000 // ~45 Mbps+ (5G / LTE-A)

    fun isNetworkMetered(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.isActiveNetworkMetered ?: false
        }.getOrDefault(false)
    }

    fun getDownstreamBandwidthKbps(context: Context): Int {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps?.linkDownstreamBandwidthKbps ?: 0
        }.getOrDefault(0)
    }

    fun resolveProfile(context: Context, modeKey: String?): AdaptiveNetworkProfile {
        val mode = TurboNetworkMode.fromKey(modeKey)
        val metered = isNetworkMetered(context)
        val downstreamKbps = getDownstreamBandwidthKbps(context)
        val isFastCellular = metered && downstreamKbps >= FAST_CELLULAR_DOWNSTREAM_KBPS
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
        } else if (mode == TurboNetworkMode.ADAPTIVE && isFastCellular) {
            // Fast 5G / LTE-A cellular: unlock 12 parallel TCP sockets & high peer throughput
            // without wasting excess probe quota.
            AdaptiveNetworkProfile(
                isMetered = true,
                isTurboActive = true,
                autoProbeTopCount = 3,
                httpProbeBytes = 524_288,
                httpWarmupDiscardBytes = 131_072,
                streamingMaxConnections = 240,
                streamingConnectionSpeed = 90,
                bulkDownloadMaxConnections = 320,
                bulkDownloadConnectionSpeed = 120,
                maxHttpSegmentsCap = 12
            )
        } else {
            val isStrictSaver = mode == TurboNetworkMode.DATA_SAVER
            AdaptiveNetworkProfile(
                isMetered = metered,
                isTurboActive = false,
                autoProbeTopCount = if (isStrictSaver) 2 else 3,
                httpProbeBytes = 524_288, // 512 KB probe on mobile/saver
                httpWarmupDiscardBytes = 131_072, // Discard first 128 KB Slow Start
                streamingMaxConnections = if (isStrictSaver) 100 else 160,
                streamingConnectionSpeed = if (isStrictSaver) 35 else 60,
                bulkDownloadMaxConnections = if (isStrictSaver) 110 else 180,
                bulkDownloadConnectionSpeed = if (isStrictSaver) 40 else 65,
                maxHttpSegmentsCap = if (isStrictSaver) 4 else 8
            )
        }
    }
}
