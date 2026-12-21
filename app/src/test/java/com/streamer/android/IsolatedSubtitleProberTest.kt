package com.streamer.android

import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.probe.subtitle.BencodeTorrentParser
import com.streamer.android.data.probe.subtitle.ContainerTrackHeaderParser
import com.streamer.android.data.probe.subtitle.IsolatedSubtitleProber
import com.streamer.android.data.probe.subtitle.NativeTorrentSubtitleProber
import com.streamer.android.data.probe.subtitle.PrimaryP2pHeaderProber
import com.streamer.android.data.probe.subtitle.RawBitTorrentSubPieceClient
import com.streamer.android.data.probe.subtitle.SubtitleProbeUiState
import com.streamer.android.data.probe.subtitle.TorrentHeaderRescueProvider
import com.streamer.android.data.probe.subtitle.TrackCacheStore
import com.streamer.android.ui.viewmodel.StreamsViewModel
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

class IsolatedSubtitleProberTest {

    @Test
    fun `bencode parser extracts multi-file torrent offsets, target episode, and sidecar Arabic subtitles`() {
        val infoDict = buildString {
            append("d")
            append("5:filesl")
            // File 0: S01E01.mkv (100 MB)
            append("d6:lengthi104857600e4:pathl10:S01E01.mkvee")
            // File 1: S01E02.mkv (120 MB)
            append("d6:lengthi125829120e4:pathl10:S01E02.mkvee")
            // File 2: Subs/S01E02.Arabic.srt (45 KB)
            append("d6:lengthi46080e4:pathl4:Subs17:S01E02.Arabic.srtee")
            append("e")
            append("4:name10:MyShow.S01")
            append("12:piece lengthi4194304e")
            append("e")
        }
        val expectedHash = BencodeTorrentParser.sha1Hex(infoDict.toByteArray(StandardCharsets.US_ASCII))
        val fullTorrent = "d8:announce36:udp://tracker.opentrackr.org:1337/an4:info${infoDict}e"
            .toByteArray(StandardCharsets.US_ASCII)

        val meta = BencodeTorrentParser.parseFullTorrentFile(fullTorrent, expectedInfoHashHex = expectedHash)
        assertNotNull("Valid torrent should parse and pass SHA-1 check", meta)
        meta!!
        assertEquals(4_194_304L, meta.pieceLength)
        assertEquals(3, meta.files.size)
        assertEquals(0L, meta.files[0].byteOffset)
        assertEquals(104_857_600L, meta.files[1].byteOffset)

        val ep2 = BencodeTorrentParser.selectTargetVideoFile(
            meta = meta,
            preferredFileIdx = null,
            filenameHint = null,
            targetSeason = 1,
            targetEpisode = 2
        )
        assertNotNull(ep2)
        assertEquals(1, ep2!!.fileIdx)
        assertEquals("S01E02.mkv", ep2.fileName)

        val sidecars = BencodeTorrentParser.extractSidecarSubtitles(meta, ep2)
        assertEquals(1, sidecars.size)
        assertTrue(sidecars[0].isArabic)
        assertTrue(sidecars[0].isSidecarFile)
        assertEquals("SRT", sidecars[0].codec)
    }

    @Test
    fun `mkv EBML parser extracts Arabic BCP-47, English SRT, Forced Arabic, and Audio tracks from 64KB head`() {
        val track1 = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(1)), // TrackNumber = 1
            buildEbmlElement(0x83, byteArrayOf(1)), // TrackType = Video (1)
            buildEbmlElement(0x86, "V_MPEGH/ISO/HEVC".toByteArray())
        ))
        val track2 = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(2)),
            buildEbmlElement(0x83, byteArrayOf(2)), // Audio
            buildEbmlElement(0x22B59C, "jpn".toByteArray()),
            buildEbmlElement(0x86, "A_EAC3".toByteArray())
        ))
        val track3 = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(3)),
            buildEbmlElement(0x83, byteArrayOf(17)), // Subtitle
            buildEbmlElement(0x22B59D, "ar-SA".toByteArray()), // BCP-47 Arabic
            buildEbmlElement(0x536E, "العربية (Netflix)".toByteArray(StandardCharsets.UTF_8)),
            buildEbmlElement(0x86, "S_TEXT/UTF8".toByteArray())
        ))
        val track4 = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(4)),
            buildEbmlElement(0x83, byteArrayOf(17)), // Subtitle
            buildEbmlElement(0x22B59C, "eng".toByteArray()),
            buildEbmlElement(0x86, "S_TEXT/ASS".toByteArray())
        ))
        val track5 = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(5)),
            buildEbmlElement(0x83, byteArrayOf(17)), // Subtitle
            buildEbmlElement(0x22B59C, "ara".toByteArray()),
            buildEbmlElement(0x55AA, byteArrayOf(1)), // FlagForced = 1
            buildEbmlElement(0x536E, "Arabic Forced".toByteArray()),
            buildEbmlElement(0x86, "S_HDMV/PGS".toByteArray())
        ))

        val tracksElem = buildEbmlElement(0x1654AE6B, concat(track1, track2, track3, track4, track5))
        val ebmlHeader = buildEbmlElement(0x1A45DFA3, buildEbmlElement(0x4282, "matroska".toByteArray()))
        val segment = buildEbmlElement(0x18538067, tracksElem)
        val mkvHead = concat(ebmlHeader, segment)

        val result = ContainerTrackHeaderParser.parseLeadingBytes(mkvHead, totalFileSize = 1_500_000_000L)
        assertTrue("Expected Complete MKV parse, got $result", result is ContainerTrackHeaderParser.HeaderParseResult.Complete)
        val tracks = (result as ContainerTrackHeaderParser.HeaderParseResult.Complete).tracks

        assertEquals("MKV", tracks.containerFormat)
        assertTrue(tracks.hasArabicSubtitle)
        assertTrue(tracks.hasFullArabicSubtitle)
        assertFalse(tracks.hasForcedOnlyArabic)
        assertEquals(3, tracks.subtitleTracks.size)
        assertEquals("SRT", tracks.subtitleTracks[0].codec)
        assertEquals("العربية", tracks.subtitleTracks[0].languageNameAr)
        assertEquals("eng", tracks.subtitleTracks[1].languageCode)
        assertEquals("ASS", tracks.subtitleTracks[1].codec)
        assertTrue(tracks.subtitleTracks[2].isForced)
        assertEquals(1, tracks.audioTracks.size)
        assertEquals("jpn", tracks.audioTracks[0].languageCode)
    }

    @Test
    fun `mkv SeekHead points to remote Tracks element beyond 64KB and remote slice parses cleanly`() {
        val seekEntry = buildEbmlElement(0x4DBB, concat(
            buildEbmlElement(0x53AB, byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B)), // SeekID = Tracks
            buildEbmlElement(0x53AC, byteArrayOf(0x00, 0x10, 0x00, 0x00)) // SeekPosition = 1 MB relative to Segment
        ))
        val seekHead = buildEbmlElement(0x114D9B74, seekEntry)
        val clusterPlaceholder = buildEbmlElement(0x1F43B675, ByteArray(128))
        val ebmlHeader = buildEbmlElement(0x1A45DFA3, buildEbmlElement(0x4282, "matroska".toByteArray()))
        val segment = buildEbmlElement(0x18538067, concat(seekHead, clusterPlaceholder))
        val mkvHead = concat(ebmlHeader, segment)

        val res = ContainerTrackHeaderParser.parseLeadingBytes(mkvHead, totalFileSize = 2_000_000_000L)
        assertTrue("Expected NeedRemoteRange from SeekHead, got $res", res is ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange)
        val remote = res as ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange
        assertTrue(remote.isExactTracksElement)
        assertTrue("Offset should be >= 1MB", remote.fileOffset >= 0x100000L)

        // Now simulate fetching that exact remote Tracks slice
        val arSubTrack = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(3)),
            buildEbmlElement(0x83, byteArrayOf(17)),
            buildEbmlElement(0x22B59C, "ara".toByteArray()),
            buildEbmlElement(0x86, "S_TEXT/UTF8".toByteArray())
        ))
        val remoteSlice = buildEbmlElement(0x1654AE6B, arSubTrack)
        val parsedRemote = ContainerTrackHeaderParser.parseRemoteRange("MKV", remoteSlice, isExactTracksElement = true)
        assertNotNull(parsedRemote)
        assertTrue(parsedRemote!!.hasFullArabicSubtitle)
    }

    @Test
    fun `mp4 parser unpacks faststart moov ISO-639-2 Arabic subtitle and detects non-faststart tail moov`() {
        // Pack "ara" into 15-bit ISO-639-2/T: ('a'-0x60=1, 'r'-0x60=18, 'a'-0x60=1)
        val packedAra = ((1 shl 10) or (18 shl 5) or 1)
        val mdhdBody = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0) // version 0 + flags
            putInt(0); putInt(0); putInt(1000); putInt(60000)
            putShort(packedAra.toShort())
            putShort(0)
        }.array()
        val hdlrBody = ByteArrayOutputStream().apply {
            write(ByteArray(8)) // version/flags + pre_defined
            write("subt".toByteArray(StandardCharsets.ISO_8859_1))
            write(ByteArray(12)) // reserved
            write("Arabic\u0000".toByteArray(StandardCharsets.UTF_8))
        }.toByteArray()
        val stsdBody = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // version/flags
            write(byteArrayOf(0, 0, 0, 1)) // entry count
            write(byteArrayOf(0, 0, 0, 16)) // entry size
            write("tx3g".toByteArray(StandardCharsets.ISO_8859_1))
            write(ByteArray(8))
        }.toByteArray()

        val mdia = buildMp4Box("mdia", concat(
            buildMp4Box("mdhd", mdhdBody),
            buildMp4Box("hdlr", hdlrBody),
            buildMp4Box("minf", buildMp4Box("stbl", buildMp4Box("stsd", stsdBody)))
        ))
        val moov = buildMp4Box("moov", buildMp4Box("trak", mdia))
        val ftyp = buildMp4Box("ftyp", "isom\u0000\u0000\u0002\u0000isom".toByteArray(StandardCharsets.ISO_8859_1))

        // 1) Faststart MP4 (ftyp + moov at start)
        val faststartRes = ContainerTrackHeaderParser.parseLeadingBytes(concat(ftyp, moov), totalFileSize = 500_000_000L)
        assertTrue(faststartRes is ContainerTrackHeaderParser.HeaderParseResult.Complete)
        val tracks = (faststartRes as ContainerTrackHeaderParser.HeaderParseResult.Complete).tracks
        assertEquals("MP4", tracks.containerFormat)
        assertTrue(tracks.hasFullArabicSubtitle)
        assertEquals("TX3G", tracks.subtitleTracks[0].codec)

        // 2) Non-faststart MP4 (ftyp + huge mdat first -> must request remote range at mdat end!)
        val hugeMdatHeader = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(500_000_000)
            put("mdat".toByteArray(StandardCharsets.ISO_8859_1))
        }.array()
        val nonFastRes = ContainerTrackHeaderParser.parseLeadingBytes(
            concat(ftyp, hugeMdatHeader, ByteArray(128)),
            totalFileSize = 500_100_000L
        )
        assertTrue(nonFastRes is ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange)
        val needTail = nonFastRes as ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange
        assertEquals("MP4", needTail.containerFormat)
        assertEquals(ftyp.size.toLong() + 500_000_000L, needTail.fileOffset)
    }

    @Test
    fun `shared block pool cooperatively assembles 64KB header across two peers when first peer chokes`() {
        val blockSize = RawBitTorrentSubPieceClient.BLOCK_SIZE
        val blocks = (0 until 4).map { idx ->
            RawBitTorrentSubPieceClient.BlockSlice(
                pieceIndex = 0,
                blockOffset = idx * blockSize,
                blockLength = blockSize,
                destOffset = idx * blockSize
            )
        }
        val pool = RawBitTorrentSubPieceClient.SharedRangeBlockPool(blocks, totalLength = 4 * blockSize)
        assertEquals(4, pool.missingBlocks().size)
        assertNull(pool.assembleIfComplete())

        // Peer A delivers blocks 0 and 1, then chokes/disconnects!
        val payload0 = ByteArray(blockSize) { 0x11 }
        val payload1 = ByteArray(blockSize) { 0x22 }
        assertFalse(pool.putBlock(0, 0 * blockSize, payload0, 0, blockSize))
        assertFalse(pool.putBlock(0, 1 * blockSize, payload1, 0, blockSize))
        assertEquals(2, pool.receivedCount())

        // Peer B should ONLY be asked for the 2 missing blocks (blocks 2 and 3)
        val remainingForPeerB = pool.missingBlocks()
        assertEquals(2, remainingForPeerB.size)
        assertEquals(2 * blockSize, remainingForPeerB[0].blockOffset)
        assertEquals(3 * blockSize, remainingForPeerB[1].blockOffset)

        val payload2 = ByteArray(blockSize) { 0x33 }
        val payload3 = ByteArray(blockSize) { 0x44 }
        assertFalse(pool.putBlock(0, 2 * blockSize, payload2, 0, blockSize))
        assertTrue(pool.putBlock(0, 3 * blockSize, payload3, 0, blockSize))

        val assembled = pool.assembleIfComplete()
        assertNotNull(assembled)
        assertEquals(4 * blockSize, assembled!!.size)
        assertArrayEquals(payload0, assembled.copyOfRange(0, blockSize))
        assertArrayEquals(payload1, assembled.copyOfRange(blockSize, 2 * blockSize))
        assertArrayEquals(payload2, assembled.copyOfRange(2 * blockSize, 3 * blockSize))
        assertArrayEquals(payload3, assembled.copyOfRange(3 * blockSize, 4 * blockSize))
    }

    @Test
    fun `compact IPv6 peer parser extracts valid peers and skips loopback`() {
        val client = RawBitTorrentSubPieceClient(OkHttpClient())
        val validIp = InetAddress.getByName("2606:4700:4700::1111").address
        val loopbackIp = InetAddress.getByName("::1").address
        val raw = ByteArrayOutputStream().apply {
            write(validIp)
            write(byteArrayOf(0x1A.toByte(), 0xE1.toByte())) // port 6881
            write(loopbackIp)
            write(byteArrayOf(0x1A.toByte(), 0xE2.toByte())) // port 6882 (should be skipped)
        }.toByteArray()

        val peers = client.parseCompactIpv6Peers(raw, 0, raw.size)
        assertEquals(1, peers.size)
        assertEquals(6881, peers[0].port)
    }

    @Test
    fun `font-heavy MKV header exceeding 200KB requests 384KB remote range and parses Arabic tracks`() {
        // Simulate an anime MKV with 240 KB of embedded ASS font attachments BEFORE the Tracks element
        val hugeVoidAttachment = buildEbmlElement(0xEC, ByteArray(240_000) { 0x00 })
        val arTrack = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(3)),
            buildEbmlElement(0x83, byteArrayOf(17)),
            buildEbmlElement(0x22B59C, "ara".toByteArray()),
            buildEbmlElement(0x86, "S_TEXT/ASS".toByteArray())
        ))
        val tracksElem = buildEbmlElement(0x1654AE6B, arTrack)
        val ebmlHeader = buildEbmlElement(0x1A45DFA3, buildEbmlElement(0x4282, "matroska".toByteArray()))
        val segment = buildEbmlElement(0x18538067, concat(hugeVoidAttachment, tracksElem))
        val fullMkv = concat(ebmlHeader, segment)

        // First 64 KB read should ask for a 384 KB slice (393,216 bytes)
        val first64k = fullMkv.copyOf(65_536)
        val firstRes = ContainerTrackHeaderParser.parseLeadingBytes(first64k, totalFileSize = 800_000_000L)
        assertTrue("Expected NeedRemoteRange, got $firstRes", firstRes is ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange)
        val remoteReq = firstRes as ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange
        assertEquals(393_216, remoteReq.length)

        // Remote slice (fullMkv fits inside 384 KB) must parse embedded Arabic ASS subtitle cleanly!
        val parsed = ContainerTrackHeaderParser.parseRemoteRange("MKV", fullMkv, isExactTracksElement = false)
        assertNotNull(parsed)
        assertTrue(parsed!!.hasFullArabicSubtitle)
        assertEquals("ASS", parsed.subtitleTracks[0].codec)
    }

    @Test
    fun `prober automatically falls back to Tier-2 rescue provider and caches result on first attempt`() = runTest {
        val rescueCalls = AtomicInteger(0)
        val stageLog = mutableListOf<String>()
        val fakeRescue = TorrentHeaderRescueProvider { infoHash, _, _, _, onStage ->
            rescueCalls.incrementAndGet()
            onStage("مسار الإنقاذ التلقائي...", "Auto-rescue...")
            EmbeddedMediaTracks(
                containerFormat = "MKV",
                subtitleTracks = listOf(
                    EmbeddedTrackInfo(
                        languageCode = "ara",
                        languageNameAr = "العربية",
                        languageNameEn = "Arabic",
                        codec = "SRT",
                        isArabic = true
                    )
                ),
                isVerifiedFromHeader = true,
                detectionSource = "WEBTOR_RESCUE"
            )
        }

        val prober = IsolatedSubtitleProber(rescueProvider = fakeRescue)
        // Use a synthetic unroutable infoHash with no trackers so Tier-1 finds 0 peers quickly and triggers Tier-2
        val fakeStream = ResolvedStream(
            id = "s_rescue_1",
            addonName = "Torrentio",
            title = "Test Movie 1080p",
            qualityBadge = "1080p",
            url = null,
            externalUrl = null,
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            sources = listOf("tracker:udp://127.0.0.1:1/announce"),
            seeders = 10,
            fileSizeLabel = "2.1 GB",
            isDebridCached = false,
            isPlayableDirectly = true
        )

        val res1 = prober.inspectStreamSubtitles(
            stream = fakeStream,
            onStageUpdate = { ar, _ -> stageLog.add(ar) }
        )
        assertTrue("Expected Loaded via Tier-2 rescue, got $res1", res1 is SubtitleProbeUiState.Loaded)
        val loaded1 = res1 as SubtitleProbeUiState.Loaded
        assertTrue(loaded1.tracks.hasFullArabicSubtitle)
        assertEquals("WEBTOR_RESCUE", loaded1.tracks.detectionSource)
        assertEquals(1, rescueCalls.get())
        assertTrue(stageLog.any { it.contains("الإنقاذ") })

        // Second call must hit in-memory cache (0ms, 0 extra rescue calls)
        val res2 = prober.inspectStreamSubtitles(stream = fakeStream)
        assertTrue(res2 is SubtitleProbeUiState.Loaded)
        assertEquals(0L, (res2 as SubtitleProbeUiState.Loaded).elapsedMs)
        assertEquals(1, rescueCalls.get())
    }

    @Test
    fun `arabic subtitle filter prioritizes HTTP and high seeders for scan and ranks full Arabic above forced`() {
        val httpDebrid = ResolvedStream(
            id = "http_1",
            addonName = "RD",
            title = "1080p Debrid",
            qualityBadge = "1080p",
            url = "https://cdn.example.com/movie.mkv",
            externalUrl = null,
            infoHash = null,
            seeders = 0,
            fileSizeLabel = "2.5 GB",
            isDebridCached = true,
            isPlayableDirectly = true
        )
        val highSeederP2p = ResolvedStream(
            id = "p2p_high",
            addonName = "Torrentio",
            title = "1080p High",
            qualityBadge = "1080p",
            url = null,
            externalUrl = null,
            infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            seeders = 250,
            fileSizeLabel = "2.0 GB",
            isDebridCached = false,
            isPlayableDirectly = true
        )
        val lowSeederP2p = ResolvedStream(
            id = "p2p_low",
            addonName = "Torrentio",
            title = "1080p Low",
            qualityBadge = "1080p",
            url = null,
            externalUrl = null,
            infoHash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            seeders = 15,
            fileSizeLabel = "1.8 GB",
            isDebridCached = false,
            isPlayableDirectly = true
        )

        val prioritized = StreamsViewModel.prioritizeCandidatesForArabicScan(
            listOf(lowSeederP2p, highSeederP2p, httpDebrid)
        )
        assertEquals(listOf("http_1", "p2p_high", "p2p_low"), prioritized.map { it.id })

        val forcedArTracks = EmbeddedMediaTracks(
            subtitleTracks = listOf(
                EmbeddedTrackInfo("ara", "العربية", "Arabic", isForced = true, isArabic = true)
            )
        )
        val fullArTracks = EmbeddedMediaTracks(
            subtitleTracks = listOf(
                EmbeddedTrackInfo("ara", "العربية", "Arabic", isForced = false, isArabic = true)
            )
        )
        val englishOnlyTracks = EmbeddedMediaTracks(
            subtitleTracks = listOf(
                EmbeddedTrackInfo("eng", "الإنجليزية", "English", isForced = false, isArabic = false)
            )
        )

        val probeStates = mapOf(
            "http_1" to SubtitleProbeUiState.Loaded(forcedArTracks, 120L),
            "p2p_high" to SubtitleProbeUiState.Loaded(englishOnlyTracks, 500L),
            "p2p_low" to SubtitleProbeUiState.Loaded(fullArTracks, 900L)
        )

        val filtered = StreamsViewModel.filterAndRankArabicEmbeddedStreams(
            baseOrderedStreams = listOf(httpDebrid, highSeederP2p, lowSeederP2p),
            probeStates = probeStates
        )
        // Must exclude English-only ("p2p_high") and place Full Arabic ("p2p_low") ahead of Forced Arabic ("http_1")!
        assertEquals(listOf("p2p_low", "http_1"), filtered.map { it.id })
    }

    @Test
    fun `mkv 2-hop chained SeekHead resolves remote Tracks via parseContainerWithRangeReader`() = runTest {
        // Segment layout:
        // [0..] SeekHead #1 -> points to SeekHead #2 at Segment+200KB (0x32000)
        // [Segment+200KB] SeekHead #2 -> points to Tracks at Segment+500KB (0x7A120)
        // [Segment+500KB] Tracks containing Arabic SRT subtitle
        val seekEntryToSecondHead = buildEbmlElement(0x4DBB, concat(
            buildEbmlElement(0x53AB, byteArrayOf(0x11, 0x4D, 0x9B.toByte(), 0x74)), // SeekID = SeekHead
            buildEbmlElement(0x53AC, byteArrayOf(0x00, 0x03, 0x20, 0x00)) // 0x32000 = 204,800
        ))
        val seekHead1 = buildEbmlElement(0x114D9B74, seekEntryToSecondHead)

        val seekEntryToTracks = buildEbmlElement(0x4DBB, concat(
            buildEbmlElement(0x53AB, byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B)), // SeekID = Tracks
            buildEbmlElement(0x53AC, byteArrayOf(0x00, 0x07, 0xA1.toByte(), 0x20)) // 0x7A120 = 500,000
        ))
        val seekHead2 = buildEbmlElement(0x114D9B74, seekEntryToTracks)

        val arSubTrack = buildEbmlElement(0xAE, concat(
            buildEbmlElement(0xD7, byteArrayOf(4)),
            buildEbmlElement(0x83, byteArrayOf(17)),
            buildEbmlElement(0x22B59C, "ara".toByteArray()),
            buildEbmlElement(0x86, "S_TEXT/UTF8".toByteArray())
        ))
        val tracksElem = buildEbmlElement(0x1654AE6B, arSubTrack)

        val ebmlHeader = buildEbmlElement(0x1A45DFA3, buildEbmlElement(0x4282, "matroska".toByteArray()))
        val segmentHeader = byteArrayOf(
            0x18, 0x53, 0x80.toByte(), 0x67,
            0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte() // unknown size
        )
        val segmentDataStart = ebmlHeader.size + segmentHeader.size
        val fileBytes = ByteArray(segmentDataStart + 520_000)
        System.arraycopy(ebmlHeader, 0, fileBytes, 0, ebmlHeader.size)
        System.arraycopy(segmentHeader, 0, fileBytes, ebmlHeader.size, segmentHeader.size)
        System.arraycopy(seekHead1, 0, fileBytes, segmentDataStart, seekHead1.size)
        // Put Cluster marker right after SeekHead #1 so parser knows Tracks isn't inline
        val clusterMarker = buildEbmlElement(0x1F43B675, ByteArray(32))
        System.arraycopy(clusterMarker, 0, fileBytes, segmentDataStart + seekHead1.size, clusterMarker.size)
        // Place SeekHead #2 at Segment + 0x32000
        System.arraycopy(seekHead2, 0, fileBytes, segmentDataStart + 0x32000, seekHead2.size)
        // Place Tracks at Segment + 0x7A120
        System.arraycopy(tracksElem, 0, fileBytes, segmentDataStart + 0x7A120, tracksElem.size)

        val outcome = ContainerTrackHeaderParser.parseContainerWithRangeReader(
            totalFileSize = fileBytes.size.toLong(),
            readRange = { offset, len ->
                val start = offset.toInt().coerceIn(0, fileBytes.size)
                val end = (offset + len).toInt().coerceIn(start, fileBytes.size)
                if (end <= start) null else fileBytes.copyOfRange(start, end)
            }
        )
        assertTrue("Expected Success via chained SeekHead, got $outcome", outcome is ContainerTrackHeaderParser.ContainerReadOutcome.Success)
        val tracks = (outcome as ContainerTrackHeaderParser.ContainerReadOutcome.Success).tracks
        assertEquals("MKV", tracks.containerFormat)
        assertTrue(tracks.hasFullArabicSubtitle)
    }

    @Test
    fun `mp4 large 1_5MB moov extracts trailing Arabic subtitle via Smart trak Box-Skipping with minimal IO`() = runTest {
        // Build a 1.5 MB moov box where trak #1 is a huge 1.4 MB video trak (huge stsz sample table)
        // and trak #2 at the end is a tiny Arabic subtitle trak!
        val mvhd = buildMp4Box("mvhd", ByteArray(100))

        val videoHdlr = ByteArrayOutputStream().apply {
            write(ByteArray(8))
            write("vide".toByteArray(StandardCharsets.ISO_8859_1))
            write(ByteArray(12))
            write("Video\u0000".toByteArray())
        }.toByteArray()
        val videoMdhd = ByteArray(24)
        val hugeStsz = buildMp4Box("stsz", ByteArray(1_400_000)) // 1.4 MB sample size table!
        val videoTrak = buildMp4Box("trak", buildMp4Box("mdia", concat(
            buildMp4Box("mdhd", videoMdhd),
            buildMp4Box("hdlr", videoHdlr),
            buildMp4Box("minf", buildMp4Box("stbl", hugeStsz))
        )))

        val packedAra = ((1 shl 10) or (18 shl 5) or 1)
        val subMdhd = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0); putInt(0); putInt(0); putInt(1000); putInt(60000)
            putShort(packedAra.toShort()); putShort(0)
        }.array()
        val subHdlr = ByteArrayOutputStream().apply {
            write(ByteArray(8))
            write("sbtl".toByteArray(StandardCharsets.ISO_8859_1))
            write(ByteArray(12))
            write("Arabic\u0000".toByteArray())
        }.toByteArray()
        val subStsd = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(byteArrayOf(0, 0, 0, 1))
            write(byteArrayOf(0, 0, 0, 16))
            write("tx3g".toByteArray(StandardCharsets.ISO_8859_1))
            write(ByteArray(8))
        }.toByteArray()
        val subTrak = buildMp4Box("trak", buildMp4Box("mdia", concat(
            buildMp4Box("mdhd", subMdhd),
            buildMp4Box("hdlr", subHdlr),
            buildMp4Box("minf", buildMp4Box("stbl", buildMp4Box("stsd", subStsd)))
        )))

        val ftyp = buildMp4Box("ftyp", "isom\u0000\u0000\u0002\u0000isom".toByteArray(StandardCharsets.ISO_8859_1))
        val moov = buildMp4Box("moov", concat(mvhd, videoTrak, subTrak))
        val fullMp4 = concat(ftyp, moov)

        var totalBytesRead = 0L
        val outcome = ContainerTrackHeaderParser.parseContainerWithRangeReader(
            totalFileSize = fullMp4.size.toLong(),
            readRange = { offset, len ->
                val start = offset.toInt().coerceIn(0, fullMp4.size)
                val end = (offset + len).toInt().coerceIn(start, fullMp4.size)
                if (end <= start) null else {
                    totalBytesRead += (end - start)
                    fullMp4.copyOfRange(start, end)
                }
            }
        )

        assertTrue("Expected Success via Smart trak skipping, got $outcome", outcome is ContainerTrackHeaderParser.ContainerReadOutcome.Success)
        val tracks = (outcome as ContainerTrackHeaderParser.ContainerReadOutcome.Success).tracks
        assertEquals("MP4", tracks.containerFormat)
        assertTrue(tracks.hasFullArabicSubtitle)
        assertEquals("TX3G", tracks.subtitleTracks[0].codec)
        // Must have skipped the 1.4 MB video stbl and read < 250 KB total!
        assertTrue("Expected < 250 KB total I/O, actually read $totalBytesRead bytes", totalBytesRead < 250_000L)
    }

    @Test
    fun `unsupported MPEG-TS container returns Unsupported instead of unrecognized timeout`() = runTest {
        val tsData = ByteArray(4 * 188)
        for (i in 0 until 4) {
            tsData[i * 188] = 0x47
        }
        val outcome = ContainerTrackHeaderParser.parseContainerWithRangeReader(
            totalFileSize = 10_000_000L,
            readRange = { _, _ -> tsData }
        )
        assertTrue("Expected Unsupported for MPEG-TS, got $outcome", outcome is ContainerTrackHeaderParser.ContainerReadOutcome.Unsupported)
        assertEquals("TS", (outcome as ContainerTrackHeaderParser.ContainerReadOutcome.Unsupported).formatName)
    }

    @Test
    fun `computeRequiredBlockKeys maps cross-piece byte ranges accurately into 16KB block keys`() {
        val pieceLen = 65_536L // 4 blocks per piece
        // Span last 8 KB of piece 0 and first 24 KB of piece 1 -> block 3 of piece 0 + blocks 0,1 of piece 1
        val start = 65_536L - 8_192L
        val keys = NativeTorrentSubtitleProber.computeRequiredBlockKeys(
            absStart = start,
            absEndExclusive = start + 32_768L,
            pieceLength = pieceLen
        )
        val expected = listOf(
            NativeTorrentSubtitleProber.blockKey(0, 3),
            NativeTorrentSubtitleProber.blockKey(1, 0),
            NativeTorrentSubtitleProber.blockKey(1, 1)
        )
        assertEquals(expected, keys)
    }

    @Test
    fun `native-first prober persists to L2 TrackCacheStore, skips network on reload, and reports accurate failure kind`() = runTest {
        val nativeCalls = AtomicInteger(0)
        val l2Backing = mutableMapOf<String, EmbeddedMediaTracks>()
        val fakeStore = object : TrackCacheStore {
            override suspend fun load(cacheKey: String): EmbeddedMediaTracks? = l2Backing[cacheKey]
            override suspend fun loadBatch(cacheKeys: List<String>): Map<String, EmbeddedMediaTracks> =
                cacheKeys.mapNotNull { k -> l2Backing[k]?.let { k to it } }.toMap()
            override suspend fun save(cacheKey: String, tracks: EmbeddedMediaTracks) {
                l2Backing[cacheKey] = tracks
            }
        }

        val arTracks = EmbeddedMediaTracks(
            containerFormat = "MKV",
            subtitleTracks = listOf(
                EmbeddedTrackInfo("ara", "العربية", "Arabic", codec = "SRT", isArabic = true)
            ),
            isVerifiedFromHeader = true,
            detectionSource = "NATIVE_LT_SUBPIECE"
        )

        val fakeNative = PrimaryP2pHeaderProber { infoHash, _, _, _, _, onProgress ->
            nativeCalls.incrementAndGet()
            onProgress(
                NativeTorrentSubtitleProber.LiveProbeProgress(
                    stageAr = "قراءة أول 64KB...",
                    stageEn = "Reading 64KB...",
                    connectedPeers = 7,
                    connectedSeeds = 3
                )
            )
            if (infoHash.startsWith("aaaa")) {
                NativeTorrentSubtitleProber.NativeProbeResult.Success(arTracks)
            } else {
                NativeTorrentSubtitleProber.NativeProbeResult.Failed(
                    failureKind = NativeTorrentSubtitleProber.ProbeFailureKind.NO_PEERS,
                    peersSeen = 0,
                    seedsSeen = 0
                )
            }
        }

        val streamOk = ResolvedStream(
            id = "s_ok",
            addonName = "Torrentio",
            title = "Movie OK",
            qualityBadge = "1080p",
            url = null,
            externalUrl = null,
            infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            seeders = 42,
            fileSizeLabel = "2.2 GB",
            isDebridCached = false,
            isPlayableDirectly = true
        )
        val streamDead = streamOk.copy(
            id = "s_dead",
            infoHash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            seeders = 0
        )

        val prober1 = IsolatedSubtitleProber(
            primaryP2pProber = fakeNative,
            trackCacheStore = fakeStore
        )

        val resOk = prober1.inspectStreamSubtitles(streamOk, allowTier2Rescue = false)
        assertTrue(resOk is SubtitleProbeUiState.Loaded)
        assertEquals(1, nativeCalls.get())
        assertTrue("L2 Room cache store should now contain verified tracks", l2Backing.containsKey(streamOk.trackCacheKey))

        // Simulate app restart with fresh L1 memory cache: must hit L2 Room store with ZERO native network calls!
        val proberAfterRestart = IsolatedSubtitleProber(
            primaryP2pProber = fakeNative,
            trackCacheStore = fakeStore
        )
        val preloaded = proberAfterRestart.preloadCachedResults(listOf(streamOk, streamDead))
        assertEquals(1, preloaded.size)
        assertTrue(preloaded[streamOk.id]?.hasFullArabicSubtitle == true)
        val resAfterRestart = proberAfterRestart.inspectStreamSubtitles(streamOk)
        assertTrue(resAfterRestart is SubtitleProbeUiState.Loaded)
        assertTrue((resAfterRestart as SubtitleProbeUiState.Loaded).fromCache)
        assertEquals(1, nativeCalls.get())

        // Dead swarm must accurately classify NO_PEERS instead of generic error
        val resDead = proberAfterRestart.inspectStreamSubtitles(streamDead, allowTier2Rescue = false)
        assertTrue(resDead is SubtitleProbeUiState.Error)
        assertEquals(
            NativeTorrentSubtitleProber.ProbeFailureKind.NO_PEERS,
            (resDead as SubtitleProbeUiState.Error).failureKind
        )
    }

    // ---- Test binary builders ----

    private fun buildEbmlElement(id: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        when {
            id <= 0xFF -> out.write(id)
            id <= 0xFFFF -> {
                out.write((id shr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            id <= 0xFFFFFF -> {
                out.write((id shr 16) and 0xFF)
                out.write((id shr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            else -> {
                out.write((id ushr 24) and 0xFF)
                out.write((id ushr 16) and 0xFF)
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
        }
        val len = body.size
        when {
            len < 127 -> out.write(0x80 or len)
            len < 16383 -> {
                out.write(0x40 or (len shr 8))
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x20 or (len shr 16))
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(body)
        return out.toByteArray()
    }

    private fun buildMp4Box(type: String, body: ByteArray): ByteArray {
        val total = 8 + body.size
        return ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(total)
            put(type.toByteArray(StandardCharsets.ISO_8859_1))
            put(body)
        }.array()
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        arrays.forEach { out.write(it) }
        return out.toByteArray()
    }
}
