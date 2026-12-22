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
import android.webkit.WebView
import androidx.core.app.NotificationCompat
import org.json.JSONObject

/**
 * Owns the hidden scanner WebView and native trading bridges independently
 * from MainActivity. The WebView is created only after startForeground().
 */
class MonitoringForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var scannerHost: BackgroundWebViewHost? = null
    private var scannerStarted = false
    private var foregroundStarted = false
    private var reconciliationBridge: BinanceReconciliationBridge? = null
    private lateinit var accounts: NativeAccountRepository
    private var timeframe = "4H"
    private var qualified = "0"
    private var countdown = "--:--:--"
    private var oco = "--"
    private var finalSignals = "0"
    private var processed = "0 / 0"

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        accounts = NativeAccountRepository(applicationContext)
        val manager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "AlgoAutoTrader:MonitoringWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_WANTED, false).apply()
                stopScanner()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val payload = intent.getStringExtra(EXTRA_STATS)
                if (!payload.isNullOrBlank()) updateStats(payload)
                if (!foregroundStarted) {
                    val wanted = getSharedPreferences(PREFS, MODE_PRIVATE)
                        .getBoolean(KEY_WANTED, false)
                    if (!wanted || !hasValidSavedCsv()) {
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putBoolean(KEY_WANTED, false).apply()
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    startForegroundCompat()
                    startScannerHost()
                } else if (!hasValidSavedCsv()) {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(KEY_WANTED, false).apply()
                    stopScanner()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                } else {
                    notifyStats()
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                val wanted = intent?.action == ACTION_START ||
                    getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_WANTED, false)
                if (!wanted || !hasValidSavedCsv()) {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(KEY_WANTED, false).apply()
                    stopSelf()
                    return START_NOT_STICKY
                }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_WANTED, true).apply()
                val initial = intent?.getStringExtra(EXTRA_STATS)
                if (!initial.isNullOrBlank()) updateStats(initial)
                startForegroundCompat()
                startScannerHost()
                return START_STICKY
            }
            else -> return START_STICKY
        }
    }


    /** CSV is mandatory: never start or restore the background scanner without
     * a non-empty, validated list previously saved by the foreground UI.
     */
    private fun hasValidSavedCsv(): Boolean {
        return try {
            val raw = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString("csv_symbols", null) ?: return false
            val symbols = org.json.JSONArray(raw)
            if (symbols.length() !in 1..500) return false
            (0 until symbols.length()).all { index ->
                symbols.optString(index).matches(Regex("[A-Z0-9]{1,24}USDT"))
            }
        } catch (_: Exception) { false }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    @Synchronized
    private fun startScannerHost() {
        if (scannerHost != null) return
        scannerStarted = false
        val host = BackgroundWebViewHost(
            context = applicationContext,
            attachBridges = { scannerWebView ->
                scannerWebView.addJavascriptInterface(
                    ServiceAlgoNativeBridge(scannerWebView, this, accounts), "AlgoNative"
                )
                val engine = BinanceExecutionEngine(applicationContext)
                scannerWebView.addJavascriptInterface(
                    LiveTradingBridge(
                        webView = scannerWebView,
                        credentials = { accounts.credentials() },
                        engine = engine,
                        gateway = BinanceSpotGateway()
                    ), "LiveTradingNative"
                )
                reconciliationBridge = BinanceReconciliationBridge(
                    webView = scannerWebView,
                    credentials = { accounts.credentials() },
                    reconciler = BinanceExecutionReconciler(applicationContext)
                )
                scannerWebView.addJavascriptInterface(
                    reconciliationBridge!!, "ReconciliationNative"
                )
            },
            onPageReady = { scannerWebView ->
                scannerStarted = true
                scannerWebView.evaluateJavascript(
                    "window.__ALGO_BACKGROUND_HOST__=true;" +
                        "if(window.startBackgroundScanner){window.startBackgroundScanner();}",
                    null
                )
            },
            onError = { message ->
                updateStats(JSONObject().put("qualified", "ERR").put("countdown", "WebView").toString())
                notifyStats()
                android.util.Log.e("AlgoMonitor", "Background WebView failed: $message")
                stopMonitoringFromBridge()
            }
        )
        scannerHost = host
        host.start()
    }

    fun ensureScannerRunning(): Boolean {
        if (scannerHost == null) startScannerHost()
        return scannerHost != null
    }

    fun updateNotificationStats(raw: String) {
        updateStats(raw)
        notifyStats()
    }

    /** Update the OCO count from the native Binance account query and refresh
     * the foreground notification immediately. A failed query must not overwrite
     * the last known count with a placeholder or zero.
     */
    @Synchronized
    fun updateOpenOcoCount(count: Int) {
        if (count < 0) return
        oco = count.toString()
        try {
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val snapshot = JSONObject(prefs.getString(KEY_LAST_STATS, "{}") ?: "{}")
            snapshot.put("oco", oco)
            prefs.edit()
                .putString(KEY_LAST_STATS, snapshot.toString())
                .putLong(KEY_LAST_STATS_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) { }
        if (foregroundStarted) notifyStats()
    }

    fun stopMonitoringFromBridge() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_WANTED, false).apply()
        stopScanner()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @Synchronized
    private fun stopScanner() {
        reconciliationBridge?.shutdown()
        reconciliationBridge = null
        scannerHost?.destroy()
        scannerHost = null
        scannerStarted = false
        foregroundStarted = false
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
            // Keep the latest scanner snapshot available to the visible Activity WebView.
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_LAST_STATS, data.toString())
                .putLong(KEY_LAST_STATS_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) { }
    }

    private fun notifyStats() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "مراقبة التداول", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "مراقبة Binance وإدارة التداول أثناء عمل الخدمة الأمامية"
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
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // A user-started foreground service is not stopped by swiping away the task.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopScanner()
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
        private const val PREFS = "monitoring_state"
        private const val KEY_WANTED = "monitoring_wanted"
        private const val KEY_LAST_STATS = "last_monitoring_stats"
        private const val KEY_LAST_STATS_AT = "last_monitoring_stats_at"
    }
}
