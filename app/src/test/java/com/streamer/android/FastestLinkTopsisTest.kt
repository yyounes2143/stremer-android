package com.streamer.android

import com.streamer.android.data.local.HostReliabilityEntity
import com.streamer.android.data.local.StreamerDao
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.probe.AdaptiveTelemetryAndTopsis
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

class FastestLinkTopsisTest {

    private fun createInMemoryDao(): StreamerDao {
        val store = ConcurrentHashMap<String, HostReliabilityEntity>()
        return Proxy.newProxyInstance(
            StreamerDao::class.java.classLoader,
            arrayOf(StreamerDao::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getAllHostReliabilities" -> store.values.toList()
                "getHostReliability" -> store[(args?.getOrNull(0) as? String).orEmpty()]
                "upsertHostReliability" -> {
                    val entity = args?.getOrNull(0) as? HostReliabilityEntity
                    if (entity != null) store[entity.hostKey] = entity
                    Unit
                }
                else -> null
            }
        } as StreamerDao
    }

    private fun sampleStream(
        id: String,
        quality: String = "1080P",
        seeders: Int = 50,
        sizeBytes: Long = 1_500_000_000L
    ): ResolvedStream = ResolvedStream(
        id = id,
        addonName = "Torrentio",
        title = "Episode 1080p WEB-DL",
        qualityBadge = quality,
        url = null,
        externalUrl = null,
        infoHash = "0123456789abcdef0123456789abcdef01234567",
        fileIdx = 0,
        magnetUrl = null,
        fileSizeLabel = "1.4 GB",
        isDebridCached = false,
        isPlayableDirectly = false,
        seeders = seeders,
        sizeBytes = sizeBytes
    )

    @Test
    fun qiuSrikantHeadroom_penalizesLeecherContentionAndTrustsLiveMeasuredSpeed() {
        val engine = AdaptiveTelemetryAndTopsis(createInMemoryDao())
        val reqBitrate = engine.estimateRequiredBitrateBps(sizeBytes = 1_500_000_000L, durationSeconds = 2_880.0)

        // Equal seeders (25), but one swarm has heavy leecher contention (200 leechers vs 5 leechers)
        val cleanHeadroom = engine.computeP2pSwarmHeadroom(
            seeders = 25,
            leechers = 5,
            verifiedLivePeers = 0,
            piece0Verified = false,
            measuredProbeSpeedBps = 0L,
            requiredBitrateBps = reqBitrate
        )
        val congestedHeadroom = engine.computeP2pSwarmHeadroom(
            seeders = 25,
            leechers = 200,
            verifiedLivePeers = 0,
            piece0Verified = false,
            measuredProbeSpeedBps = 0L,
            requiredBitrateBps = reqBitrate
        )
        assertTrue(
            "Clean swarm ($cleanHeadroom) must have higher headroom than leecher-congested swarm ($congestedHeadroom)",
            cleanHeadroom > congestedHeadroom * 1.6
        )

        // Inflated tracker claiming 500 seeders, but live deep probe only delivered 80 KB/s!
        val fakeHighSeedersHeadroom = engine.computeP2pSwarmHeadroom(
            seeders = 500,
            leechers = 10,
            verifiedLivePeers = 4,
            piece0Verified = true,
            measuredProbeSpeedBps = 80_000L, // 80 KB/s = 640 kbps << 4.1 Mbps required!
            requiredBitrateBps = reqBitrate
        )
        assertTrue(
            "Live measured 80 KB/s reality must NOT be inflated by fake 500 seeders (got $fakeHighSeedersHeadroom)",
            fakeHighSeedersHeadroom < 0.5
        )
    }

    @Test
    fun peakEwmaFastFailParadox_penalizesFast503HostBelowHealthyHost() = runBlocking {
        val engine = AdaptiveTelemetryAndTopsis(createInMemoryDao())

        // Fast-failing 20ms HTTP 503 host vs healthy 150ms host
        engine.recordHostFailure("dead-cdn.example", measuredRttMs = 20L)
        engine.recordHostFailure("dead-cdn.example", measuredRttMs = 18L)
        engine.recordHostSuccess("healthy-cdn.example", rttMs = 150L, speedBps = 12_000_000L)
        engine.recordHostSuccess("healthy-cdn.example", rttMs = 140L, speedBps = 13_500_000L)

        val healthyScore = engine.getHostReliabilityScore("healthy-cdn.example")
        val fastFailScore = engine.getHostReliabilityScore("dead-cdn.example")
        assertTrue(
            "Healthy 150ms host ($healthyScore) must strongly beat fast-failing 20ms host ($fastFailScore)",
            healthyScore > fastFailScore + 0.35
        )
    }

    @Test
    fun topsisSpeedFirst_ranksFastestLinkNumberOneAndIsRankReversalProof() {
        val engine = AdaptiveTelemetryAndTopsis(createInMemoryDao())

        val fastNoSubStream = sampleStream(id = "fast_no_sub", quality = "1080P", seeders = 120)
        val slowWithArSubStream = sampleStream(id = "slow_ar_sub", quality = "1080P", seeders = 6)
        val deadStream = sampleStream(id = "dead_stream", quality = "4K", seeders = 0)

        val arabicTracks = EmbeddedMediaTracks(
            containerFormat = "MKV",
            subtitleTracks = listOf(
                EmbeddedTrackInfo(
                    languageCode = "ara",
                    languageNameAr = "العربية",
                    languageNameEn = "Arabic",
                    codec = "SRT",
                    isForced = false,
                    isArabic = true
                )
            ),
            isVerifiedFromHeader = true
        )

        val fastScore = engine.computeTopsisSpeedFirstScore(
            stream = fastNoSubStream,
            headroomRatio = 6.0,
            latencyMs = 45L,
            isDirectHttp = true,
            hostKey = "fast.cdn",
            trackerResponded = true,
            verifiedPeers = 15,
            piece0Verified = true,
            isWarmReady = true,
            verifiedTracks = null,
            isDead = false
        )
        val slowArScore = engine.computeTopsisSpeedFirstScore(
            stream = slowWithArSubStream,
            headroomRatio = 1.1,
            latencyMs = 850L,
            isDirectHttp = false,
            hostKey = null,
            trackerResponded = true,
            verifiedPeers = 2,
            piece0Verified = false,
            isWarmReady = false,
            verifiedTracks = arabicTracks,
            isDead = false
        )
        val deadScore = engine.computeTopsisSpeedFirstScore(
            stream = deadStream,
            headroomRatio = 0.0,
            latencyMs = -1L,
            isDirectHttp = false,
            hostKey = null,
            trackerResponded = false,
            verifiedPeers = 0,
            piece0Verified = false,
            isWarmReady = false,
            verifiedTracks = arabicTracks,
            isDead = true
        )

        assertTrue("Speed-First TOPSIS must rank fast stream ($fastScore) clearly above slow Arabic stream ($slowArScore)", fastScore > slowArScore + 25.0)
        assertEquals("DEAD stream must always score 0.0", 0.0, deadScore, 0.0001)

        // Rank-Reversal-Proof check: Fixed-Ideal TOPSIS score is completely independent of sibling list items
        val fastScoreRecomputed = engine.computeTopsisSpeedFirstScore(
            stream = fastNoSubStream,
            headroomRatio = 6.0,
            latencyMs = 45L,
            isDirectHttp = true,
            hostKey = "fast.cdn",
            trackerResponded = true,
            verifiedPeers = 15,
            piece0Verified = true,
            isWarmReady = true,
            verifiedTracks = null,
            isDead = false
        )
        assertEquals("Fixed-Ideal TOPSIS must be deterministic and rank-reversal-proof", fastScore, fastScoreRecomputed, 0.00001)
    }
}
