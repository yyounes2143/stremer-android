package com.streamer.android.data.probe

import com.streamer.android.data.local.HostReliabilityEntity
import com.streamer.android.data.local.StreamerDao
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.ResolvedStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Adaptive Network Telemetry & Multi-Criteria Decision Engine:
 *
 * 1) Qiu-Srikant Fluid Swarm Headroom Model:
 *    Converts (seeders, leechers, verified live peers, measured throughput) + episode required bitrate
 *    (sizeBytes * 8 / durationSec) into a realistic Swarm Headroom Ratio `R = B_hat / B_req`.
 *
 * 2) Peak EWMA + Discounted Thompson Sampling (DS-TS, gamma = 0.95) persisted in Room:
 *    Tracks per-CDN-host / per-tracker historical reliability with a 3000ms failure penalty to
 *    eliminate the Envoy #20907 "fast-fail paradox" where dead hosts answer 404/503 in 20ms.
 *
 * 3) Rank-Reversal-Proof Fixed-Ideal TOPSIS (Speed-First configuration):
 *    Normalizes every stream against fixed physical bounds (never min-max of current list) so
 *    adding/removing links never reverses existing rankings:
 *      - 0.45: Headroom & Verified Throughput
 *      - 0.25: Log-TTFB / Handshake RTT (+ Piece 0 readiness)
 *      - 0.15: Historical & Live Swarm Reliability (Peak EWMA + DS-TS + verified peers)
 *      - 0.10: Quality Fit (1080p/4K/720p practical balance)
 *      - 0.05: Embedded Subtitle Bonus (speed remains king; subtitle pills shown prominently)
 */
class AdaptiveTelemetryAndTopsis(
    private val dao: StreamerDao
) {
    private val hostCache = ConcurrentHashMap<String, HostReliabilityEntity>()

    @Volatile
    private var loadedFromDisk = false

    suspend fun ensureLoaded() {
        if (loadedFromDisk) return
        val rows = runCatching { dao.getAllHostReliabilities() }.getOrElse { emptyList() }
        rows.forEach { hostCache[it.hostKey] = it }
        loadedFromDisk = true
    }

    suspend fun recordHostSuccess(
        hostKey: String,
        rttMs: Long,
        speedBps: Long = 0L
    ) {
        if (hostKey.isBlank()) return
        ensureLoaded()
        val now = System.currentTimeMillis()
        val cleanKey = hostKey.lowercase(Locale.US)
        val clampedRtt = rttMs.coerceIn(10L, 10_000L).toDouble()
        val existing = hostCache[cleanKey]

        val updated = if (existing == null) {
            HostReliabilityEntity(
                hostKey = cleanKey,
                ewmaRttMs = clampedRtt,
                ewmaSpeedBps = speedBps.coerceAtLeast(0L).toDouble(),
                alphaSuccess = 2.0,
                betaFailure = 1.0,
                sampleCount = 1,
                updatedAt = now
            )
        } else {
            val dtSec = ((now - existing.updatedAt).coerceAtLeast(100L)) / 1000.0
            val w = exp(-dtSec / EWMA_DECAY_SECONDS)
            val newRtt = existing.ewmaRttMs * w + clampedRtt * (1.0 - w)
            val newSpeed = if (speedBps > 0L) {
                if (existing.ewmaSpeedBps <= 0.0) speedBps.toDouble()
                else existing.ewmaSpeedBps * w + speedBps.toDouble() * (1.0 - w)
            } else existing.ewmaSpeedBps

            // Discounted Thompson Sampling (DS-TS, gamma = 0.95)
            val newAlpha = (existing.alphaSuccess * DS_TS_GAMMA) + 1.0
            val newBeta = (existing.betaFailure * DS_TS_GAMMA).coerceAtLeast(0.5)
            existing.copy(
                ewmaRttMs = newRtt,
                ewmaSpeedBps = newSpeed,
                alphaSuccess = newAlpha,
                betaFailure = newBeta,
                sampleCount = existing.sampleCount + 1,
                updatedAt = now
            )
        }

        hostCache[cleanKey] = updated
        runCatching { dao.upsertHostReliability(updated) }
    }

    suspend fun recordHostFailure(
        hostKey: String,
        measuredRttMs: Long = 0L
    ) {
        if (hostKey.isBlank()) return
        ensureLoaded()
        val now = System.currentTimeMillis()
        val cleanKey = hostKey.lowercase(Locale.US)
        // Envoy #20907 Fast-Fail Paradox Protection: penalize failed hosts with >= 3000ms RTT
        val penalizedRtt = maxOf(measuredRttMs, FAILURE_PENALTY_RTT_MS).toDouble()
        val existing = hostCache[cleanKey]

        val updated = if (existing == null) {
            HostReliabilityEntity(
                hostKey = cleanKey,
                ewmaRttMs = penalizedRtt,
                ewmaSpeedBps = 0.0,
                alphaSuccess = 1.0,
                betaFailure = 2.5,
                sampleCount = 1,
                updatedAt = now
            )
        } else {
            val dtSec = ((now - existing.updatedAt).coerceAtLeast(100L)) / 1000.0
            val w = exp(-dtSec / EWMA_DECAY_SECONDS)
            val newRtt = existing.ewmaRttMs * w + penalizedRtt * (1.0 - w)
            val newAlpha = (existing.alphaSuccess * DS_TS_GAMMA).coerceAtLeast(0.5)
            val newBeta = (existing.betaFailure * DS_TS_GAMMA) + 1.25
            existing.copy(
                ewmaRttMs = newRtt,
                alphaSuccess = newAlpha,
                betaFailure = newBeta,
                sampleCount = existing.sampleCount + 1,
                updatedAt = now
            )
        }

        hostCache[cleanKey] = updated
        runCatching { dao.upsertHostReliability(updated) }
    }

    /**
     * Returns a 0.0..1.0 historical reliability score combining DS-TS posterior mean
     * `alpha / (alpha + beta)` and Peak EWMA latency health.
     */
    fun getHostReliabilityScore(hostKey: String?): Double {
        if (hostKey.isNullOrBlank()) return 0.72 // Neutral prior
        val entry = hostCache[hostKey.lowercase(Locale.US)] ?: return 0.72
        val posteriorMean = entry.alphaSuccess / (entry.alphaSuccess + entry.betaFailure).coerceAtLeast(1.0)
        val rttScore = normalizeLogLatency(entry.ewmaRttMs.toLong())
        return (posteriorMean * 0.72 + rttScore * 0.28).coerceIn(0.05, 1.0)
    }

    fun getHostEwmaSpeedBps(hostKey: String?): Double {
        if (hostKey.isNullOrBlank()) return 0.0
        return hostCache[hostKey.lowercase(Locale.US)]?.ewmaSpeedBps ?: 0.0
    }

    fun extractHostKey(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching { URI(url).host?.lowercase(Locale.US) }.getOrNull()
    }

    /**
     * Computes episode required video bitrate (bps) from actual container duration when known,
     * or realistic quality/media-type fallback duration (48 min episode / 115 min movie).
     */
    fun estimateRequiredBitrateBps(
        sizeBytes: Long,
        durationSeconds: Double?,
        isMovie: Boolean = false
    ): Double {
        val safeSize = if (sizeBytes > 10L * 1024L * 1024L) sizeBytes.toDouble() else 1.4 * 1024.0 * 1024.0 * 1024.0
        val durSec = when {
            durationSeconds != null && durationSeconds in 180.0..28_800.0 -> durationSeconds
            isMovie || safeSize > 6.5 * 1024.0 * 1024.0 * 1024.0 -> 6_600.0 // ~110 min
            else -> 2_880.0 // ~48 min TV episode
        }
        return (safeSize * 8.0 / durSec).coerceIn(800_000.0, 95_000_000.0)
    }

    /**
     * Qiu-Srikant Fluid Swarm Bandwidth & Headroom Estimator:
     * Accounts for:
     * - Diminishing logarithmic returns of seeders `ln(1 + S)`
     * - Leecher contention `S / (S + 0.55 * L + 1)`
     * - Availability probability factor `1 - exp(-S / S0)`
     * - Live verified peer throughput blending when Stage 2 deep probe succeeded!
     */
    fun computeP2pSwarmHeadroom(
        seeders: Int,
        leechers: Int,
        verifiedLivePeers: Int,
        piece0Verified: Boolean,
        measuredProbeSpeedBps: Long,
        requiredBitrateBps: Double
    ): Double {
        if (seeders <= 0 && verifiedLivePeers <= 0 && measuredProbeSpeedBps <= 0L) return 0.0

        val s = maxOf(seeders, verifiedLivePeers).toDouble()
        val l = leechers.coerceAtLeast(0).toDouble()

        val availabilityFactor = 1.0 - exp(-s / 4.5)
        val contentionRatio = ((s + 1.5) / (s + 0.55 * l + 1.5)).coerceIn(0.22, 1.0)
        // Baseline per-peer effective upload on modern mobile/residential connections (~2.8 Mbps logarithmic scale)
        val estimatedSwarmBitsPerSec = (ln(1.0 + s) * 6_200_000.0) * availabilityFactor * contentionRatio

        val liveMeasuredBitsPerSec = measuredProbeSpeedBps.toDouble() * 8.0
        val blendedBitsPerSec = when {
            // Stage 2 actually measured real live transfer speed -> TRUST REALITY!
            // Never let fake/stale tracker seeder counts inflate a slow 100 KB/s swarm into "EXCELLENT"!
            piece0Verified && liveMeasuredBitsPerSec > 0.0 -> {
                val realPlusRamp = liveMeasuredBitsPerSec * 1.25
                val cappedEstimate = minOf(estimatedSwarmBitsPerSec, liveMeasuredBitsPerSec * 1.45)
                maxOf(liveMeasuredBitsPerSec, realPlusRamp * 0.75 + cappedEstimate * 0.25)
            }
            // Stage 2 ran and verified Piece 0, but libtorrent reported 0 B/s payload rate (very slow burst)
            piece0Verified && verifiedLivePeers > 0 ->
                minOf(estimatedSwarmBitsPerSec * 0.55, 4_500_000.0)
            // Stage 1 only (tracker scrape before live deep probe)
            verifiedLivePeers == 0 && measuredProbeSpeedBps == 0L && seeders > 0 ->
                estimatedSwarmBitsPerSec
            else -> estimatedSwarmBitsPerSec * 0.70
        }

        return (blendedBitsPerSec / requiredBitrateBps.coerceAtLeast(800_000.0)).coerceIn(0.0, 15.0)
    }

    /**
     * Computes HTTP / Debrid Headroom Ratio using Warmup-Discarded Tail Goodput (or speedBps fallback).
     */
    fun computeHttpHeadroom(
        tailGoodputBps: Long,
        fallbackSpeedBps: Long,
        requiredBitrateBps: Double
    ): Double {
        val bytesPerSec = if (tailGoodputBps > 0L) tailGoodputBps else fallbackSpeedBps
        if (bytesPerSec <= 0L) return 0.0
        val bitsPerSec = bytesPerSec.toDouble() * 8.0
        return (bitsPerSec / requiredBitrateBps.coerceAtLeast(800_000.0)).coerceIn(0.0, 20.0)
    }

    /**
     * Rank-Reversal-Proof Fixed-Ideal TOPSIS Score (0.0 .. 100.0).
     * Weights match the user's "Speed-First with subtitle badges shown" preference:
     *   w_headroom   = 0.45 (Real throughput / Swarm Headroom vs required episode bitrate)
     *   w_latency    = 0.25 (Log-TTFB / Handshake RTT + Piece-0 verified instant-start bonus)
     *   w_reliability = 0.15 (Peak EWMA + DS-TS + verified peers / tracker response)
     *   w_quality    = 0.10 (Practical quality fit: 1080p/4K/720p)
     *   w_subtitles  = 0.05 (Small tie-breaker bonus for verified Arabic/multi subs)
     */
    fun computeTopsisSpeedFirstScore(
        stream: ResolvedStream,
        headroomRatio: Double,
        latencyMs: Long,
        isDirectHttp: Boolean,
        hostKey: String?,
        trackerResponded: Boolean,
        verifiedPeers: Int,
        piece0Verified: Boolean,
        isWarmReady: Boolean,
        verifiedTracks: EmbeddedMediaTracks?,
        isDead: Boolean
    ): Double {
        if (isDead) return 0.0

        // 1) Normalized Headroom (0..1 against fixed physical ideal 6.0x; sharp penalty below 1.3x!)
        val cHeadroom = when {
            headroomRatio <= 0.0 -> 0.0
            headroomRatio < 1.3 -> (headroomRatio / 1.3) * 0.32
            else -> (0.32 + ((minOf(headroomRatio, 6.0) - 1.3) / 4.7) * 0.68).coerceIn(0.0, 1.0)
        }

        // 2) Normalized Log-Latency (0..1 between 30ms ideal and 1800ms anti-ideal) + instant readiness boost
        val baseLat = if (latencyMs > 0L) normalizeLogLatency(latencyMs) else if (isDirectHttp) 0.55 else 0.42
        val readinessBonus = when {
            isWarmReady -> 0.14
            piece0Verified -> 0.09
            isDirectHttp -> 0.06
            else -> 0.0
        }
        val cLatency = (baseLat + readinessBonus).coerceIn(0.0, 1.0)

        // 3) Normalized Reliability (Peak EWMA + live verification evidence)
        val histRel = getHostReliabilityScore(hostKey)
        val liveEvidence = when {
            isDirectHttp -> 0.96
            piece0Verified && verifiedPeers >= 3 -> 0.98
            piece0Verified -> 0.88
            verifiedPeers > 0 -> 0.78
            trackerResponded -> 0.66
            else -> 0.42
        }
        val cReliability = (histRel * 0.40 + liveEvidence * 0.60).coerceIn(0.0, 1.0)

        // 4) Quality Fit (balanced practical streaming quality)
        val cQuality = when (stream.qualityBadge.uppercase(Locale.US)) {
            "1080P" -> 1.00
            "4K" -> if (headroomRatio >= 2.2) 0.98 else 0.72
            "720P" -> 0.78
            "HD" -> 0.70
            "480P" -> 0.48
            else -> 0.55
        }

        // 5) Embedded Subtitle Tie-Breaker (small 5% weight so Speed remains #1!)
        val cSubs = when {
            verifiedTracks?.hasFullArabicSubtitle == true -> 1.0
            verifiedTracks?.hasForcedOnlyArabic == true -> 0.55
            verifiedTracks?.subtitleTracks?.isNotEmpty() == true -> 0.35
            stream.hintedSubtitleLangs.any { it.contains("العربية") || it.equals("Arabic", true) } -> 0.30
            else -> 0.0
        }

        // Fixed-Ideal TOPSIS Euclidean Distance to Ideal (1,1,1,1,1) vs Anti-Ideal (0,0,0,0,0)
        val v = doubleArrayOf(
            cHeadroom * W_HEADROOM,
            cLatency * W_LATENCY,
            cReliability * W_RELIABILITY,
            cQuality * W_QUALITY,
            cSubs * W_SUBTITLES
        )
        val w = doubleArrayOf(W_HEADROOM, W_LATENCY, W_RELIABILITY, W_QUALITY, W_SUBTITLES)

        var dPlusSq = 0.0
        var dMinusSq = 0.0
        for (i in v.indices) {
            val diffIdeal = w[i] - v[i]
            dPlusSq += diffIdeal * diffIdeal
            dMinusSq += v[i] * v[i]
        }
        val dPlus = sqrt(dPlusSq)
        val dMinus = sqrt(dMinusSq)
        val denom = dPlus + dMinus
        val closeness = if (denom > 0.0) dMinus / denom else 0.0
        return (closeness * 100.0).coerceIn(0.0, 100.0)
    }

    private fun normalizeLogLatency(rttMs: Long): Double {
        val clamped = rttMs.coerceIn(30L, 1800L).toDouble()
        val num = ln(1800.0) - ln(clamped)
        val den = ln(1800.0) - ln(30.0)
        return (num / den).coerceIn(0.0, 1.0).pow(1.0)
    }

    companion object {
        private const val EWMA_DECAY_SECONDS = 300.0 // 5-minute time-decayed EWMA window
        private const val DS_TS_GAMMA = 0.95
        private const val FAILURE_PENALTY_RTT_MS = 3000L

        // Speed-First Fixed-Ideal TOPSIS weights (sum = 1.0)
        private const val W_HEADROOM = 0.45
        private const val W_LATENCY = 0.25
        private const val W_RELIABILITY = 0.15
        private const val W_QUALITY = 0.10
        private const val W_SUBTITLES = 0.05
    }
}
