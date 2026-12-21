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
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject

/** Owns the scanner WebView so market monitoring is independent of MainActivity. */
class MonitoringForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var scannerWebView: WebView? = null
    private var runtimeStarted = false
    private var currentStatus = "تهيئة الماسح بالخلفية"
    private val configPrefs by lazy {
        getSharedPreferences(CONFIG_PREFS, MODE_PRIVATE)
    }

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
        if (intent?.action == ACTION_STOP) {
            stopRuntime()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat(buildNotification())
        if (!runtimeStarted) {
            try {
                startRuntimeFromSavedConfig()
            } catch (e: Exception) {
                runtimeStarted = false
                configPrefs.edit().putBoolean(KEY_ACTIVE, false).commit()
                updateStatus("تعذر تهيئة ماسح الخلفية: ${e.message ?: "خطأ داخلي"}")
                stopSelf(startId)
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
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

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "مراقبة التداول",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "تشغيل ماسح Binance داخل خدمة Android مستقلة"
                setShowBadge(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("ALGO Auto Trader")
            .setContentText(currentStatus.take(100))
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun updateStatus(message: String) {
        currentStatus = message.ifBlank { "الماسح يعمل في الخلفية" }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun startRuntimeFromSavedConfig() {
        val rawSymbols = configPrefs.getString(KEY_SYMBOLS, null)
        val timeframe = configPrefs.getString(KEY_TIMEFRAME, "4h") ?: "4h"
        val shares = configPrefs.getInt(KEY_SHARES, 10)
        val gap = configPrefs.getString(KEY_GAP, "0.20") ?: "0.20"
        val symbols = try {
            JSONArray(rawSymbols ?: "[]")
        } catch (_: Exception) {
            JSONArray()
        }
        if (symbols.length() == 0 || timeframe !in TIMEFRAMES || shares !in 1..30) {
            updateStatus("الخدمة جاهزة؛ ارفع CSV واضغط START من التطبيق")
            configPrefs.edit().putBoolean(KEY_ACTIVE, false).apply()
            return
        }
        startScannerWebView(symbols, timeframe, shares, gap)
    }

    private fun startScannerWebView(
        symbols: JSONArray,
        timeframe: String,
        shares: Int,
        gap: String
    ) {
        stopScannerWebView()
        runtimeStarted = true
        configPrefs.edit().putBoolean(KEY_ACTIVE, true).commit()
        updateStatus("تحميل الماسح المستقل...")

        val web = WebView(applicationContext)
        scannerWebView = web
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = true
        }
        web.addJavascriptInterface(ScannerServiceBridge(), "AlgoNative")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view !== scannerWebView) return
                val config = JSONObject().apply {
                    put("symbols", symbols)
                    put("timeframe", timeframe)
                    put("shares", shares)
                    put("gap", gap)
                }
                val script = "window.__startBackgroundFromNative && window.__startBackgroundFromNative(${config});"
                view?.evaluateJavascript(script, null)
            }
        }
        web.loadUrl("file:///android_asset/index.html?background=1")
    }

    private fun stopScannerWebView() {
        val old = scannerWebView
        scannerWebView = null
        runtimeStarted = false
        if (old != null) {
            old.stopLoading()
            old.removeJavascriptInterface("AlgoNative")
            old.destroy()
        }
    }

    private fun stopRuntime() {
        stopScannerWebView()
        configPrefs.edit().putBoolean(KEY_ACTIVE, false).commit()
        updateStatus("تم إيقاف ماسح الخلفية")
    }

    inner class ScannerServiceBridge {
        @JavascriptInterface
        fun updateBackgroundStatus(message: String) {
            runOnUiThread { updateStatus(message) }
        }

        // The background scanner is deliberately read-only in this phase.
        @JavascriptInterface fun refreshOpenOcoCount(): Boolean = false
        @JavascriptInterface fun refreshUsdtBalance(): Boolean = false
        @JavascriptInterface fun startBackgroundMonitoring(): Boolean = true
        @JavascriptInterface fun stopBackgroundMonitoring(): Boolean {
            stopService(Intent(this@MonitoringForegroundService, MonitoringForegroundService::class.java)
                .setAction(ACTION_STOP))
            return true
        }
    }

    private fun runOnUiThread(block: () -> Unit) {
        android.os.Handler(mainLooper).post(block)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the foreground service running when the task is swiped away.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopScannerWebView()
        configPrefs.edit().putBoolean(KEY_ACTIVE, false).commit()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.algo.autotrader.action.START_MONITORING"
        const val ACTION_STOP = "com.algo.autotrader.action.STOP_MONITORING"
        const val CONFIG_PREFS = "algo_background_monitoring"
        const val KEY_SYMBOLS = "csv_symbols_json"
        const val KEY_TIMEFRAME = "timeframe"
        const val KEY_SHARES = "capital_shares"
        const val KEY_GAP = "stop_limit_gap"
        const val KEY_ACTIVE = "active"
        private const val CHANNEL_ID = "algo_monitoring"
        private const val NOTIFICATION_ID = 4107
        private val TIMEFRAMES = setOf("5m", "15m", "30m", "1h", "2h", "4h")
    }
}
