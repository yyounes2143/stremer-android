package com.streamer.android.data.torrent

import android.app.ActivityManager
import android.content.Context
import com.streamer.android.data.probe.AdaptiveNetworkProfile
import kotlin.math.roundToInt

enum class DeviceResourceTier(
    val labelAr: String,
    val labelEn: String
) {
    STANDARD("تلقائي (قياسي)", "Auto (Standard)"),
    HIGH("تلقائي (عالي)", "Auto (High)"),
    ULTRA("تلقائي (فائق)", "Auto (Ultra)")
}

data class TorrentAutoResourceProfile(
    val tier: DeviceResourceTier,
    val totalRamGb: Double,
    val webtorCacheBytes: Long,
    val webtorConnectionsLimit: Int,
    val rasterbarStreamConnections: Int,
    val rasterbarStreamConnectionSpeed: Int,
    val rasterbarStreamDiskQueueBytes: Int,
    val rasterbarStreamOutQueue: Int,
    val rasterbarStreamRingCacheBytes: Long,
    val rasterbarBulkConnections: Int,
    val rasterbarBulkConnectionSpeed: Int,
    val rasterbarBulkDiskQueueBytes: Int,
    val rasterbarBulkOutQueue: Int,
    val aioThreads: Int,
    val hashingThreads: Int,
    val recvSocketBufferBytes: Int,
    val sendBufferWatermarkBytes: Int
) {
    val webtorCacheMb: Int get() = (webtorCacheBytes / (1024L * 1024L)).toInt()
    val rasterbarRingCacheMb: Int get() = (rasterbarStreamRingCacheBytes / (1024L * 1024L)).toInt()

    fun formatSummary(isArabic: Boolean): String {
        val ramLabel = if (totalRamGb > 0.0) "${totalRamGb.roundToInt()}GB RAM" else "RAM"
        return if (isArabic) {
            "${tier.labelAr} ($ramLabel) • Webtor ${webtorCacheMb}MB / $webtorConnectionsLimit اتصال • Rasterbar $rasterbarStreamConnections–$rasterbarBulkConnections اتصال"
        } else {
            "${tier.labelEn} ($ramLabel) • Webtor ${webtorCacheMb}MB / $webtorConnectionsLimit conns • Rasterbar $rasterbarStreamConnections–$rasterbarBulkConnections conns"
        }
    }
}

/**
 * Adaptive RAM & connection auto-tuner shared across BOTH torrent engines:
 * - Webtor-Core v3.0 (`anacrolix/torrent v1.64.0`)
 * - C++ libtorrent Rasterbar 2.0 (`libtorrent4j 2.1.0-39`, streaming + Ghost bulk downloads)
 *
 * Inspects real Android total RAM (`ActivityManager.MemoryInfo.totalMem`) and current network
 * profile so every device automatically gets maximum safe startup & download throughput without OOM.
 */
object TorrentResourceAutoTuner {

    private const val MB = 1024L * 1024L
    private const val MIN_RING_CACHE_BYTES = 16L * MB
    private const val MAX_RING_CACHE_BYTES = 96L * MB
    @Volatile
    private var cachedTotalRamGb: Double? = null

    fun detectTotalRamGb(context: Context): Double {
        cachedTotalRamGb?.let { if (it > 0.0) return it }
        val resolved = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching 6.0
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            if (mi.totalMem > 0L) {
                mi.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
            } else {
                6.0
            }
        }.getOrDefault(6.0)
        cachedTotalRamGb = resolved
        return resolved
    }

    private fun clampRingCacheToHeap(desiredBytes: Long, maxHeapBytes: Long): Long {
        val heapBudget = if (maxHeapBytes > 0L) {
            (maxHeapBytes / 6L).coerceIn(MIN_RING_CACHE_BYTES, MAX_RING_CACHE_BYTES)
        } else {
            MAX_RING_CACHE_BYTES
        }
        return desiredBytes.coerceIn(MIN_RING_CACHE_BYTES, heapBudget)
    }

    fun resolve(
        context: Context,
        networkProfile: AdaptiveNetworkProfile? = null
    ): TorrentAutoResourceProfile {
        val ramGb = detectTotalRamGb(context)
        val isTurbo = networkProfile?.isTurboActive ?: true
        val isMetered = networkProfile?.isMetered ?: false
        return resolveForRamGb(
            totalRamGb = ramGb,
            isTurboActive = isTurbo,
            isMetered = isMetered
        )
    }

    fun resolveForRamGb(
        totalRamGb: Double,
        isTurboActive: Boolean = true,
        isMetered: Boolean = false,
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory()
    ): TorrentAutoResourceProfile {
        val base = when {
            totalRamGb <= 4.5 -> TorrentAutoResourceProfile(
                tier = DeviceResourceTier.STANDARD,
                totalRamGb = totalRamGb,
                webtorCacheBytes = 96L * MB,
                webtorConnectionsLimit = 140,
                rasterbarStreamConnections = 160,
                rasterbarStreamConnectionSpeed = 180,
                rasterbarStreamDiskQueueBytes = (12L * MB).toInt(),
                rasterbarStreamOutQueue = 3000,
                rasterbarStreamRingCacheBytes = clampRingCacheToHeap(32L * MB, maxHeapBytes),
                rasterbarBulkConnections = 220,
                rasterbarBulkConnectionSpeed = 220,
                rasterbarBulkDiskQueueBytes = (16L * MB).toInt(),
                rasterbarBulkOutQueue = 3500,
                aioThreads = 4,
                hashingThreads = 2,
                recvSocketBufferBytes = (2L * MB).toInt(),
                sendBufferWatermarkBytes = (1L * MB).toInt()
            )

            totalRamGb < 10.0 -> TorrentAutoResourceProfile(
                tier = DeviceResourceTier.HIGH,
                totalRamGb = totalRamGb,
                webtorCacheBytes = 160L * MB,
                webtorConnectionsLimit = 200,
                rasterbarStreamConnections = 260,
                rasterbarStreamConnectionSpeed = 220,
                rasterbarStreamDiskQueueBytes = (16L * MB).toInt(),
                rasterbarStreamOutQueue = 3500,
                rasterbarStreamRingCacheBytes = clampRingCacheToHeap(64L * MB, maxHeapBytes),
                rasterbarBulkConnections = 380,
                rasterbarBulkConnectionSpeed = 280,
                rasterbarBulkDiskQueueBytes = (24L * MB).toInt(),
                rasterbarBulkOutQueue = 4500,
                aioThreads = 6,
                hashingThreads = 3,
                recvSocketBufferBytes = (4L * MB).toInt(),
                sendBufferWatermarkBytes = (2L * MB).toInt()
            )

            else -> TorrentAutoResourceProfile(
                tier = DeviceResourceTier.ULTRA,
                totalRamGb = totalRamGb,
                webtorCacheBytes = 224L * MB,
                webtorConnectionsLimit = 240,
                rasterbarStreamConnections = 340,
                rasterbarStreamConnectionSpeed = 260,
                rasterbarStreamDiskQueueBytes = (24L * MB).toInt(),
                rasterbarStreamOutQueue = 4000,
                rasterbarStreamRingCacheBytes = clampRingCacheToHeap(96L * MB, maxHeapBytes),
                rasterbarBulkConnections = 480,
                rasterbarBulkConnectionSpeed = 320,
                rasterbarBulkDiskQueueBytes = (32L * MB).toInt(),
                rasterbarBulkOutQueue = 5000,
                aioThreads = 8,
                hashingThreads = 4,
                recvSocketBufferBytes = (4L * MB).toInt(),
                sendBufferWatermarkBytes = (2L * MB).toInt()
            )
        }

        if (isTurboActive) return base

        // Data Saver / slow metered cellular: preserve smooth playback while reducing RAM, radio & battery overhead
        val connScale = if (isMetered) 0.60 else 0.55
        val scaledWebtorCacheMb = ((base.webtorCacheBytes / MB) * 0.65).toLong().coerceAtLeast(64L)
        val scaledRingBytes = clampRingCacheToHeap(
            (base.rasterbarStreamRingCacheBytes / 2L).coerceAtLeast(MIN_RING_CACHE_BYTES),
            maxHeapBytes
        )
        return base.copy(
            webtorCacheBytes = scaledWebtorCacheMb * MB,
            webtorConnectionsLimit = (base.webtorConnectionsLimit * connScale).toInt().coerceIn(80, 160),
            rasterbarStreamConnections = (base.rasterbarStreamConnections * connScale).toInt().coerceIn(100, 200),
            rasterbarStreamConnectionSpeed = (base.rasterbarStreamConnectionSpeed * 0.55).toInt().coerceIn(60, 140),
            rasterbarStreamRingCacheBytes = scaledRingBytes,
            rasterbarBulkConnections = (base.rasterbarBulkConnections * connScale).toInt().coerceIn(120, 240),
            rasterbarBulkConnectionSpeed = (base.rasterbarBulkConnectionSpeed * 0.55).toInt().coerceIn(70, 160),
            aioThreads = base.aioThreads.coerceAtMost(4),
            hashingThreads = base.hashingThreads.coerceAtMost(2),
            recvSocketBufferBytes = (2L * MB).toInt(),
            sendBufferWatermarkBytes = (1L * MB).toInt()
        )
    }
}
