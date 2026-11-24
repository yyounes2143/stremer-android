package com.streamer.android.data.model

object AddonPresets {
    val testedStreamingAddons = listOf(
        AddonPreset(
            name = "Torrentio",
            category = "Torrent",
            description = "Top torrent & Debrid provider (YTS, EZTV, RARBG, 1337x, TorrentGalaxy, NyaaSi).",
            descriptionAr = "أقوى إضافة تورنت لـ Stremio تجلب روابط 4K و 1080p HEVC/SDR من أشهر المتتبعات العالمية وتدعم P2P و Debrid.",
            manifestUrl = TORRENTIO_MANIFEST_URL,
            configureUrl = "https://torrentio.strem.fun/configure"
        ),
        AddonPreset(
            name = "Comet",
            category = "Torrent",
            description = "Fast high-availability Stremio torrent & Debrid search engine.",
            descriptionAr = "محرك بحث سريع ومستقر لروابط التورنت و Debrid بفلترة دقيقة للجودات والأكواد.",
            manifestUrl = COMET_MANIFEST_URL,
            configureUrl = "https://comet.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "MediaFusion",
            category = "Torrent",
            description = "Universal torrent, anime, multi-language cinema, and Debrid addon.",
            descriptionAr = "إضافة شاملة للأفلام والمسلسلات والأنمي مع روابط تورنت متعددة وخصائص Debrid.",
            manifestUrl = MEDIAFUSION_MANIFEST_URL,
            configureUrl = "https://mediafusion.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "Jackettio",
            category = "Torrent",
            description = "ElfHosted Jackett-backed torrent & Debrid stream resolver.",
            descriptionAr = "فهرسة إضافية عبر Jackett لجلب روابط التورنت النادرة والجودات العالية.",
            manifestUrl = "https://jackettio.elfhosted.com/manifest.json",
            configureUrl = "https://jackettio.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "KnightCrawler",
            category = "Torrent",
            description = "ElfHosted torrent indexer & cached Debrid provider.",
            descriptionAr = "مفهرس تورنت احتياطي سريع يعرض الروابط بأحجامها وعدد السيدرز.",
            manifestUrl = "https://knightcrawler.elfhosted.com/manifest.json",
            configureUrl = "https://knightcrawler.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "Easynews",
            category = "Torrent",
            description = "Direct HTTP Usenet video streams via Easynews.",
            descriptionAr = "روابط بث HTTP مباشرة من شبكة Usenet لمشتركي Easynews.",
            manifestUrl = "https://ea627ddf0ee7-easynews.baby-beamup.club/manifest.json",
            configureUrl = "https://ea627ddf0ee7-easynews.baby-beamup.club/configure"
        )
    )

    val testedSubtitleAddons = listOf(
        AddonPreset(
            name = "OpenSubtitles v3",
            category = "Subtitles",
            description = "Official Stremio multi-language subtitle addon with strong Arabic & English coverage.",
            descriptionAr = "الإضافة الرسمية للترجمة في Stremio — توفر ترجمات عربية وإنجليزية دقيقة لجميع الأفلام والمسلسلات.",
            manifestUrl = OPENSUBTITLES_MANIFEST_URL,
            configureUrl = "https://opensubtitles-v3.strem.io"
        ),
        AddonPreset(
            name = "SubDL Subtitles",
            category = "Subtitles",
            description = "Community SubDL subtitle provider with extensive Arabic & anime subtitle archives.",
            descriptionAr = "إضافة SubDL الشهيرة للترجمات العربية الاحترافية ومسلسلات الأنمي والأفلام الحديثة.",
            manifestUrl = SUBDL_MANIFEST_URL,
            configureUrl = "https://subdl.strem.top"
        ),
        AddonPreset(
            name = "SubSource Subtitles",
            category = "Subtitles",
            description = "SubSource subtitle provider (successor to Subscene) rich in Arabic releases.",
            descriptionAr = "بديل Subscene الأقوى للترجمات العربية الاحترافية المتوافقة مع نسخ WEB-DL و BluRay.",
            manifestUrl = SUBSOURCE_MANIFEST_URL,
            configureUrl = "https://subsource.strem.bar"
        )
    )

    val testedCatalogAddons = listOf(
        AddonPreset(
            name = "Cinemeta",
            category = "Catalog",
            description = "Official Stremio movies & TV shows catalog and IMDb metadata.",
            descriptionAr = "الكتالوج الرسمي لـ Stremio مع بيانات IMDb والتقييمات وقوائم الحلقات الكاملة.",
            manifestUrl = CINEMETA_MANIFEST_URL,
            configureUrl = CINEMETA_BASE_URL
        ),
        AddonPreset(
            name = "The Movie Database (TMDB)",
            category = "Catalog",
            description = "TMDB trending, top rated, upcoming movies, series, and anime metadata.",
            descriptionAr = "قاعدة بيانات TMDB للأفلام والمسلسلات والأنمي الأكثر رواجاً بتحديث يومي.",
            manifestUrl = TMDB_MANIFEST_URL,
            configureUrl = "https://94c8cb9f702d-tmdb-addon.baby-beamup.club/configure"
        ),
        AddonPreset(
            name = "Anime Kitsu",
            category = "Catalog",
            description = "Comprehensive anime catalog, episodes, and ratings from Kitsu.",
            descriptionAr = "كتالوج أنمي متكامل من Kitsu مع المواسم والحلقات والتقييمات.",
            manifestUrl = "https://anime-kitsu.strem.fun/manifest.json",
            configureUrl = "https://anime-kitsu.strem.fun/"
        ),
        AddonPreset(
            name = "Cyberflix Catalog",
            category = "Catalog",
            description = "Curated catalogs from Netflix, Disney+, Prime, Apple TV+, and Max.",
            descriptionAr = "كتالوجات مجمعة من Netflix و Apple TV+ و Disney+ و HBO Max.",
            manifestUrl = "https://cyberflix.elfhosted.com/manifest.json",
            configureUrl = "https://cyberflix.elfhosted.com/"
        ),
        AddonPreset(
            name = "Streaming Catalogs",
            category = "Catalog",
            description = "Trending catalogs grouped by major streaming networks.",
            descriptionAr = "قوائم الأعمال الرائجة مقسمة حسب منصات البث العالمية.",
            manifestUrl = "https://7a82163c306e-stremio-netflix-catalog-addon.baby-beamup.club/manifest.json",
            configureUrl = "https://7a82163c306e-stremio-netflix-catalog-addon.baby-beamup.club/configure"
        )
    )

    val subtitleLanguages = listOf(
        "ara" to "العربية (Arabic)",
        "eng" to "الإنجليزية (English)",
        "fra" to "الفرنسية (French)",
        "spa" to "الإسبانية (Spanish)",
        "deu" to "الألمانية (German)",
        "por" to "البرتغالية (Portuguese)",
        "ita" to "الإيطالية (Italian)",
        "jpn" to "اليابانية (Japanese)",
        "kor" to "الكورية (Korean)",
        "tur" to "التركية (Turkish)"
    )

    fun normalizeSubtitleLangCode(raw: String): String {
        val clean = raw.trim().lowercase()
        if (clean == "ar" || clean == "ara" || clean == "arb" || clean == "arabic" ||
            clean.startsWith("ar-") || clean.startsWith("ar_") || clean.startsWith("ara") ||
            clean.contains("arabic") || clean.contains("عرب")
        ) {
            return "ara"
        }
        return when (clean) {
            "en", "eng", "english" -> "eng"
            "fr", "fre", "fra", "french" -> "fra"
            "es", "spa", "spanish" -> "spa"
            "de", "ger", "deu", "german" -> "deu"
            "pt", "por", "pob", "portuguese" -> "por"
            "it", "ita", "italian" -> "ita"
            "ja", "jpn", "japanese" -> "jpn"
            "ko", "kor", "korean" -> "kor"
            "tr", "tur", "turkish" -> "tur"
            else -> clean
        }
    }

    fun subtitleLanguageDisplayName(code: String): String {
        val norm = normalizeSubtitleLangCode(code)
        return subtitleLanguages.firstOrNull { it.first == norm }?.second
            ?: norm.uppercase()
    }
}
