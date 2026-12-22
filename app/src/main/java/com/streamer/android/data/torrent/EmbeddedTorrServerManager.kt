package com.streamer.android.data.torrent

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.streamer.android.data.probe.NetworkProfileHelper
import com.streamer.android.webtor.webtorengine.Webtorengine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the lifecycle of the embedded native **Webtor-Core** Go JNI engine (`webtor-engine.aar` ->
 * `libgojni.so` built on `anacrolix/torrent` with Webtor's `SetResponsive`, dynamic `SetReadaheadFunc`,
 * head+tail `Warmup`, 20s `Linger`, parallel HTTPS `.torrent` fast-fetch, and 100% RAM LRU cache).
 *
 * Key properties:
 * - Runs **in-process via JNI** (`dlopen`, zero `ProcessBuilder` / `exec()`), 100% compliant with
 *   Android 10–16 (`targetSdk = 36`) and 16 KB ELF page alignment.
 * - Exposes a private TorrServer-compatible HTTP API on `127.0.0.1:8095`.
 * - Falls back gracefully in <1ms if JNI is unavailable (e.g. JVM unit tests or unsupported 32-bit x86).
 */
class EmbeddedTorrServerManager(
    private val context: Context,
    private val torrServerClient: TorrServerClient,
    val port: Int = DEFAULT_EMBEDDED_PORT
) {
    val baseUrl: String = "http://127.0.0.1:$port"

    private val startMutex = Mutex()
    private val tunedOnce = AtomicBoolean(false)
    @Volatile private var jniUnavailableReason: String? = null
    @Volatile private var lastHealthyStatus: TorrServerStatus? = null
    @Volatile private var lastHealthyAtMs: Long = 0L
    @Volatile private var lastSyncedDnsCsv: String? = null

    fun isProcessAlive(): Boolean {
        if (jniUnavailableReason != null) return false
        return try {
            Webtorengine.isRunning()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Ensures the embedded Webtor-Core JNI server is running, responsive on `/echo`,
     * and tuned for instant RAM streaming. Safe to call concurrently from playback or download.
     */
    suspend fun ensureRunning(applyAutoTune: Boolean = true): TorrServerStatus = withContext(Dispatchers.IO) {
        jniUnavailableReason?.let { reason ->
            return@withContext TorrServerStatus(
                isAvailable = false,
                baseUrl = baseUrl,
                errorMessage = reason
            )
        }

        // Ultra-fast 0ms path: JNI server already running & recently confirmed healthy (skip /echo & DNS JNI!)
        if (isProcessAlive()) {
            val cached = lastHealthyStatus
            if (cached != null && cached.isAvailable && (System.currentTimeMillis() - lastHealthyAtMs) < HEALTH_CACHE_TTL_MS) {
                if (!applyAutoTune || tunedOnce.get()) {
                    return@withContext cached
                }
            }
            val quickProbe = torrServerClient.probeServer(baseUrl)
            if (quickProbe.isAvailable) {
                syncAndroidDnsToGo(force = false)
                val tuned = ensureAutoTunedIfNeeded(applyAutoTune)
                val ready = quickProbe.copy(tunedForInstantStart = tuned)
                lastHealthyStatus = ready
                lastHealthyAtMs = System.currentTimeMillis()
                return@withContext ready
            }
        }

        startMutex.withLock {
            jniUnavailableReason?.let { reason ->
                return@withLock TorrServerStatus(
                    isAvailable = false,
                    baseUrl = baseUrl,
                    errorMessage = reason
                )
            }

            // Double-check after acquiring lock
            if (isProcessAlive()) {
                val recheck = torrServerClient.probeServer(baseUrl)
                if (recheck.isAvailable) {
                    syncAndroidDnsToGo(force = false)
                    val tuned = ensureAutoTunedIfNeeded(applyAutoTune)
                    val ready = recheck.copy(tunedForInstantStart = tuned)
                    lastHealthyStatus = ready
                    lastHealthyAtMs = System.currentTimeMillis()
                    return@withLock ready
                }
            }

            tunedOnce.set(false)
            val dataDir = File(context.cacheDir, "webtor_core_embedded").apply { mkdirs() }

            val startFailure = try {
                syncAndroidDnsToGo(force = true)
                Log.i(TAG, "Starting embedded Webtor-Core JNI engine on $baseUrl (cache=${dataDir.absolutePath})")
                Webtorengine.startServer(port.toLong(), dataDir.absolutePath)
                null
            } catch (ule: UnsatisfiedLinkError) {
                val msg = "مكتبة Webtor-Core الأصلية غير مدعومة على هذه المعمارية: ${ule.message}"
                jniUnavailableReason = msg
                Log.w(TAG, msg, ule)
                msg
            } catch (ncdf: NoClassDefFoundError) {
                val msg = "فئة Webtor-Core JNI غير متوفرة: ${ncdf.message}"
                jniUnavailableReason = msg
                Log.w(TAG, msg, ncdf)
                msg
            } catch (err: Throwable) {
                Log.e(TAG, "Failed to start embedded Webtor-Core engine: ${err.message}", err)
                "تعذر تشغيل محرك Webtor-Core المدمج: ${err.message}"
            }

            if (startFailure != null) {
                return@withLock TorrServerStatus(
                    isAvailable = false,
                    baseUrl = baseUrl,
                    errorMessage = startFailure
                )
            }

            // Poll /echo every 50ms for up to 2.5 seconds until Go HTTP listener confirms readiness
            var lastStatus = TorrServerStatus(
                isAvailable = false,
                baseUrl = baseUrl,
                errorMessage = "جاري تشغيل محرك Webtor-Core المدمج..."
            )
            repeat(50) {
                val probe = torrServerClient.probeServer(baseUrl)
                if (probe.isAvailable) {
                    val tuned = ensureAutoTunedIfNeeded(applyAutoTune)
                    val version = probe.version.ifBlank {
                        try { Webtorengine.engineVersion() } catch (_: Throwable) { "WebtorCore-anacrolix/3.0" }
                    }
                    Log.i(TAG, "Embedded Webtor-Core READY on $baseUrl ($version, ${probe.latencyMs}ms, tuned=$tuned)")
                    val ready = probe.copy(version = version, tunedForInstantStart = tuned)
                    lastHealthyStatus = ready
                    lastHealthyAtMs = System.currentTimeMillis()
                    return@withLock ready
                }
                lastStatus = probe
                delay(50L)
            }

            Log.w(TAG, "Embedded Webtor-Core did not respond in time: ${lastStatus.errorMessage}")
            lastStatus
        }
    }

    private fun syncAndroidDnsToGo(force: Boolean) {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val linkProps = cm.getLinkProperties(cm.activeNetwork) ?: return
            val dnsList = linkProps.dnsServers
                .sortedByDescending { it is Inet4Address }
                .mapNotNull { it.hostAddress?.trim()?.substringBefore('%') }
                .filter { it.isNotBlank() && !it.startsWith("127.") && it != "::1" }
                .distinct()
            if (dnsList.isNotEmpty()) {
                val csv = dnsList.joinToString(",")
                if (force || csv != lastSyncedDnsCsv) {
                    Webtorengine.setDNSServers(csv)
                    lastSyncedDnsCsv = csv
                }
            }
        }
    }

    private suspend fun ensureAutoTunedIfNeeded(applyAutoTune: Boolean): Boolean {
        if (!applyAutoTune) return tunedOnce.get()
        if (tunedOnce.get()) return true
        val networkProfile = NetworkProfileHelper.resolveProfile(context, "ADAPTIVE")
        val autoProfile = TorrentResourceAutoTuner.resolve(context, networkProfile)
        val ok = runCatching {
            torrServerClient.applyFastStreamSettings(
                rawBaseUrl = baseUrl,
                targetCacheBytes = autoProfile.webtorCacheBytes,
                connectionsLimit = autoProfile.webtorConnectionsLimit
            ).isSuccess
        }.getOrDefault(false)
        if (ok) tunedOnce.set(true)
        return ok
    }

    fun stop() {
        tunedOnce.set(false)
        lastHealthyStatus = null
        lastHealthyAtMs = 0L
        lastSyncedDnsCsv = null
        if (jniUnavailableReason != null) return
        try {
            Webtorengine.stopServer()
        } catch (t: Throwable) {
            Log.w(TAG, "Ignored error while stopping Webtor-Core: ${t.message}")
        }
    }

    /**
     * Mutex-serialized shutdown so eco-mode sleep and `ensureRunning()` can never race.
     */
    suspend fun stopSafely() = withContext(Dispatchers.IO) {
        startMutex.withLock {
            if (!isProcessAlive()) {
                tunedOnce.set(false)
                return@withLock
            }
            Log.i(TAG, "Stopping embedded Webtor-Core JNI engine cleanly (eco/idle sleep)")
            stop()
        }
    }

    companion object {
        private const val TAG = "EmbeddedWebtorCore"
        const val DEFAULT_EMBEDDED_PORT = 8095
        private const val HEALTH_CACHE_TTL_MS = 45_000L
    }
}
