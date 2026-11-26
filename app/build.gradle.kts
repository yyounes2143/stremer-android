import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.streamer.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aistudio.streamer.ynkzpv"
        minSdk = 26
        targetSdk = 36
        versionCode = 440
        versionName = "4.4.0"
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debugConfig")
        }
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += "lib/*/libc++_shared.so"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.window.size)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.common)
    implementation(libs.jellyfin.media3.ffmpeg.decoder)
    implementation(libs.mpv.android.lib)

    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.android.arm64)
    implementation(libs.libtorrent4j.android.arm)
    implementation(libs.libtorrent4j.android.x8664)
    implementation(libs.libtorrent4j.android.x86)
    implementation(files("libs/webtor-engine.aar"))

    debugImplementation(libs.androidx.ui.tooling)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

val copySignedApkToRepo by tasks.registering {
    doLast {
        val builtApk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk").get().asFile
        if (!builtApk.exists()) {
            throw GradleException("Built APK not found at: ${builtApk.absolutePath}")
        }
        val versionTag = "v4.4.0"

        // A) Export full uncompressed signed APK directly into app-apk-full/ for direct AI Studio download
        val fullDir = rootProject.file("app-apk-full")
        fullDir.mkdirs()
        fullDir.listFiles()?.forEach { it.delete() }
        val fullApkDest = File(fullDir, "Streamer-${versionTag}-signed.apk")
        builtApk.copyTo(fullApkDest, overwrite = true)

        // B) Export 9 MB split ZIP parts into app-apk/ so GitHub push always includes every chunk
        val targetDir = rootProject.file("app-apk")
        targetDir.mkdirs()
        targetDir.listFiles()?.forEach { it.delete() }

        // 1) Compress the 100% full, untouched 4-ABI signed APK into a temp ZIP (level 9)
        val tempZip = File(temporaryDir, "Streamer-${versionTag}-full-signed.zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(tempZip))).use { zos ->
            zos.setLevel(Deflater.BEST_COMPRESSION)
            zos.putNextEntry(ZipEntry("Streamer-${versionTag}-signed.apk"))
            builtApk.inputStream().use { input -> input.copyTo(zos) }
            zos.closeEntry()
        }

        // 2) Split the ZIP into ~9 MB parts (.zip.001, .zip.002, ...) so every file is well under
        //    AI Studio & GitHub per-file upload limits while preserving the 100% full APK!
        val chunkSizeBytes = 9 * 1024 * 1024 // 9 MB per part
        val buffer = ByteArray(64 * 1024)
        var partIndex = 1
        tempZip.inputStream().use { input ->
            var remainingInChunk = chunkSizeBytes
            var currentFile = File(targetDir, String.format(Locale.US, "Streamer-${versionTag}-full-signed.zip.%03d", partIndex))
            var out = BufferedOutputStream(FileOutputStream(currentFile))
            try {
                while (true) {
                    val toRead = minOf(buffer.size, remainingInChunk)
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    remainingInChunk -= read
                    if (remainingInChunk == 0) {
                        out.close()
                        partIndex++
                        remainingInChunk = chunkSizeBytes
                        currentFile = File(targetDir, String.format(Locale.US, "Streamer-${versionTag}-full-signed.zip.%03d", partIndex))
                        out = BufferedOutputStream(FileOutputStream(currentFile))
                    }
                }
            } finally {
                out.close()
                if (currentFile.exists() && currentFile.length() == 0L) {
                    currentFile.delete()
                    partIndex--
                }
            }
        }
        tempZip.delete()

        val fullApkMb = String.format(Locale.US, "%.2f", builtApk.length() / (1024.0 * 1024.0))
        File(targetDir, "README-INSTALL.txt").writeText(
            """
            Streamer Android $versionTag (النسخة الكاملة $fullApkMb MB)
            ================================================
            الجديد في هذا التحديث ($versionTag) — تسريع التنزيل التوربو + ميزات التنزيل الذكي:
            - تسريع بداية التنزيل وصعود التدفق: حفظ جدول DHT بين الجلسات، سباق جلب .torrent عبر HTTPS بالتوازي مع بدء الجلسة، رفع الخيوط الأولية للـ HTTP المتعدد إلى 8 مع إيقاظ فوري وتجاوز قفل الاختناق المؤقت، وتوحيد فحص Range لطلب واحد.
            - المشاهدة أثناء التنزيل (مشاهدة الآن ▶): تشغيل الجزء الذي تم تنزيله فوراً داخل المشغّل بينما يواصل التطبيق التنزيل مع إعطاء أولوية للقطع القادمة أمام موضع المشاهدة (للتورنت و HTTP معاً دون تحميل مزدوج).
            - وضع التركيز السريع (تركيز 🚀): توجيه كامل أولوية الشبكة وسرعة الحزمة المشتركة نحو حلقة أو فيلم واحد محدد لإكماله بأسرع وقت أثناء تنزيل مجموعة حلقات.
            - مشاركة رابط التنزيل (مشاركة 🔗): مشاركة الرابط المباشر أو رابط Magnet غني بالتراكرز لأي تنزيل جارٍ أو متوقف أو في الانتظار لفتحه أو تنزيله في أي مكان آخر.
            - بالإضافة إلى محرك Webtor-Core المدمج (المستوى 2) وترقية libtorrent4j و MPV من v4.3.0.

            ملاحظة: النسخة الكاملة غير المضغوطة موجودة أيضاً في مجلد app-apk-full/Streamer-${versionTag}-signed.apk عند تنزيل المشروع مباشرة من AI Studio.

            طريقة فك الضغط والتثبيت من GitHub (بخطوتين):
            1. حمّل جميع الأجزاء ($partIndex ملفات: .zip.001 إلى .zip.${String.format(Locale.US, "%03d", partIndex)}) وضعها في نفس المجلد على هاتفك.
            2. افتح تطبيق ZArchiver، اضغط على الملف الأول فقط:
               Streamer-${versionTag}-full-signed.zip.001
               ثم اختر "استخراج هنا / Extract here" ليخرج لك الملف الكامل:
               Streamer-${versionTag}-signed.apk
               وثبّته مباشرة!
            """.trimIndent()
        )

        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(builtApk.readBytes()).joinToString("") { b -> "%02x".format(b) }
        println("FULL_APK_EXPORT_READY: $partIndex parts in app-apk/ + uncompressed APK in app-apk-full/Streamer-${versionTag}-signed.apk (${fullApkMb} MB) | SHA256: $digest")
    }
}

tasks.matching { it.name == "assembleDebug" || it.name == "packageDebug" }.configureEach {
    finalizedBy(copySignedApkToRepo)
}

