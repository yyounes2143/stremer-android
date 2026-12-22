# ==============================================================================
# Streamer Android - ProGuard / R8 Rules (v5.2.0)
# ==============================================================================

# Preserve metadata, annotations, generics, inner classes, and stack trace lines
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep native method names and descriptor classes globally for JNI binding safety
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Preserve enum values()/valueOf(String)
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep Kotlin Metadata for kotlinx.serialization and Navigation Compose reflection
-keep class kotlin.Metadata { *; }

# ==============================================================================
# kotlinx.serialization (models + type-safe Navigation Compose routes)
# ==============================================================================
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}

-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class **$$serializer { *; }
-keep class kotlinx.serialization.KSerializer { *; }
-keep class kotlinx.serialization.SerialName { *; }
-keep class kotlinx.serialization.Serializable { *; }
-keep class kotlinx.serialization.json.** { *; }

# App serialized models and Navigation Compose @Serializable routes
-keep class com.streamer.android.data.model.** { *; }
-keep class com.streamer.android.ui.navigation.** { *; }

# ==============================================================================
# libtorrent4j (C++ SWIG JNI wrappers, directors, enums, alert listeners)
# ==============================================================================
-keep class org.libtorrent4j.** { *; }
-keep interface org.libtorrent4j.** { *; }
-keep class * implements org.libtorrent4j.AlertListener { *; }

# ==============================================================================
# mpv-android-lib (libmpv JNI bridge, event/log observers, MPVNode)
# ==============================================================================
-keep class is.xyz.mpv.** { *; }
-keep interface is.xyz.mpv.** { *; }
-keep class * implements is.xyz.mpv.MPVLib$EventObserver { *; }
-keep class * implements is.xyz.mpv.MPVLib$LogObserver { *; }

# ==============================================================================
# Embedded Webtor-Core Go gomobile AAR (verified from app/libs/webtor-engine.aar)
# Exact packages: com.streamer.android.webtor.webtorengine.* and go.*
# ==============================================================================
-keep class com.streamer.android.webtor.** { *; }
-keep class go.** { *; }
-keep interface go.** { *; }

# ==============================================================================
# Room database, entities, DAOs, and KSP-generated _Impl classes
# ==============================================================================
-keep class androidx.room.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class com.streamer.android.data.local.** { *; }

# ==============================================================================
# NAS / LAN Storage: SMBJ, BouncyCastle, Apache Commons Net (FTP), SLF4J
# ==============================================================================
-keep class com.hierynomus.smbj.** { *; }
-keep class com.hierynomus.mssmb2.** { *; }
-keep class com.hierynomus.asn1.** { *; }
-keep class com.hierynomus.security.** { *; }
-keep class com.hierynomus.protocol.** { *; }
-keep class com.hierynomus.msdtyp.** { *; }
-keep class com.hierynomus.msfscc.** { *; }
-keep class org.bouncycastle.** { *; }
-keep class org.apache.commons.net.** { *; }
-keep class org.slf4j.** { *; }
-keep class * extends java.security.Provider { *; }

# ==============================================================================
# Networking, Imaging & Media3 / Jellyfin FFmpeg decoder
# ==============================================================================
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class coil.** { *; }
-keep class androidx.media3.** { *; }
-keep class org.jellyfin.media3.** { *; }

# ==============================================================================
# Narrow suppressions for optional JVM-only dependencies absent on Android
# ==============================================================================
-dontwarn javax.annotation.**
-dontwarn javax.el.**
-dontwarn java.beans.**
-dontwarn com.sun.**
-dontwarn org.slf4j.impl.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.naming.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.bouncycastle.jsse.**
