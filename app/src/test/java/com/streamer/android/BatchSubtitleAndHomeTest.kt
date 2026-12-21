package com.streamer.android

import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.EpisodeMatchResult
import com.streamer.android.ui.theme.SubtitleFontCatalog
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BatchSubtitleAndHomeTest {

    private fun buildZipBytes(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun zipSeasonPackExtractsExactRequestedEpisodeInsteadOfEpisodeOne() {
        val engine = SubtitleParserEngine(OkHttpClient())
        val zipBytes = buildZipBytes(
            mapOf(
                "Season 01/Show.S01E01.1080p.WEB-DL.ar.srt" to "1\n00:00:01,000 --> 00:00:03,000\nالحلقة الأولى\n",
                "Season 01/Show.S01E02.1080p.WEB-DL.ar.srt" to "1\n00:00:01,000 --> 00:00:03,000\nالحلقة الثانية\n",
                "Season 01/Show.S01E05.1080p.WEB-DL.ar.srt" to "1\n00:00:01,000 --> 00:00:03,000\nالحلقة الخامسة\n"
            )
        )

        val ep2Text = String(
            engine.extractArchiveForEpisode(zipBytes, targetSeason = 1, targetEpisode = 2, videoFileName = "Show.S01E02.WEB-DL.mkv"),
            Charsets.UTF_8
        )
        assertTrue("Expected Episode 2 Arabic text, got: $ep2Text", ep2Text.contains("الحلقة الثانية"))
        assertFalse("Must NOT return Episode 1 text for Episode 2", ep2Text.contains("الحلقة الأولى"))

        val ep5Text = String(
            engine.extractArchiveForEpisode(zipBytes, targetSeason = 1, targetEpisode = 5, videoFileName = "Show.S01E05.WEB-DL.mkv"),
            Charsets.UTF_8
        )
        assertTrue("Expected Episode 5 Arabic text, got: $ep5Text", ep5Text.contains("الحلقة الخامسة"))
    }

    @Test
    fun zipWithOnlyEpisodeOneThrowsForEpisodeThreeInsteadOfSilentFallback() {
        val engine = SubtitleParserEngine(OkHttpClient())
        val zipBytes = buildZipBytes(
            mapOf(
                "Show.S01E01.1080p.ar.srt" to "1\n00:00:01,000 --> 00:00:03,000\nEpisode 1 Only\n"
            )
        )

        val result = runCatching {
            engine.extractArchiveForEpisode(zipBytes, targetSeason = 1, targetEpisode = 3)
        }
        assertTrue("Archive containing only Ep 1 MUST fail when Ep 3 is requested", result.isFailure)
    }

    @Test
    fun singleGenericSubtitleInsideZipStillSucceedsForTargetEpisode() {
        val engine = SubtitleParserEngine(OkHttpClient())
        val zipBytes = buildZipBytes(
            mapOf(
                "arabic.srt" to "1\n00:00:01,000 --> 00:00:03,000\nترجمة عامة للحلقة\n"
            )
        )

        val text = String(
            engine.extractArchiveForEpisode(zipBytes, targetSeason = 1, targetEpisode = 4),
            Charsets.UTF_8
        )
        assertTrue(text.contains("ترجمة عامة للحلقة"))
    }

    @Test
    fun episodeFilenameParserEvaluatesMatchesPacksAndMismatchesAccurately() {
        assertEquals(
            EpisodeMatchResult.EXACT_MATCH,
            EpisodeFilenameParser.evaluateEpisodeMatch("Breaking.Bad.S02E05.1080p.WEB-DL", 2, 5)
        )
        assertEquals(
            EpisodeMatchResult.MISMATCH,
            EpisodeFilenameParser.evaluateEpisodeMatch("Breaking.Bad.S02E01.1080p.WEB-DL", 2, 5)
        )
        assertEquals(
            EpisodeMatchResult.SEASON_PACK_CANDIDATE,
            EpisodeFilenameParser.evaluateEpisodeMatch("Breaking.Bad.S02.Complete.1080p.WEB-DL", 2, 5)
        )
        assertEquals(
            EpisodeMatchResult.EXACT_MATCH,
            EpisodeFilenameParser.evaluateEpisodeMatch("[SubsPlease] Solo Leveling - 07 (1080p).srt", 1, 7)
        )
        assertEquals(
            EpisodeMatchResult.MISMATCH,
            EpisodeFilenameParser.evaluateEpisodeMatch("[SubsPlease] Solo Leveling - 01 (1080p).srt", 1, 7)
        )
    }

    @Test
    fun canonicalEpisodeIdHandlesSeriesAnimeAndStripsDuplicates() {
        assertEquals("tt0903747:2:5", EpisodeFilenameParser.buildCanonicalEpisodeId("tt0903747", "series", 2, 5))
        assertEquals("tt0903747:2:5", EpisodeFilenameParser.buildCanonicalEpisodeId("tt0903747:1:1", "series", 2, 5))
        assertEquals("tt2560140:1:12", EpisodeFilenameParser.buildCanonicalEpisodeId("tt2560140", "anime", 1, 12))
        assertEquals("kitsu:7442:9", EpisodeFilenameParser.buildCanonicalEpisodeId("kitsu:7442", "anime", 1, 9))
    }

    @Test
    fun subtitleFontCatalogHas24UniqueArabicFontsAndPreservesLegacyIds() {
        assertEquals(24, SubtitleFontCatalog.all.size)
        assertEquals(23, SubtitleFontCatalog.maxId)
        assertEquals(24, SubtitleFontCatalog.all.map { it.id }.distinct().size)
        assertEquals("Cairo", SubtitleFontCatalog.byId(0).mpvFontName)
        assertEquals("Tajawal", SubtitleFontCatalog.byId(1).mpvFontName)
        assertEquals("Almarai", SubtitleFontCatalog.byId(2).mpvFontName)
        assertEquals("Noto Sans Arabic", SubtitleFontCatalog.byId(3).mpvFontName)
        assertEquals("Amiri", SubtitleFontCatalog.byId(4).mpvFontName)
        SubtitleFontCatalog.all.forEach { opt ->
            assertTrue(opt.labelAr.isNotBlank())
            assertTrue(opt.labelEn.isNotBlank())
            assertTrue(opt.mpvFontName.isNotBlank())
            assertTrue(opt.ttfFileName.endsWith(".ttf"))
        }
    }

    @Test
    fun stremioMetaParserPreservesKitsuEpisodeIdsAndFullIsoTimestamps() {
        val client = com.streamer.android.data.remote.StremioApiClient()
        val sampleKitsuJson = """
            {
              "meta": {
                "id": "kitsu:50021",
                "imdb_id": "tt26743760",
                "type": "series",
                "name": "The Apothecary Diaries Season 3",
                "videos": [
                  {
                    "id": "kitsu:50021:10",
                    "title": "Episode 10",
                    "season": 1,
                    "episode": 10,
                    "released": "2026-12-04T14:30:00.000Z"
                  }
                ]
              }
            }
        """.trimIndent()

        val detail = client.parseMetaResponseBody(
            body = sampleKitsuJson,
            baseUrl = com.streamer.android.data.model.KITSU_ANIME_BASE_URL,
            fallbackId = "mal:61987",
            fallbackType = "series"
        )
        assertEquals(1, detail.episodes.size)
        // Must NOT overwrite kitsu:50021:10 with tt26743760:1:10 (which is Season 1 Episode 10!)
        assertEquals("kitsu:50021:10", detail.episodes.first().id)
        // Must preserve full ISO-8601 timestamp rather than truncating to "2026-12-04"
        assertEquals("2026-12-04T14:30:00.000Z", detail.episodes.first().released)
    }

    @Test
    fun strictReleaseFilterRejectsFutureSameDayEpisodesAndUndatedFallbacks() {
        val zone = java.time.ZoneId.of("Africa/Algiers") // UTC+1
        val now = java.time.Instant.parse("2026-12-04T00:50:00Z") // 01:50 AM local

        val episodes = listOf(
            com.streamer.android.data.model.EpisodeItem(
                id = "tt1:1:1", title = "Ep 1", season = 1, episode = 1,
                overview = null, thumbnailUrl = null, released = "2026-12-04T14:00:00+00:00" // 13h in future!
            ),
            com.streamer.android.data.model.EpisodeItem(
                id = "tt1:1:2", title = "Ep 2", season = 1, episode = 2,
                overview = null, thumbnailUrl = null, released = null // Undated
            )
        )
        val aired = com.streamer.android.data.repository.StreamerRepository.filterStrictlyAiredEpisodes(
            episodes = episodes,
            nowInstant = now,
            zone = zone
        )
        assertTrue("Future same-day and undated episodes MUST NEVER be returned as aired", aired.isEmpty())
    }

    @Test
    fun todayAnimeFilterRejectsHentaiChineseAndTvShortsWhileKeepingRealJpAnime() {
        val repo = com.streamer.android.data.repository.StreamerRepository.Companion
        // Valid JP TV anime
        assertTrue(repo.isEligibleTodayAnime("JP", "TV", false, listOf("Mystery", "Drama"), "RELEASING", 45000, 61987))
        // Valid major JP ONA (e.g. Netflix/Crunchyroll)
        assertTrue(repo.isEligibleTodayAnime("JP", "ONA", false, listOf("Action"), "RELEASING", 55437, 61469))
        // Reject Hentai OVA
        assertFalse(repo.isEligibleTodayAnime("JP", "OVA", true, listOf("Hentai"), "RELEASING", 2000, 99999))
        assertFalse(repo.isEligibleTodayAnime("JP", "TV", false, listOf("Erotica"), "RELEASING", 5000, 99998))
        // Reject Chinese Donghua
        assertFalse(repo.isEligibleTodayAnime("CN", "ONA", false, listOf("Action"), "RELEASING", 25000, 58123))
        // Reject 1-min TV_SHORT & low-popularity ONA promos
        assertFalse(repo.isEligibleTodayAnime("JP", "TV_SHORT", false, listOf("Comedy"), "RELEASING", 1200, 59123))
        assertFalse(repo.isEligibleTodayAnime("JP", "ONA", false, listOf("Comedy"), "RELEASING", 1331, 59124))
        // Reject missing MAL ID
        assertFalse(repo.isEligibleTodayAnime("JP", "TV", false, listOf("Action"), "RELEASING", 50000, null))
    }

    @Test
    fun libraryReleaseEvaluatorExcludesOldFinishedShowsAndCompletedEpisodes() {
        val zone = java.time.ZoneId.of("UTC")
        val now = java.time.Instant.parse("2026-12-04T15:00:00Z")

        val fav = com.streamer.android.data.local.FavoriteEntity(
            id = "tt0903747", type = "series", title = "Breaking Bad",
            posterUrl = null, backgroundUrl = null, year = "2008", rating = "9.5", description = null
        )
        val detail = com.streamer.android.data.model.MediaDetail(
            item = com.streamer.android.data.model.MediaItem(
                id = "tt0903747", type = "series", title = "Breaking Bad",
                posterUrl = null, backgroundUrl = null, year = "2008", rating = "9.5", description = null
            ),
            runtime = null, cast = emptyList(), directors = emptyList(), episodes = emptyList()
        )

        // 1) Old finished show (latest episode aired in 2013) MUST be excluded even if user only watched S01E01
        val oldEpisodes = listOf(
            com.streamer.android.data.model.EpisodeItem("tt0903747:1:1", "Pilot", 1, 1, null, null, "2008-01-20T02:00:00Z"),
            com.streamer.android.data.model.EpisodeItem("tt0903747:5:16", "Felina", 5, 16, null, null, "2013-09-29T01:00:00Z")
        )
        val partialHistory = listOf(
            com.streamer.android.data.local.WatchHistoryEntity(
                mediaKey = "tt0903747:tt0903747:1:1", mediaId = "tt0903747", episodeId = "tt0903747:1:1",
                type = "series", title = "Breaking Bad", subtitle = "S01E01", posterUrl = null,
                streamUrl = "", positionMs = 2800_000L, durationMs = 3000_000L
            )
        )
        val oldResult = com.streamer.android.data.repository.StreamerRepository.evaluateLibraryShowRelease(
            fav, detail, oldEpisodes, partialHistory, now, zone
        )
        assertEquals("Old finished show (>14d) must NOT appear as new release", null, oldResult)

        // 2) Ongoing show with new episode aired 2 hours ago -> MUST appear with exact HH:mm airTimeLabel
        val ongoingEpisodes = listOf(
            com.streamer.android.data.model.EpisodeItem("tt0903747:3:8", "Ep 8", 3, 8, null, null, "2026-11-27T13:00:00Z"),
            com.streamer.android.data.model.EpisodeItem("tt0903747:3:9", "Ep 9", 3, 9, null, null, "2026-12-04T13:00:00Z"),
            com.streamer.android.data.model.EpisodeItem("tt0903747:3:10", "Ep 10", 3, 10, null, null, "2026-12-11T13:00:00Z") // future
        )
        val freshResult = com.streamer.android.data.repository.StreamerRepository.evaluateLibraryShowRelease(
            fav, detail, ongoingEpisodes, emptyList(), now, zone
        )
        assertTrue("Ongoing show with episode aired 2h ago must appear", freshResult != null)
        assertEquals(3, freshResult?.season)
        assertEquals(9, freshResult?.episode)
        assertEquals(0L, freshResult?.daysSinceRelease)
        assertEquals("13:00", freshResult?.airTimeLabel)

        // 3) Once user completes S03E09 (>=85%), it MUST disappear immediately
        val completedHistory = listOf(
            com.streamer.android.data.local.WatchHistoryEntity(
                mediaKey = "tt0903747:tt0903747:3:9", mediaId = "tt0903747", episodeId = "tt0903747:3:9",
                type = "series", title = "Breaking Bad", subtitle = "S03E09", posterUrl = null,
                streamUrl = "", positionMs = 2700_000L, durationMs = 3000_000L // 90%
            )
        )
        val afterCompletion = com.streamer.android.data.repository.StreamerRepository.evaluateLibraryShowRelease(
            fav, detail, ongoingEpisodes, completedHistory, now, zone
        )
        assertEquals("Completed latest episode must be hidden", null, afterCompletion)
    }

    @Test
    fun rolling24hConstantAndRecentAnimeReleasePaginationResultWorkCorrectly() {
        assertEquals(86_400L, com.streamer.android.data.repository.StreamerRepository.ROLLING_24H_SECONDS)
        val epNew = com.streamer.android.data.model.EpisodeReleaseCardItem(
            mediaId = "mal:61987",
            type = "series",
            title = "The Apothecary Diaries",
            secondaryTitle = "Kusuriya no Hitorigoto",
            posterUrl = null,
            backdropUrl = null,
            rating = "8.9",
            year = "2026",
            season = 1,
            episode = 10,
            episodeTitle = "",
            releasedDate = "2026-12-03",
            daysSinceRelease = 0L,
            isAnime = true,
            airTimeLabel = "14:30",
            airingAtEpochSec = 1796308200L
        )
        val epOld = epNew.copy(
            mediaId = "mal:61469",
            title = "Steel Ball Run",
            secondaryTitle = null,
            episode = 5,
            releasedDate = "2026-11-10",
            daysSinceRelease = 23L,
            airingAtEpochSec = 1794321000L
        )
        val page = com.streamer.android.data.model.RecentAnimeReleasesPageResult(
            items = listOf(epOld, epNew).sortedByDescending { it.airingAtEpochSec ?: 0L },
            nextPage = 3,
            hasNextPage = true
        )
        assertEquals("mal:61987", page.items.first().mediaId)
        assertEquals("EP 10", page.items.first().episodeCode)
        assertEquals("Kusuriya no Hitorigoto", page.items.first().secondaryTitle)
        assertTrue(page.hasNextPage)
        assertEquals(3, page.nextPage)
    }

    @Test
    fun kitsuToCinemetaMultiSeasonBridgeMergesAllSeasonsAndFocusesSequelSeason() {
        val client = com.streamer.android.data.remote.StremioApiClient()
        val kitsuJson = """
            {
              "meta": {
                "id": "kitsu:50021",
                "imdb_id": "tt26743760",
                "type": "series",
                "name": "The Apothecary Diaries Season 3",
                "videos": [
                  { "id": "kitsu:50021:1", "title": "Locusts", "season": 1, "episode": 1, "imdbSeason": 3, "imdbEpisode": 1, "released": "2026-10-02T14:00:00.000Z" },
                  { "id": "kitsu:50021:13", "title": "Extra Ep 13", "season": 1, "episode": 13, "imdbSeason": 3, "imdbEpisode": 13, "released": "2026-12-25T14:00:00.000Z" }
                ]
              }
            }
        """.trimIndent()
        val kitsuDetail = client.parseMetaResponseBody(kitsuJson, com.streamer.android.data.model.KITSU_ANIME_BASE_URL, "mal:61987", "series")
        assertEquals(3, kitsuDetail.initialSelectedSeason)
        assertEquals(3, kitsuDetail.episodes.first().bridgedImdbSeason)

        val parentCinemeta = com.streamer.android.data.model.MediaDetail(
            item = com.streamer.android.data.model.MediaItem(
                id = "tt26743760", type = "series", title = "The Apothecary Diaries",
                posterUrl = "https://img/p.jpg", backgroundUrl = "https://img/b.jpg",
                year = "2023", rating = "8.8", description = "Parent series", imdbId = "tt26743760"
            ),
            runtime = "24 min",
            cast = listOf("Aoi Yuki"),
            directors = emptyList(),
            episodes = listOf(
                com.streamer.android.data.model.EpisodeItem("tt26743760:1:1", "Maomao", 1, 1, null, null, "2023-10-22"),
                com.streamer.android.data.model.EpisodeItem("tt26743760:2:1", "S2 Ep 1", 2, 1, null, null, "2025-01-10"),
                com.streamer.android.data.model.EpisodeItem("tt26743760:3:1", "Locusts", 3, 1, null, null, "2026-10-02")
            )
        )

        val merged = com.streamer.android.data.repository.StreamerRepository.mergeKitsuWithParentCinemeta(kitsuDetail, parentCinemeta)
        assertTrue("Multi-season parent bridge must succeed", merged != null)
        assertEquals("tt26743760", merged?.item?.id)
        assertEquals("The Apothecary Diaries", merged?.item?.title)
        assertEquals(listOf(1, 2, 3), merged?.episodes?.map { it.season }?.distinct())
        assertEquals(3, merged?.initialSelectedSeason)
        // Extra Kitsu episode (S3E13) not yet on Cinemeta must be preserved under Season 3 with its working Kitsu ID!
        val extra = merged?.episodes?.firstOrNull { it.season == 3 && it.episode == 13 }
        assertTrue("Missing Kitsu S3E13 must be merged into Season 3", extra != null)
        assertEquals("kitsu:50021:13", extra?.id)

        // Guard: Single-season Cinemeta stub with fewer episodes than Kitsu S1 must NOT downgrade Kitsu
        val s1Kitsu = kitsuDetail.copy(
            initialSelectedSeason = 1,
            episodes = (1..24).map { ep ->
                com.streamer.android.data.model.EpisodeItem("kitsu:999:$ep", "Ep $ep", 1, ep, null, null, "2026-10-01", 1, ep)
            }
        )
        val incompleteCinemeta = parentCinemeta.copy(
            episodes = (1..12).map { ep ->
                com.streamer.android.data.model.EpisodeItem("tt999:1:$ep", "Ep $ep", 1, ep, null, null, "2026-10-01")
            }
        )
        val guardResult = com.streamer.android.data.repository.StreamerRepository.mergeKitsuWithParentCinemeta(s1Kitsu, incompleteCinemeta)
        assertEquals("Incomplete S1 Cinemeta stub must return null so richer Kitsu S1 stays active", null, guardResult)
    }
}
