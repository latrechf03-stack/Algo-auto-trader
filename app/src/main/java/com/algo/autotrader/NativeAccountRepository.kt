package com.algo.autotrader

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Application-scoped access to credentials and read-only account data.
 * API secrets remain in Android native code and are never returned to JavaScript.
 */
class NativeAccountRepository(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("secure_api", Context.MODE_PRIVATE)
    private val alias = "algo_binance_aes_key"

    data class Balances(
        val total: Double,
        val spot: Double,
        val funding: Double,
        val earn: Double,
        val spotFree: Double
    )

    fun credentials(): Pair<String, String> {
        val key = prefs.getString("key", null) ?: error("احفظ مفاتيح API أولاً")
        val secret = prefs.getString("secret", null) ?: error("احفظ مفاتيح API أولاً")
        return decrypt(key) to decrypt(secret)
    }

    fun saveCredentials(key: String, secret: String): Boolean {
        require(key.isNotBlank() && secret.isNotBlank()) { "أدخل المفتاحين أولاً" }
        return prefs.edit()
            .putString("key", encrypt(key.trim()))
            .putString("secret", encrypt(secret.trim()))
            .commit()
    }

    fun readBalances(): Balances {
        val (key, secret) = credentials()
        val wallets = JSONArray(signedRequest("GET", "/sapi/v1/asset/wallet/balance",
            "quoteAsset=USDT&needBalanceDetail=false", key, secret))
        var spot: Double? = null
        var funding: Double? = null
        for (i in 0 until wallets.length()) {
            val item = wallets.optJSONObject(i) ?: continue
            val name = item.optString("walletName").trim().lowercase(Locale.US)
            val amount = item.optString("balance").toDoubleOrNull()
            if (name == "spot") spot = amount
            if (name == "funding") funding = amount
        }
        val spotValue = spot ?: error("لم تُرجع Binance رصيد Spot")
        val fundingValue = funding ?: readFundingFallback(key, secret)
        val earn = JSONObject(signedRequest("GET", "/sapi/v1/simple-earn/account", "", key, secret))
            .optString("totalAmountInUSDT", "0").toDoubleOrNull()
            ?: error("قيمة Earn غير متاحة")
        val account = JSONObject(signedRequest("GET", "/api/v3/account", "", key, secret))
        val balances = account.optJSONArray("balances") ?: JSONArray()
        var free = 0.0
        for (i in 0 until balances.length()) {
            val item = balances.optJSONObject(i) ?: continue
            if (item.optString("asset").equals("USDT", true)) {
                free = item.optString("free", "0").toDoubleOrNull() ?: 0.0
                break
            }
        }
        return Balances(spotValue + fundingValue + earn, spotValue, fundingValue, earn, free)
    }

    fun readOpenOcoCount(): Int {
        val (key, secret) = credentials()
        val lists = JSONArray(signedRequest("GET", "/api/v3/openOrderList", "", key, secret))
        var count = 0
        for (i in 0 until lists.length()) {
            if (lists.optJSONObject(i)?.optString("listOrderStatus") == "EXECUTING") count++
        }
        return count
    }

    fun testConnection() {
        val (key, secret) = credentials()
        signedRequest("GET", "/api/v3/account", "", key, secret)
    }

    private fun readFundingFallback(key: String, secret: String): Double {
        val assets = JSONArray(signedRequest("POST", "/sapi/v1/asset/get-funding-asset",
            "needBtcValuation=true", key, secret))
        var btc = 0.0
        for (i in 0 until assets.length()) {
            btc += assets.optJSONObject(i)?.optString("btcValuation", "0")?.toDoubleOrNull() ?: 0.0
        }
        val ticker = JSONObject(publicRequest("/api/v3/ticker/price?symbol=BTCUSDT"))
        return btc * ticker.getString("price").toDouble()
    }

    private fun aesKey(): java.security.Key {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) ?: error("مفتاح التشفير غير موجود")
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        require(bytes.size > 12) { "بيانات التشفير غير صالحة" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aesKey(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    private fun signedRequest(method: String, path: String, params: String, key: String, secret: String): String {
        val query = (if (params.isBlank()) "" else "$params&") +
            "timestamp=${System.currentTimeMillis()}&recvWindow=10000"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val signature = mac.doFinal(query.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
        return request(method, "$path?$query&signature=$signature", key)
    }

    private fun publicRequest(path: String): String = request("GET", path, null)

    private fun request(method: String, pathAndQuery: String, key: String?): String {
        val connection = (URL("https://api.binance.com$pathAndQuery").openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            if (!key.isNullOrBlank()) connection.setRequestProperty("X-MBX-APIKEY", key)
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw IllegalStateException("Binance HTTP $status: ${body.take(300)}")
            return body
        } finally {
            connection.disconnect()
        }
    }
}
