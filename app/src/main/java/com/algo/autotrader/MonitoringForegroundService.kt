package com.algo.autotrader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Owns the scanner WebView and the live-trading bridges independently of MainActivity.
 * Diagnostic logging added for foreground notification/channel startup.
 */
class MonitoringForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var web: WebView? = null
    private var live: LiveTradingBridge? = null
    private var reconciliation: BinanceReconciliationBridge? = null
    private var engine: BinanceExecutionEngine? = null

    // Native Android scheduler: avoids depending on JavaScript setInterval while
    // the service-owned WebView is not visible to the user.
    private val schedulerHandler = Handler(Looper.getMainLooper())
    @Volatile private var schedulerEnabled = false
    private val schedulerRunnable = object : Runnable {
        override fun run() {
            if (!schedulerEnabled) return
            val currentWeb = web
            if (currentWeb == null) {
                schedulerEnabled = false
                return
            }
            try {
                currentWeb.evaluateJavascript(
                    "if (typeof window.schedulerTick === 'function') { window.schedulerTick(); }",
                    null
                )
            } catch (e: Exception) {
                Log.e(TAG, "Native scheduler tick failed", e)
                reportStartupFailure("تعذر تنفيذ دورة المراقبة: ${e.message ?: e.javaClass.simpleName}")
            }
            if (schedulerEnabled) schedulerHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    private val prefs by lazy {
        getSharedPreferences("background_trading", MODE_PRIVATE)
    }

    @Volatile private var monitorStatus = "المراقبة: بدء التشغيل"
    @Volatile private var connectionStatus = "Binance: جارٍ الاتصال"
    @Volatile private var tradingStatus = "التداول: حسب إعداداتك"

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "DIAG onCreate entered; sdk=${Build.VERSION.SDK_INT}; package=$packageName")
        createChannel()
        logNotificationDiagnostics("after onCreate/createChannel")

        try {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlgoAutoTrader:Trading")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to acquire partial wake lock", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "DIAG onStartCommand entered; action=${intent?.action}; startId=$startId")
        if (intent?.action != ACTION_STOP) {
            setStartupState("SERVICE_RECEIVED", "وصل طلب التشغيل إلى خدمة Android")
        }
        if (intent?.action == ACTION_STOP) {
            stopRuntime(clearSavedConfig = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Promote to foreground before doing any WebView or network work.
        logNotificationDiagnostics("before startForeground")
        try {
            val notification = buildNotification()
            Log.i(TAG, "DIAG notification built; channel=$CHANNEL; id=$NOTIFICATION_ID")
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            Log.i(TAG, "DIAG startForeground returned successfully")
            setStartupState("FOREGROUND_STARTED", "تم تشغيل خدمة Android وإظهار إشعار المراقبة")
            logNotificationDiagnostics("after startForeground")
        } catch (e: Exception) {
            Log.e(TAG, "DIAG startForeground failed: ${e.javaClass.name}: ${e.message}", e)
            monitorStatus = "المراقبة: تعذر بدء خدمة المقدمة"
            connectionStatus = (e.message ?: e.javaClass.simpleName).take(100)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_START -> {
                val raw = intent.getStringExtra(EXTRA_CONFIG)
                    ?: prefs.getString(KEY_CONFIG, null)

                if (raw.isNullOrBlank()) {
                    reportStartupFailure("إعدادات التشغيل غير موجودة")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }

                if (!prefs.edit().putString(KEY_CONFIG, raw).commit()) {
                    reportStartupFailure("تعذر حفظ إعدادات التشغيل")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }

                startRuntime(raw)
            }

            else -> {
                // START_STICKY recreation: restore only a previously saved explicit START.
                val saved = prefs.getString(KEY_CONFIG, null)
                if (saved.isNullOrBlank()) {
                    reportStartupFailure("لا توجد إعدادات محفوظة لاستعادة المراقبة")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startRuntime(saved)
            }
        }

        return START_STICKY
    }

    private fun startRuntime(raw: String) {
        if (web != null) return

        val config = try {
            JSONObject(raw)
        } catch (e: Exception) {
            reportStartupFailure("صيغة إعدادات الخلفية غير صالحة: ${e.message}")
            prefs.edit().remove(KEY_CONFIG).apply()
            stopSelf()
            return
        }

        val symbols = config.optJSONArray("symbols")
        val capital = config.optDouble("capital", 0.0)
        if (symbols == null || symbols.length() == 0 || !capital.isFinite() || capital <= 0.0) {
            reportStartupFailure("إعدادات الخلفية ناقصة: الأزواج أو رأس المال")
            prefs.edit().remove(KEY_CONFIG).apply()
            stopSelf()
            return
        }

        try {
            val view = WebView(this)
            web = view

            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
            }

            view.webChromeClient = WebChromeClient()
            view.webViewClient = object : WebViewClient() {
                private var bootstrapped = false

                override fun onPageFinished(v: WebView?, url: String?) {
                    super.onPageFinished(v, url)
                    if (url != PAGE || bootstrapped) return
                    bootstrapped = true

                    val configLiteral = JSONObject.quote(config.toString())
                    val script = """
                        (function () {
                          try {
                            if (typeof window.startEngineFromBackground !== 'function') {
                              if (window.AlgoNative && window.AlgoNative.reportBackgroundFailure) {
                                window.AlgoNative.reportBackgroundFailure('لم يتم العثور على دالة startEngineFromBackground داخل index.html');
                              }
                              if (window.AlgoNative && window.AlgoNative.updateStatus) {
                                window.AlgoNative.updateStatus(
                                  'المراقبة: فشل تحميل دالة التشغيل',
                                  'Binance: صفحة التطبيق غير مكتملة',
                                  'التداول: لم يبدأ'
                                );
                              }
                              return;
                            }
                            window.startEngineFromBackground(JSON.parse($configLiteral));
                          } catch (e) {
                            if (window.AlgoNative && window.AlgoNative.updateStatus) {
                              window.AlgoNative.updateStatus(
                                'المراقبة: خطأ بدء المحرك',
                                String(e && e.message ? e.message : e),
                                'التداول: لم يبدأ'
                              );
                            }
                          }
                        })();
                    """.trimIndent()

                    setStartupState("ENGINE_STARTING", "تم تحميل صفحة الخلفية؛ جارٍ تشغيل محرك المراقبة")
                    // The JavaScript engine reports READY/FAILED through BackgroundBridge.
                    view.evaluateJavascript(script, null)
                    startNativeSchedulerInternal()
                }

                override fun onReceivedError(
                    v: WebView?,
                    request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    super.onReceivedError(v, request, error)
                    if (request?.isForMainFrame == true) {
                        reportStartupFailure(
                            "تعذر تحميل واجهة محرك الخلفية: ${error?.description ?: "خطأ WebView"}"
                        )
                    }
                }
            }

            val secure = getSharedPreferences("secure_api", MODE_PRIVATE)
            val credentials = {
                val key = secure.getString("key", null)
                    ?: error("احفظ مفاتيح API أولاً")
                val secret = secure.getString("secret", null)
                    ?: error("احفظ مفاتيح API أولاً")
                decrypt(key) to decrypt(secret)
            }

            engine = BinanceExecutionEngine(applicationContext)
            live = LiveTradingBridge(
                view,
                credentials,
                engine!!,
                BinanceSpotGateway()
            ) { executionResult ->
                showExecutionNotification(executionResult)
            }
            reconciliation = BinanceReconciliationBridge(
                view,
                credentials,
                BinanceExecutionReconciler(applicationContext)
            )

            view.addJavascriptInterface(BackgroundBridge(), "AlgoNative")
            view.addJavascriptInterface(live!!, "LiveTradingNative")
            view.addJavascriptInterface(reconciliation!!, "ReconciliationNative")

            monitorStatus = "المراقبة: تحميل صفحة المحرك"
            setStartupState("WEBVIEW_LOADING", "خدمة الخلفية بدأت؛ جارٍ تحميل محرك المراقبة")
            updateNotification()
            view.loadUrl(PAGE)

        } catch (e: Exception) {
            Log.e(TAG, "Background runtime initialization failed", e)
            reportStartupFailure("فشل تهيئة محرك الخلفية: ${e.message ?: e.javaClass.simpleName}")
            stopRuntime(clearSavedConfig = true)
            stopSelf()
        }
    }

    // Must be publicly accessible to Android WebView reflection.
    inner class BackgroundBridge {
        @JavascriptInterface
        fun refreshUsdtBalance(): Boolean = true

        @JavascriptInterface
        fun updateStatus(monitor: String, connection: String, trading: String) {
            monitorStatus = monitor.take(100)
            connectionStatus = connection.take(100)
            tradingStatus = trading.take(100)
            updateNotification()
        }

        @JavascriptInterface
        fun refreshOpenOcoCount(): Boolean = true

        @JavascriptInterface
        fun startBackgroundMonitoring(config: String): Boolean = true

        @JavascriptInterface
        fun reportBackgroundReady(): Boolean {
            setStartupState("RUNNING", "خدمة المراقبة الخلفية تعمل بنجاح")
            monitorStatus = "المراقبة: تعمل في الخلفية"
            updateNotification()
            Log.i(TAG, "Background startup handshake: RUNNING")
            return true
        }

        @JavascriptInterface
        fun reportBackgroundFailure(message: String): Boolean {
            val safeMessage = message.take(180).ifBlank { "فشل غير محدد في تشغيل محرك الخلفية" }
            setStartupState("FAILED", safeMessage)
            reportStartupFailure(safeMessage)
            return true
        }

        @JavascriptInterface
        fun startNativeScheduler(): Boolean {
            return try {
                startNativeSchedulerInternal()
                true
            } catch (e: Exception) {
                Log.e(TAG, "Unable to start native scheduler", e)
                false
            }
        }

        @JavascriptInterface
        fun stopNativeScheduler(): Boolean {
            stopNativeSchedulerInternal()
            return true
        }

        @JavascriptInterface
        fun stopBackgroundMonitoring(): Boolean {
            stopRuntime(clearSavedConfig = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return true
        }
    }

    private fun setStartupState(state: String, message: String) {
        try {
            prefs.edit()
                .putString("startup_state", state)
                .putString("startup_message", message.take(180))
                .putLong("startup_updated_at", System.currentTimeMillis())
                .apply()
            Log.i(TAG, "Startup handshake: $state — ${message.take(180)}")
        } catch (e: Exception) {
            Log.e(TAG, "Unable to persist startup handshake", e)
        }
    }

    private fun reportStartupFailure(message: String) {
        setStartupState("FAILED", message)
        monitorStatus = message.take(120)
        connectionStatus = "تحقق من سجل التطبيق وإعدادات Android"
        tradingStatus = "التداول: متوقف"
        Log.e(TAG, message)
        updateNotification()
    }

    private fun showExecutionNotification(result: JSONObject) {
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val symbol = result.optString("symbol", "زوج غير معروف")
            val state = result.optString("state", "")
            val message = result.optString("message", "تم تحديث حالة التنفيذ")
            val ok = result.optBoolean("ok", false)

            val title: String
            val body: String
            if (ok && state == "PROTECTED") {
                title = "اكتمل الشراء وتفعيل OCO"
                body = "$symbol — تم تنفيذ الشراء وتفعيل أوامر جني الربح ووقف الخسارة."
            } else {
                title = "تنبيه تنفيذ التداول — $symbol"
                body = message
            }

            val notification = NotificationCompat.Builder(this, EVENT_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()

            manager.notify(
                EVENT_NOTIFICATION_BASE + (System.currentTimeMillis() % 100000).toInt(),
                notification
            )
        } catch (e: Exception) {
            Log.e(TAG, "Unable to show execution notification", e)
        }
    }

    private fun updateNotification() {
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.e(TAG, "Unable to update foreground notification", e)
        }
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        require(bytes.size > 12) { "بيانات التشفير غير صالحة" }

        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
        }
        val key = keyStore.getKey(KEY_ALIAS, null)
            ?: error("مفتاح التشفير غير موجود")

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(128, bytes.copyOfRange(0, 12))
        )

        return String(
            cipher.doFinal(bytes.copyOfRange(12, bytes.size)),
            Charsets.UTF_8
        )
    }

    private fun startNativeSchedulerInternal() {
        if (web == null) {
            schedulerEnabled = false
            reportStartupFailure("مجدول Android غير جاهز: صفحة المراقبة لم تُحمّل")
            return
        }
        schedulerEnabled = true
        schedulerHandler.removeCallbacks(schedulerRunnable)
        schedulerHandler.post(schedulerRunnable)
        monitorStatus = "المراقبة: تعمل بجدولة Android الأصلية"
        updateNotification()
        Log.i(TAG, "Native scheduler started by foreground service")
    }

    private fun stopNativeSchedulerInternal() {
        schedulerEnabled = false
        schedulerHandler.removeCallbacks(schedulerRunnable)
        Log.i(TAG, "Native scheduler stopped")
    }

    private fun stopRuntime(clearSavedConfig: Boolean) {
        stopNativeSchedulerInternal()
        try {
            live?.shutdown()
        } catch (e: Exception) {
            Log.e(TAG, "Live bridge shutdown failed", e)
        }
        live = null

        try {
            reconciliation?.shutdown()
        } catch (e: Exception) {
            Log.e(TAG, "Reconciliation bridge shutdown failed", e)
        }
        reconciliation = null

        web?.let { view ->
            try {
                view.removeJavascriptInterface("AlgoNative")
                view.removeJavascriptInterface("LiveTradingNative")
                view.removeJavascriptInterface("ReconciliationNative")
                view.stopLoading()
                view.loadUrl("about:blank")
                view.destroy()
            } catch (e: Exception) {
                Log.e(TAG, "WebView shutdown failed", e)
            }
        }
        web = null
        engine = null

        if (clearSavedConfig) {
            prefs.edit()
                .remove(KEY_CONFIG)
                .putString("startup_state", "STOPPED")
                .putString("startup_message", "تم إيقاف خدمة المراقبة")
                .putLong("startup_updated_at", System.currentTimeMillis())
                .apply()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            Log.i(TAG, "DIAG createChannel skipped: API below 26")
            return
        }

        Log.i(TAG, "DIAG createChannel entered; channel=$CHANNEL")
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL,
            "مراقبة التداول",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "إشعار دائم لحالة المراقبة والتداول في الخلفية"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(
            NotificationChannel(
                EVENT_CHANNEL,
                "تنبيهات التداول",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات الشراء وتفعيل أوامر OCO وأخطاء التنفيذ"
                enableVibration(true)
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        val actual = manager.getNotificationChannel(CHANNEL)
        Log.i(
            TAG,
            "DIAG createChannel complete; exists=${actual != null}; " +
                "importance=${actual?.importance}; appNotificationsEnabled=${manager.areNotificationsEnabled()}"
        )
    }

    private fun logNotificationDiagnostics(stage: String) {
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channel = if (Build.VERSION.SDK_INT >= 26) {
                manager.getNotificationChannel(CHANNEL)
            } else null
            val permission = if (Build.VERSION.SDK_INT >= 33) {
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            } else {
                android.content.pm.PackageManager.PERMISSION_GRANTED
            }

            Log.i(
                TAG,
                "DIAG $stage; notificationsEnabled=${manager.areNotificationsEnabled()}; " +
                    "channelId=$CHANNEL; channelExists=${channel != null}; " +
                    "channelImportance=${channel?.importance}; " +
                    "postNotificationsPermission=$permission; targetSdk=${applicationInfo.targetSdkVersion}"
            )
        } catch (e: Exception) {
            Log.e(TAG, "DIAG diagnostics failed at $stage", e)
        }
    }

    private fun buildNotification(): Notification {
        val detail = "$monitorStatus | $connectionStatus | $tradingStatus"

        val openApp = PendingIntent.getActivity(
            this,
            4108,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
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
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the foreground service requested when the Activity is dismissed.
        // Android may still stop it under system policy or an explicit Force Stop.
        Log.i(TAG, "Activity task removed; foreground monitoring remains requested")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.i(TAG, "DIAG onDestroy entered")
        stopRuntime(clearSavedConfig = false)

        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.e(TAG, "Wake lock release failed", e)
        }
        wakeLock = null

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.algo.autotrader.action.START_MONITORING"
        const val ACTION_STOP = "com.algo.autotrader.action.STOP_MONITORING"
        const val EXTRA_CONFIG = "background_trading_config"

        const val MONITORING_CHANNEL_ID = "algo_monitoring_v3"
        private const val CHANNEL = MONITORING_CHANNEL_ID
        private const val EVENT_CHANNEL = "algo_trade_events_v1"
        private const val EVENT_NOTIFICATION_BASE = 5200
        private const val NOTIFICATION_ID = 4107
        private const val TICK_INTERVAL_MS = 1_000L
        private const val KEY_CONFIG = "scanner_config"
        private const val KEY_ALIAS = "algo_binance_aes_key"
        private const val PAGE = "file:///android_asset/index.html"
        private const val TAG = "AlgoMonitoringService"
    }
}
