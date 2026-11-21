package com.streamer.android.ui.i18n

import androidx.compose.runtime.staticCompositionLocalOf
import com.streamer.android.data.model.ResolverProvider

data class AppStrings(
    val isArabic: Boolean,
    val brandName: String,
    val navHome: String,
    val navDiscover: String,
    val navLibrary: String,
    val navSettings: String,

    // Common
    val back: String,
    val close: String,
    val retry: String,
    val clear: String,
    val show: String,
    val hide: String,
    val active: String,
    val installed: String,
    val quickInstall: String,
    val configure: String,
    val movieBadge: String,
    val seriesBadge: String,
    val movieLabel: String,
    val seriesLabel: String,

    // Home
    val addonsCountBadge: (Int) -> String,
    val streamNow: String,
    val details: String,
    val heroSubtitleFallback: String,
    val continueWatching: String,
    val continueWatchingSub: String,
    val loadingCatalogs: String,
    val catalogLoadError: String,
    val stremioAddonsBtn: String,

    // Discover
    val globalSearchTitle: String,
    val globalSearchSubtitle: String,
    val searchPlaceholder: String,
    val filterAll: String,
    val filterMovies: String,
    val filterSeries: String,
    val discoverEmptyTitle: String,
    val discoverEmptyDesc: String,
    val noResultsFor: (String) -> String,

    // Library
    val libraryTitle: String,
    val librarySubtitle: String,
    val tabFavorites: String,
    val tabHistory: String,
    val tabTrakt: String,
    val noFavoritesTitle: String,
    val noFavoritesDesc: String,
    val emptyHistoryTitle: String,
    val emptyHistoryDesc: String,
    val clearHistory: String,
    val resumeAtMinutes: (Long) -> String,
    val syncTraktWatchlist: String,

    // Media Detail & Streams
    val findStreams: String,
    val episodes: String,
    val seasonLabel: (Int) -> String,
    val castPrefix: (String) -> String,
    val availableStreams: String,
    val subtitlesCount: (Int) -> String,
    val queryingStreams: String,
    val noStreamingAddonsTitle: String,
    val noStreamingAddonsDesc: String,
    val configureStremioAddons: String,
    val play: String,
    val externalPlayerBtn: String,
    val debridCachedBadge: String,
    val addToFavoritesDesc: String,
    val removeFromFavoritesDesc: String,

    // Player
    val playbackIssue: String,
    val openInExternalPlayer: String,
    val subtitlesBtn: (Int) -> String,
    val noSubtitlesReturned: String,
    val off: String,
    val playbackSpeed: String,
    val activeSuffix: String,
    val aspectFit: String,
    val aspectZoom: String,
    val aspectFill: String,

    // Stremio Addons
    val stremioAddonsTitle: String,
    val addAddonUrlTitle: String,
    val addAddonUrlDesc: String,
    val addBtn: String,
    val browseCatalogBtn: String,
    val installedAddonsHeader: (Int) -> String,
    val testedStreamingAddons: String,
    val testedCatalogAddons: String,

    // Universal Resolvers
    val universalResolversTitle: String,
    val verifyAndSave: String,
    val hideGuide: String,
    val howToGetKey: String,
    val apiKeyLabel: (String) -> String,
    val openProviderPortal: (String) -> String,

    // Settings
    val settingsTitle: String,
    val settingsSubtitle: String,
    val addonsSummary: (Int, Int) -> String,
    val universalResolversRow: String,
    val resolversActiveSummary: (Int) -> String,
    val resolversDefaultSummary: String,
    val traktIntegration: String,
    val traktConnectedAs: (String) -> String,
    val traktDefaultSummary: String,
    val preferredSubtitleLang: String,
    val appLanguageTitle: String,
    val preferExternalPlayerTitle: String,
    val preferExternalPlayerDesc: String,
    val autoPlayNextTitle: String,
    val autoPlayNextDesc: String,
    val diagnosticsVersion: String,
    val userIdentifier: String,
    val generating: String,
    val userIdCopied: String,
    val traktDialogDesc: String,
    val traktUsernameLabel: String,
    val traktClientIdLabel: String,
    val traktTokenLabel: String,
    val saveAndSync: String
)

val ArabicStrings = AppStrings(
    isArabic = true,
    brandName = "ستريمر",
    navHome = "الرئيسية",
    navDiscover = "استكشاف",
    navLibrary = "المكتبة",
    navSettings = "الإعدادات",

    back = "رجوع",
    close = "إغلاق",
    retry = "إعادة المحاولة",
    clear = "مسح",
    show = "إظهار",
    hide = "إخفاء",
    active = "نشط",
    installed = "مثبّت",
    quickInstall = "تثبيت سريع",
    configure = "إعداد",
    movieBadge = "فيلم",
    seriesBadge = "مسلسل",
    movieLabel = "فيلم",
    seriesLabel = "مسلسل",

    addonsCountBadge = { count -> "$count إضافات" },
    streamNow = "شاهد الآن",
    details = "التفاصيل",
    heroSubtitleFallback = "أفلام ومسلسلات وإضافات Stremio والمحللات الشاملة",
    continueWatching = "متابعة المشاهدة",
    continueWatchingSub = "أكمل من حيث توقفت",
    loadingCatalogs = "جاري تحميل قوائم Stremio…",
    catalogLoadError = "تعذر الوصول إلى إضافات الكتالوج. تحقق من الاتصال أو إدارة الإضافات.",
    stremioAddonsBtn = "إضافات Stremio",

    globalSearchTitle = "البحث الشامل",
    globalSearchSubtitle = "ابحث عبر Cinemeta وجميع إضافات Stremio المثبّتة",
    searchPlaceholder = "ابحث عن أفلام، مسلسلات، أنمي…",
    filterAll = "الكل",
    filterMovies = "أفلام",
    filterSeries = "مسلسلات",
    discoverEmptyTitle = "اكتشف كل شيء",
    discoverEmptyDesc = "اكتب اسم فيلم أو مسلسل للبحث في جميع وحدات وإضافات Stremio النشطة.",
    noResultsFor = { q -> "لا توجد نتائج لـ \"$q\"" },

    libraryTitle = "مكتبتك",
    librarySubtitle = "وصول سريع إلى المفضلة وسجل المشاهدة وTrakt",
    tabFavorites = "المفضلة",
    tabHistory = "السجل",
    tabTrakt = "Trakt",
    noFavoritesTitle = "لا توجد مفضلات بعد",
    noFavoritesDesc = "اضغط على أيقونة القلب في أي فيلم أو مسلسل لحفظه هنا للوصول السريع.",
    emptyHistoryTitle = "سجل المشاهدة فارغ",
    emptyHistoryDesc = "الأفلام والحلقات التي تشاهدها في ستريمر ستظهر هنا لتكملها لاحقاً.",
    clearHistory = "مسح السجل",
    resumeAtMinutes = { mins -> "استئناف من الدقيقة $mins" },
    syncTraktWatchlist = "مزامنة قائمة Trakt",

    findStreams = "البحث عن روابط البث",
    episodes = "الحلقات",
    seasonLabel = { s -> "الموسم $s" },
    castPrefix = { cast -> "طاقم التمثيل: $cast" },
    availableStreams = "روابط البث المتاحة",
    subtitlesCount = { c -> "$c ترجمة" },
    queryingStreams = "جاري البحث في إضافات Stremio والمحللات الشاملة…",
    noStreamingAddonsTitle = "لا توجد إضافات بث مفعّلة",
    noStreamingAddonsDesc = "قم بتثبيت إضافة بث Stremio (مثل Torrentio أو MediaFusion أو Jackettio أو Comet) وأضف مفتاح Debrid في الإعدادات.",
    configureStremioAddons = "إعداد إضافات Stremio",
    play = "تشغيل",
    externalPlayerBtn = "VLC / خارجي",
    debridCachedBadge = "DEBRID+",
    addToFavoritesDesc = "إضافة إلى المفضلة",
    removeFromFavoritesDesc = "إزالة من المفضلة",

    playbackIssue = "مشكلة في التشغيل",
    openInExternalPlayer = "فتح في مشغل خارجي",
    subtitlesBtn = { c -> "الترجمة ($c)" },
    noSubtitlesReturned = "لم تُرجع إضافات الترجمة أي ملفات ترجمة لهذا العنوان.",
    off = "إيقاف",
    playbackSpeed = "سرعة التشغيل",
    activeSuffix = "(نشط)",
    aspectFit = "ملاءمة",
    aspectZoom = "تكبير",
    aspectFill = "ملء الشاشة",

    stremioAddonsTitle = "إضافات Stremio",
    addAddonUrlTitle = "إضافة رابط إضافة Stremio",
    addAddonUrlDesc = "الصق رابط manifest بصيغة HTTPS أو stremio:// لأي إضافة (مثل Torrentio أو Annatar أو Cyberflix).",
    addBtn = "إضافة",
    browseCatalogBtn = "تصفح الإضافات",
    installedAddonsHeader = { c -> "الإضافات المثبّتة ($c)" },
    testedStreamingAddons = "إضافات البث المختبرة",
    testedCatalogAddons = "إضافات الكتالوج المختبرة",

    universalResolversTitle = "المحللات الشاملة (Debrid)",
    verifyAndSave = "تحقق وحفظ",
    hideGuide = "إخفاء الدليل",
    howToGetKey = "كيفية الحصول على المفتاح",
    apiKeyLabel = { name -> "مفتاح API لـ $name" },
    openProviderPortal = { name -> "فتح صفحة API لـ $name" },

    settingsTitle = "الإعدادات",
    settingsSubtitle = "إعداد إضافات Stremio، مفاتيح Debrid، الترجمة وTrakt",
    addonsSummary = { enabled, total -> "$enabled مفعّلة من أصل $total مثبّتة" },
    universalResolversRow = "المحللات الشاملة (Debrid)",
    resolversActiveSummary = { count -> "$count خدمة موثّقة ونشطة" },
    resolversDefaultSummary = "Real-Debrid، AllDebrid، Premiumize، Offcloud…",
    traktIntegration = "ربط حساب Trakt",
    traktConnectedAs = { user -> "متصل بالحساب @$user" },
    traktDefaultSummary = "مزامنة قائمة المشاهدة وسجل الحلقات",
    preferredSubtitleLang = "لغة الترجمة المفضلة",
    appLanguageTitle = "لغة التطبيق",
    preferExternalPlayerTitle = "تفضيل المشغل الخارجي",
    preferExternalPlayerDesc = "تشغيل الروابط عبر VLC أو MX Player أو MPV افتراضياً",
    autoPlayNextTitle = "تشغيل الحلقة التالية تلقائياً",
    autoPlayNextDesc = "الانتقال التلقائي للحلقة التالية في المسلسلات",
    diagnosticsVersion = "التشخيص والإصدار",
    userIdentifier = "معرّف المستخدم",
    generating = "جاري الإنشاء…",
    userIdCopied = "تم نسخ معرّف المستخدم",
    traktDialogDesc = "أدخل اسم مستخدم Trakt ومعرّف العميل Client ID (من trakt.tv/oauth/applications) لمزامنة قائمتك.",
    traktUsernameLabel = "اسم مستخدم Trakt",
    traktClientIdLabel = "Trakt Client ID",
    traktTokenLabel = "رمز OAuth Access Token (اختياري)",
    saveAndSync = "حفظ ومزامنة"
)

val EnglishStrings = AppStrings(
    isArabic = false,
    brandName = "STREAMER",
    navHome = "Home",
    navDiscover = "Discover",
    navLibrary = "Library",
    navSettings = "Settings",

    back = "Back",
    close = "Close",
    retry = "Retry",
    clear = "Clear",
    show = "Show",
    hide = "Hide",
    active = "ACTIVE",
    installed = "Installed",
    quickInstall = "Quick Install",
    configure = "Configure",
    movieBadge = "MOVIE",
    seriesBadge = "SERIES",
    movieLabel = "Movie",
    seriesLabel = "Series",

    addonsCountBadge = { count -> "$count Addons" },
    streamNow = "Stream Now",
    details = "Details",
    heroSubtitleFallback = "Movies, TV Shows, Stremio Addons & Universal Resolvers",
    continueWatching = "Continue Watching",
    continueWatchingSub = "Pick up where you left off",
    loadingCatalogs = "Loading Stremio catalogs…",
    catalogLoadError = "Unable to reach Stremio catalog addons. Check your connection or manage addons in Settings.",
    stremioAddonsBtn = "Stremio Addons",

    globalSearchTitle = "Global Search",
    globalSearchSubtitle = "Search across Cinemeta & all installed Stremio addons",
    searchPlaceholder = "Search movies, TV shows, anime…",
    filterAll = "All",
    filterMovies = "Movies",
    filterSeries = "TV Shows",
    discoverEmptyTitle = "Discover Everything",
    discoverEmptyDesc = "Type a movie or TV series title to query your active Stremio search modules.",
    noResultsFor = { q -> "No results found for \"$q\"" },

    libraryTitle = "Your Library",
    librarySubtitle = "Quick access to favorites, watch history & Trakt",
    tabFavorites = "Favorites",
    tabHistory = "History",
    tabTrakt = "Trakt",
    noFavoritesTitle = "No Favorites Yet",
    noFavoritesDesc = "Tap the heart icon on any movie or TV show to save it here for instant access.",
    emptyHistoryTitle = "Watch History Empty",
    emptyHistoryDesc = "Movies and episodes you stream in Streamer will appear here so you can resume anytime.",
    clearHistory = "Clear History",
    resumeAtMinutes = { mins -> "Resume at ${mins}m" },
    syncTraktWatchlist = "Sync Trakt Watchlist",

    findStreams = "Find Streams",
    episodes = "Episodes",
    seasonLabel = { s -> "Season $s" },
    castPrefix = { cast -> "Cast: $cast" },
    availableStreams = "Available Streams",
    subtitlesCount = { c -> "$c subs" },
    queryingStreams = "Querying Stremio addons & Universal Resolvers…",
    noStreamingAddonsTitle = "No Streaming Addons Enabled",
    noStreamingAddonsDesc = "Install a Stremio streaming addon (such as Torrentio, MediaFusion, Jackettio, or Comet) and configure your Universal Resolver key in Settings.",
    configureStremioAddons = "Configure Stremio Addons",
    play = "Play",
    externalPlayerBtn = "VLC / Ext",
    debridCachedBadge = "DEBRID+",
    addToFavoritesDesc = "Add to Favorites",
    removeFromFavoritesDesc = "Remove from Favorites",

    playbackIssue = "Playback Issue",
    openInExternalPlayer = "Open in External Player",
    subtitlesBtn = { c -> "Subtitles ($c)" },
    noSubtitlesReturned = "No external subtitle tracks returned by subtitle addons for this title.",
    off = "Off",
    playbackSpeed = "Playback Speed",
    activeSuffix = "(Active)",
    aspectFit = "Fit",
    aspectZoom = "Zoom",
    aspectFill = "Fill",

    stremioAddonsTitle = "Stremio Addons",
    addAddonUrlTitle = "Add Stremio Addon URL",
    addAddonUrlDesc = "Paste an HTTPS or stremio:// manifest URL from a configured addon (e.g. Torrentio, Annatar, Cyberflix).",
    addBtn = "Add",
    browseCatalogBtn = "Browse Catalog",
    installedAddonsHeader = { c -> "Installed Addons ($c)" },
    testedStreamingAddons = "Tested Streaming Addons",
    testedCatalogAddons = "Tested Catalog Addons",

    universalResolversTitle = "Universal Resolvers",
    verifyAndSave = "Verify & Save",
    hideGuide = "Hide Guide",
    howToGetKey = "How to get key",
    apiKeyLabel = { name -> "$name API Key" },
    openProviderPortal = { name -> "Open $name API Page" },

    settingsTitle = "Settings",
    settingsSubtitle = "Configure Stremio Addons, Debrid Resolvers, Subtitles & Trakt",
    addonsSummary = { enabled, total -> "$enabled enabled of $total installed" },
    universalResolversRow = "Universal Resolvers (Debrid)",
    resolversActiveSummary = { count -> "$count verified service(s)" },
    resolversDefaultSummary = "Real-Debrid, AllDebrid, Premiumize, Offcloud…",
    traktIntegration = "Trakt Integration",
    traktConnectedAs = { user -> "Connected as @$user" },
    traktDefaultSummary = "Sync watchlist & watched progress",
    preferredSubtitleLang = "Preferred Subtitle Language",
    appLanguageTitle = "App Language",
    preferExternalPlayerTitle = "Prefer External Player",
    preferExternalPlayerDesc = "Launch VLC, MX Player, or MPV by default",
    autoPlayNextTitle = "Auto-Play Next Episode",
    autoPlayNextDesc = "Automatically queue next series episode",
    diagnosticsVersion = "Diagnostics & Version",
    userIdentifier = "User Identifier",
    generating = "Generating…",
    userIdCopied = "User Identifier copied",
    traktDialogDesc = "Enter your Trakt username and API Client ID (from trakt.tv/oauth/applications) to sync your watchlist.",
    traktUsernameLabel = "Trakt Username",
    traktClientIdLabel = "Trakt Client ID",
    traktTokenLabel = "OAuth Access Token (Optional)",
    saveAndSync = "Save & Sync"
)

fun ResolverProvider.localizedTagline(isArabic: Boolean): String {
    if (!isArabic) return tagline
    return when (this) {
        ResolverProvider.REAL_DEBRID -> "فك قيود الروابط والتورنت المخزن بسرعة فائقة"
        ResolverProvider.TORBOX -> "تورنت سحابي سريع جداً مع دعم بث فوري لعدة أجهزة"
        ResolverProvider.ALL_DEBRID -> "محلل فوري متعدد الاستضافات والتورنت المخزن"
        ResolverProvider.PREMIUMIZE -> "تورنت سحابي وUsenet وبث مدعوم بـ VPN"
        ResolverProvider.DEBRID_LINK -> "مسرّع بث Debrid وصندوق بذور سحابي"
        ResolverProvider.OFFCLOUD -> "جلب سحابي عن بُعد وبث فوري"
        ResolverProvider.ORIONOID -> "مجمّع وفهرس روابط البث والبيانات"
        ResolverProvider.EASYNEWS -> "بث فيديو Usenet مباشر عبر HTTP"
    }
}

fun ResolverProvider.localizedSteps(isArabic: Boolean): List<String> {
    if (!isArabic) return setupSteps
    return when (this) {
        ResolverProvider.REAL_DEBRID -> listOf(
            "قم بزيارة real-debrid.com وسجّل الدخول إلى حسابك.",
            "افتح صفحة real-debrid.com/apitoken لعرض مفتاح API الخاص بك.",
            "انسخ المفتاح والصقه بالأسفل ثم اضغط تحقق وحفظ."
        )
        ResolverProvider.TORBOX -> listOf(
            "سجّل الدخول إلى torbox.app وافتح صفحة Settings.",
            "انزل إلى قسم API Key واضغط على Copy لنسخ المفتاح.",
            "الصق المفتاح بالأسفل واضغط تحقق وحفظ لتسريع روابط التورنت."
        )
        ResolverProvider.ALL_DEBRID -> listOf(
            "سجّل الدخول إلى alldebrid.com وانتقل إلى صفحة alldebrid.com/apikeys/.",
            "اضغط على Generate في قسم API Key.",
            "الصق المفتاح بالأسفل وتحقق من الاتصال."
        )
        ResolverProvider.PREMIUMIZE -> listOf(
            "سجّل الدخول في premiumize.me وافتح صفحة الحساب.",
            "انزل إلى قسم API Key وانسخ المفتاح.",
            "الصق المفتاح بالأسفل لتفعيل Premiumize."
        )
        ResolverProvider.DEBRID_LINK -> listOf(
            "قم بزيارة debrid-link.com وافتح إعدادات الحساب.",
            "في قسم Passkey / API اضغط Show لإظهار المفتاح.",
            "الصق المفتاح بالأسفل وتحقق من حالة حسابك."
        )
        ResolverProvider.OFFCLOUD -> listOf(
            "سجّل الدخول إلى offcloud.com وافتح Settings -> Account.",
            "اختر تبويب API Key لعرض المفتاح.",
            "انسخ المفتاح والصقه بالأسفل."
        )
        ResolverProvider.ORIONOID -> listOf(
            "أنشئ حساباً أو سجّل الدخول على orionoid.com.",
            "افتح panel.orionoid.com واضغط Generate تحت قسم API Key.",
            "الصق مفتاح Orionoid بالأسفل."
        )
        ResolverProvider.EASYNEWS -> listOf(
            "أدخل بيانات Easynews بصيغة username:password.",
            "تُستخدم مع إضافات Easynews وروابط Usenet المباشرة."
        )
    }
}

val LocalAppStrings = staticCompositionLocalOf { ArabicStrings }
