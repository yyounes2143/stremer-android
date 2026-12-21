package com.streamer.android

import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.data.power.AppResourceGovernor
import com.streamer.android.data.power.StorageCacheCleaner
import com.streamer.android.data.power.putBounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AppResourceGovernorTest {

    private fun makeDownloadEntity(
        id: String,
        status: String,
        infoHash: String? = null,
        stagingPath: String? = null
    ) = DownloadItemEntity(
        id = id,
        mediaType = "series",
        mediaId = "tt1234567",
        mediaTitle = "Test Show",
        posterUrl = "",
        episodeId = "tt1234567:1:1",
        season = 1,
        episode = 1,
        episodeTitle = "Episode 1",
        sourceLabel = "TestSource",
        qualityBadge = "1080p",
        streamUrl = "https://example.com/ep1.mkv",
        infoHash = infoHash,
        fileIdx = 0,
        status = status,
        downloadedBytes = 100L,
        totalBytes = 1000L,
        relativeFolder = "Streamer/Series/Test Show/Season 01",
        fileName = "Test.mkv",
        stagingPath = stagingPath,
        createdAt = 1L,
        updatedAt = 1L
    )

    @Test
    fun putBounded_enforcesMaximumSizeWithoutDroppingNewEntry() {
        val map = ConcurrentHashMap<String, Int>()
        for (i in 1..250) {
            map.putBounded("k_$i", i, maxSize = 100)
        }
        assertTrue("Map size ${map.size} must never exceed 100", map.size <= 100)
        assertEquals(250, map["k_250"])
    }

    @Test
    fun sweepOrphanDownloadStaging_removesOrphansAndCompletedLeftovers_butPreservesPausedQueuedActiveFailed() {
        val root = Files.createTempDirectory("streamer_staging_test").toFile()
        try {
            val httpDir = File(root, "http").apply { mkdirs() }
            val torrDir = File(root, "torrserve_dl").apply { mkdirs() }

            // 1) PAUSED HTTP download -> MUST be preserved (both .part and .part.ranges)
            val pausedPart = File(httpDir, "paused_item_0001.part").apply { writeText("partial-bytes") }
            val pausedRanges = File(httpDir, "paused_item_0001.part.ranges").apply { writeText("0-100") }

            // 2) QUEUED TorrServer download -> MUST be preserved
            val queuedPart = File(torrDir, "queued_item_0002.part").apply { writeText("partial-torr") }

            // 3) FAILED HTTP download -> MUST be preserved (so Retry works without redownload)
            val failedPart = File(httpDir, "failed_item_0003.part").apply { writeText("retryable") }

            // 4) PAUSED Ghost-BT swarm dir -> MUST be preserved
            val pausedBtDir = File(root, "ghost_bt_aabbccddeeff0011").apply { mkdirs() }
            File(pausedBtDir, "ep1.mkv").writeText("bt-data")

            // 5) COMPLETED leftover HTTP file -> SHOULD be swept
            val completedLeftover = File(httpDir, "done_item_000004.part").apply { writeText("stale") }

            // 6) Completely orphaned Ghost-BT folder -> SHOULD be swept
            val orphanBtDir = File(root, "ghost_bt_9999888877776666").apply { mkdirs() }
            File(orphanBtDir, "orphan.mkv").writeText("orphan-bt-data")

            // 7) Completely orphaned HTTP file -> SHOULD be swept
            val orphanHttp = File(httpDir, "dead_orphan_1234.part").apply { writeText("dead") }

            val dbRows = listOf(
                makeDownloadEntity(
                    id = "paused_item_0001_full_uuid",
                    status = DownloadStatus.PAUSED,
                    stagingPath = pausedPart.absolutePath
                ),
                makeDownloadEntity(
                    id = "queued_item_0002_full_uuid",
                    status = DownloadStatus.QUEUED,
                    stagingPath = queuedPart.absolutePath
                ),
                makeDownloadEntity(
                    id = "failed_item_0003_full_uuid",
                    status = DownloadStatus.FAILED,
                    stagingPath = failedPart.absolutePath
                ),
                makeDownloadEntity(
                    id = "bt_paused_0005",
                    status = DownloadStatus.PAUSED,
                    infoHash = "aabbccddeeff0011223344556677889900aabbcc"
                ),
                makeDownloadEntity(
                    id = "done_item_000004_full_uuid",
                    status = DownloadStatus.COMPLETED,
                    stagingPath = completedLeftover.absolutePath
                )
            )

            val deleted = StorageCacheCleaner.sweepOrphanDownloadStaging(root, dbRows)

            assertEquals(3, deleted)
            assertTrue("Paused HTTP .part must survive", pausedPart.exists())
            assertTrue("Paused HTTP .ranges must survive", pausedRanges.exists())
            assertTrue("Queued TorrServer .part must survive", queuedPart.exists())
            assertTrue("Failed HTTP .part must survive for Retry", failedPart.exists())
            assertTrue("Paused Ghost-BT dir must survive", pausedBtDir.exists())

            assertFalse("Completed leftover staging file should be swept", completedLeftover.exists())
            assertFalse("Orphan Ghost-BT dir should be swept", orphanBtDir.exists())
            assertFalse("Orphan HTTP file should be swept", orphanHttp.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlinePlaybackEcoMode_sleepsIdleEnginesAndRestoresImmediatelyOnExit() = runBlocking {
        val activeDownloads = AtomicBoolean(false)
        val activeStream = AtomicBoolean(false)
        val stopTorrCount = AtomicInteger(0)
        val stopBuiltinCount = AtomicInteger(0)
        val trimCount = AtomicInteger(0)
        val prewarmCount = AtomicInteger(0)

        val gov = AppResourceGovernor(
            hasActiveDownloads = { activeDownloads.get() },
            hasActiveOnlineStream = { activeStream.get() },
            stopEmbeddedTorrServer = { stopTorrCount.incrementAndGet() },
            shutdownIdleBuiltinTorrent = { stopBuiltinCount.incrementAndGet() },
            shutdownIdleDownloadBt = { },
            cancelSubtitleProbes = { },
            evictIdleHttpConnections = { },
            trimMemoryCaches = { trimCount.incrementAndGet() },
            prewarmStreamingEngine = { prewarmCount.incrementAndGet() },
            backgroundSleepDelayMs = 80L,
            dispatcher = Dispatchers.IO
        )

        // Enter downloaded playback -> engines sleep + RAM caches trimmed
        gov.setOfflineDownloadsZone(true)
        gov.setOfflinePlaybackActive(true)
        delay(120L)

        assertTrue(gov.isEnginesSleeping())
        assertTrue(stopTorrCount.get() >= 1)
        assertTrue(stopBuiltinCount.get() >= 1)
        assertTrue(trimCount.get() >= 1)
        assertEquals(0, prewarmCount.get())

        // Exit player back to DownloadedSeriesScreen -> still in Downloads zone, stays asleep!
        gov.setOfflinePlaybackActive(false)
        delay(100L)
        assertTrue(gov.isEnginesSleeping())
        assertEquals(0, prewarmCount.get())

        // Exit Downloads zone back to Home/Discover -> immediately pre-warms streaming engine!
        gov.setOfflineDownloadsZone(false)
        delay(120L)
        assertFalse(gov.isEnginesSleeping())
        assertEquals(1, prewarmCount.get())
    }

    @Test
    fun offlinePlaybackEcoMode_neverStopsTorrServerWhileDownloadsAreActive() = runBlocking {
        val activeDownloads = AtomicBoolean(true)
        val stopTorrCount = AtomicInteger(0)
        val stopBuiltinCount = AtomicInteger(0)
        val trimCount = AtomicInteger(0)

        val gov = AppResourceGovernor(
            hasActiveDownloads = { activeDownloads.get() },
            hasActiveOnlineStream = { false },
            stopEmbeddedTorrServer = { stopTorrCount.incrementAndGet() },
            shutdownIdleBuiltinTorrent = { stopBuiltinCount.incrementAndGet() },
            shutdownIdleDownloadBt = { },
            cancelSubtitleProbes = { },
            evictIdleHttpConnections = { },
            trimMemoryCaches = { trimCount.incrementAndGet() },
            prewarmStreamingEngine = { },
            backgroundSleepDelayMs = 80L,
            dispatcher = Dispatchers.IO
        )

        gov.setOfflinePlaybackActive(true)
        delay(120L)

        assertEquals("Must NOT stop EmbeddedTorrServer while downloads are active", 0, stopTorrCount.get())
        assertFalse(gov.isEnginesSleeping())
        assertTrue("Still safe to sleep idle streaming-only libtorrent", stopBuiltinCount.get() >= 1)
        assertTrue("Still safe to trim UI RAM caches", trimCount.get() >= 1)

        // Once downloads finish while still watching offline -> sleeps automatically!
        activeDownloads.set(false)
        gov.onDownloadsBecameIdle()
        delay(120L)
        assertEquals(1, stopTorrCount.get())
        assertTrue(gov.isEnginesSleeping())
    }

    @Test
    fun backgroundSleep_sleepsAfterDelayAndRewarmsOnForeground() = runBlocking {
        val stopTorrCount = AtomicInteger(0)
        val prewarmCount = AtomicInteger(0)

        val gov = AppResourceGovernor(
            hasActiveDownloads = { false },
            hasActiveOnlineStream = { false },
            stopEmbeddedTorrServer = { stopTorrCount.incrementAndGet() },
            shutdownIdleBuiltinTorrent = { },
            shutdownIdleDownloadBt = { },
            cancelSubtitleProbes = { },
            evictIdleHttpConnections = { },
            trimMemoryCaches = { },
            prewarmStreamingEngine = { prewarmCount.incrementAndGet() },
            backgroundSleepDelayMs = 80L,
            dispatcher = Dispatchers.IO
        )

        gov.onAppBackgrounded()
        delay(180L)
        assertTrue(gov.isEnginesSleeping())
        assertEquals(1, stopTorrCount.get())

        gov.onAppForegrounded()
        delay(120L)
        assertFalse(gov.isEnginesSleeping())
        assertEquals(1, prewarmCount.get())
    }
}
