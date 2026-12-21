package com.streamer.android

import com.streamer.android.data.model.DiscoverContentType
import com.streamer.android.data.model.DiscoverFilterState
import com.streamer.android.data.model.DiscoverGenre
import com.streamer.android.data.model.DiscoverRegion
import com.streamer.android.data.model.DiscoverSort
import com.streamer.android.data.remote.ArabicSearchResolver
import com.streamer.android.data.remote.DiscoverSearchEngine
import com.streamer.android.data.remote.JustWatchGraphqlClient
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.remote.runCatchingNonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverSearchAndTmdbCrashTest {

    @Test(expected = CancellationException::class)
    fun runCatchingNonCancellable_rethrowsCancellationException() {
        runCatchingNonCancellable {
            throw CancellationException("StandaloneCoroutine was cancelled")
        }
    }

    @Test
    fun runCatchingNonCancellable_wrapsNormalRuntimeExceptions() {
        val result = runCatchingNonCancellable {
            throw IllegalStateException("Network timeout")
        }
        assertTrue(result.isFailure)
        assertEquals("Network timeout", result.exceptionOrNull()?.message)
    }

    @Test
    fun arabicSearchResolver_normalizesDiacriticsAndAlefVariants() {
        assertEquals("صراع العروش", ArabicSearchResolver.normalizeArabic("صِرَاعُ العُرُوش"))
        assertEquals("اشياء غريبه", ArabicSearchResolver.normalizeArabic("أشياء غريبة"))
        assertTrue(ArabicSearchResolver.containsArabic("صراع"))
    }

    @Test
    fun arabicSearchResolver_matchesPrefixAndFullArabicTitles() {
        val prefixMatches = ArabicSearchResolver.matchLocalAliases("صراع")
        assertTrue(
            "Typing 'صراع' should immediately match Game of Thrones",
            prefixMatches.any { it.englishTitle == "Game of Thrones" }
        )

        val fullGot = ArabicSearchResolver.matchLocalAliases("صراع العروش")
        assertEquals("Game of Thrones", fullGot.firstOrNull()?.englishTitle)

        val mouse = ArabicSearchResolver.matchLocalAliases("الفأر")
        assertTrue(mouse.any { it.englishTitle == "Mouse" })

        val breakingBad = ArabicSearchResolver.matchLocalAliases("اختلال ضال")
        assertEquals("Breaking Bad", breakingBad.firstOrNull()?.englishTitle)

        val squidGame = ArabicSearchResolver.matchLocalAliases("لعبة الحبار")
        assertEquals("Squid Game", squidGame.firstOrNull()?.englishTitle)

        val aot = ArabicSearchResolver.matchLocalAliases("هجوم العمالقة")
        assertEquals("Attack on Titan", aot.firstOrNull()?.englishTitle)
    }

    @Test
    fun justWatchClient_parsesDualTitlesExternalIdsPostersAndPagination() {
        val sampleJson = """
            {
              "data": {
                "popularTitles": {
                  "pageInfo": { "hasNextPage": true, "endCursor": "Mjc=" },
                  "edges": [
                    {
                      "node": {
                        "id": "ts271855",
                        "objectType": "SHOW",
                        "en": {
                          "title": "Mouse",
                          "originalTitle": "마우스",
                          "originalReleaseYear": 2021,
                          "posterUrl": "/poster/242371897/{profile}/mouse-2021.{format}",
                          "backdrops": [{ "backdropUrl": "/backdrop/347103870/{profile}/mouse.{format}" }],
                          "externalIds": { "imdbId": "tt13634792", "tmdbId": "117378" },
                          "scoring": { "imdbScore": 8.6, "tmdbScore": 8.3 },
                          "genres": [{ "shortName": "crm", "translation": "Crime" }]
                        },
                        "ar": { "title": "الفأر" }
                      }
                    },
                    {
                      "node": {
                        "id": "ts462074",
                        "objectType": "SHOW",
                        "en": {
                          "title": "The Remarried Empress",
                          "originalTitle": "재혼 황후",
                          "originalReleaseYear": 2026,
                          "posterUrl": "/poster/348414901/{profile}/the-remarried-empress.{format}",
                          "externalIds": { "imdbId": null, "tmdbId": "279246" },
                          "scoring": { "imdbScore": null, "tmdbScore": 8.319 },
                          "genres": [{ "shortName": "drm", "translation": "Drama" }]
                        }
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val client = JustWatchGraphqlClient(OkHttpClient())
        val parsed = client.parsePopularTitlesResponse(sampleJson, page = 1, includeArabicHint = true)

        assertTrue(parsed.hasMore)
        assertEquals("Mjc=", parsed.nextCursor)
        assertEquals(2, parsed.items.size)

        val mouse = parsed.items[0]
        assertEquals("tt13634792", mouse.id)
        assertEquals("tt13634792", mouse.imdbId)
        assertEquals("Mouse", mouse.title)
        assertEquals("الفأر", mouse.arabicTitle)
        assertEquals("2021", mouse.year)
        assertEquals("8.6", mouse.rating)
        assertEquals("https://images.justwatch.com/poster/242371897/s332/mouse-2021.jpg", mouse.posterUrl)
        assertEquals("https://images.justwatch.com/backdrop/347103870/s1440/mouse.jpg", mouse.backgroundUrl)

        val empress = parsed.items[1]
        assertEquals("tmdb:279246", empress.id)
        assertEquals("8.3", empress.rating)
    }

    @Test
    fun zeroKeyEngine_liveVerifiesKoreaTurkeyArabicAnimePaginationAndArabicSearch() = runBlocking {
        val stremio = StremioApiClient()
        val jw = JustWatchGraphqlClient(stremio.okHttpClient, stremio.json)
        val arabic = ArabicSearchResolver(stremio.okHttpClient, stremio.json)
        val engine = DiscoverSearchEngine(stremio, jw, arabic)

        // 1) South Korea (All + Popular) — previously returned empty!
        val krPage1 = engine.discoverMedia(
            DiscoverFilterState(region = DiscoverRegion.KR),
            page = 1
        ).getOrThrow()
        assertTrue("South Korea must return rich results (got ${krPage1.items.size})", krPage1.items.size >= 10)
        assertTrue("South Korea must support next page pagination", krPage1.hasMore && !krPage1.nextCursor.isNullOrBlank())

        // Verify Page 2 returns fresh non-identical results via cursor
        val krPage2 = engine.discoverMedia(
            DiscoverFilterState(region = DiscoverRegion.KR),
            page = 2,
            afterCursor = krPage1.nextCursor
        ).getOrThrow()
        assertTrue("South Korea page 2 must return items", krPage2.items.size >= 5)
        assertNotEquals(krPage1.items.first().id, krPage2.items.first().id)

        // 2) Turkey (All + Popular) — previously returned empty!
        val trPage = engine.discoverMedia(
            DiscoverFilterState(region = DiscoverRegion.TR),
            page = 1
        ).getOrThrow()
        assertTrue("Turkey must return rich results (got ${trPage.items.size})", trPage.items.size >= 10)

        // 3) Arabic region (Egypt/Saudi/Lebanon/Syria/etc.)
        val arPage = engine.discoverMedia(
            DiscoverFilterState(region = DiscoverRegion.AR),
            page = 1
        ).getOrThrow()
        assertTrue("Arabic region must return rich results (got ${arPage.items.size})", arPage.items.size >= 10)

        // 4) Anime + Action + Top Rated
        val animePage = engine.discoverMedia(
            DiscoverFilterState(
                contentType = DiscoverContentType.ANIME,
                genre = DiscoverGenre.ACTION,
                sortBy = DiscoverSort.TOP_RATED
            ),
            page = 1
        ).getOrThrow()
        assertTrue("Anime + Action + Top Rated must return rich results", animePage.items.size >= 10)

        // 5) Arabic native search ("صراع" -> Game of Thrones, "الفأر" -> Mouse, "الحفرة" -> The Pit)
        val siraaResults = jw.search("صراع")
        assertTrue(
            "Arabic search 'صراع' must return Game of Thrones",
            siraaResults.any { it.imdbId == "tt0944947" || it.title.contains("Game of Thrones", ignoreCase = true) }
        )

        val mouseResults = jw.search("الفأر")
        assertTrue(
            "Arabic search 'الفأر' must return Mouse (tt13634792)",
            mouseResults.any { it.imdbId == "tt13634792" || it.title.equals("Mouse", ignoreCase = true) }
        )

        val hufraResults = jw.search("الحفرة")
        assertTrue(
            "Arabic search 'الحفرة' must return Çukur / The Pit (tt7431994)",
            hufraResults.any { it.imdbId == "tt7431994" }
        )
    }

    @Test
    fun stremioApiClient_parsesMessyTmdbSeriesPayloadWithoutCrashAndDeduplicatesEpisodes() {
        val messyTmdbJson = """
            {
              "meta": {
                "id": "tmdb:1399",
                "imdb_id": "tt0944947",
                "type": "series",
                "name": "Game of Thrones",
                "releaseInfo": 2011,
                "imdbRating": 9.2,
                "runtime": 57,
                "director": "David Benioff",
                "genres": ["Drama", "Fantasy"],
                "videos": [
                  {
                    "id": "tmdb:1399:1:1",
                    "title": "Winter Is Coming",
                    "season": 1,
                    "episode": 1,
                    "description": "Eddard Stark is torn between his family and an old friend."
                  },
                  {
                    "id": "tmdb:1399:1:1",
                    "title": "Winter Is Coming (Duplicate)",
                    "season": 1,
                    "episode": 1
                  },
                  {
                    "id": "",
                    "name": "The Kingsroad",
                    "season": 1,
                    "episode": 2,
                    "overview": "While Bran recovers from his fall, Ned takes only his daughters to King's Landing."
                  }
                ]
              }
            }
        """.trimIndent()

        val client = StremioApiClient()
        val detail = client.parseMetaResponseBody(
            body = messyTmdbJson,
            baseUrl = "https://94c8cb9f702d-tmdb-addon.baby-beamup.club",
            fallbackId = "tmdb:1399",
            fallbackType = "series"
        )

        assertEquals("Game of Thrones", detail.item.title)
        assertEquals("tt0944947", detail.item.imdbId)
        assertEquals("2011", detail.item.year)
        assertEquals("9.2", detail.item.rating)
        assertEquals(listOf("David Benioff"), detail.directors)

        assertEquals(2, detail.episodes.size)
        assertEquals("tt0944947:1:1", detail.episodes[0].id)
        assertEquals("Winter Is Coming", detail.episodes[0].title)
        assertNotNull(detail.episodes[0].overview)

        assertEquals("tt0944947:1:2", detail.episodes[1].id)
        assertEquals("The Kingsroad", detail.episodes[1].title)
    }
}
