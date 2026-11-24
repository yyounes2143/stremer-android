package com.streamer.android.data.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.streamer.android.MainActivity
import com.streamer.android.R
import com.streamer.android.StreamerApp
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Policy-compliant `dataSync` Foreground Service keeping active torrent & HTTP downloads
 * running smoothly when the user leaves the app or turns off the screen.
 * Displays live combined speed, active download count, progress bar, and Pause/Resume All controls.
 */
class DownloadForegroundService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled coroutine error in DownloadForegroundService", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)
    private var telemetryJob: Job? = null
    private var completionJob: Job? = null
    private var notificationCounter = 3000
    private var startedAtElapsedMs: Long = 0L
    private var isForegroundActive: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startedAtElapsedMs = SystemClock.elapsedRealtime()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? StreamerApp
        if (app == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startedAtElapsedMs = SystemClock.elapsedRealtime()

        // CRITICAL: Always promote to foreground FIRST before launching any async work or collectors,
        // preventing Android's 10-second ForegroundServiceDidNotStartInTimeException!
        val promoted = promoteToForegroundSafely(app.downloadEngine.telemetry.value)
        if (!promoted) {
            // If Android blocks foreground promotion (e.g. background restriction), exit cleanly
            // without crashing; downloads continue safely in-process while the app is open.
            stopSelf()
            return START_NOT_STICKY
        }

        acquireDownloadLocks()
        ensureObservingEngine(app)

        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                serviceScope.launch(Dispatchers.IO) { app.downloadEngine.pauseAll() }
            }
            ACTION_RESUME_ALL -> {
                serviceScope.launch(Dispatchers.IO) { app.downloadEngine.resumeAll() }
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureObservingEngine(app: StreamerApp) {
        val nm = getSystemService(NotificationManager::class.java) ?: return

        if (telemetryJob?.isActive != true) {
            telemetryJob = serviceScope.launch {
                var lastUpdateMs = 0L
                app.downloadEngine.telemetry.collect { snap ->
                    val hasWork = snap.activeCount > 0 || snap.queuedCount > 0
                    if (!hasWork) {
                        // Grace period after start so initial connecting/reconcile ticks never kill FGS early
                        val elapsed = SystemClock.elapsedRealtime() - startedAtElapsedMs
                        if (elapsed < 4_500L) {
                            delay((4_500L - elapsed).coerceAtLeast(500L))
                        } else {
                            delay(1_500L)
                        }
                        val latest = app.downloadEngine.telemetry.value
                        if (latest.activeCount == 0 && latest.queuedCount == 0) {
                            stopServiceCleanly()
                            return@collect
                        }
                    } else {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdateMs >= 900L) {
                            lastUpdateMs = now
                            runCatching {
                                nm.notify(ACTIVE_NOTIFICATION_ID, buildProgressNotification(snap))
                            }.onFailure { err ->
                                Log.w(TAG, "Failed to update progress notification: ${err.message}")
                            }
                        }
                    }
                }
            }
        }

        if (completionJob?.isActive != true) {
            completionJob = serviceScope.launch {
                app.downloadEngine.completionEvents.collect { event ->
                    if (!canPostNotifications()) return@collect
                    runCatching {
                        val openIntent = Intent(this@DownloadForegroundService, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        val contentPi = PendingIntent.getActivity(
                            this@DownloadForegroundService,
                            event.downloadId.hashCode(),
                            openIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        val doneNotif = NotificationCompat.Builder(this@DownloadForegroundService, CHANNEL_COMPLETE_ID)
                            .setSmallIcon(R.drawable.ic_stat_download)
                            .setContentTitle("اكتمل التنزيل: ${event.title}")
                            .setContentText("${event.subtitle} • حُفظ في ${event.savedFolder}")
                            .setAutoCancel(true)
                            .setContentIntent(contentPi)
                            .build()
                        nm.notify(notificationCounter++, doneNotif)
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to post completion notification: ${err.message}")
                    }
                }
            }
        }
    }

    private fun promoteToForegroundSafely(snap: DownloadTelemetrySnapshot): Boolean {
        return try {
            val notification = buildProgressNotification(snap)
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            ServiceCompat.startForeground(this, ACTIVE_NOTIFICATION_ID, notification, fgType)
            isForegroundActive = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Could not promote DownloadForegroundService to foreground", t)
            isForegroundActive = false
            false
        }
    }

    private fun acquireDownloadLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Streamer::DownloadWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                // Max 6-hour safety timeout so battery can never leak indefinitely
                wakeLock?.acquire(6L * 60L * 60L * 1000L)
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "Streamer::DownloadWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseDownloadLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun stopServiceCleanly() {
        releaseDownloadLocks()
        runCatching {
            if (isForegroundActive) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                isForegroundActive = false
            }
        }
        stopSelf()
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun buildProgressNotification(snap: DownloadTelemetrySnapshot): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pausePi = PendingIntent.getService(
            this,
            102,
            Intent(this, DownloadForegroundService::class.java).apply { action = ACTION_PAUSE_ALL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val resumePi = PendingIntent.getService(
            this,
            103,
            Intent(this, DownloadForegroundService::class.java).apply { action = ACTION_RESUME_ALL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val speedText = formatNotificationSpeed(snap.totalSpeedBps)
        val title = when {
            snap.isWaitingForNetwork && (snap.activeCount > 0 || snap.queuedCount > 0) ->
                "بانتظار عودة الاتصال بالإنترنت..."
            snap.activeCount > 0 ->
                "جاري التنزيل (${snap.activeCount}) • $speedText"
            snap.queuedCount > 0 ->
                "تجهيز التنزيلات (${snap.queuedCount})..."
            else ->
                "مدير تنزيلات Streamer"
        }

        val body = buildString {
            if (snap.activeTitle.isNotBlank()) append(snap.activeTitle)
            if (snap.overallProgressPercent > 0) {
                if (isNotEmpty()) append(" • ")
                append("${snap.overallProgressPercent}%")
            }
            if (snap.queuedCount > 0) {
                if (isNotEmpty()) append(" • ")
                append("بالانتظار: ${snap.queuedCount}")
            }
            if (isEmpty()) append("جاري الاتصال بالمصادر...")
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ACTIVE_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(100, snap.overallProgressPercent, snap.overallProgressPercent <= 0)
            .setContentIntent(contentPi)

        if (snap.activeCount > 0 || snap.queuedCount > 0) {
            builder.addAction(0, "إيقاف مؤقت", pausePi)
        }
        if (snap.pausedCount > 0) {
            builder.addAction(0, "استئناف الكل", resumePi)
        }
        return builder.build()
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val activeChannel = NotificationChannel(
            CHANNEL_ACTIVE_ID,
            "التنزيلات الجارية",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "يعرض سرعة وتقدم التنزيلات النشطة في الخلفية"
            setShowBadge(false)
        }
        val completeChannel = NotificationChannel(
            CHANNEL_COMPLETE_ID,
            "التنزيلات المكتملة",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "إشعار عند اكتمال تنزيل فيلم أو حلقة"
        }
        runCatching {
            nm.createNotificationChannel(activeChannel)
            nm.createNotificationChannel(completeChannel)
        }
    }

    private fun formatNotificationSpeed(bps: Long): String {
        if (bps <= 0L) return "0 KB/s"
        val kb = bps / 1024.0
        val mb = kb / 1024.0
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.1f MB/s", mb)
        } else {
            String.format(Locale.US, "%.0f KB/s", kb)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val app = application as? StreamerApp
        val snap = app?.downloadEngine?.telemetry?.value
        if (snap == null || (snap.activeCount == 0 && snap.queuedCount == 0)) {
            app?.downloadEngine?.shutdownIfIdleNow()
            stopServiceCleanly()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        releaseDownloadLocks()
        val app = application as? StreamerApp
        app?.downloadEngine?.shutdownIfIdleNow()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadFgService"
        const val ACTION_START_OR_UPDATE = "com.streamer.android.download.START_OR_UPDATE"
        const val ACTION_PAUSE_ALL = "com.streamer.android.download.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.streamer.android.download.RESUME_ALL"

        private const val ACTIVE_NOTIFICATION_ID = 2501
        private const val CHANNEL_ACTIVE_ID = "streamer_downloads_active"
        private const val CHANNEL_COMPLETE_ID = "streamer_downloads_complete"
    }
}
