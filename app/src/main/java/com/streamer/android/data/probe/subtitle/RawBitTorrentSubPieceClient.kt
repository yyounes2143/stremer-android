package com.streamer.android.data.probe.subtitle

import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/**
 * 100% Isolated, Zero-Disk, Pure-Kotlin Raw BitTorrent Sub-Piece Client
 * (BEP-3 + BEP-6 Fast + BEP-9 ut_metadata + BEP-10 + BEP-11 ut_pex + BEP-15 UDP + IPv6).
 *
 * v4.9.3 First-Attempt Reliability Upgrades:
 * - Queries the dynamically refreshed live tracker list (`VerifiedPublicTrackers.effectiveLiveTrackers()`)
 *   including both IPv4 (`peers`) and IPv6 (`peers6`) endpoints.
 * - Cooperative [SharedRangeBlockPool]: all racing peers contribute 16 KB blocks into a shared
 *   assembly buffer so partial progress is NEVER thrown away when one peer chokes or disconnects.
 * - Live BEP-11 `ut_pex` harvesting: extracts additional live peers mid-handshake and spawns
 *   a dynamic follow-up wave if initial peers choke.
 * - Shared `ut_metadata` broadcast: once ANY peer finishes BEP-9 metadata, sibling peers
 *   immediately switch to block reading without waiting.
 * - Closes EVERY socket immediately on completion or coroutine cancellation (zero leaks).
 */
class RawBitTorrentSubPieceClient(
    private val httpClient: OkHttpClient
) {
    data class PeerEndpoint(val ip: String, val port: Int)

    data class PeerProbeOutcome(
        val tracks: EmbeddedMediaTracks,
        val meta: BencodeTorrentParser.ParsedTorrentMeta,
        val targetFile: BencodeTorrentParser.TorrentFileEntry,
        val responsivePeer: PeerEndpoint? = null
    )

    internal data class BlockSlice(
        val pieceIndex: Int,
        val blockOffset: Int,
        val blockLength: Int,
        val destOffset: Int
    )

    /**
     * Thread-safe shared assembly pool for a contiguous torrent byte range.
     * Multiple racing peers cooperate to fill every 16 KB block: if Peer A delivers blocks 0 & 1
     * and chokes, Peer B only needs blocks 2 & 3 to complete the header immediately!
     */
    internal class SharedRangeBlockPool(
        val blocks: List<BlockSlice>,
        val totalLength: Int
    ) {
        private val lock = Any()
        private val buffer = ByteArray(totalLength)
        private val receivedKeys = HashSet<Long>(blocks.size * 2)
        private val blockByKey = HashMap<Long, BlockSlice>(blocks.size * 2).apply {
            blocks.forEach { b -> put(blockKey(b.pieceIndex, b.blockOffset), b) }
        }
        @Volatile
        private var assembledSnapshot: ByteArray? = null

        fun putBlock(
            pieceIndex: Int,
            blockOffset: Int,
            src: ByteArray,
            srcOffset: Int,
            srcLength: Int
        ): Boolean {
            if (assembledSnapshot != null) return true
            val key = blockKey(pieceIndex, blockOffset)
            val target = blockByKey[key] ?: return false
            val copyLen = minOf(srcLength, target.blockLength)
            if (copyLen <= 0 || srcOffset < 0 || srcOffset + copyLen > src.size) return false

            synchronized(lock) {
                if (assembledSnapshot != null) return true
                if (receivedKeys.add(key)) {
                    src.copyInto(buffer, target.destOffset, srcOffset, srcOffset + copyLen)
                }
                if (receivedKeys.size >= blocks.size) {
                    assembledSnapshot = buffer.copyOf()
                    return true
                }
                return false
            }
        }

        fun missingBlocks(): List<BlockSlice> {
            if (assembledSnapshot != null) return emptyList()
            synchronized(lock) {
                if (assembledSnapshot != null) return emptyList()
                return blocks.filter { b -> blockKey(b.pieceIndex, b.blockOffset) !in receivedKeys }
            }
        }

        fun receivedCount(): Int = synchronized(lock) { receivedKeys.size }

        fun isComplete(): Boolean = assembledSnapshot != null

        fun assembleIfComplete(): ByteArray? = assembledSnapshot
    }

    private val random = SecureRandom()

    /**
     * Discovers live peer endpoints for [infoHashHex] in parallel via BEP-15 UDP Announce
     * and BEP-3 HTTP/HTTPS Announce (supporting both IPv4 `peers` and IPv6 `peers6`).
     */
    suspend fun discoverPeers(
        infoHashHex: String,
        extraTrackerUrls: List<String>,
        timeoutMs: Long = 3_200L
    ): List<PeerEndpoint> = withContext(Dispatchers.IO) {
        val infoHashBytes = hexTo20Bytes(infoHashHex) ?: return@withContext emptyList()
        val peerId = generatePeerId()
        val found = ConcurrentHashMap.newKeySet<PeerEndpoint>()

        val liveAll = VerifiedPublicTrackers.effectiveLiveTrackers()
        val udpTrackers = (
            extraTrackerUrls.filter { it.startsWith("udp://", true) } +
                liveAll.filter { it.startsWith("udp://", true) }
            )
            .filter { tr -> VerifiedPublicTrackers.DEAD_TRACKER_HOSTS.none { tr.contains(it, true) } }
            .distinct()
            .take(14)

        val httpTrackers = (
            extraTrackerUrls.filter { it.startsWith("http://", true) || it.startsWith("https://", true) } +
                liveAll.filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            )
            .filter { tr -> VerifiedPublicTrackers.DEAD_TRACKER_HOSTS.none { tr.contains(it, true) } }
            .distinct()
            .take(8)

        withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val jobs = ArrayList<Deferred<Unit>>()
                udpTrackers.forEach { tr ->
                    jobs.add(async {
                        val peers = runCatching { announceUdpTracker(tr, infoHashBytes, peerId) }.getOrNull().orEmpty()
                        found.addAll(peers)
                        Unit
                    })
                }
                httpTrackers.forEach { tr ->
                    jobs.add(async {
                        val peers = runCatching { announceHttpTracker(tr, infoHashHex, peerId) }.getOrNull().orEmpty()
                        found.addAll(peers)
                        Unit
                    })
                }

                // Wait until all trackers finish OR we have a strong, diverse peer pool (prevents cold-DNS cutoff)
                val startedAt = System.currentTimeMillis()
                val remaining = jobs.toMutableList()
                while (remaining.isNotEmpty()) {
                    val finished = select<Deferred<Unit>> {
                        remaining.forEach { d -> d.onAwait { d } }
                    }
                    remaining.remove(finished)
                    val elapsed = System.currentTimeMillis() - startedAt
                    if ((found.size >= 40 && elapsed >= 650L) ||
                        (found.size >= 18 && elapsed >= 1_400L)
                    ) {
                        break
                    }
                }
                remaining.forEach { it.cancel() }
            }
        }

        found.filter { isValidPeerEndpoint(it) }
            .shuffled()
            .take(72)
    }

    /**
     * Races up to [maxConcurrentPeers] live peers in parallel with cooperative shared block assembly
     * and live BEP-11 PEX peer expansion. Cancels all remaining sockets immediately on first win.
     */
    suspend fun racePeersForContainerTracks(
        infoHashHex: String,
        peers: List<PeerEndpoint>,
        initialMeta: BencodeTorrentParser.ParsedTorrentMeta?,
        preferredFileIdx: Int?,
        filenameHint: String?,
        targetSeason: Int?,
        targetEpisode: Int?,
        maxConcurrentPeers: Int = 20,
        totalTimeoutMs: Long = 8_500L
    ): PeerProbeOutcome? = withContext(Dispatchers.IO) {
        if (peers.isEmpty()) return@withContext null
        val infoHashBytes = hexTo20Bytes(infoHashHex) ?: return@withContext null
        val sharedMeta = AtomicReference(initialMeta)
        val sharedPools = ConcurrentHashMap<String, SharedRangeBlockPool>()
        val pexQueue = ConcurrentLinkedQueue<PeerEndpoint>()
        val attemptedPeers = ConcurrentHashMap.newKeySet<PeerEndpoint>()

        withTimeoutOrNull(totalTimeoutMs) {
            coroutineScope {
                val sem = Semaphore(maxConcurrentPeers)
                val allJobs = ArrayList<Deferred<PeerProbeOutcome?>>()
                val remaining = ArrayList<Deferred<PeerProbeOutcome?>>()

                fun launchPeer(peer: PeerEndpoint) {
                    if (!isValidPeerEndpoint(peer)) return
                    if (!attemptedPeers.add(peer)) return
                    val job = async {
                        sem.withPermit {
                            if (!isActive) return@withPermit null
                            probeSinglePeer(
                                peer = peer,
                                infoHashHex = infoHashHex,
                                infoHashBytes = infoHashBytes,
                                sharedMeta = sharedMeta,
                                sharedPools = sharedPools,
                                pexQueue = pexQueue,
                                preferredFileIdx = preferredFileIdx,
                                filenameHint = filenameHint,
                                targetSeason = targetSeason,
                                targetEpisode = targetEpisode
                            )
                        }
                    }
                    allJobs.add(job)
                    remaining.add(job)
                }

                // Wave 1: Launch up to 40 discovered peers (preserving caller priority order at the front!)
                peers.take(40).forEach { launchPeer(it) }

                var winner: PeerProbeOutcome? = null
                var pexSpawned = 0
                val maxPexExtra = 24

                while (remaining.isNotEmpty() && winner == null) {
                    val (doneJob, outcome) = select<Pair<Deferred<PeerProbeOutcome?>, PeerProbeOutcome?>> {
                        remaining.forEach { d ->
                            d.onAwait { res -> d to res }
                        }
                    }
                    remaining.remove(doneJob)
                    if (outcome != null) {
                        winner = outcome
                        break
                    }
                    // Opportunistically feed newly harvested PEX peers into the race as slots free up!
                    while (pexSpawned < maxPexExtra && remaining.size < maxConcurrentPeers) {
                        val pexPeer = pexQueue.poll() ?: break
                        if (isValidPeerEndpoint(pexPeer) && pexPeer !in attemptedPeers) {
                            launchPeer(pexPeer)
                            pexSpawned++
                        }
                    }
                }

                // Immediately cancel & close every remaining peer socket!
                allJobs.forEach { it.cancel() }
                winner
            }
        }
    }

    // ==================== SINGLE RAW TCP PEER SESSION ====================

    private suspend fun probeSinglePeer(
        peer: PeerEndpoint,
        infoHashHex: String,
        infoHashBytes: ByteArray,
        sharedMeta: AtomicReference<BencodeTorrentParser.ParsedTorrentMeta?>,
        sharedPools: ConcurrentHashMap<String, SharedRangeBlockPool>,
        pexQueue: ConcurrentLinkedQueue<PeerEndpoint>,
        preferredFileIdx: Int?,
        filenameHint: String?,
        targetSeason: Int?,
        targetEpisode: Int?
    ): PeerProbeOutcome? {
        val socket = Socket()
        // Instant kill-switch: closing the socket immediately unblocks any blocking read/connect on cancellation!
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            runCatching { socket.close() }
        }
        return try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(peer.ip, peer.port), PEER_CONNECT_TIMEOUT_MS)
            socket.soTimeout = PEER_READ_TIMEOUT_MS

            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 32 * 1024))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 8 * 1024))

            // 1) Send BEP-3 + BEP-10 (0x10) + Fast Extension (0x04) Handshake
            val peerId = generatePeerId()
            val hs = ByteArray(68)
            hs[0] = 19
            "BitTorrent protocol".toByteArray(StandardCharsets.ISO_8859_1).copyInto(hs, 1)
            hs[25] = 0x10 // BEP-10 Extension Protocol
            hs[27] = 0x04 // BEP-6 Fast Extension
            infoHashBytes.copyInto(hs, 28)
            peerId.copyInto(hs, 48)
            output.write(hs)
            output.flush()

            // 2) Read peer's 68-byte Handshake
            val peerHs = ByteArray(68)
            input.readFully(peerHs)
            if (peerHs[0].toInt() != 19) return null
            for (i in 0 until 20) {
                if (peerHs[28 + i] != infoHashBytes[i]) return null
            }
            val peerSupportsExtensions = (peerHs[25].toInt() and 0x10) != 0

            // Advertise both ut_metadata (BEP-9) and ut_pex (BEP-11)
            if (peerSupportsExtensions) {
                sendExtendedHandshake(output)
            }

            // Send Interested immediately so peer unchokes us ASAP!
            sendSimpleMessage(output, MSG_INTERESTED)
            output.flush()

            val session = PeerWireState(input = input, output = output, pexQueue = pexQueue)

            // 3) If we don't have `.torrent` metainfo yet, fetch BEP-9 ut_metadata (or pick up sibling peer's result!)
            var meta = sharedMeta.get()
            if (meta == null) {
                if (!peerSupportsExtensions) return null
                val fetched = fetchUtMetadataFromPeer(
                    session = session,
                    expectedInfoHashHex = infoHashHex,
                    sharedMeta = sharedMeta,
                    deadlineMs = System.currentTimeMillis() + 4_000L
                )
                if (fetched != null) {
                    sharedMeta.compareAndSet(null, fetched)
                    meta = sharedMeta.get()
                }
            }
            val resolvedMeta = meta ?: return null

            val targetFile = BencodeTorrentParser.selectTargetVideoFile(
                meta = resolvedMeta,
                preferredFileIdx = preferredFileIdx,
                filenameHint = filenameHint,
                targetSeason = targetSeason,
                targetEpisode = targetEpisode
            ) ?: return null

            // 4) Cooperatively read first 64 KB of the target video file into shared pool
            val headLen = minOf(INITIAL_HEADER_BYTES.toLong(), targetFile.length).toInt()
            if (headLen < 64) return null

            val headPool = getOrCreatePool(sharedPools, resolvedMeta, targetFile.byteOffset, headLen)
                ?: return null
            val headBytes = readFileByteRangeIntoSharedPool(
                session = session,
                pool = headPool,
                deadlineMs = System.currentTimeMillis() + 4_800L
            ) ?: return null

            // 5) Parse MKV EBML or MP4 moov header
            when (val parsed = ContainerTrackHeaderParser.parseLeadingBytes(headBytes, targetFile.length)) {
                is ContainerTrackHeaderParser.HeaderParseResult.Complete -> {
                    PeerProbeOutcome(parsed.tracks, resolvedMeta, targetFile, responsivePeer = peer)
                }
                is ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange -> {
                    // Follow-up targeted cooperative read on the ALREADY-UNCHOKED peer connection!
                    val clampedOffset = parsed.fileOffset.coerceIn(0L, (targetFile.length - 1L).coerceAtLeast(0L))
                    val clampedLen = minOf(
                        parsed.length.toLong(),
                        MAX_FOLLOWUP_BYTES.toLong(),
                        (targetFile.length - clampedOffset).coerceAtLeast(0L)
                    ).toInt()
                    if (clampedLen < 64) return null

                    val followPool = getOrCreatePool(
                        sharedPools,
                        resolvedMeta,
                        targetFile.byteOffset + clampedOffset,
                        clampedLen
                    ) ?: return null

                    val slice = readFileByteRangeIntoSharedPool(
                        session = session,
                        pool = followPool,
                        deadlineMs = System.currentTimeMillis() + 3_800L
                    ) ?: return null

                    val remoteTracks = ContainerTrackHeaderParser.parseRemoteRange(
                        containerFormat = parsed.containerFormat,
                        rangeBytes = slice,
                        isExactTracksElement = parsed.isExactTracksElement
                    ) ?: return null

                    PeerProbeOutcome(remoteTracks, resolvedMeta, targetFile, responsivePeer = peer)
                }
                is ContainerTrackHeaderParser.HeaderParseResult.UnsupportedContainer,
                is ContainerTrackHeaderParser.HeaderParseResult.Unrecognized -> null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            cancelHandle?.dispose()
            runCatching { socket.close() }
        }
    }

    private fun getOrCreatePool(
        sharedPools: ConcurrentHashMap<String, SharedRangeBlockPool>,
        meta: BencodeTorrentParser.ParsedTorrentMeta,
        absTorrentOffset: Long,
        length: Int
    ): SharedRangeBlockPool? {
        if (length <= 0 || absTorrentOffset < 0L || absTorrentOffset >= meta.totalLength) return null
        val clampedLen = minOf(length.toLong(), meta.totalLength - absTorrentOffset).toInt()
        if (clampedLen <= 0) return null
        val key = "$absTorrentOffset:$clampedLen"
        return sharedPools.computeIfAbsent(key) {
            val blocks = buildBlockSlices(meta, absTorrentOffset, clampedLen)
            SharedRangeBlockPool(blocks, clampedLen)
        }.takeIf { it.blocks.isNotEmpty() }
    }

    internal fun buildBlockSlices(
        meta: BencodeTorrentParser.ParsedTorrentMeta,
        absTorrentOffset: Long,
        clampedLen: Int
    ): List<BlockSlice> {
        val blocks = ArrayList<BlockSlice>()
        var remaining = clampedLen
        var curAbs = absTorrentOffset
        var destPos = 0
        while (remaining > 0) {
            val pieceIdx = (curAbs / meta.pieceLength).toInt()
            val offsetInPiece = (curAbs % meta.pieceLength).toInt()
            val pieceTotalSize = minOf(meta.pieceLength, meta.totalLength - pieceIdx.toLong() * meta.pieceLength).toInt()
            val roomInPiece = (pieceTotalSize - offsetInPiece).coerceAtLeast(0)
            if (roomInPiece <= 0) break
            val blockLen = minOf(BLOCK_SIZE, remaining, roomInPiece)
            blocks.add(BlockSlice(pieceIdx, offsetInPiece, blockLen, destPos))
            curAbs += blockLen
            destPos += blockLen
            remaining -= blockLen
        }
        return blocks
    }

    private class PeerWireState(
        val input: DataInputStream,
        val output: DataOutputStream,
        val pexQueue: ConcurrentLinkedQueue<PeerEndpoint>,
        var isChoked: Boolean = true,
        var hasAllPieces: Boolean = false,
        var bitfield: ByteArray? = null,
        val havePieces: HashSet<Int> = HashSet(),
        val allowedFastPieces: HashSet<Int> = HashSet(),
        var peerUtMetadataId: Int? = null,
        var metadataSize: Int? = null
    ) {
        fun definitelyLacksPiece(pieceIndex: Int): Boolean {
            if (hasAllPieces) return false
            if (pieceIndex in havePieces || pieceIndex in allowedFastPieces) return false
            val bf = bitfield ?: return false
            val byteIdx = pieceIndex / 8
            if (byteIdx !in bf.indices) return false
            val bitMask = 1 shl (7 - (pieceIndex % 8))
            return (bf[byteIdx].toInt() and bitMask) == 0
        }

        fun canRequestPieceNow(pieceIndex: Int): Boolean {
            return !isChoked || pieceIndex in allowedFastPieces
        }
    }

    private fun fetchUtMetadataFromPeer(
        session: PeerWireState,
        expectedInfoHashHex: String,
        sharedMeta: AtomicReference<BencodeTorrentParser.ParsedTorrentMeta?>,
        deadlineMs: Long
    ): BencodeTorrentParser.ParsedTorrentMeta? {
        var requested = false
        val metadataPieces = HashMap<Int, ByteArray>()
        var totalPieces = 0

        while (System.currentTimeMillis() < deadlineMs) {
            // Instant short-circuit if a sibling peer already resolved ut_metadata!
            sharedMeta.get()?.let { return it }

            val msg = readNextMessage(session) ?: return sharedMeta.get()
            if (msg.id == MSG_EXTENDED && msg.payload.isNotEmpty()) {
                val extId = msg.payload[0].toInt() and 0xFF
                val extBody = msg.payload.copyOfRange(1, msg.payload.size)
                if (extId == 0) {
                    parseExtendedHandshake(session, extBody)
                } else if (extId == LOCAL_UT_METADATA_ID) {
                    val decoded = BencodeTorrentParser.decodeWithOffset(extBody, 0)
                    val dict = decoded?.first as? BencodeTorrentParser.BValue.BDict
                    val dataStart = decoded?.second ?: -1
                    if (dict != null && dataStart in 0..extBody.size) {
                        val msgType = dict.getInt("msg_type")?.toInt()
                        val pieceIdx = dict.getInt("piece")?.toInt()
                        if (msgType == 1 && pieceIdx != null) {
                            metadataPieces[pieceIdx] = extBody.copyOfRange(dataStart, extBody.size)
                            if (totalPieces > 0 && metadataPieces.size >= totalPieces) {
                                val expectedSize = session.metadataSize ?: return sharedMeta.get()
                                val assembled = ByteArray(expectedSize)
                                var writePos = 0
                                for (i in 0 until totalPieces) {
                                    val chunk = metadataPieces[i] ?: return sharedMeta.get()
                                    val copyLen = minOf(chunk.size, expectedSize - writePos)
                                    chunk.copyInto(assembled, writePos, 0, copyLen)
                                    writePos += copyLen
                                }
                                return BencodeTorrentParser.parseRawInfoDict(assembled, expectedInfoHashHex)
                            }
                        } else if (msgType == 2) {
                            return sharedMeta.get()
                        }
                    }
                }
            }

            if (!requested && session.peerUtMetadataId != null && session.metadataSize != null) {
                val metaSize = session.metadataSize!!
                if (metaSize <= 0 || metaSize > MAX_UT_METADATA_BYTES) return sharedMeta.get()
                totalPieces = (metaSize + BLOCK_SIZE - 1) / BLOCK_SIZE
                val peerExtId = session.peerUtMetadataId!!
                for (i in 0 until totalPieces) {
                    val bencodeReq = "d8:msg_typei0e5:piecei${i}ee".toByteArray(StandardCharsets.US_ASCII)
                    sendExtendedMessage(session.output, peerExtId, bencodeReq)
                }
                session.output.flush()
                requested = true
            }
        }
        return sharedMeta.get()
    }

    /**
     * Cooperatively fills [pool] using pipelined 16 KB BEP-3 sub-piece requests.
     * Requests ONLY blocks not yet filled by sibling peers, and returns immediately
     * the instant [pool] becomes complete from ANY combination of peers!
     */
    private fun readFileByteRangeIntoSharedPool(
        session: PeerWireState,
        pool: SharedRangeBlockPool,
        deadlineMs: Long
    ): ByteArray? {
        pool.assembleIfComplete()?.let { return it }

        val requestedKeys = HashSet<Long>()

        fun sendMissingIfEligible(): Boolean {
            val missing = pool.missingBlocks()
            if (missing.isEmpty()) return true
            val eligible = missing.filter { b ->
                val k = blockKey(b.pieceIndex, b.blockOffset)
                k !in requestedKeys &&
                    !session.definitelyLacksPiece(b.pieceIndex) &&
                    session.canRequestPieceNow(b.pieceIndex)
            }
            if (eligible.isNotEmpty()) {
                // Request up to 12 blocks per pipeline burst so slow peers aren't overwhelmed
                val batch = eligible.take(12)
                sendPipelinedRequests(session.output, batch)
                batch.forEach { b -> requestedKeys.add(blockKey(b.pieceIndex, b.blockOffset)) }
                return true
            }
            return false
        }

        sendMissingIfEligible()

        while (System.currentTimeMillis() < deadlineMs) {
            pool.assembleIfComplete()?.let { return it }

            val missing = pool.missingBlocks()
            if (missing.isEmpty()) return pool.assembleIfComplete()
            // If this peer lacks EVERY remaining missing piece, exit cleanly so slot frees for another peer
            if (missing.all { session.definitelyLacksPiece(it.pieceIndex) }) {
                return pool.assembleIfComplete()
            }

            val msg = readNextMessage(session) ?: return pool.assembleIfComplete()
            when (msg.id) {
                MSG_PIECE -> {
                    if (msg.payload.size >= 8) {
                        val pIdx = readIntBe(msg.payload, 0)
                        val bOff = readIntBe(msg.payload, 4)
                        val completed = pool.putBlock(
                            pieceIndex = pIdx,
                            blockOffset = bOff,
                            src = msg.payload,
                            srcOffset = 8,
                            srcLength = msg.payload.size - 8
                        )
                        if (completed) {
                            return pool.assembleIfComplete()
                        }
                        // Pipeline next missing blocks if we finished our burst
                        sendMissingIfEligible()
                    }
                }
                MSG_UNCHOKE, MSG_ALLOWED_FAST, MSG_HAVE, MSG_HAVE_ALL -> {
                    sendMissingIfEligible()
                }
                MSG_REJECT_REQUEST -> {
                    if (requestedKeys.isNotEmpty()) {
                        return pool.assembleIfComplete()
                    }
                }
                MSG_CHOKE -> {
                    if (requestedKeys.isNotEmpty()) {
                        // Peer choked us after possibly sending partial blocks (already safely saved in `pool`!)
                        // Clear requestedKeys and return if we can't use AllowedFast
                        val canStillRequest = pool.missingBlocks().any { session.canRequestPieceNow(it.pieceIndex) }
                        if (!canStillRequest) {
                            return pool.assembleIfComplete()
                        }
                    }
                }
            }
        }
        return pool.assembleIfComplete()
    }

    private data class WireMessage(val id: Int, val payload: ByteArray)

    private fun readNextMessage(session: PeerWireState): WireMessage? {
        while (true) {
            val length = session.input.readInt()
            if (length == 0) continue // keep-alive
            if (length < 0 || length > MAX_WIRE_MESSAGE_BYTES) return null
            val id = session.input.readUnsignedByte()
            val payload = ByteArray(length - 1)
            if (payload.isNotEmpty()) {
                session.input.readFully(payload)
            }
            when (id) {
                MSG_CHOKE -> session.isChoked = true
                MSG_UNCHOKE -> session.isChoked = false
                MSG_HAVE -> if (payload.size >= 4) session.havePieces.add(readIntBe(payload, 0))
                MSG_BITFIELD -> session.bitfield = payload
                MSG_HAVE_ALL -> session.hasAllPieces = true
                MSG_HAVE_NONE -> session.bitfield = ByteArray(1)
                MSG_ALLOWED_FAST -> if (payload.size >= 4) session.allowedFastPieces.add(readIntBe(payload, 0))
                MSG_EXTENDED -> {
                    if (payload.isNotEmpty()) {
                        val extId = payload[0].toInt() and 0xFF
                        val extBody = payload.copyOfRange(1, payload.size)
                        if (extId == 0) {
                            parseExtendedHandshake(session, extBody)
                        } else if (extId == LOCAL_UT_PEX_ID) {
                            parseUtPexMessage(extBody, session.pexQueue)
                        }
                    }
                }
            }
            return WireMessage(id, payload)
        }
    }

    private fun parseExtendedHandshake(session: PeerWireState, body: ByteArray) {
        val dict = (BencodeTorrentParser.decodeWithOffset(body, 0)?.first as? BencodeTorrentParser.BValue.BDict)
            ?: return
        val mDict = dict.getDict("m")
        mDict?.getInt("ut_metadata")?.toInt()?.takeIf { it > 0 }?.let {
            session.peerUtMetadataId = it
        }
        dict.getInt("metadata_size")?.toInt()?.takeIf { it > 0 }?.let {
            session.metadataSize = it
        }
    }

    private fun parseUtPexMessage(body: ByteArray, sink: ConcurrentLinkedQueue<PeerEndpoint>) {
        val dict = (BencodeTorrentParser.decodeWithOffset(body, 0)?.first as? BencodeTorrentParser.BValue.BDict)
            ?: return
        dict.getBytes("added")?.let { raw4 ->
            parseCompactIpv4Peers(raw4, 0, raw4.size).forEach { sink.offer(it) }
        }
        dict.getBytes("added6")?.let { raw6 ->
            parseCompactIpv6Peers(raw6, 0, raw6.size).forEach { sink.offer(it) }
        }
    }

    private fun sendSimpleMessage(output: DataOutputStream, id: Int) {
        output.writeInt(1)
        output.writeByte(id)
    }

    private fun sendExtendedHandshake(output: DataOutputStream) {
        val payload = "d1:md11:ut_metadatai${LOCAL_UT_METADATA_ID}e6:ut_pexi${LOCAL_UT_PEX_ID}eee"
            .toByteArray(StandardCharsets.US_ASCII)
        sendExtendedMessage(output, 0, payload)
    }

    private fun sendExtendedMessage(output: DataOutputStream, extId: Int, body: ByteArray) {
        output.writeInt(2 + body.size)
        output.writeByte(MSG_EXTENDED)
        output.writeByte(extId)
        output.write(body)
    }

    private fun sendPipelinedRequests(output: DataOutputStream, blocks: List<BlockSlice>) {
        for (b in blocks) {
            output.writeInt(13)
            output.writeByte(MSG_REQUEST)
            output.writeInt(b.pieceIndex)
            output.writeInt(b.blockOffset)
            output.writeInt(b.blockLength)
        }
        output.flush()
    }

    // ==================== TRACKER PEER DISCOVERY (BEP-15 UDP + BEP-3 HTTP + IPv6) ====================

    private fun announceUdpTracker(
        trackerUrl: String,
        infoHashBytes: ByteArray,
        peerId: ByteArray
    ): List<PeerEndpoint> {
        val uri = URI(trackerUrl)
        val host = uri.host ?: return emptyList()
        val port = if (uri.port > 0) uri.port else 80
        val addr = InetAddress.getByName(host)

        DatagramSocket().use { socket ->
            socket.soTimeout = 2_000
            val tx1 = random.nextInt()
            val connReq = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(0x41727101980L)
                putInt(0) // action: connect
                putInt(tx1)
            }.array()
            socket.send(DatagramPacket(connReq, connReq.size, addr, port))

            val connBuf = ByteArray(32)
            val connPkt = DatagramPacket(connBuf, connBuf.size)
            socket.receive(connPkt)
            if (connPkt.length < 16) return emptyList()
            val connResp = ByteBuffer.wrap(connBuf, 0, connPkt.length).order(ByteOrder.BIG_ENDIAN)
            if (connResp.int != 0 || connResp.int != tx1) return emptyList()
            val connectionId = connResp.long

            val tx2 = random.nextInt()
            val annReq = ByteBuffer.allocate(98).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(connectionId)
                putInt(1) // action: announce
                putInt(tx2)
                put(infoHashBytes)
                put(peerId)
                putLong(0L) // downloaded
                putLong(1_000_000_000L) // left
                putLong(0L) // uploaded
                putInt(2) // event: started
                putInt(0) // IP default
                putInt(random.nextInt()) // key
                putInt(80) // num_want
                putShort((10000 + random.nextInt(40000)).toShort()) // ephemeral port
            }.array()
            socket.send(DatagramPacket(annReq, annReq.size, addr, port))

            val respBuf = ByteArray(4096)
            val respPkt = DatagramPacket(respBuf, respBuf.size)
            socket.receive(respPkt)
            if (respPkt.length < 26) return emptyList()
            val resp = ByteBuffer.wrap(respBuf, 0, respPkt.length).order(ByteOrder.BIG_ENDIAN)
            if (resp.int != 1 || resp.int != tx2) return emptyList()
            resp.int // interval
            resp.int // leechers
            resp.int // seeders

            return parseCompactIpv4Peers(respBuf, 20, respPkt.length - 20)
        }
    }

    private fun announceHttpTracker(
        trackerUrl: String,
        infoHashHex: String,
        peerId: ByteArray
    ): List<PeerEndpoint> {
        val hashEnc = percentEncodeHex(infoHashHex)
        val peerIdEnc = percentEncodeBytes(peerId)
        val sep = if (trackerUrl.contains('?')) "&" else "?"
        val url = "${trackerUrl}${sep}info_hash=$hashEnc&peer_id=$peerIdEnc&port=51413&uploaded=0&downloaded=0&left=1000000000&compact=1&numwant=80&event=started"

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "qBittorrent/4.6.3")
            .get()
            .build()

        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val raw = resp.body?.bytes() ?: return emptyList()
            val root = (BencodeTorrentParser.decodeWithOffset(raw, 0)?.first as? BencodeTorrentParser.BValue.BDict)
                ?: return emptyList()

            val out = ArrayList<PeerEndpoint>()
            root.getBytes("peers")?.let { compact4 ->
                out.addAll(parseCompactIpv4Peers(compact4, 0, compact4.size))
            } ?: root.getList("peers")?.forEach { item ->
                val d = item as? BencodeTorrentParser.BValue.BDict ?: return@forEach
                val ip = d.getString("ip") ?: return@forEach
                val p = d.getInt("port")?.toInt() ?: return@forEach
                out.add(PeerEndpoint(ip, p))
            }
            root.getBytes("peers6")?.let { compact6 ->
                out.addAll(parseCompactIpv6Peers(compact6, 0, compact6.size))
            }
            out
        }
    }

    internal fun parseCompactIpv4Peers(buf: ByteArray, offset: Int, length: Int): List<PeerEndpoint> {
        val count = length / 6
        if (count <= 0) return emptyList()
        val out = ArrayList<PeerEndpoint>(count)
        var pos = offset
        for (i in 0 until count) {
            val b0 = buf[pos].toInt() and 0xFF
            val b1 = buf[pos + 1].toInt() and 0xFF
            val b2 = buf[pos + 2].toInt() and 0xFF
            val b3 = buf[pos + 3].toInt() and 0xFF
            val port = ((buf[pos + 4].toInt() and 0xFF) shl 8) or (buf[pos + 5].toInt() and 0xFF)
            pos += 6
            if (port in 1..65535 && b0 != 0 && b0 != 127) {
                out.add(PeerEndpoint("$b0.$b1.$b2.$b3", port))
            }
        }
        return out
    }

    internal fun parseCompactIpv6Peers(buf: ByteArray, offset: Int, length: Int): List<PeerEndpoint> {
        val count = length / 18
        if (count <= 0) return emptyList()
        val out = ArrayList<PeerEndpoint>(count)
        var pos = offset
        for (i in 0 until count) {
            val addrBytes = buf.copyOfRange(pos, pos + 16)
            val port = ((buf[pos + 16].toInt() and 0xFF) shl 8) or (buf[pos + 17].toInt() and 0xFF)
            pos += 18
            if (port !in 1..65535) continue
            val inet = runCatching { InetAddress.getByAddress(addrBytes) }.getOrNull() ?: continue
            if (inet.isLoopbackAddress || inet.isAnyLocalAddress) continue
            val host = inet.hostAddress?.takeIf { it.isNotBlank() } ?: continue
            out.add(PeerEndpoint(host, port))
        }
        return out
    }

    private fun isValidPeerEndpoint(peer: PeerEndpoint): Boolean {
        return peer.port in 1..65535 &&
            peer.ip.isNotBlank() &&
            !peer.ip.startsWith("0.") &&
            !peer.ip.startsWith("127.") &&
            peer.ip != "::1"
    }

    // ==================== SMALL UTILITIES ====================

    private fun generatePeerId(): ByteArray {
        val id = ByteArray(20)
        "-qB4630-".toByteArray(StandardCharsets.US_ASCII).copyInto(id, 0)
        val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        for (i in 8 until 20) {
            id[i] = chars[random.nextInt(chars.length)].code.toByte()
        }
        return id
    }

    private fun hexTo20Bytes(hex: String): ByteArray? {
        val clean = hex.trim().lowercase(Locale.US)
        if (clean.length != 40) return null
        val out = ByteArray(20)
        return try {
            for (i in 0 until 20) {
                out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            out
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun percentEncodeHex(hex: String): String {
        val clean = hex.trim().lowercase(Locale.US)
        val sb = StringBuilder(60)
        for (i in 0 until 40 step 2) {
            sb.append('%').append(clean[i]).append(clean[i + 1])
        }
        return sb.toString()
    }

    private fun percentEncodeBytes(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            sb.append('%').append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun readIntBe(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    companion object {
        private const val TAG = "RawBtSubPieceClient"
        internal const val BLOCK_SIZE = 16_384
        private const val INITIAL_HEADER_BYTES = 65_536       // 64 KB (4 blocks)
        private const val MAX_FOLLOWUP_BYTES = 393_216        // 384 KB cap for font-heavy MKV / tail MP4 moov
        private const val MAX_UT_METADATA_BYTES = 2 * 1024 * 1024
        private const val MAX_WIRE_MESSAGE_BYTES = 512 * 1024
        private const val PEER_CONNECT_TIMEOUT_MS = 2_400
        private const val PEER_READ_TIMEOUT_MS = 3_600
        private const val LOCAL_UT_METADATA_ID = 1
        private const val LOCAL_UT_PEX_ID = 2

        private const val MSG_CHOKE = 0
        private const val MSG_UNCHOKE = 1
        private const val MSG_INTERESTED = 2
        private const val MSG_HAVE = 4
        private const val MSG_BITFIELD = 5
        private const val MSG_REQUEST = 6
        private const val MSG_PIECE = 7
        private const val MSG_HAVE_ALL = 0x0E
        private const val MSG_HAVE_NONE = 0x0F
        private const val MSG_REJECT_REQUEST = 0x10
        private const val MSG_ALLOWED_FAST = 0x11
        private const val MSG_EXTENDED = 20

        internal fun blockKey(pieceIndex: Int, blockOffset: Int): Long {
            return (pieceIndex.toLong() shl 32) or (blockOffset.toLong() and 0xFFFFFFFFL)
        }
    }
}
