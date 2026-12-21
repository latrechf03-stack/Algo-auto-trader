package com.algo.autotrader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject

/** Keeps the app process awake while the user has explicitly started monitoring. */
class MonitoringForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var timeframe = "4H"
    private var qualified = "0"
    private var countdown = "--:--:--"
    private var oco = "--"
    private var finalSignals = "0"
    private var processed = "0 / 0"

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val manager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AlgoAutoTrader:MonitoringWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val payload = intent.getStringExtra(EXTRA_STATS)
                if (!payload.isNullOrBlank()) updateStats(payload)
                // This action is sent only after ACTION_START has made the service foreground.
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIFICATION_ID, buildNotification())
                return START_STICKY
            }
            else -> {
                val initial = intent?.getStringExtra(EXTRA_STATS)
                if (!initial.isNullOrBlank()) updateStats(initial)
                val notification = buildNotification()
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        // Keep the foreground service alive when the Activity is backgrounded.
        // Android may recreate it after process pressure; the scanner state itself
        // is still owned by the Activity/WebView in this release.
        return START_STICKY
    }

    private fun updateStats(raw: String) {
        try {
            val data = JSONObject(raw)
            timeframe = data.optString("timeframe", timeframe).take(8)
            qualified = data.optString("qualified", qualified).take(12)
            countdown = data.optString("countdown", countdown).take(16)
            oco = data.optString("oco", oco).take(12)
            finalSignals = data.optString("finalSignals", finalSignals).take(12)
            processed = data.optString("processed", processed).take(24)
        } catch (_: Exception) {
            // Ignore malformed UI updates and retain the last valid notification values.
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "مراقبة التداول",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إبقاء مراقبة السوق نشطة وعرض إحصاءاتها عند إطفاء الشاشة"
                setShowBadge(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val details = "العملات المؤهلة: $qualified  |  إغلاق $timeframe: $countdown\n" +
            "أوامر OCO المفتوحة: $oco  |  اجتازت الفحص النهائي: $finalSignals\n" +
            "تقدم المعالجة: $processed"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("ALGO Auto Trader · مراقبة $timeframe")
            .setContentText("مؤهلة $qualified · إغلاق $countdown · OCO $oco")
            .setStyle(NotificationCompat.BigTextStyle().bigText(details))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Do not stop the user-started foreground service just because the
        // Activity task was swiped away. The user can stop monitoring explicitly
        // from the app; Android/vendor force-stop policies remain authoritative.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.algo.autotrader.action.START_MONITORING"
        const val ACTION_STOP = "com.algo.autotrader.action.STOP_MONITORING"
        const val ACTION_UPDATE = "com.algo.autotrader.action.UPDATE_MONITORING_STATS"
        const val EXTRA_STATS = "monitoring_stats"
        private const val CHANNEL_ID = "algo_monitoring"
        private const val NOTIFICATION_ID = 4107
    }
}
