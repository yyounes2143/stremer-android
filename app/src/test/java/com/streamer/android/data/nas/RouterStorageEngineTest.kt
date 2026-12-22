package com.streamer.android.data.nas

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class RouterStorageEngineTest {

    private class InMemoryRouterFile(
        private val data: ByteArray,
        override val fileName: String = "Test.4K.HDR.HEVC.mkv",
        override val protocol: RouterProtocol = RouterProtocol.SMB
    ) : RouterRandomAccessFile {
        val readCalls = AtomicInteger(0)
        val probeCalls = AtomicInteger(0)
        override val fileSize: Long = data.size.toLong()

        override fun readAt(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (fileOffset < 0L || fileOffset >= data.size) return -1
            readCalls.incrementAndGet()
            val avail = minOf(length, data.size - fileOffset.toInt())
            System.arraycopy(data, fileOffset.toInt(), buffer, offset, avail)
            return avail
        }

        override fun readDirectProbe(fileOffset: Long, length: Int): ByteArray? {
            if (fileOffset < 0L || fileOffset >= data.size || length <= 0) return null
            probeCalls.incrementAndGet()
            val avail = minOf(length, data.size - fileOffset.toInt())
            return data.copyOfRange(fileOffset.toInt(), fileOffset.toInt() + avail)
        }

        override fun close() = Unit
    }

    @Test
    fun pathNormalization_blocksTraversalAndCollapsesSlashes() {
        assertEquals("Movies/4K/Dune.mkv", RouterPathUtils.normalizeRelativePath("/Movies//4K/./Sub/../Dune.mkv"))
        assertEquals("", RouterPathUtils.normalizeRelativePath("../../.."))
        assertEquals("Movies\\4K\\Dune.mkv", RouterPathUtils.toSmbPath("/Movies/4K/Dune.mkv"))
        assertEquals("/Movies/4K/Dune.mkv", RouterPathUtils.toFtpPath("Movies\\4K\\Dune.mkv"))
        assertEquals("Movies", RouterPathUtils.parentPath("Movies/4K"))
        assertEquals("", RouterPathUtils.parentPath("Movies"))
        assertTrue(RouterPathUtils.isValidHost("192.168.50.1"))
        assertFalse(RouterPathUtils.isValidHost("192.168.50.1/evil"))
        assertFalse(RouterPathUtils.isValidHost("192.168.50.1\r\nHost: x"))
    }

    @Test
    fun sidecarSubtitleMatching_prioritizesArabicMatch() {
        val video = RouterFileItem("Dune.2024.2160p.HEVC.HDR.mkv", "Movies/Dune.2024.2160p.HEVC.HDR.mkv", false, 20_000_000_000L)
        val subEn = RouterFileItem("Dune.2024.2160p.HEVC.HDR.en.srt", "Movies/Dune.2024.2160p.HEVC.HDR.en.srt", false, 80_000L)
        val subAr = RouterFileItem("Dune.2024.2160p.HEVC.HDR.ar.srt", "Movies/Dune.2024.2160p.HEVC.HDR.ar.srt", false, 85_000L)
        val unrelated = RouterFileItem("OtherMovie.ar.srt", "Movies/OtherMovie.ar.srt", false, 50_000L)
        val otherVideo = RouterFileItem("OtherMovie.mkv", "Movies/OtherMovie.mkv", false, 5_000_000_000L)

        val matched = RouterPathUtils.findMatchingSubtitles(video, listOf(video, subEn, subAr, unrelated, otherVideo))
        assertEquals(2, matched.size)
        assertEquals(subAr.name, matched[0].name)
        assertEquals(subEn.name, matched[1].name)
        assertEquals("4K", video.qualityBadge)
        assertEquals("HDR", video.dynamicRangeBadge)
        assertEquals("HEVC", video.codecBadge)
    }

    @Test
    fun naturalNameComparator_ordersEpisodesNumerically() {
        val unsorted = listOf("Episode 10.mkv", "Episode 2.mkv", "Episode 1.mkv", "Episode 21.mkv")
        val sorted = unsorted.sortedWith(NaturalNameComparator)
        assertEquals(listOf("Episode 1.mkv", "Episode 2.mkv", "Episode 10.mkv", "Episode 21.mkv"), sorted)
    }

    @Test
    fun ringBufferReader_servesSequentialRandomSeeksAndTailCacheAccurately() {
        // 14 MB > 8 MB ring buffer + 4 MB tail probe window, guaranteeing prefetch stays < tailProbeWindowStart
        val totalSize = 14 * 1024 * 1024 + 137
        val payload = ByteArray(totalSize) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val source = InMemoryRouterFile(payload)

        BufferedPrefetchRingReader(source = source, bufferSizeMb = 8, turboPrefetch = true).use { reader ->
            // 1) Sequential read of first 1 MB
            val firstRead = readExact(reader, 0L, 1024 * 1024)
            assertArrayEquals(payload.copyOfRange(0, 1024 * 1024), firstRead)

            // 2) Tail probe (simulating MKV Cues / MP4 moov probe at EOF)
            val tailOffset = (totalSize - 64 * 1024).toLong()
            val tail1 = readExact(reader, tailOffset, 64 * 1024)
            assertArrayEquals(payload.copyOfRange(tailOffset.toInt(), totalSize), tail1)
            val probesAfterTail1 = source.probeCalls.get()
            assertTrue("Expected direct tail probe to fire at least once", probesAfterTail1 >= 1)

            // 3) Second tail probe must hit RAM probeCacheBytes without extra direct probe calls
            val tail2 = readExact(reader, tailOffset + 1024, 32 * 1024)
            assertArrayEquals(payload.copyOfRange(tailOffset.toInt() + 1024, tailOffset.toInt() + 1024 + 32 * 1024), tail2)
            assertEquals(probesAfterTail1, source.probeCalls.get())

            // 4) Mid-file random seek
            val midOffset = 3L * 1024L * 1024L + 777L
            val midChunk = readExact(reader, midOffset, 128 * 1024)
            assertArrayEquals(payload.copyOfRange(midOffset.toInt(), midOffset.toInt() + 128 * 1024), midChunk)

            // 5) Re-read header from RAM header cache
            val headerAgain = readExact(reader, 512L, 4096)
            assertArrayEquals(payload.copyOfRange(512, 512 + 4096), headerAgain)
        }
    }

    private fun readExact(reader: BufferedPrefetchRingReader, start: Long, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length)
        val tmp = ByteArray(32 * 1024)
        var pos = start
        var remaining = length
        while (remaining > 0) {
            val n = reader.read(pos, tmp, 0, minOf(tmp.size, remaining))
            if (n <= 0) break
            out.write(tmp, 0, n)
            pos += n
            remaining -= n
        }
        return out.toByteArray()
    }
}
