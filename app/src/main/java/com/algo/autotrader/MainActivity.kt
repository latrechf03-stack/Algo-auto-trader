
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
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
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

        web.webViewClient = WebViewClient()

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

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == pickFile) {

            val result = if (
                resultCode == RESULT_OK &&
                data?.data != null
            ) {
                arrayOf(data.data!!)
            } else {
                null
            }

            fileChooser?.onReceiveValue(result)
            fileChooser = null
        }
    }

    // إنشاء أو استرجاع مفتاح التشفير من Android Keystore
    private fun aesKey(): java.security.Key {

        val keyStore = java.security.KeyStore
            .getInstance("AndroidKeyStore")
            .apply {
                load(null)
            }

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

    // تشفير البيانات
    private fun encrypt(value: String): String {

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        cipher.init(
            Cipher.ENCRYPT_MODE,
            aesKey()
        )

        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))

        return Base64.encodeToString(
            cipher.iv + encrypted,
            Base64.NO_WRAP
        )
    }

    // فك التشفير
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

    inner class Bridge {

        // حفظ مفاتيح Binance مشفرة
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

        // اختبار الاتصال دون تجميد واجهة التطبيق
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

                    val timestamp = System.currentTimeMillis()

                    val query =
                        "timestamp=$timestamp&recvWindow=5000"

                    val mac = Mac.getInstance("HmacSHA256")

                    mac.init(
                        SecretKeySpec(
                            secret.toByteArray(Charsets.UTF_8),
                            "HmacSHA256"
                        )
                    )

                    val signature = mac
                        .doFinal(query.toByteArray(Charsets.UTF_8))
                        .joinToString("") {
                            String.format(
                                Locale.US,
                                "%02x",
                                it.toInt() and 0xff
                            )
                        }

                    val url = URL(
                        "https://api.binance.com/api/v3/account?" +
                            query +
                            "&signature=" +
                            signature
                    )

                    val connection =
                        url.openConnection() as HttpURLConnection

                    try {

                        connection.requestMethod = "GET"
                        connection.connectTimeout = 10000
                        connection.readTimeout = 10000

                        connection.setRequestProperty(
                            "X-MBX-APIKEY",
                            key
                        )

                        connection.setRequestProperty(
                            "Accept",
                            "application/json"
                        )

                        val responseCode = connection.responseCode

                        if (responseCode == 200) {

                            updateApiStatus(
                                "نجح الاتصال بحساب Binance"
                            )

                        } else {

                            val errorText = try {
                                connection.errorStream
                                    ?.bufferedReader()
                                    ?.use { it.readText() }
                                    .orEmpty()
                            } catch (e: Exception) {
                                ""
                            }

                            val message = when (responseCode) {
                                401 -> "مفتاح API غير صحيح أو غير مصرح"
                                403 -> "تم رفض الاتصال من Binance"
                                429 -> "طلبات كثيرة، حاول لاحقاً"
                                -1021 -> "اختلاف توقيت الجهاز عن Binance"
                                else -> "فشل الاتصال: HTTP $responseCode"
                            }

                            updateApiStatus(
                                if (errorText.isNotBlank()) {
                                    message
                                } else {
                                    message
                                }
                            )
                        }

                    } finally {
                        connection.disconnect()
                    }

                } catch (e: Exception) {

                    updateApiStatus(
                        "تعذر الاتصال: تحقق من الإنترنت والمفاتيح"
                    )
                }
            }

            // تعني أن عملية الاختبار بدأت، وليس أنها نجحت.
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
