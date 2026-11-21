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
        versionCode = 200
        versionName = "2.0.0"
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
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.common)

    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.android.arm64)
    implementation(libs.libtorrent4j.android.arm)
    implementation(libs.libtorrent4j.android.x8664)
    implementation(libs.libtorrent4j.android.x86)

    debugImplementation(libs.androidx.ui.tooling)
}

val copySignedApkToRepo by tasks.registering {
    doLast {
        val builtApk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk").get().asFile
        if (!builtApk.exists()) {
            throw GradleException("Built APK not found at: ${builtApk.absolutePath}")
        }
        val targetDir = rootProject.file("app-apk")
        targetDir.mkdirs()
        // Remove any stale APK/ZIP files so only the latest full build exists in app-apk/
        targetDir.listFiles()?.filter {
            it.extension.equals("apk", ignoreCase = true) || it.extension.equals("zip", ignoreCase = true)
        }?.forEach { it.delete() }

        // Zip the 100% full, untouched universal signed APK with maximum DEFLATE compression
        // so it stays comfortably under GitHub's 50 MB file limit while keeping the inner APK complete!
        val destZip = File(targetDir, "Streamer-v2.0.0-full-signed.zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(destZip))).use { zos ->
            zos.setLevel(Deflater.BEST_COMPRESSION)
            zos.putNextEntry(ZipEntry("Streamer-v2.0.0-signed.apk"))
            builtApk.inputStream().use { input -> input.copyTo(zos) }
            zos.closeEntry()
        }

        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(builtApk.readBytes()).joinToString("") { b -> "%02x".format(b) }
        val fullApkMb = String.format(Locale.US, "%.2f", builtApk.length() / (1024.0 * 1024.0))
        val zipMb = String.format(Locale.US, "%.2f", destZip.length() / (1024.0 * 1024.0))
        println("FULL_APK_ZIPPED: ${destZip.name} | Inner Full APK: ${fullApkMb} MB | Zipped Size: ${zipMb} MB | Inner SHA256: $digest")
    }
}

tasks.matching { it.name == "assembleDebug" || it.name == "packageDebug" }.configureEach {
    finalizedBy(copySignedApkToRepo)
}

