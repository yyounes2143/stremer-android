# التقرير النهائي: تشخيص بطء البث في Streamer Android ومقارنة دمج TorrServer و rqbit

**التاريخ:** 25 نوفمبر 2026  
**المستودع المُحلَّل:** [`yyounes2143/stremer-android`](https://github.com/yyounes2143/stremer-android/tree/main) (الإصدار `3.1.0`، `targetSdk = 36`، `minSdk = 26`)

## 1. الخلاصة التنفيذية

* **هل يمكن دمج `TorrServer` و `rqbit` معاً في تطبيق واحد؟** **نعم**، ولكن عبر **معمارية موجّه محركات موحّد (`TorrentBackend` Router)** بحيث يعمل **محرك واحد فقط في اللحظة** لكل مهمة، وليس تشغيلهما بالتوازي على نفس ملف التورنت (لأن تشغيلهما معاً يضاعف استهلاك الذاكرة والاتصالات ويشتت سرعة الإنترنت).
* **كيف تستفيد من الجمع بينهما؟** يغطي كل محرك نقطة ضعف الآخر:
  * **[TorrServer MatriX.151](https://github.com/YouROK/TorrServer/releases)** (أو نواة `anacrolix/torrent` عبر **[rivulet-engine](https://github.com/rivulet-kodi/rivulet-engine)**): الأسرع بفارق ساحق في **البث المباشر على التورنت البطيء والمتوسط والتقديم (`Seeking`)** بفضل `ResponsiveMode=true` والتخزين في الـ RAM (`0.57` ثانية لأول بايت و`2.07` ثانية لأول 512 KB على 300 KB/s)، ودون استهلاك ذاكرة التخزين الداخلية (eMMC/UFS).
  * **[rqbit v9.1.0](https://github.com/ikatson/rqbit/releases)** (`librqbit` بلغة Rust): الأسرع في **التورنت السريع** (`0.16` ثانية) والأخف استهلاكاً للذاكرة (`16 MB RAM` مقابل `~60 MB` لـ TorrServer)، مما يجعله مثالياً **للأجهزة ضعيفة الذاكرة (2–3 GB RAM)** و**للتحميل الكامل في الخلفية** (`DownloadManagerEngine.kt`).
  * **محركك الحالي المُصلَح (`libtorrent4j` أو الترقية إلى [frostwire-jlibtorrent 2.1.2.1](https://github.com/frostwire/frostwire-jlibtorrent/releases)):** يعمل كمحرك افتراضي مدمج جاهز للعمل على `targetSdk = 36` بدون تعقيدات تراخيص أو حظر `exec()`.

## 2. تشخيص أسباب البطء وفشل التشغيل في الكود الحالي

أظهر فحص الشيفرة المصدرية في `TorrentStreamingEngine.kt` و`PlayerScreen.kt` و`StreamerMpvEngine.kt` و`app/build.gradle.kts` خمسة أسباب مباشرة للبطء وفشل بدء التشغيل في التورنت البطيء:

| # | المشكلة وموقعها في الكود | الأثر الفعلي المُثبَت | الحل المباشر |
| :--- | :--- | :--- | :--- |
| **1** | تعارض `TorrentFlags.DEFAULT_DONT_DOWNLOAD` مع `prioritizeFiles` ثم `prioritizePieces` + `SEQUENTIAL_DOWNLOAD` (`TorrentStreamingEngine.kt` أسطر `346`، `1140`، `1158`، `1160`) | في اختبارنا على `libtorrent 2.x`، هدر المحرك **2.42 MB** على قطع عشوائية قبل اكتمال `Piece 0` (1 MB)، فتأخر البث حتى انتهاء المهلة (`35s`) حتى على تورنت سريع! | حذف `prioritizeFiles` قبل `prioritizePieces`، وحذف `SEQUENTIAL_DOWNLOAD` عند استخدام `setPieceDeadline(0)`. |
| **2** | جدار التخزين المؤقت المزدوج (`TorrentStreamingEngine.kt:1193-1244`، `PlayerScreen.kt:829-836`، `StreamerMpvEngine.kt:138-141`) | ينتظر اكتمال **1 إلى 3 قطع كاملة** (`2.2–12 MB`) + القطعة الأخيرة `lastPiece` + كتابتها على القرص، ثم يبدأ ExoPlayer (`2000ms`) أو MPV (`cache-pause-initial=yes`) بتخزين ثانٍ. | إصدار `Ready` فور جاهزية **القطعة `0` فقط**، وتخفيض `bufferForPlaybackMs` في ExoPlayer إلى `1000–1500ms` وإلغاء `cache-pause-initial` في MPV. |
| **3** | مهل زمنية قاسية (`TorrentStreamingEngine.kt:1373-1376`): `piece_timeout=6`، `request_timeout=8`، `peer_timeout=15` | تطرد الأقران البطيئين قبل إكمال قطعة بحجم `2–4 MB`، فيفشل التورنت البطيء في البدء أصلاً. | رفع المهل إلى `piece_timeout=20`، `request_timeout=20`، `peer_timeout=45`، `peer_connect_timeout=10`. |
| **4** | تسخين وهمي في `warmPool` (`TorrentStreamingEngine.kt:236`) | استدعاء `handle.pause()` يقطع كل اتصالات الأقران (TCP/uTP) فعلياً، فيبدأ الاتصال من الصفر عند الضغط على تشغيل. | استبدال `handle.pause()` بضبط أولوية القطع على `Priority.IGNORE` مع إبقاء الاتصال بالأقران نشطاً بدون تحميل. |
| **5** | 5 تراكرز ميتة في `PUBLIC_TRACKERS` (`TorrentStreamingEngine.kt:1762-1778`) | 4 تراكرز بدون DNS (`moeking`، `tiny-vps`، `tamersunion`، `gbitt`) والتراكر الوحيد عبر HTTP (`openbittorrent`) لا يستجيب (**0 تراكر HTTP/HTTPS شغّال**). | إزالة التراكرز الميتة وإضافة تراكرز HTTP/HTTPS حيّة مثل `http://tracker.opentrackr.org:1337/announce`. |

## 3. نتائج الاختبار العملي في بيئة الاختبار

### منهجية الاختبار
نظراً لأن جدار الحماية في بيئة الاختبار يحجب حركة BitTorrent الخارجية (يسمح بـ HTTP/HTTPS فقط)، تم بناء **شبكة BitTorrent محلية حقيقية** على `127.0.0.1` / `127.0.0.2` (تراكر HTTP فعلي + 3 سيدرز `libtorrent` بقيود سرعة فعلية عبر `ignore_limits_on_local_network=False`) لاختبار النسخ الرسمية من **[rqbit v9.1.0](https://github.com/ikatson/rqbit/releases)** و**[TorrServer MatriX.151](https://github.com/YouROK/TorrServer/releases)** مقابل منطق التطبيق الحالي ومنطق `libtorrent` المُحسَّن على 3 ملفات فيديو حقيقية (25 MB لكل منها):
* **سريع (`fast_1080p_mkv`):** قطع `1 MB`، سرعة السيدر `5 MB/s`.
* **متوسط بـ `moov` في النهاية (`tail_moov_mp4`):** قطع `2 MB`، سرعة السيدر `1.2 MB/s`.
* **بطيء (`slow_movie_mkv`):** قطع `2 MB`، سرعة السيدر `300 KB/s`.

### جدول النتائج المُقاسة

| المحرك | سريع 5 MB/s (البيانات / أول 512 KB) | متوسط MP4 1.2 MB/s (أول 512 KB / نهاية 256 KB) | بطيء 300 KB/s (أول بايت / أول 512 KB) | التقديم 50% على البطيء | استهلاك RAM |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **تطبيقك الحالي (`libtorrent4j`)** | `1.76s` / فشل المهلة `35.02s` | فشل المهلة `35.01s` / `25.03s` | فشل المهلة `35.02s` / `35.02s` | `7.53s` | `41.1–49.4 MB` |
| **`libtorrent` بعد الإصلاح** | `0.52s` / `0.88s` | `5.55s` / **`0.00s`** (مسبقاً) | `7.57s` / `7.57s` | `10.50s` | `52.0–74.1 MB` |
| **`rqbit v9.1.0`** | **`0.01s`** / **`0.16s`** | `1.54s` / `5.50s` | `7.58s` / `7.58s` | `27.51s` | **`15.8–16.0 MB`** |
| **`TorrServer MatriX.151` (افتراضي `Preload=50`)** | `0.08s` / `0.57s` | `0.53s` / `6.50s` | `0.57s` / `2.57s` | **`8.00s`** | `58.6–63.5 MB` |
| **`TorrServer MatriX.151` (مضبوط `Preload=5`)** | `0.08s` / `0.35s` | **`0.55s`** / **`2.49s`** | **`0.57s`** / **`2.07s`** | **`8.00s`** | `57.2–66.4 MB` |

### تفسير الفروقات التقنية
* **تفوّق `TorrServer` على البطيء:** يفعّل [`ResponsiveMode = true`](https://github.com/YouROK/TorrServer/blob/master/server/settings/btsets.go)، مما يسمح بإرسال البايتات فور وصول البلوكات (16 KB) إلى الـ RAM دون انتظار اكتمال القطعة الكاملة (2 MB تستغرق ~6.8 ثانية على `300 KB/s`) وكتابتها على القرص.
* **ميزة وحدود `rqbit`:** خفيف جداً على الذاكرة (`~16 MB`) وفائق السرعة مع السيدرز السريعة (`0.16s`)، لكنه ينتظر اكتمال القطعة الكاملة قبل البث، وبسبب طبيعته المتسلسلة الصارمة ([ikatson/rqbit](https://github.com/ikatson/rqbit)) تأخّر التقديم على البطيء إلى `27.51s`.
* **إصلاح `libtorrent`:** أزال التعطّل الكامل (`35s` -> `0.88s` في السريع)، وحقق تقديماً أسرع من `rqbit` على البطيء (`10.5s` مقابل `27.51s`) بفضل `clearPieceDeadlines()` + `setPieceDeadline(0)`.

## 4. كيف تدمج `TorrServer` و `rqbit` معاً في تطبيقك وتستفيد منهما؟

### المعمارية المقترحة: واجهة موحّدة (`TorrentEngineBackend`)
بدلاً من ربط `PlayerScreen.kt` و`DownloadManagerEngine.kt` مباشرة بـ `TorrentStreamingEngine`، أنشئ واجهة Kotlin موحّدة تطبّقها المحركات الثلاثة، بحيث يُعيد كل محرك رابط بث محلي `http://127.0.0.1:<port>/...` متوافق مع **ExoPlayer (Media3)** و**MPV**:

```kotlin
interface TorrentEngineBackend {
    val id: String // "torrserver", "rqbit", "libtorrent"
    suspend fun isAvailable(): Boolean
    suspend fun startStream(magnet: String, fileIdx: Int?): Result<StreamHandle>
    suspend fun stopStream()
}
```

### مصفوفة التوجيه الذكي (كيف تستفيد من المحركين معاً)

| السيناريو داخل تطبيقك | المحرك الأنسب للتوجيه التلقائي | السبب العملي من نتائج الاختبار |
| :--- | :--- | :--- |
| **مشاهدة مباشرة (تورنت بطيء أو متوسط أو ملفات 4K/MP4)** | **TorrServer** (عبر `TorrServe` المحلي أو `rivulet-engine` `.so`) | أسرع فتح (`0.57–2.07s`)، تقديم سريع (`8.0s`)، وحفظ عمر ذاكرة الهاتف (`UseDisk=false`). |
| **أجهزة ضعيفة الذاكرة (RAM أقل من 3 GB) أو Android TV منخفض المواصفات** | **`rqbit` (`librqbit`)** | يستهلك `~16 MB RAM` فقط مقارنة بـ `~60 MB` في TorrServer (يتجنب قتل التطبيق عبر OOM). |
| **التحميل الكامل للمشاهدة لاحقاً (`DownloadManagerEngine.kt`)** | **`rqbit` (`librqbit`)** أو **`frostwire-jlibtorrent`** | `TorrServer` مصمم للبث في الـ RAM لا للتحميل الدائم على القرص؛ `rqbit` ممتاز للكتابة المتوازية (`pwritev`) والخفيفة. |
| **الوضع الافتراضي بدون تثبيت أي تطبيق خارجي** | **`libtorrent` المُصلَح** (أو **[frostwire-jlibtorrent 2.1.2.1](https://github.com/frostwire/frostwire-jlibtorrent/releases)**) | يعمل فوراً داخل APK واحد ومتوافق مع `targetSdk 36` وصفحات **16 KB**. |

### قواعد ذهبية عند الدمج (ما يجب تجنّبه)
1. **لا تشغّل المحركين معاً على نفس التورنت:** أوقف المحرك غير النشط تماماً (أو أفرغ الكاش) قبل تشغيل الآخر، حتى لا تتضارب المنافذ أو تتوزع سرعة الإنترنت والذاكرة بينهما.
2. **انتبه لحظر `exec()` على أندرويد 10+ (`targetSdk = 36`):**
   * لا يمكنك تشغيل ملف `TorrServer-android-arm64` أو `rqbit` التنفيذي بـ `ProcessBuilder` داخل تطبيقك (`targetSdk 36`) بسبب سياسة SELinux W^X ([rivulet-engine PLATFORMS.md](https://github.com/rivulet-kodi/rivulet-engine/blob/main/docs/PLATFORMS.md))؛ لهذا لا يزال [TorrServe على F-Droid](https://apt.izzysoft.de/fdroid/index/apk/ru.yourok.torrserve?repo=main) يستهدف `targetSdk 28`.
   * **الحل المتوافق مع `targetSdk 36` لدمج TorrServer:** إما **الربط عبر HTTP المحلي** (`http://127.0.0.1:8090/stream/...`) مع تطبيق `TorrServe` المثبّت اختيارياً على جهاز المستخدم (أسهل حل، صفر زيادة في حجم APK، ويتجنّب الربط المباشر مع رخصة **GPL-3.0**)، أو دمج نواة `anacrolix/torrent` كمكتبة `.so` عبر `-buildmode=c-shared` كما يفعل **[rivulet-engine](https://github.com/rivulet-kodi/rivulet-engine)** (`dlopen()`).
   * **الحل المتوافق مع `targetSdk 36` لدمج `rqbit`:** بناء **`librqbit`** عبر `cargo-ndk` + JNI أو UniFFI كما في مشروعي **[FluxDown](https://github.com/zerx-lab/FluxDown)** و**[neotorrent](https://github.com/lodev09/neotorrent)** مع محاذاة **16 KB page size** (NDK r28+).
3. **حجم الـ APK:** تطبيقك حالياً يجمع 4 معماريات (`arm64`، `arm`، `x86_64`، `x86`) في APK واحد. إذا أضفت مكتبتي `.so` (Rust + Go) بجانب `libtorrent4j` و`mpv`، سيتضخم الحجم كثيراً — استخدم **ABI Splits** أو **Android App Bundle (`.aab`)** لإصدار نسخة خفيفة لكل معمارية.

## 5. خارطة طريق التنفيذ الموصى بها

1. **المرحلة 1 (الأعلى عائداً — فورية):** طبّق الإصلاحات الـ 5 على `TorrentStreamingEngine.kt` و`PlayerScreen.kt` و`StreamerMpvEngine.kt`، وفكّر بالترقية من `libtorrent4j` إلى **[frostwire-jlibtorrent 2.1.2.1](https://github.com/frostwire/frostwire-jlibtorrent/releases)** (توافق 16 KB + WebTorrent + نقل JNI أسرع).
2. **المرحلة 2 (إضافة TorrServer بدون تضخيم الـ APK):** أنشئ واجهة `TorrentEngineBackend` وأضف خيار **«تفعيل خادم TorrServe المحلي (`127.0.0.1:8090`)»** في `SettingsScreen.kt` مع فحص تلقائي لـ `/echo` والرجوع التلقائي لمحرك `libtorrent` إذا لم يكن TorrServe شغّالاً.
3. **المرحلة 3 (دمج محلي كامل اختياري):** إذا أردت الاستغناء التام عن أي تطبيق خارجي والحصول على سرعة `TorrServer` + خفّة `rqbit` داخل التطبيق نفسه، ادمج **`librivulet-engine.so`** للبث المباشر و**`librqbit`** (عبر `cargo-ndk`) للتحميلات والأجهزة ضعيفة الذاكرة مع تفعيل ABI Splits.
