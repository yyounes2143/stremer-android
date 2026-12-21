package com.streamer.android.data.remote

import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.power.putBounded
import com.streamer.android.data.model.StremioCatalogResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ArabicTitleAlias(
    val arabicTerms: List<String>,
    val englishTitle: String,
    val type: String, // "movie" or "series"
    val imdbId: String? = null
)

data class ArabicResolutionResult(
    val englishQueries: List<String>,
    val directItems: List<MediaItem>,
    val matchedArabicLabelByEnglishLower: Map<String, String>
)

/**
 * Multi-layer Arabic -> Global Cinema search resolver:
 * 1) Zero-latency normalized Arabic alias & prefix matcher (120+ popular series, movies, anime, K-drama, Turkish)
 * 2) Arabic Wikipedia prefixsearch + English langlinks bridge (resolves almost any Arabic work title or prefix!)
 * 3) TMDB Stremio Addon (ar-SA) native Arabic catalog search
 * 4) Fast Google Translate ar->en fallback (cached, 2.5s timeout)
 */
class ArabicSearchResolver(
    baseClient: OkHttpClient,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
) {
    private val fastHttp: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val wikiCache = ConcurrentHashMap<String, List<Pair<String, String>>>()
    private val translateCache = ConcurrentHashMap<String, String>()

    fun clearCaches() {
        wikiCache.clear()
        translateCache.clear()
    }

    suspend fun resolveArabicQuery(
        rawQuery: String,
        typeFilter: String? = null,
        includeSlowSources: Boolean = true
    ): ArabicResolutionResult = withContext(Dispatchers.IO) {
        val clean = rawQuery.trim()
        if (clean.isBlank() || !containsArabic(clean)) {
            return@withContext ArabicResolutionResult(emptyList(), emptyList(), emptyMap())
        }

        val labelMap = LinkedHashMap<String, String>()
        val englishQueries = LinkedHashSet<String>()

        // Layer 1: Instant 0ms local Arabic alias & prefix matcher
        val localAliases = matchLocalAliases(clean, typeFilter)
        localAliases.forEach { alias ->
            englishQueries.add(alias.englishTitle)
            labelMap[alias.englishTitle.lowercase(Locale.US)] = alias.arabicTerms.first()
        }

        val directItems = mutableListOf<MediaItem>()

        coroutineScope {
            // Layer 2: Arabic Wikipedia prefixsearch -> English title bridge (~180ms)
            val wikiJob = async {
                withTimeoutOrNull(2_800L) {
                    fetchWikipediaArabicToEnglishTitles(clean)
                }.orEmpty()
            }

            // Layer 3: Fast Google Translate ar->en (~220ms)
            val translateJob = async {
                withTimeoutOrNull(2_400L) {
                    translateArToEn(clean)
                }
            }

            // Layer 4: TMDB Stremio Addon ar-SA native catalog search (for full searches)
            val tmdbArJob = if (includeSlowSources) {
                async {
                    withTimeoutOrNull(3_600L) {
                        fetchTmdbAddonArabicSearch(clean, typeFilter)
                    }.orEmpty()
                }
            } else null

            val wikiPairs = wikiJob.await()
            wikiPairs.forEach { (arTitle, enTitle) ->
                val cleanedEn = cleanMediaTitle(enTitle)
                if (cleanedEn.length >= 2) {
                    englishQueries.add(cleanedEn)
                    labelMap.putIfAbsent(cleanedEn.lowercase(Locale.US), arTitle)
                }
            }

            val translated = translateJob.await()?.let { cleanMediaTitle(it) }
            if (!translated.isNullOrBlank() && translated.length >= 2 && !containsArabic(translated)) {
                englishQueries.add(translated)
                labelMap.putIfAbsent(translated.lowercase(Locale.US), clean)
            }

            tmdbArJob?.await()?.let { directItems.addAll(it) }
        }

        ArabicResolutionResult(
            englishQueries = englishQueries.take(6),
            directItems = directItems,
            matchedArabicLabelByEnglishLower = labelMap
        )
    }

    private fun fetchWikipediaArabicToEnglishTitles(arabicQuery: String): List<Pair<String, String>> {
        val normKey = normalizeArabic(arabicQuery)
        wikiCache[normKey]?.let { return it }

        val result = runCatchingNonCancellable {
            val queriesToTry = buildList {
                add(arabicQuery)
                if (arabicQuery.length <= 18 && !arabicQuery.contains("مسلسل") && !arabicQuery.contains("فيلم")) {
                    add("$arabicQuery (مسلسل)")
                }
            }

            val collected = LinkedHashMap<String, Pair<Int, Pair<String, String>>>()

            for ((qIdx, q) in queriesToTry.withIndex()) {
                val encoded = URLEncoder.encode(q, "UTF-8")
                val url = "https://ar.wikipedia.org/w/api.php?action=query&generator=prefixsearch" +
                    "&gpssearch=$encoded&gpslimit=8&prop=langlinks|description&lllang=en&lllimit=20&format=json&origin=*"
                val body = executeGet(url) ?: continue
                val root = json.parseToJsonElement(body).jsonObject
                val pages = root["query"]?.jsonObject?.get("pages")?.jsonObject ?: continue

                for ((_, pageEl) in pages) {
                    val pageObj = runCatching { pageEl.jsonObject }.getOrNull() ?: continue
                    val arTitle = pageObj["title"]?.jsonPrimitive?.contentOrNull?.trim() ?: continue
                    val desc = pageObj["description"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
                    val langLinks = pageObj["langlinks"]?.jsonArray ?: continue
                    val enTitle = langLinks.firstOrNull()?.jsonObject?.get("*")?.jsonPrimitive?.contentOrNull?.trim()
                        ?: continue

                    val isMedia = isLikelyMediaEntry(arTitle, enTitle, desc)
                    val score = (if (isMedia) 10 else 0) + (if (qIdx == 0) 2 else 1)
                    val cleanEn = cleanMediaTitle(enTitle)
                    val key = cleanEn.lowercase(Locale.US)
                    val prev = collected[key]
                    if (prev == null || score > prev.first) {
                        collected[key] = score to (arTitle.substringBefore(" (").trim() to cleanEn)
                    }
                }
            }

            collected.values
                .sortedByDescending { it.first }
                .map { it.second }
                .take(5)
        }.getOrElse { emptyList() }

        if (result.isNotEmpty()) {
            wikiCache.putBounded(normKey, result, 150)
        }
        return result
    }

    private fun isLikelyMediaEntry(arTitle: String, enTitle: String, desc: String): Boolean {
        val combined = "$arTitle $enTitle $desc".lowercase(Locale.US)
        return "مسلسل" in combined ||
            "فيلم" in combined ||
            "أنمي" in combined ||
            "انمي" in combined ||
            "دراما" in combined ||
            "tv series" in combined ||
            "television" in combined ||
            "film" in combined ||
            "movie" in combined ||
            "anime" in combined ||
            "miniseries" in combined ||
            "drama" in combined ||
            "franchise" in combined
    }

    private suspend fun fetchTmdbAddonArabicSearch(
        query: String,
        typeFilter: String?
    ): List<MediaItem> = coroutineScope {
        val encodedConfig = "%7B%22language%22%3A%22ar-SA%22%7D"
        val baseUrl = "$TMDB_ADDON_HOST/$encodedConfig"
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")

        val types = when (typeFilter) {
            "movie" -> listOf("movie")
            "series" -> listOf("series")
            else -> listOf("series", "movie")
        }

        types.map { mediaType ->
            async {
                runCatchingNonCancellable {
                    val url = "$baseUrl/catalog/$mediaType/tmdb.search/search=$encodedQuery.json"
                    val body = executeGet(url) ?: return@runCatchingNonCancellable emptyList()
                    val resp = json.decodeFromString<StremioCatalogResponse>(body)
                    resp.metas
                        .filter { it.id.isNotBlank() && it.name.isNotBlank() }
                        .take(12)
                        .map { meta ->
                            val rel = meta.resolvedReleaseInfo
                            val yearVal = rel?.take(4)?.takeIf { it.all(Char::isDigit) }
                            MediaItem(
                                id = meta.id,
                                type = mediaType,
                                title = meta.name,
                                posterUrl = meta.poster,
                                backgroundUrl = meta.background ?: meta.poster,
                                year = yearVal ?: rel,
                                rating = meta.resolvedImdbRating,
                                description = meta.description,
                                genres = meta.resolvedGenres,
                                sourceAddonUrl = TMDB_ADDON_HOST,
                                imdbId = meta.resolvedImdbId,
                                arabicTitle = meta.name.takeIf { containsArabic(it) }
                            )
                        }
                }.getOrElse { emptyList() }
            }
        }.awaitAll().flatten()
    }

    fun translateArToEn(text: String): String? {
        val clean = text.trim()
        if (clean.isBlank() || !containsArabic(clean)) return null
        val normKey = normalizeArabic(clean)
        translateCache[normKey]?.let { return it }

        return runCatchingNonCancellable {
            val encoded = URLEncoder.encode(clean.take(160), "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=ar&tl=en&dt=t&q=$encoded"
            val body = executeGet(url) ?: return@runCatchingNonCancellable null
            val root = json.parseToJsonElement(body).jsonArray
            val segments = root.firstOrNull()?.jsonArray ?: return@runCatchingNonCancellable null
            val translated = buildString {
                segments.forEach { seg ->
                    val part = runCatching { seg.jsonArray.firstOrNull()?.jsonPrimitive?.contentOrNull }.getOrNull()
                    if (!part.isNullOrEmpty()) append(part)
                }
            }.trim()
            if (translated.isNotBlank()) {
                translateCache.putBounded(normKey, translated, 250)
                translated
            } else null
        }.getOrNull()
    }

    private fun executeGet(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            )
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        return fastHttp.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        }
    }

    companion object {
        const val TMDB_ADDON_HOST = "https://94c8cb9f702d-tmdb-addon.baby-beamup.club"

        private val ARABIC_CHAR_REGEX = Regex("""[\u0600-\u06FF]""")
        private val DIACRITICS_REGEX = Regex("""[\u064B-\u065F\u0670\u0640]""")
        private val WIKI_DISAMBIG_REGEX = Regex("""\s*\((?:[^)]*(?:film|movie|tv series|series|anime|miniseries|franchise|season|drama|\d{4})[^)]*)\)\s*$""", RegexOption.IGNORE_CASE)

        fun containsArabic(text: String): Boolean = ARABIC_CHAR_REGEX.containsMatchIn(text)

        fun normalizeArabic(text: String): String {
            return text
                .trim()
                .replace(DIACRITICS_REGEX, "")
                .replace('أ', 'ا')
                .replace('إ', 'ا')
                .replace('آ', 'ا')
                .replace('ٱ', 'ا')
                .replace('ة', 'ه')
                .replace('ى', 'ي')
                .replace(Regex("""\s+"""), " ")
                .lowercase(Locale.US)
        }

        fun cleanMediaTitle(raw: String): String {
            return raw.replace(WIKI_DISAMBIG_REGEX, "").trim()
        }

        /**
         * Instant 0ms matcher for popular Arabic titles & partial prefixes
         * (e.g. "صراع" -> Game of Thrones / House of the Dragon, "الفأر" -> Mouse / Ratatouille).
         */
        fun matchLocalAliases(rawQuery: String, typeFilter: String? = null): List<ArabicTitleAlias> {
            val normQuery = normalizeArabic(rawQuery)
            if (normQuery.length < 2) return emptyList()
            val strippedAl = normQuery.removePrefix("ال").trim()

            data class Scored(val score: Int, val alias: ArabicTitleAlias)

            val matches = CURATED_ARABIC_ALIASES.mapNotNull { alias ->
                if (typeFilter != null && alias.type != typeFilter) return@mapNotNull null
                var bestScore = 0
                for (term in alias.arabicTerms) {
                    val normTerm = normalizeArabic(term)
                    val termNoAl = normTerm.removePrefix("ال").trim()
                    val score = when {
                        normTerm == normQuery || (strippedAl.length >= 2 && termNoAl == strippedAl) -> 100
                        normTerm.startsWith(normQuery) || (strippedAl.length >= 2 && termNoAl.startsWith(strippedAl)) -> 85
                        normTerm.split(" ").any { it.startsWith(normQuery) || (strippedAl.length >= 2 && it.removePrefix("ال").startsWith(strippedAl)) } -> 70
                        normTerm.contains(normQuery) || (normQuery.length >= 3 && normQuery.contains(normTerm)) -> 55
                        else -> 0
                    }
                    if (score > bestScore) bestScore = score
                }
                if (bestScore > 0) Scored(bestScore, alias) else null
            }

            return matches
                .sortedByDescending { it.score }
                .map { it.alias }
                .distinctBy { it.englishTitle.lowercase(Locale.US) }
                .take(5)
        }

        private val CURATED_ARABIC_ALIASES: List<ArabicTitleAlias> = listOf(
            // Iconic TV Series
            ArabicTitleAlias(listOf("صراع العروش", "لعبة العروش", "غيم اوف ثرونز"), "Game of Thrones", "series", "tt0944947"),
            ArabicTitleAlias(listOf("آل التنين", "بيت التنين", "منزل التنين", "صراع التنين"), "House of the Dragon", "series", "tt11198330"),
            ArabicTitleAlias(listOf("اختلال ضال", "بريكينج باد", "بريكنج باد"), "Breaking Bad", "series", "tt0903747"),
            ArabicTitleAlias(listOf("من الأفضل الاتصال بسول", "بيتر كول سول"), "Better Call Saul", "series", "tt3032476"),
            ArabicTitleAlias(listOf("لعبة الحبار", "سكويد جيم"), "Squid Game", "series", "tt10919420"),
            ArabicTitleAlias(listOf("الفأر", "مسلسل الفأر", "ماوس"), "Mouse", "series", "tt13634792"),
            ArabicTitleAlias(listOf("أشياء غريبة", "سترينجر ثينقز", "اشياء غريبه"), "Stranger Things", "series", "tt4574334"),
            ArabicTitleAlias(listOf("لا كاسا دي بابيل", "بيت الورق", "سرقة المال", "البروفيسور"), "Money Heist", "series", "tt6468322"),
            ArabicTitleAlias(listOf("الهروب من السجن", "بريزون بريك", "سجن"), "Prison Break", "series", "tt0455275"),
            ArabicTitleAlias(listOf("الموتى السائرون", "ووكينج ديد"), "The Walking Dead", "series", "tt1520211"),
            ArabicTitleAlias(listOf("الفايكنج", "فايكنجز"), "Vikings", "series", "tt2306299"),
            ArabicTitleAlias(listOf("بيكي بلايندرز", "عصابة برمنغهام"), "Peaky Blinders", "series", "tt2442560"),
            ArabicTitleAlias(listOf("ظلام", "دارك"), "Dark", "series", "tt5753856"),
            ArabicTitleAlias(listOf("الآخر منا", "ذا لاست اوف اس", "الأخير منا"), "The Last of Us", "series", "tt3581920"),
            ArabicTitleAlias(listOf("الرفاق", "ذا بويز", "الاولاد"), "The Boys", "series", "tt1190634"),
            ArabicTitleAlias(listOf("سيد الخواتم خواتم القوة", "خواتم القوة"), "The Lord of the Rings: The Rings of Power", "series", "tt7631058"),
            ArabicTitleAlias(listOf("الويتشر", "الساحر"), "The Witcher", "series", "tt5180504"),
            ArabicTitleAlias(listOf("شرلوك", "شيرلوك"), "Sherlock", "series", "tt1475582"),
            ArabicTitleAlias(listOf("دكستر", "ديكستر"), "Dexter", "series", "tt0773262"),
            ArabicTitleAlias(listOf("الضياع", "لوست", "المفقودون"), "Lost", "series", "tt0411008"),
            ArabicTitleAlias(listOf("من", "فروم"), "From", "series", "tt9813792"),
            ArabicTitleAlias(listOf("فصل", "سيفيرانس"), "Severance", "series", "tt11280740"),
            ArabicTitleAlias(listOf("سوبرناتشورال", "خارق للطبيعة"), "Supernatural", "series", "tt0460681"),
            ArabicTitleAlias(listOf("يوميات مصاص دماء", "مصاص دماء"), "The Vampire Diaries", "series", "tt1405406"),
            ArabicTitleAlias(listOf("الأصليون"), "The Originals", "series", "tt2632424"),
            ArabicTitleAlias(listOf("أصدقاء", "فريندز"), "Friends", "series", "tt0108778"),
            ArabicTitleAlias(listOf("المكتب", "ذا اوفيس"), "The Office", "series", "tt0386676"),
            ArabicTitleAlias(listOf("سوتس", "بدلات"), "Suits", "series", "tt1632701"),
            ArabicTitleAlias(listOf("تشيرنوبل", "تشرنوبل"), "Chernobyl", "series", "tt7366338"),
            ArabicTitleAlias(listOf("آل سوبرانو", "سوبرانو"), "The Sopranos", "series", "tt0141842"),
            ArabicTitleAlias(listOf("السلك", "ذا واير"), "The Wire", "series", "tt0306414"),
            ArabicTitleAlias(listOf("الخلافة", "ساكسيشن"), "Succession", "series", "tt7660850"),
            ArabicTitleAlias(listOf("البطريق", "ذا بنغوين"), "The Penguin", "series", "tt15435876"),
            ArabicTitleAlias(listOf("أربعاء", "وينزداي"), "Wednesday", "series", "tt13443470"),
            ArabicTitleAlias(listOf("أركين", "اركين"), "Arcane", "series", "tt11126994"),
            ArabicTitleAlias(listOf("المنتاليست", "العقلي", "الوسيط الروحي"), "The Mentalist", "series", "tt1196946"),
            ArabicTitleAlias(listOf("دكتور هاوس", "الطبيب هاوس", "هاوس"), "House", "series", "tt0412142"),
            ArabicTitleAlias(listOf("الطبيب الجيد", "غود دكتور"), "The Good Doctor", "series", "tt6470478"),
            ArabicTitleAlias(listOf("صومعة", "سايلو"), "Silo", "series", "tt14688458"),
            ArabicTitleAlias(listOf("شوجون", "شوغون"), "Shogun", "series", "tt2788316"),
            ArabicTitleAlias(listOf("السقوط", "فول اوت"), "Fallout", "series", "tt12637874"),
            ArabicTitleAlias(listOf("قائمة سوداء", "بلاك ليست"), "The Blacklist", "series", "tt2741602"),
            ArabicTitleAlias(listOf("ناركوس"), "Narcos", "series", "tt2707408"),
            ArabicTitleAlias(listOf("لوكي"), "Loki", "series", "tt9140554"),
            ArabicTitleAlias(listOf("الماندالوري", "ماندالوريان"), "The Mandalorian", "series", "tt8111088"),
            ArabicTitleAlias(listOf("المرآة السوداء", "بلاك ميرور"), "Black Mirror", "series", "tt2085059"),
            ArabicTitleAlias(listOf("التاج", "ذا كراون"), "The Crown", "series", "tt4786824"),
            ArabicTitleAlias(listOf("بريدجرتون"), "Bridgerton", "series", "tt8740790"),
            ArabicTitleAlias(listOf("الحديقة الجوراسية"), "Jurassic Park", "movie", "tt0107290"),

            // K-Dramas & Asian Series
            ArabicTitleAlias(listOf("كلنا موتى", "جميعنا موتى"), "All of Us Are Dead", "series", "tt14169960"),
            ArabicTitleAlias(listOf("المجد", "ذا غلوري"), "The Glory", "series", "tt21344706"),
            ArabicTitleAlias(listOf("ملكة الدموع"), "Queen of Tears", "series", "tt27668559"),
            ArabicTitleAlias(listOf("هبوط اضطراري للحب"), "Crash Landing on You", "series", "tt10850932"),
            ArabicTitleAlias(listOf("خيمياء الأرواح"), "Alchemy of Souls", "series", "tt20859920"),
            ArabicTitleAlias(listOf("المحامية الاستثنائية وو"), "Extraordinary Attorney Woo", "series", "tt20869502"),
            ArabicTitleAlias(listOf("فينتشنزو", "فينسينزو"), "Vincenzo", "series", "tt13433812"),
            ArabicTitleAlias(listOf("أليس في بوردرلاند", "اليس في ارض الحدود"), "Alice in Borderland", "series", "tt10795658"),
            ArabicTitleAlias(listOf("منزل جميل", "سويت هوم"), "Sweet Home", "series", "tt11612120"),
            ArabicTitleAlias(listOf("الجمال الحقيقي"), "True Beauty", "series", "tt13274038"),
            ArabicTitleAlias(listOf("العفريت", "غوبلن"), "Guardian: The Lonely and Great God", "series", "tt5994364"),
            ArabicTitleAlias(listOf("زهرة الشر"), "Flower of Evil", "series", "tt11691684"),

            // Turkish & Arabic Dramas
            ArabicTitleAlias(listOf("قيامة أرطغرل", "ارطغرل"), "Dirilis: Ertugrul", "series", "tt4320258"),
            ArabicTitleAlias(listOf("المؤسس عثمان", "قيامة عثمان"), "Kurulus: Osman", "series", "tt10829400"),
            ArabicTitleAlias(listOf("الحفرة", "شوكور"), "The Pit", "series", "tt7431994"),
            ArabicTitleAlias(listOf("وادي الذئاب"), "Valley of the Wolves", "series", "tt0421384"),
            ArabicTitleAlias(listOf("حريم السلطان", "القرن العظيم"), "Magnificent Century", "series", "tt1848220"),
            ArabicTitleAlias(listOf("الطائر الرفراف", "فريد"), "Yali Capkini", "series", "tt21949022"),
            ArabicTitleAlias(listOf("الطائر المبكر"), "Erkenci Kus", "series", "tt8473302"),
            ArabicTitleAlias(listOf("انت اطرق بابي", "أنت اطرق بابي"), "Sen Cal Kapimi", "series", "tt12439466"),
            ArabicTitleAlias(listOf("القضاء"), "Yargi", "series", "tt15096658"),
            ArabicTitleAlias(listOf("الهيبة"), "Al Hayba", "series", "tt6964446"),
            ArabicTitleAlias(listOf("الحشاشين"), "Al-Hashashin", "series", "tt27700161"),
            ArabicTitleAlias(listOf("باب الحارة"), "Bab Al-Hara", "series", "tt1641247"),
            ArabicTitleAlias(listOf("ما وراء الطبيعة"), "Paranormal", "series", "tt12411074"),

            // Anime
            ArabicTitleAlias(listOf("هجوم العمالقة", "اتاك اون تايتن"), "Attack on Titan", "series", "tt2560140"),
            ArabicTitleAlias(listOf("ون بيس", "القطعة الواحدة"), "One Piece", "series", "tt0388629"),
            ArabicTitleAlias(listOf("ناروتو", "ناروتو شيبودن"), "Naruto", "series", "tt0409591"),
            ArabicTitleAlias(listOf("مذكرة الموت", "ديث نوت"), "Death Note", "series", "tt0877057"),
            ArabicTitleAlias(listOf("قاتل الشياطين", "كيميتسو نو يايبا", "ديمون سلاير"), "Demon Slayer", "series", "tt9335498"),
            ArabicTitleAlias(listOf("جوجوتسو كايسن", "جوجيتسو كايسن"), "Jujutsu Kaisen", "series", "tt12343534"),
            ArabicTitleAlias(listOf("سولو ليفلينج", "الارتقاء المنفرد"), "Solo Leveling", "series", "tt21209876"),
            ArabicTitleAlias(listOf("القناص", "هنتر اكس هنتر"), "Hunter x Hunter", "series", "tt2098220"),
            ArabicTitleAlias(listOf("المحقق كونان", "كونان"), "Detective Conan", "series", "tt0131179"),
            ArabicTitleAlias(listOf("دراغون بول", "كرات التنين"), "Dragon Ball Z", "series", "tt0214341"),
            ArabicTitleAlias(listOf("بليتش"), "Bleach", "series", "tt0434665"),
            ArabicTitleAlias(listOf("رجل المنشار", "تشينسو مان"), "Chainsaw Man", "series", "tt13616990"),
            ArabicTitleAlias(listOf("فينلاند ساغا", "ملحمة فينلاند"), "Vinland Saga", "series", "tt10233448"),
            ArabicTitleAlias(listOf("أكاديمية بطلي", "بوكو نو هيرو"), "My Hero Academia", "series", "tt5626028"),
            ArabicTitleAlias(listOf("الكيميائي المعدني الكامل"), "Fullmetal Alchemist: Brotherhood", "series", "tt1355642"),
            ArabicTitleAlias(listOf("رجل اللكمة الواحدة", "ون بنش مان"), "One Punch Man", "series", "tt4508902"),
            ArabicTitleAlias(listOf("طوكيو غول", "غول طوكيو"), "Tokyo Ghoul", "series", "tt3741634"),
            ArabicTitleAlias(listOf("البرسيم الأسود", "بلاك كلوفر"), "Black Clover", "series", "tt7441658"),
            ArabicTitleAlias(listOf("فريرين"), "Frieren: Beyond Journey's End", "series", "tt22248376"),

            // Iconic Movies
            ArabicTitleAlias(listOf("بين النجوم", "انترستيلر"), "Interstellar", "movie", "tt0816692"),
            ArabicTitleAlias(listOf("بداية", "استهلال", "انسبشن"), "Inception", "movie", "tt1375666"),
            ArabicTitleAlias(listOf("فارس الظلام", "باتمان فارس الظلام"), "The Dark Knight", "movie", "tt0468569"),
            ArabicTitleAlias(listOf("العراب", "الأب الروحي"), "The Godfather", "movie", "tt0068646"),
            ArabicTitleAlias(listOf("الخلاص من شاوشانك", "شاوشانك"), "The Shawshank Redemption", "movie", "tt0111161"),
            ArabicTitleAlias(listOf("نادي القتال", "فايت كلوب"), "Fight Club", "movie", "tt0137523"),
            ArabicTitleAlias(listOf("كثيب", "ديون"), "Dune", "movie", "tt1160419"),
            ArabicTitleAlias(listOf("أوبنهايمر", "اوبنهايمر"), "Oppenheimer", "movie", "tt15398776"),
            ArabicTitleAlias(listOf("سيد الخواتم"), "The Lord of the Rings: The Fellowship of the Ring", "movie", "tt0120737"),
            ArabicTitleAlias(listOf("هاري بوتر"), "Harry Potter", "movie", "tt0241527"),
            ArabicTitleAlias(listOf("سبايدرمان", "الرجل العنكبوت"), "Spider-Man", "movie", "tt10872600"),
            ArabicTitleAlias(listOf("أفاتار", "افاتار"), "Avatar", "movie", "tt0499549"),
            ArabicTitleAlias(listOf("المنتقمون", "افنجرز"), "Avengers", "movie", "tt4154796"),
            ArabicTitleAlias(listOf("مباريات الجوع", "ألعاب الجوع"), "The Hunger Games", "movie", "tt1392170"),
            ArabicTitleAlias(listOf("المصارع", "غلاديايتر"), "Gladiator", "movie", "tt0172495"),
            ArabicTitleAlias(listOf("الوحش"), "Beast", "movie", "tt13223398"),
            ArabicTitleAlias(listOf("الفأر الطباخ", "خلطبيطة بالصلصة", "راتاتوي"), "Ratatouille", "movie", "tt0382932"),
            ArabicTitleAlias(listOf("طفيلي", "باراسايت"), "Parasite", "movie", "tt6751668"),
            ArabicTitleAlias(listOf("الجوكر", "جوكر"), "Joker", "movie", "tt7286456"),
            ArabicTitleAlias(listOf("جون ويك"), "John Wick", "movie", "tt2911666"),
            ArabicTitleAlias(listOf("تايتانيك", "تيتانيك"), "Titanic", "movie", "tt0120338"),
            ArabicTitleAlias(listOf("المصفوفة", "ماتريكس"), "The Matrix", "movie", "tt0133093"),
            ArabicTitleAlias(listOf("قراصنة الكاريبي"), "Pirates of the Caribbean", "movie", "tt0325980"),
            ArabicTitleAlias(listOf("سريع وغاضب", "فاست اند فيوريوس"), "Fast & Furious", "movie", "tt0232500"),
            ArabicTitleAlias(listOf("صراع الجبابرة"), "Clash of the Titans", "movie", "tt0800320"),
            ArabicTitleAlias(listOf("الأسد الملك", "الاسد الملك"), "The Lion King", "movie", "tt0110357"),
            ArabicTitleAlias(listOf("حكاية لعبة"), "Toy Story", "movie", "tt0114709"),
            ArabicTitleAlias(listOf("البحث عن نيمو"), "Finding Nemo", "movie", "tt0266543"),
            ArabicTitleAlias(listOf("ديدبول", "ديدبول وولفرين"), "Deadpool & Wolverine", "movie", "tt6263850"),
            ArabicTitleAlias(listOf("قلباً وقالباً", "انسايد اوت"), "Inside Out 2", "movie", "tt22022452"),
            ArabicTitleAlias(listOf("الروبوت البري"), "The Wild Robot", "movie", "tt29623480")
        )
    }
}
