package com.algo.autotrader

import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import android.os.Build
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.math.BigDecimal
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var web: WebView

    // Android's system document picker bridge for HTML <input type="file">.
    private var csvFilePathCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserRequestCode = 4109

    // The only page permitted inside the bridge-enabled WebView.
    private val trustedPageUrl = "file:///android_asset/index.html"

    private val prefs by lazy {
        getSharedPreferences("secure_api", MODE_PRIVATE)
    }

    private val alias = "algo_binance_aes_key"

    private val executor = Executors.newSingleThreadExecutor()

    private var liveTradingBridge: LiveTradingBridge? = null
    private var reconciliationBridge: BinanceReconciliationBridge? = null
    private var executionEngine: BinanceExecutionEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Create the notification channels as soon as the app opens, not only
        // after the foreground service starts. This makes the real app channels
        // visible in ColorOS/Android notification settings even before START.
        createAppNotificationChannels()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4108)
        }
        setupWebView()
    }

    private fun createAppNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager

        val monitoring = android.app.NotificationChannel(
            MonitoringForegroundService.MONITORING_CHANNEL_ID,
            "مراقبة التداول",
            android.app.NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "إشعار دائم يوضح أن مراقبة ALGO Auto Trader تعمل في الخلفية"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }

        val events = android.app.NotificationChannel(
            "algo_trade_events_v1",
            "تنبيهات التداول",
            android.app.NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "تنبيهات الشراء وأوامر OCO وأخطاء التنفيذ"
            enableVibration(true)
            setShowBadge(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }

        manager.createNotificationChannel(monitoring)
        manager.createNotificationChannel(events)
    }

    @Deprecated("Deprecated in Android API; retained for WebView file chooser compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != fileChooserRequestCode) return

        val callback = csvFilePathCallback ?: return
        csvFilePathCallback = null

        val results = if (resultCode == Activity.RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        } else {
            null
        }
        callback.onReceiveValue(results)
    }

    private fun setupWebView() {
        web = WebView(this)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            // Allow WebView to read the content:// URI returned by Android's document picker.
            allowContentAccess = true
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                // Complete any previous request before replacing its callback.
                csvFilePathCallback?.onReceiveValue(null)
                csvFilePathCallback = filePathCallback ?: return false

                return try {
                    // Do not rely on the WebView-provided MIME filter: some OPPO
                    // file providers label CSV files as application/octet-stream and
                    // disable them when text/csv is requested.
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    startActivityForResult(intent, fileChooserRequestCode)
                    true
                } catch (_: Exception) {
                    csvFilePathCallback?.onReceiveValue(null)
                    csvFilePathCallback = null
                    false
                }
            }
        }

        web.webViewClient = object : WebViewClient() {
            // addJavascriptInterface is powerful and is exposed to every frame.
            // Keep this WebView locked to the single bundled app page.
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val target = request?.url?.toString() ?: return true
                return !request.isForMainFrame || target != trustedPageUrl
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                url: String?
            ): Boolean {
                return url != trustedPageUrl
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // لا نحقن بطاقة أرصدة إضافية؛ الواجهة HTML تحتوي البطاقة الأصلية.
            }
        }

        web.addJavascriptInterface(Bridge(), "AlgoNative")

        // محرك التنفيذ الحقيقي. تبقى المفاتيح داخل Android ولا تصل إلى JavaScript.
        executionEngine = BinanceExecutionEngine(applicationContext)
        liveTradingBridge = LiveTradingBridge(
            webView = web,
            credentials = {
                val encryptedKey = prefs.getString("key", null)
                    ?: error("احفظ مفاتيح API أولاً")
                val encryptedSecret = prefs.getString("secret", null)
                    ?: error("احفظ مفاتيح API أولاً")
                decrypt(encryptedKey) to decrypt(encryptedSecret)
            },
            engine = executionEngine!!,
            gateway = BinanceSpotGateway()
        )
        web.addJavascriptInterface(liveTradingBridge!!, "LiveTradingNative")

        // جسر المصالحة للقراءة فقط؛ لا يستدعي محرك التنفيذ ولا يرسل أوامر.
        reconciliationBridge = BinanceReconciliationBridge(
            webView = web,
            credentials = {
                val encryptedKey = prefs.getString("key", null)
                    ?: error("احفظ مفاتيح API أولاً")
                val encryptedSecret = prefs.getString("secret", null)
                    ?: error("احفظ مفاتيح API أولاً")
                decrypt(encryptedKey) to decrypt(encryptedSecret)
            },
            reconciler = BinanceExecutionReconciler(applicationContext)
        )
        web.addJavascriptInterface(
            reconciliationBridge!!,
            "ReconciliationNative"
        )

        setContentView(web)
        web.loadUrl(trustedPageUrl)
    }

    private fun aesKey(): java.security.Key {
        val keyStore = java.security.KeyStore
            .getInstance("AndroidKeyStore")
            .apply { load(null) }

        if (keyStore.containsAlias(alias)) {
            return keyStore.getKey(alias, null)
        }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )

        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE
                )
                .setRandomizedEncryptionRequired(true)
                .build()
        )

        return generator.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey())

        val encrypted = cipher.doFinal(
            value.toByteArray(Charsets.UTF_8)
        )

        return Base64.encodeToString(
            cipher.iv + encrypted,
            Base64.NO_WRAP
        )
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)

        require(bytes.size > 12) {
            "بيانات التشفير غير صالحة"
        }

        val iv = bytes.copyOfRange(0, 12)
        val encrypted = bytes.copyOfRange(12, bytes.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        cipher.init(
            Cipher.DECRYPT_MODE,
            aesKey(),
            GCMParameterSpec(128, iv)
        )

        return String(
            cipher.doFinal(encrypted),
            Charsets.UTF_8
        )
    }

    private fun signQuery(
        query: String,
        secret: String
    ): String {
        val mac = Mac.getInstance("HmacSHA256")

        mac.init(
            SecretKeySpec(
                secret.toByteArray(Charsets.UTF_8),
                "HmacSHA256"
            )
        )

        return mac.doFinal(
            query.toByteArray(Charsets.UTF_8)
        ).joinToString("") {
            String.format(
                Locale.US,
                "%02x",
                it.toInt() and 0xff
            )
        }
    }

    private fun signedRequest(
        method: String,
        path: String,
        params: String,
        key: String,
        secret: String
    ): String {
        var connection: HttpURLConnection? = null

        try {
            val timestamp = System.currentTimeMillis()

            val query = if (params.isBlank()) {
                "timestamp=$timestamp&recvWindow=10000"
            } else {
                "$params&timestamp=$timestamp&recvWindow=10000"
            }

            val signature = signQuery(query, secret)

            val url = URL(
                "https://api.binance.com$path?$query&signature=$signature"
            )

            connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = 15000
            connection.readTimeout = 15000

            connection.setRequestProperty("X-MBX-APIKEY", key)
            connection.setRequestProperty(
                "Accept",
                "application/json"
            )

            val code = connection.responseCode

            val stream = if (code in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val body = stream?.bufferedReader()?.use {
                it.readText()
            } ?: ""

            if (code !in 200..299) {
                throw Exception("HTTP $code: $body")
            }

            return body

        } finally {
            connection?.disconnect()
        }
    }

    private fun publicRequest(path: String): String {
        var connection: HttpURLConnection? = null

        try {
            connection = URL(
                "https://api.binance.com$path"
            ).openConnection() as HttpURLConnection

            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 10000

            val code = connection.responseCode

            if (code !in 200..299) {
                throw Exception("HTTP $code")
            }

            return connection.inputStream
                .bufferedReader()
                .use { it.readText() }

        } finally {
            connection?.disconnect()
        }
    }

    private fun formatAmount(value: Double): String = formatAmount(BigDecimal.valueOf(value))

    private fun formatAmount(value: BigDecimal): String =
        value.setScale(8, java.math.RoundingMode.DOWN)
            .stripTrailingZeros()
            .toPlainString()
            .ifEmpty { "0" }

    private fun updateApiStatus(message: String) {
        runOnUiThread {
            if (!::web.isInitialized) return@runOnUiThread

            val safeMessage = JSONObject.quote(message)

            web.evaluateJavascript(
                """
                (function(){
                    var el = document.getElementById('apiStatus');
                    if(el) el.textContent = $safeMessage;
                })();
                """.trimIndent(),
                null
            )
        }
    }

    private fun updateBalanceDisplay(
        total: String,
        spot: String,
        funding: String,
        earn: String,
        spotFree: String,
        status: String
    ) {
        runOnUiThread {
            if (!::web.isInitialized) return@runOnUiThread

            val jsTotal = JSONObject.quote(total)
            val jsSpot = JSONObject.quote(spot)
            val jsFunding = JSONObject.quote(funding)
            val jsEarn = JSONObject.quote(earn)
            val jsSpotFree = JSONObject.quote(spotFree)
            val jsStatus = JSONObject.quote(status)

            web.evaluateJavascript(
                """
                (function(){
                    function put(id, value){
                        var el = document.getElementById(id);
                        if(el) el.textContent = value;
                    }

                    put('usdtBalance', $jsTotal);
                    put('totalBalance', $jsTotal);
                    put('spotBalance', $jsSpot);
                    put('fundingBalance', $jsFunding);
                    put('earnBalance', $jsEarn);
                    put('availableBalance', $jsSpotFree);
                    put('balanceStatus', $jsStatus);
                    if (typeof window.updateCapitalAllocation === 'function') {
                        window.updateCapitalAllocation($jsTotal);
                    }
                })();
                """.trimIndent(),
                null
            )
        }
    }

    private data class WalletValues(
        var spot: Double? = null,
        var funding: Double? = null
    )

    private fun readSpotAndFunding(
        key: String,
        secret: String
    ): WalletValues {
        val result = WalletValues()

        val response = signedRequest(
            "GET",
            "/sapi/v1/asset/wallet/balance",
            "quoteAsset=USDT&needBalanceDetail=false",
            key,
            secret
        )

        val wallets = JSONArray(response)

        for (i in 0 until wallets.length()) {
            val wallet = wallets.getJSONObject(i)

            val name = wallet.optString("walletName", "")
                .trim()
                .lowercase(Locale.US)

            val balance = wallet.optString("balance", "")
                .toDoubleOrNull()

            if (balance != null) {
                if (name == "spot") result.spot = balance
                if (name == "funding") result.funding = balance
            }
        }

        return result
    }

    private fun readEarnBalance(
        key: String,
        secret: String
    ): Double {
        val response = signedRequest(
            "GET",
            "/sapi/v1/simple-earn/account",
            "",
            key,
            secret
        )

        val json = JSONObject(response)

        return json.optString(
            "totalAmountInUSDT",
            "0"
        ).toDoubleOrNull()
            ?: throw Exception("قيمة Earn غير متاحة")
    }

    private fun readFundingFallback(
        key: String,
        secret: String
    ): Double {
        val response = signedRequest(
            "POST",
            "/sapi/v1/asset/get-funding-asset",
            "needBtcValuation=true",
            key,
            secret
        )

        val assets = JSONArray(response)
        var totalBtc = 0.0

        for (i in 0 until assets.length()) {
            val item = assets.getJSONObject(i)
            totalBtc += item.optString(
                "btcValuation",
                "0"
            ).toDoubleOrNull() ?: 0.0
        }

        val ticker = JSONObject(
            publicRequest("/api/v3/ticker/price?symbol=BTCUSDT")
        )

        val btcPrice = ticker.getString("price").toDouble()
        return totalBtc * btcPrice
    }

    /**
     * A foreground service may continue running while Android hides its notification
     * if notification permission or app notifications are disabled. Refuse to start
     * until the user can actually see the persistent monitoring notification.
     */
    private fun ensureNotificationsEnabled(): Boolean {
        val permissionGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val appNotificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val monitoringChannelEnabled = if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            val channel = manager.getNotificationChannel(MonitoringForegroundService.MONITORING_CHANNEL_ID)
            channel == null || channel.importance != android.app.NotificationManager.IMPORTANCE_NONE
        } else {
            true
        }

        if (permissionGranted && appNotificationsEnabled && monitoringChannelEnabled) return true

        runOnUiThread {
            val reason = when {
                !permissionGranted -> "لم تمنح التطبيق إذن الإشعارات."
                !appNotificationsEnabled -> "إشعارات التطبيق معطّلة من إعدادات Android."
                else -> "قناة إشعار المراقبة معطّلة من إعدادات Android."
            }
            android.app.AlertDialog.Builder(this)
                .setTitle("يجب تفعيل إشعار المراقبة")
                .setMessage("$reason\nلن يبدأ تشغيل الخلفية حتى تتمكن من رؤية الإشعار الدائم. افتح إعدادات الإشعارات، فعّل إشعارات ALGO Auto Trader، ثم ارجع واضغط START مجدداً.")
                .setNegativeButton("إلغاء", null)
                .setPositiveButton("فتح إعدادات الإشعارات") { _, _ ->
                    try {
                        val settingsIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        startActivity(settingsIntent)
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }
                }
                .show()
        }
        return false
    }

    inner class Bridge {

        @JavascriptInterface
        fun startBackgroundMonitoring(configJson: String): Boolean {
            if (!ensureNotificationsEnabled()) return false

            // Start the service directly from the bridge call. Android permits
            // Context.startForegroundService from this thread; posting the call
            // back to the UI thread can leave the WebView waiting for a bridge
            // response while the Activity is busy processing WebView work.
            return try {
                val statusPrefs = getSharedPreferences("background_trading", MODE_PRIVATE)
                statusPrefs.edit()
                    .putString("startup_state", "REQUESTED")
                    .putString("startup_message", "تم إرسال طلب التشغيل إلى Android")
                    .putLong("startup_updated_at", System.currentTimeMillis())
                    .commit()

                val intent = Intent(this@MainActivity, MonitoringForegroundService::class.java)
                    .setAction(MonitoringForegroundService.ACTION_START)
                    .putExtra(MonitoringForegroundService.EXTRA_CONFIG, configJson)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(this@MainActivity, intent)
                } else {
                    startService(intent)
                }
                updateApiStatus("تم إرسال طلب تشغيل خدمة المراقبة الخلفية إلى Android")
                true
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                updateApiStatus("تعذر تشغيل خدمة المراقبة الخلفية: $reason")
                false
            }
        }

        @JavascriptInterface
        fun getBackgroundStartupState(): String {
            return try {
                val statusPrefs = getSharedPreferences("background_trading", MODE_PRIVATE)
                JSONObject().apply {
                    put("state", statusPrefs.getString("startup_state", "IDLE"))
                    put("message", statusPrefs.getString("startup_message", "لا توجد محاولة تشغيل حديثة"))
                    put("updatedAt", statusPrefs.getLong("startup_updated_at", 0L))
                }.toString()
            } catch (e: Exception) {
                JSONObject().put("state", "ERROR").put("message", e.message ?: "تعذر قراءة حالة الخدمة").toString()
            }
        }

        @JavascriptInterface
        fun stopBackgroundMonitoring(): Boolean {
            return try {
                getSharedPreferences("background_trading", MODE_PRIVATE).edit()
                    .putString("startup_state", "STOPPED")
                    .putString("startup_message", "تم طلب إيقاف خدمة المراقبة")
                    .putLong("startup_updated_at", System.currentTimeMillis())
                    .apply()
                stopService(Intent(this@MainActivity, MonitoringForegroundService::class.java))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun saveApiKeys(key: String, secret: String): Boolean {
            return try {
                if (key.isBlank() || secret.isBlank()) {
                    updateApiStatus("أدخل المفتاحين أولاً")
                    return false
                }

                val encryptedKey = encrypt(key.trim())
                val encryptedSecret = encrypt(secret.trim())

                val saved = prefs.edit()
                    .putString("key", encryptedKey)
                    .putString("secret", encryptedSecret)
                    .commit()

                if (saved) {
                    updateApiStatus("تم حفظ المفاتيح المشفرة بنجاح")
                } else {
                    updateApiStatus("تعذر حفظ المفاتيح")
                }

                saved
            } catch (e: Exception) {
                updateApiStatus("خطأ أثناء حفظ المفاتيح")
                false
            }
        }

        @JavascriptInterface
        fun testBinanceConnection(): Boolean {
            val encryptedKey = prefs.getString("key", null)
            val encryptedSecret = prefs.getString("secret", null)

            if (encryptedKey.isNullOrBlank() ||
                encryptedSecret.isNullOrBlank()
            ) {
                updateApiStatus("احفظ مفاتيح API أولاً")
                return false
            }

            updateApiStatus("جارٍ اختبار الاتصال مع Binance...")

            executor.execute {
                try {
                    val key = decrypt(encryptedKey)
                    val secret = decrypt(encryptedSecret)

                    signedRequest(
                        "GET",
                        "/api/v3/account",
                        "",
                        key,
                        secret
                    )

                    updateApiStatus("نجح الاتصال بحساب Binance")

                } catch (e: Exception) {
                    updateApiStatus(
                        "فشل الاتصال: تحقق من المفاتيح والصلاحيات والإنترنت"
                    )
                }
            }

            return true
        }

        /** Reads the number of currently open Spot OCO order lists from the account
         * associated with the saved API key. This is read-only: it never places or cancels orders.
         */
        @JavascriptInterface
        fun refreshOpenOcoCount(): Boolean {
            val encryptedKey = prefs.getString("key", null)
            val encryptedSecret = prefs.getString("secret", null)

            if (encryptedKey.isNullOrBlank() || encryptedSecret.isNullOrBlank()) {
                sendOpenOcoCountResult(false, 0, "احفظ مفاتيح API أولاً")
                return false
            }

            executor.execute {
                try {
                    val key = decrypt(encryptedKey)
                    val secret = decrypt(encryptedSecret)
                    val response = JSONArray(
                        signedRequest("GET", "/api/v3/openOrderList", "", key, secret)
                    )
                    var count = 0
                    for (i in 0 until response.length()) {
                        val item = response.optJSONObject(i) ?: continue
                        if (item.optString("listOrderStatus") == "EXECUTING") count++
                    }
                    sendOpenOcoCountResult(true, count, "تم تحديث عدد أوامر OCO المفتوحة")
                } catch (e: Exception) {
                    sendOpenOcoCountResult(
                        false,
                        0,
                        e.message ?: "تعذر قراءة أوامر OCO المفتوحة"
                    )
                }
            }
            return true
        }

        private fun sendOpenOcoCountResult(ok: Boolean, count: Int, message: String) {
            val payload = JSONObject().apply {
                put("ok", ok)
                put("count", count)
                put("message", message)
            }
            val quoted = JSONObject.quote(payload.toString())
            runOnUiThread {
                if (!::web.isInitialized) return@runOnUiThread
                web.evaluateJavascript(
                    "if(typeof window.onOpenOcoCountResult==='function'){window.onOpenOcoCountResult(JSON.parse($quoted));}",
                    null
                )
            }
        }

        @JavascriptInterface
        fun refreshUsdtBalance(): Boolean {
            val encryptedKey = prefs.getString("key", null)
            val encryptedSecret = prefs.getString("secret", null)

            if (encryptedKey.isNullOrBlank() ||
                encryptedSecret.isNullOrBlank()
            ) {
                updateBalanceDisplay(
                    "--", "--", "--", "--", "--",
                    "احفظ مفاتيح API أولاً"
                )
                return false
            }

            updateBalanceDisplay(
                "--", "--", "--", "--", "--",
                "جارٍ قراءة المحافظ الثلاث..."
            )

            executor.execute {
                try {
                    val key = decrypt(encryptedKey)
                    val secret = decrypt(encryptedSecret)

                    val wallets = readSpotAndFunding(key, secret)

                    val spot = wallets.spot
                        ?: throw Exception("لم تُرجع Binance رصيد Spot")

                    val funding = wallets.funding
                        ?: readFundingFallback(key, secret)

                    val earn = readEarnBalance(key, secret)
                    val spotFree = BinanceSpotGateway().readSpotFreeUsdt(key, secret)
                    val total = spot + funding + earn

                    updateBalanceDisplay(
                        formatAmount(total),
                        formatAmount(spot),
                        formatAmount(funding),
                        formatAmount(earn),
                        formatAmount(spotFree),
                        "تمت قراءة المحافظ الثلاث ورصيد Spot الحر بنجاح"
                    )

                } catch (e: Exception) {
                    updateBalanceDisplay(
                        "--",
                        "--",
                        "--",
                        "--",
                        "--",
                        "تعذرت قراءة جميع المحافظ: ${e.message ?: "تحقق من صلاحيات API"}"
                    )
                }
            }

            return true
        }
    }

    override fun onDestroy() {
        // Scanner and live trading are owned by the foreground service, not this Activity.
        liveTradingBridge?.shutdown()
        liveTradingBridge = null
        reconciliationBridge?.shutdown()
        reconciliationBridge = null

        executor.shutdownNow()

        if (::web.isInitialized) {
            web.removeJavascriptInterface("AlgoNative")
            web.removeJavascriptInterface("LiveTradingNative")
            web.removeJavascriptInterface("ReconciliationNative")
            web.destroy()
        }

        super.onDestroy()
    }
}
