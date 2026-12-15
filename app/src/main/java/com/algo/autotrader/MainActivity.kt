
package com.algo.autotrader

import android.app.Activity
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.net.Uri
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

    private val prefs by lazy {
        getSharedPreferences("secure_api", MODE_PRIVATE)
    }

    private val alias = "algo_binance_aes_key"

    private var fileChooser: ValueCallback<Array<Uri>>? = null
    private val pickFile = 701

    private val executor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupWebView()
    }

    private fun setupWebView() {
        web = WebView(this)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
        }

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                installBalanceCard()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileChooser?.onReceiveValue(null)
                fileChooser = callback

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "text/csv"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }

                return try {
                    startActivityForResult(
                        Intent.createChooser(intent, "اختر ملف CSV"),
                        pickFile
                    )
                    true
                } catch (e: Exception) {
                    fileChooser?.onReceiveValue(null)
                    fileChooser = null
                    false
                }
            }
        }

        web.addJavascriptInterface(Bridge(), "AlgoNative")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    private fun installBalanceCard() {
        if (!::web.isInitialized) return

        web.evaluateJavascript(
            """
            (function(){
                if(document.getElementById('nativeBalanceCard')) return;

                var api = document.getElementById('apiStatus');
                if(!api) return;

                var parent = api.closest('.card');
                if(!parent) return;

                var card = document.createElement('section');
                card.id = 'nativeBalanceCard';
                card.className = 'card';

                card.innerHTML = `
                    <div class="sectionhead">
                        <b>إجمالي أرصدة Binance</b>
                        <span class="muted" id="balanceStatus">
                            لم يتم التحديث
                        </span>
                    </div>

                    <div class="stat">
                        <strong id="usdtBalance" dir="ltr"
                            style="font-size:27px">--</strong>
                        <span>الإجمالي التقديري بعملة USDT</span>
                    </div>

                    <div style="
                        display:grid;
                        grid-template-columns:1fr 1fr;
                        gap:10px;
                        margin-top:14px;
                    ">
                        <div class="stat">
                            <strong id="spotBalance" dir="ltr">--</strong>
                            <span>Spot</span>
                        </div>

                        <div class="stat">
                            <strong id="fundingBalance" dir="ltr">--</strong>
                            <span>Funding</span>
                        </div>

                        <div class="stat">
                            <strong id="earnBalance" dir="ltr">--</strong>
                            <span>Earn</span>
                        </div>

                        <div class="stat">
                            <strong id="totalBalance" dir="ltr">--</strong>
                            <span>مجموع المحافظ</span>
                        </div>
                    </div>

                    <div class="actions" style="margin-top:14px">
                        <button id="refreshBalance" class="btn">
                            تحديث جميع الأرصدة
                        </button>
                    </div>
                `;

                parent.insertAdjacentElement('afterend', card);

                document.getElementById('refreshBalance')
                    .addEventListener('click', function(){
                        if(window.AlgoNative){
                            window.AlgoNative.refreshUsdtBalance();
                        }
                    });
            })();
            """.trimIndent(),
            null
        )
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == pickFile) {
            val result = if (
                resultCode == RESULT_OK && data?.data != null
            ) {
                arrayOf(data.data!!)
            } else {
                null
            }

            fileChooser?.onReceiveValue(result)
            fileChooser = null
        }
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

    private fun formatAmount(value: Double): String {
        return String.format(
            Locale.US,
            "%.8f",
            value
        ).trimEnd('0').trimEnd('.').ifEmpty { "0" }
    }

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
        status: String
    ) {
        runOnUiThread {
            if (!::web.isInitialized) return@runOnUiThread

            val jsTotal = JSONObject.quote(total)
            val jsSpot = JSONObject.quote(spot)
            val jsFunding = JSONObject.quote(funding)
            val jsEarn = JSONObject.quote(earn)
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
                    put('balanceStatus', $jsStatus);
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

        // قراءة قيمة المحافظ بعملة USDT من واجهة Binance.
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
                if (name == "spot") {
                    result.spot = balance
                }

                if (name == "funding") {
                    result.funding = balance
                }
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
        // بديل احتياطي إذا لم تُرجع واجهة المحافظ Funding.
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

    inner class Bridge {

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

        @JavascriptInterface
        fun refreshUsdtBalance(): Boolean {
            val encryptedKey = prefs.getString("key", null)
            val encryptedSecret = prefs.getString("secret", null)

            if (encryptedKey.isNullOrBlank() ||
                encryptedSecret.isNullOrBlank()
            ) {
                updateBalanceDisplay(
                    "--", "--", "--", "--",
                    "احفظ مفاتيح API أولاً"
                )
                return false
            }

            updateBalanceDisplay(
                "--", "--", "--", "--",
                "جارٍ قراءة المحافظ الثلاث..."
            )

            executor.execute {
                try {
                    val key = decrypt(encryptedKey)
                    val secret = decrypt(encryptedSecret)

                    val wallets = readSpotAndFunding(key, secret)

                    val spot = wallets.spot
                        ?: throw Exception(
                            "لم تُرجع Binance رصيد Spot"
                        )

                    val funding = wallets.funding
                        ?: readFundingFallback(key, secret)

                    val earn = readEarnBalance(key, secret)

                    val total = spot + funding + earn

                    updateBalanceDisplay(
                        formatAmount(total),
                        formatAmount(spot),
                        formatAmount(funding),
                        formatAmount(earn),
                        "تمت قراءة المحافظ الثلاث بنجاح"
                    )

                } catch (e: Exception) {
                    updateBalanceDisplay(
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
        executor.shutdownNow()

        if (::web.isInitialized) {
            web.removeJavascriptInterface("AlgoNative")
            web.destroy()
        }

        super.onDestroy()
    }
}
