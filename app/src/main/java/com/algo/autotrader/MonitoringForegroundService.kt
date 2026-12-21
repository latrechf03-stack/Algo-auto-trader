package com.algo.autotrader

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import android.webkit.*
import android.util.Base64
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** Owns the scanner WebView, live order bridge and reconciliation bridge independently of MainActivity. */
class MonitoringForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var web: WebView? = null
    private var live: LiveTradingBridge? = null
    private var reconciliation: BinanceReconciliationBridge? = null
    private var engine: BinanceExecutionEngine? = null
    private val prefs by lazy { getSharedPreferences("background_trading", MODE_PRIVATE) }
    @Volatile private var monitorStatus = "المراقبة: قيد التشغيل"
    @Volatile private var connectionStatus = "Binance: جارٍ الاتصال"
    @Volatile private var tradingStatus = "التداول: حسب إعداداتك"

    override fun onCreate() {
        super.onCreate()
        createChannel()
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlgoAutoTrader:Trading")
            .apply { setReferenceCounted(false); acquire() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A foreground notification is posted immediately, before WebView/network initialization.
        try {
            val n = notification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, n)
            }
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                stopRuntime(clearSavedConfig = true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val config = intent.getStringExtra(EXTRA_CONFIG) ?: prefs.getString(KEY_CONFIG, null)
                if (config.isNullOrBlank()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                prefs.edit().putString(KEY_CONFIG, config).commit()
                startRuntime(config)
            }
            else -> {
                // START_STICKY process recreation: keep and restore the last explicit START configuration.
                val saved = prefs.getString(KEY_CONFIG, null)
                if (!saved.isNullOrBlank()) {
                    startRuntime(saved)
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    private fun startRuntime(raw: String) {
        if (web != null) return
        val config = try { JSONObject(raw) } catch (_: Exception) {
            prefs.edit().remove(KEY_CONFIG).commit()
            monitorStatus = "المراقبة: إعدادات غير صالحة"
            updateNotification()
            stopSelf()
            return
        }
        if ((config.optJSONArray("symbols")?.length() ?: 0) <= 0 || config.optDouble("capital", 0.0) <= 0.0) {
            prefs.edit().remove(KEY_CONFIG).commit()
            monitorStatus = "المراقبة: إعدادات التشغيل ناقصة"
            updateNotification()
            stopSelf()
            return
        }

        try {
            val view = WebView(applicationContext)
            web = view
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            view.webChromeClient = WebChromeClient()
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView?, url: String?) {
                    if (url == PAGE) {
                        view.evaluateJavascript(
                            "window.startEngineFromBackground && window.startEngineFromBackground(JSON.parse(${JSONObject.quote(config.toString())}));",
                            null
                        )
                    }
                }
            }

            val secure = getSharedPreferences("secure_api", MODE_PRIVATE)
            val credentials = {
                val key = secure.getString("key", null) ?: error("احفظ مفاتيح API أولاً")
                val secret = secure.getString("secret", null) ?: error("احفظ مفاتيح API أولاً")
                decrypt(key) to decrypt(secret)
            }
            engine = BinanceExecutionEngine(applicationContext)
            live = LiveTradingBridge(view, credentials, engine!!, BinanceSpotGateway())
            reconciliation = BinanceReconciliationBridge(
                view, credentials, BinanceExecutionReconciler(applicationContext)
            )
            view.addJavascriptInterface(BackgroundBridge(), "AlgoNative")
            view.addJavascriptInterface(live!!, "LiveTradingNative")
            view.addJavascriptInterface(reconciliation!!, "ReconciliationNative")
            view.loadUrl(PAGE)
        } catch (e: Exception) {
            prefs.edit().remove(KEY_CONFIG).commit()
            monitorStatus = "المراقبة: فشل التهيئة"
            connectionStatus = (e.message ?: "خطأ غير معروف").take(90)
            updateNotification()
            stopSelf()
        }
    }

    private inner class BackgroundBridge {
        @JavascriptInterface fun refreshUsdtBalance(): Boolean = true
        @JavascriptInterface fun updateStatus(monitor: String, connection: String, trading: String) {
            monitorStatus = monitor.take(90)
            connectionStatus = connection.take(90)
            tradingStatus = trading.take(90)
            updateNotification()
        }
        @JavascriptInterface fun refreshOpenOcoCount(): Boolean = true
        @JavascriptInterface fun startBackgroundMonitoring(config: String): Boolean = false
        @JavascriptInterface fun stopBackgroundMonitoring(): Boolean {
            stopRuntime(clearSavedConfig = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return true
        }
    }

    private fun updateNotification() {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, notification())
        } catch (_: Exception) { }
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        require(bytes.size > 12) { "بيانات التشفير غير صالحة" }
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = ks.getKey(KEY_ALIAS, null) ?: error("مفتاح التشفير غير موجود")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    // Only an explicit STOP clears the saved configuration. Unexpected service/process
    // destruction must leave it intact so START_STICKY can restore the monitor.
    private fun stopRuntime(clearSavedConfig: Boolean) {
        live?.shutdown()
        live = null
        reconciliation?.shutdown()
        reconciliation = null
        web?.let {
            try {
                it.removeJavascriptInterface("AlgoNative")
                it.removeJavascriptInterface("LiveTradingNative")
                it.removeJavascriptInterface("ReconciliationNative")
                it.stopLoading()
                it.loadUrl("about:blank")
                it.destroy()
            } catch (_: Exception) { }
        }
        web = null
        engine = null
        if (clearSavedConfig) prefs.edit().remove(KEY_CONFIG).commit()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL,
                "ALGO Auto Trader - حالة التداول",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار دائم لحالة المراقبة والتداول في الخلفية"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun notification(): Notification {
        val detail = "$monitorStatus | $connectionStatus | $tradingStatus"
        val openApp = PendingIntent.getActivity(
            this,
            4108,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("ALGO Auto Trader")
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Do not clear the persisted configuration when the activity task is swiped away.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopRuntime(clearSavedConfig = false)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.algo.autotrader.action.START_MONITORING"
        const val ACTION_STOP = "com.algo.autotrader.action.STOP_MONITORING"
        const val EXTRA_CONFIG = "background_trading_config"
        private const val CHANNEL = "algo_monitoring_v3"
        private const val NOTIFICATION_ID = 4107
        private const val KEY_CONFIG = "scanner_config"
        private const val KEY_ALIAS = "algo_binance_aes_key"
        private const val PAGE = "file:///android_asset/index.html"
    }
}
