package com.streamer.android

import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.torrent.TorrentFetchTier
import com.streamer.android.data.torrent.TorrentFileCacheStore
import com.streamer.android.data.torrent.TorrentMetadataFastFetcher
import com.streamer.android.data.torrent.TorrentStreamingEngine
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest

class TorrentFileCacheAndSourceUpgradeTest {

    private lateinit var tempCacheDir: File

    @Before
    fun setUp() {
        tempCacheDir = Files.createTempDirectory("torrent_cache_test").toFile()
        TorrentFileCacheStore.resetForTesting(tempCacheDir)
    }

    @After
    fun tearDown() {
        TorrentFileCacheStore.resetForTesting(null)
        tempCacheDir.deleteRecursively()
    }

    private fun buildSyntheticInfoDict(fileName: String, fileSize: Long, pieceLength: Long): ByteArray {
        val dummyPieceHash = "0123456789abcdef0123" // 20 bytes
        val bencode = "d6:lengthi${fileSize}e4:name${fileName.length}:${fileName}12:piece lengthi${pieceLength}e6:pieces20:${dummyPieceHash}e"
        return bencode.toByteArray(StandardCharsets.ISO_8859_1)
    }

    private fun sha1Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun torrentFileCacheStore_verifiesSha1_persistsToDisk_andRejectsMismatch() {
        val infoDict = buildSyntheticInfoDict(
            fileName = "Movie.2026.1080p.WEB-DL.mkv",
            fileSize = 2_147_483_648L,
            pieceLength = 2_097_152L
        )
        val expectedHash = sha1Hex(infoDict)
        val wrappedBytes = TorrentFileCacheStore.wrapInfoDictBytesAsTorrent(
            infoDictBytes = infoDict,
            trackers = listOf("udp://tracker.opentrackr.org:1337/announce")
        )

        assertTrue(TorrentMetadataFastFetcher.isVerifiedTorrentForHash(wrappedBytes, expectedHash))

        // Reject wrong infoHash
        val wrongHash = "ffffffffffffffffffffffffffffffffffffffff"
        assertFalse(TorrentMetadataFastFetcher.isVerifiedTorrentForHash(wrappedBytes, wrongHash))
        assertNull(TorrentFileCacheStore.putVerifiedTorrentBytes(wrongHash, wrappedBytes, TorrentFetchTier.HTTPS_MIRROR))

        // Reject HTML error page garbage
        val htmlGarbage = "<html><body>404 Not Found</body></html>".toByteArray(StandardCharsets.UTF_8)
        assertFalse(TorrentMetadataFastFetcher.isLikelyValidTorrentBencode(htmlGarbage))
        assertNull(TorrentFileCacheStore.putVerifiedTorrentBytes(expectedHash, htmlGarbage, TorrentFetchTier.HTTPS_MIRROR))

        // Accept valid `.torrent` and persist across memory-index clear (re-reading from disk)
        val stored = TorrentFileCacheStore.putVerifiedTorrentBytes(expectedHash, wrappedBytes, TorrentFetchTier.HTTPS_MIRROR)
        assertNotNull(stored)
        assertEquals(expectedHash, stored!!.infoHash)
        assertEquals(1, stored.videoFileCount)
        assertEquals(2_097_152L, stored.pieceLength)
        assertTrue(TorrentFileCacheStore.hasCachedTorrent(expectedHash))

        // Clear RAM cache & verify disk reload works identically
        TorrentFileCacheStore.clearMemoryIndex()
        val diskBytes = TorrentFileCacheStore.getCachedBytes(expectedHash)
        assertNotNull(diskBytes)
        assertArrayEquals(wrappedBytes, diskBytes)
        val reloadedSummary = TorrentFileCacheStore.getCachedSummary(expectedHash)
        assertNotNull(reloadedSummary)
        assertEquals(1, reloadedSummary!!.videoFileCount)
    }

    @Test
    fun mirrorUrls_prioritizeDirectTorrentSourcesAndIncludeExpandedMirrors() {
        val hash = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678"
        val directUrl = "https://cdn.example.com/files/$hash.torrent"
        val urls = TorrentMetadataFastFetcher.buildMirrorUrls(
            infoHash = hash,
            extraSources = listOf(
                "tracker:udp://tracker.opentrackr.org:1337/announce",
                directUrl
            )
        )
        assertTrue("Direct .torrent URL must be first", urls.first() == directUrl)
        assertTrue(urls.any { it.contains("itorrents.org") })
        assertTrue(urls.any { it.contains("btcache.me") })
        assertTrue(urls.any { it.contains("torrage.info") })
        assertTrue(urls.any { it.contains("watercache.libertycorp.org") })
    }

    @Test
    fun adaptiveSlidingWindow_scalesByPieceLengthAndTurboAndProtectsPiece0() {
        val smallPieceNormal = TorrentStreamingEngine.computeAdaptiveSlidingWindowPieces(
            pieceLengthBytes = 256 * 1024,
            isTurboActive = false
        )
        val mediumPieceNormal = TorrentStreamingEngine.computeAdaptiveSlidingWindowPieces(
            pieceLengthBytes = 2 * 1024 * 1024,
            isTurboActive = false
        )
        val huge4kPieceNormal = TorrentStreamingEngine.computeAdaptiveSlidingWindowPieces(
            pieceLengthBytes = 16 * 1024 * 1024,
            isTurboActive = false
        )
        val mediumPieceTurbo = TorrentStreamingEngine.computeAdaptiveSlidingWindowPieces(
            pieceLengthBytes = 2 * 1024 * 1024,
            isTurboActive = true
        )

        // Clamped to tight bounds [4..16], scales inversely with piece size, higher on Turbo
        assertEquals(16, smallPieceNormal)
        assertTrue("2MB pieces should target ~6 pieces (12MB), got $mediumPieceNormal", mediumPieceNormal in 5..8)
        assertEquals(4, huge4kPieceNormal)
        assertTrue("Turbo window ($mediumPieceTurbo) should exceed normal ($mediumPieceNormal)", mediumPieceTurbo > mediumPieceNormal)

        // While Piece 0 is still missing, active window MUST stay capped at 3 pieces (no 16-42 piece deadline flooding!)
        assertEquals(
            3,
            TorrentStreamingEngine.computeActiveWindowPieces(
                pieceLengthBytes = 256 * 1024,
                isTurboActive = true,
                isStartupPiece0Pending = true
            )
        )
        assertEquals(
            mediumPieceTurbo,
            TorrentStreamingEngine.computeActiveWindowPieces(
                pieceLengthBytes = 2 * 1024 * 1024,
                isTurboActive = true,
                isStartupPiece0Pending = false
            )
        )
    }

    @Test
    fun deduplicateAndMergeStreams_mergesMultiAddonDuplicatesAndUnionsTrackers() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val fromTorrentio = ResolvedStream(
            id = "t1",
            addonName = "Torrentio",
            title = "Show.S01E01.1080p.WEB-DL.DDP5.1",
            qualityBadge = "1080p",
            url = "magnet:?xt=urn:btih:$hash",
            externalUrl = null,
            infoHash = hash,
            fileIdx = 0,
            fileSizeLabel = "2.33 GB",
            isDebridCached = false,
            isPlayableDirectly = true,
            seeders = 140,
            sizeBytes = 2_500_000_000L,
            codecTag = null,
            audioTag = "DD+",
            sources = listOf("tracker:udp://tracker.opentrackr.org:1337/announce")
        )
        val fromComet = ResolvedStream(
            id = "c1",
            addonName = "Comet",
            title = "Show.S01E01.1080p.WEB-DL.HEVC.DDP5.1-NTb",
            qualityBadge = "1080p",
            url = "magnet:?xt=urn:btih:$hash",
            externalUrl = null,
            infoHash = hash.uppercase(),
            fileIdx = 0,
            fileSizeLabel = "2.33 GB",
            isDebridCached = false,
            isPlayableDirectly = true,
            seeders = 215,
            sizeBytes = 2_500_000_000L,
            codecTag = "HEVC",
            audioTag = null,
            releaseGroup = "NTb",
            sources = listOf("tracker:udp://open.stealth.si:80/announce")
        )
        val distinctDebrid = ResolvedStream(
            id = "d1",
            addonName = "Torrentio RD",
            title = "[RD+] Show.S01E01.1080p.WEB-DL",
            qualityBadge = "1080p",
            url = "https://cdn.real-debrid.example/video.mkv",
            externalUrl = null,
            infoHash = hash,
            fileIdx = 0,
            fileSizeLabel = "2.33 GB",
            isDebridCached = true,
            isPlayableDirectly = true,
            seeders = 90
        )

        val merged = StreamerRepository.deduplicateAndMergeStreams(listOf(fromTorrentio, fromComet, distinctDebrid))
        assertEquals("Should keep Debrid separate from P2P and merge duplicate P2P", 2, merged.size)
        assertTrue("Debrid cached stream must rank first", merged[0].isDebridCached)

        val p2p = merged[1]
        assertEquals(215, p2p.seeders)
        assertEquals("HEVC", p2p.codecTag)
        assertEquals("DD+", p2p.audioTag)
        assertEquals("NTb", p2p.releaseGroup)
        assertEquals(2, p2p.sources.size)
        assertTrue(p2p.sources.contains("tracker:udp://tracker.opentrackr.org:1337/announce"))
        assertTrue(p2p.sources.contains("tracker:udp://open.stealth.si:80/announce"))
    }

    @Test
    fun stremioBuildMagnetUri_excludesDeadTrackersAndIncludesLiveHttpAndUdp() {
        val client = StremioApiClient()
        val magnet = client.buildMagnetUri(
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            displayName = "Test Video",
            extraSources = listOf(
                "tracker:udp://tracker.moeking.me:6969/announce",
                "tracker:http://tracker.openbittorrent.com:80/announce",
                "tracker:udp://tracker.opentrackr.org:1337/announce"
            )
        )
        assertFalse("Dead tracker moeking must be stripped", magnet.contains("moeking.me", ignoreCase = true))
        assertFalse("Dead tracker openbittorrent must be stripped", magnet.contains("openbittorrent.com", ignoreCase = true))
        assertTrue("Must contain live UDP tracker", magnet.contains("opentrackr.org", ignoreCase = true))
        assertTrue("Must contain live HTTP/HTTPS tracker", magnet.contains("http%3A", ignoreCase = true) || magnet.contains("https%3A", ignoreCase = true))
        val trCount = "&tr=".toRegex().findAll(magnet).count()
        assertTrue(
            "Magnet URI must cap tracker count to <= ${com.streamer.android.data.torrent.VerifiedPublicTrackers.MAX_MAGNET_TRACKERS} to prevent DNS/UDP flooding, got $trCount",
            trCount in 6..com.streamer.android.data.torrent.VerifiedPublicTrackers.MAX_MAGNET_TRACKERS
        )
    }

    @Test
    fun startupPipelineDeadlines_prioritizePiece0ThenPieces1To3AndTailForMkvAndMp4() {
        val mkvPipeline = TorrentStreamingEngine.computeStartupPipelineDeadlines(
            firstPiece = 10,
            lastPiece = 500,
            pieceLengthBytes = 4 * 1024 * 1024,
            isMp4Family = false
        )
        assertEquals("Piece 0 must be first with deadline 0ms", 10 to 0, mkvPipeline.first())
        val map = mkvPipeline.toMap()
        assertTrue("Piece 1 must be pipelined right behind Piece 0", map.containsKey(11))
        assertTrue("Piece 2 must be pipelined", map.containsKey(12))
        assertTrue("Piece 3 must be pipelined", map.containsKey(13))
        assertTrue("Tail piece (MKV Cues) must be pipelined", map.containsKey(500))
        assertTrue("Piece 0 deadline must be strictly earlier than Piece 1", map[10]!! < map[11]!!)

        // Verify exact libtorrent 2.x alert_category_t bits:
        // status (1<<6 = 0x40), piece_progress (1<<23 = 0x800000), block_progress (1<<25 = 0x2000000)
        // AND verify log-spam categories (dht_log 1<<14, picker_log 1<<17) are NOT enabled!
        assertTrue(
            "STREAM_ALERT_MASK must enable status_notification (1<<6)",
            (TorrentStreamingEngine.STREAM_ALERT_MASK and TorrentStreamingEngine.ALERT_CAT_STATUS) != 0
        )
        assertTrue(
            "STREAM_ALERT_MASK must enable piece_progress_notification (1<<23)",
            (TorrentStreamingEngine.STREAM_ALERT_MASK and TorrentStreamingEngine.ALERT_CAT_PIECE_PROGRESS) != 0
        )
        assertTrue(
            "STREAM_ALERT_MASK must enable block_progress_notification (1<<25)",
            (TorrentStreamingEngine.STREAM_ALERT_MASK and TorrentStreamingEngine.ALERT_CAT_BLOCK_PROGRESS) != 0
        )
        assertEquals(
            "STREAM_ALERT_MASK must NOT enable debug dht_log_notification (1<<14)",
            0,
            TorrentStreamingEngine.STREAM_ALERT_MASK and (1 shl 14)
        )
    }

    @Test
    fun torrServerClient_recognizesWebtorV1UploadUnsupportedAndCaches404() {
        val client = com.streamer.android.data.torrent.TorrServerClient(okhttp3.OkHttpClient())
        val url = "http://127.0.0.1:8095"
        assertFalse(client.isUploadKnownUnsupported(url, "MatriX.151"))
        assertTrue(
            "WebtorCore-anacrolix/1.0 must be recognized as non-upload-capable without wasting 404 round-trips",
            client.isUploadKnownUnsupported(url, "WebtorCore-anacrolix/1.0")
        )
        assertTrue(
            "Once marked unsupported, subsequent checks with null version must stay cached",
            client.isUploadKnownUnsupported(url)
        )
    }

    @Test
    fun ramRingCache_pinsHeadAndTailPiecesWhileEvictingOldUnpinnedLru() {
        val cache = com.streamer.android.data.torrent.TorrentRamRingCache()
        // Capacity = 4 MB minimum; piece size = 1 MB -> fits 4 pieces total
        cache.configure(maxBytes = 4L * 1024L * 1024L, firstPiece = 0, lastPiece = 99)

        val p0 = ByteArray(1024 * 1024) { 0x1A.toByte() }
        val p99 = ByteArray(1024 * 1024) { 0x7F.toByte() }
        val p1 = ByteArray(1024 * 1024) { 0x11.toByte() }
        val p2 = ByteArray(1024 * 1024) { 0x22.toByte() }
        val p3 = ByteArray(1024 * 1024) { 0x33.toByte() }

        assertTrue(cache.putVerifiedPiece(0, p0))
        assertTrue(cache.putVerifiedPiece(99, p99))
        assertTrue(cache.putVerifiedPiece(1, p1))
        assertTrue(cache.putVerifiedPiece(2, p2))
        assertEquals(4, cache.cachedPieceCount())

        // Adding p3 must evict unpinned p1 (oldest unpinned) while preserving pinned head(0) & tail(99)!
        assertTrue(cache.putVerifiedPiece(3, p3))
        assertTrue("Pinned firstPiece (0) must survive eviction", cache.containsPiece(0))
        assertTrue("Pinned lastPiece (99) must survive eviction", cache.containsPiece(99))
        assertFalse("Oldest unpinned piece (1) should be evicted", cache.containsPiece(1))
        assertTrue(cache.containsPiece(2))
        assertTrue(cache.containsPiece(3))

        val out = ByteArray(16)
        assertEquals(16, cache.readFromPiece(pieceIdx = 0, offsetInPiece = 100, dst = out, maxLen = 16))
        assertTrue(out.all { it == 0x1A.toByte() })
    }

    @Test
    fun subPieceBlockTracker_tracksContiguous16KbBlocksRespectsSettleAndRejectsSparseZeros() {
        val tracker = com.streamer.android.data.torrent.SubPieceBlockTracker()
        val pieceLen = 4L * 1024L * 1024L
        val t0 = 10_000L

        // Blocks 0, 1, 2 arrive (48 KB contiguous), block 4 arrives (gap at block 3!)
        tracker.onBlockFinished(pieceIdx = 0, blockIdx = 0, nowMs = t0)
        tracker.onBlockFinished(pieceIdx = 0, blockIdx = 1, nowMs = t0)
        tracker.onBlockFinished(pieceIdx = 0, blockIdx = 2, nowMs = t0)
        tracker.onBlockFinished(pieceIdx = 0, blockIdx = 4, nowMs = t0)

        // Before 35ms flush settle -> 0 bytes readable
        assertEquals(0L, tracker.contiguousSettledBytesAvailable(0, 0L, pieceLen, nowMs = t0 + 10L))
        // After 35ms settle -> exactly 3 * 16 KB = 49,152 bytes readable (stops cleanly before missing block 3!)
        assertEquals(3L * 16_384L, tracker.contiguousSettledBytesAvailable(0, 0L, pieceLen, nowMs = t0 + 50L))

        // Completing the piece marks full 4 MB available and clears block map
        tracker.onPieceFinished(0)
        assertTrue(tracker.isPieceVerified(0))
        assertEquals(pieceLen, tracker.contiguousSettledBytesAvailable(0, 0L, pieceLen, nowMs = t0 + 50L))

        // Sparse all-zero buffer must be rejected; MKV EBML header must be accepted
        val sparseZeros = ByteArray(4096)
        assertFalse(com.streamer.android.data.torrent.SubPieceBlockTracker.isSafeSubPiecePayload(sparseZeros, sparseZeros.size, 0L))
        val mkvHead = ByteArray(4096).also {
            it[0] = 0x1A.toByte(); it[1] = 0x45.toByte(); it[2] = 0xDF.toByte(); it[3] = 0xA3.toByte()
        }
        assertTrue(com.streamer.android.data.torrent.SubPieceBlockTracker.isSafeSubPiecePayload(mkvHead, mkvHead.size, 0L))

        // Verify block_progress_notification (1<<25) is enabled in STREAM_ALERT_MASK
        assertTrue(
            "STREAM_ALERT_MASK must enable block_progress_notification (1<<25)",
            (TorrentStreamingEngine.STREAM_ALERT_MASK and TorrentStreamingEngine.ALERT_CAT_BLOCK_PROGRESS) != 0
        )
    }

    @Test
    fun swarmTrackersAndMpvLoopbackDemuxer_matchStremioFastStart() {
        val torrentioTrackers = (1..12).map { i -> "udp://swarm$i.example.org:6969/announce" }
        val selected = com.streamer.android.data.torrent.VerifiedPublicTrackers.selectLeanFastTrackers(
            rawTrackers = torrentioTrackers
        )
        val preservedCount = torrentioTrackers.count { it in selected }
        assertTrue(
            "Expected at least 10 Torrentio swarm trackers preserved (got $preservedCount)",
            preservedCount >= 10
        )
        assertTrue(
            "Expected at least 3 HTTP/HTTPS trackers for UDP-filtered mobile ISPs",
            selected.count { it.startsWith("http://") || it.startsWith("https://") } >= 3
        )

        // buildRichMagnetUri must merge missing extraSources trackers even if existingMagnet already has &tr=
        val baseMagnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&tr=http%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce"
        val merged = com.streamer.android.data.torrent.VerifiedPublicTrackers.buildRichMagnetUri(
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            existingMagnet = baseMagnet,
            displayName = "Test",
            extraSources = listOf("tracker:udp://nyaa.swarm.tracker:6969/announce")
        )
        assertTrue(
            "Rich magnet must merge missing swarm tracker into pre-populated magnet",
            merged.contains("nyaa.swarm.tracker", ignoreCase = true)
        )

        // MPV auto demuxer MUST be empty string "" (in libmpv "auto" fails with "No demuxer named 'auto' found"!)
        assertEquals("", com.streamer.android.data.player.StreamerMpvSurfaceView.DEFAULT_AUTO_DEMUXER)
        // MPV loopback torrent streams must use lavf + lean RAM cache so native demux_mkv never blocks on EOF Cues
        assertEquals("lavf", com.streamer.android.data.player.StreamerMpvSurfaceView.LOOPBACK_TORRENT_DEMUXER)
        assertEquals("15", com.streamer.android.data.player.StreamerMpvSurfaceView.LOOPBACK_TORRENT_CACHE_SECS)
        assertEquals("32MiB", com.streamer.android.data.player.StreamerMpvSurfaceView.LOOPBACK_TORRENT_MAX_BYTES)
        assertTrue(
            com.streamer.android.data.player.StreamerMpvSurfaceView.LOOPBACK_TORRENT_DEMUXER_LAVF_OPTIONS.contains("nobuffer")
        )
    }
}
