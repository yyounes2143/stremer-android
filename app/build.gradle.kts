import java.io.FileInputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale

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
        versionCode = 520
        versionName = "5.2.0"
    }

    val customDebugKeystore = file("${rootDir}/debug.keystore")
    val hasCustomDebugKeystore = customDebugKeystore.exists()

    signingConfigs {
        if (hasCustomDebugKeystore) {
            create("debugConfig") {
                storeFile = customDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        val activeSigningConfig = if (hasCustomDebugKeystore) {
            signingConfigs.getByName("debugConfig")
        } else {
            signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = activeSigningConfig
        }
        debug {
            signingConfig = activeSigningConfig
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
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
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/BCKEY.DSA",
                "META-INF/BCKEY.SF"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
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
    implementation(libs.androidx.profileinstaller)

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

    // Cloud / LAN NAS Storage (SMB2/3 + FTP)
    implementation(libs.smbj) {
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15on")
    }
    implementation(libs.slf4j.nop)
    implementation(libs.commons.net)

    debugImplementation(libs.androidx.ui.tooling)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
}

val copySignedApkToRepo by tasks.registering {
    doLast {
        val apkDir = layout.buildDirectory.dir("outputs/apk/debug").get().asFile
        val builtApk = listOf("app-universal-debug.apk", "app-debug.apk")
            .map { File(apkDir, it) }
            .firstOrNull { it.exists() }
        if (builtApk == null) {
            println("FULL_APK_EXPORT_SKIPPED: no debug APK found in ${apkDir.absolutePath}")
            return@doLast
        }
        val versionTag = "v5.2.0"

        // Export full signed APK directly into app-apk-full/ for direct download
        val fullDir = rootProject.file("app-apk-full")
        fullDir.mkdirs()
        fullDir.listFiles()?.forEach { it.delete() }
        val fullApkDest = File(fullDir, "Streamer-${versionTag}-signed.apk")
        builtApk.copyTo(fullApkDest, overwrite = true)

        val fullApkMb = String.format(Locale.US, "%.2f", builtApk.length() / (1024.0 * 1024.0))
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        DigestInputStream(FileInputStream(builtApk), md).use { stream ->
            while (stream.read(buffer) != -1) {
                // Stream APK bytes through SHA-256 without loading the entire file into heap
            }
        }
        val digest = md.digest().joinToString("") { b -> "%02x".format(b) }
        println("FULL_APK_EXPORT_READY: app-apk-full/Streamer-${versionTag}-signed.apk (${fullApkMb} MB) | SHA256: $digest")
    }
}

tasks.matching { it.name == "assembleDebug" || it.name == "packageDebug" }.configureEach {
    finalizedBy(copySignedApkToRepo)
}
