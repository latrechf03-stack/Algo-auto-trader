package com.algo.autotrader

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Binance Spot read-only gateway for trade preflight.
 *
 * This class DOES NOT place, cancel, or amend orders.
 * It reads exchange filters, the free Spot USDT balance, and the latest price,
 * then delegates all sizing/risk validation to TradingPreflight.
 *
 * Keep API secrets in the Android native layer. Never expose them to WebView.
 */
class BinanceSpotGateway(
    private val baseUrl: String = "https://api.binance.com"
) {
    data class Preview(
        val plan: TradingPreflight.Plan,
        val currentPrice: BigDecimal,
        val spotFreeUsdt: BigDecimal,
        val totalCapitalUsdt: BigDecimal
    )

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun hmacSha256(payload: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
    }

    private fun http(
        method: String,
        path: String,
        query: String = "",
        apiKey: String? = null
    ): String {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(baseUrl + path + if (query.isNotEmpty()) "?$query" else "")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 12_000
                readTimeout = 12_000
                setRequestProperty("Accept", "application/json")
                if (!apiKey.isNullOrBlank()) setRequestProperty("X-MBX-APIKEY", apiKey)
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                // Do not include credentials or signed query strings in the thrown error.
                throw IllegalStateException("Binance HTTP $status: ${body.take(500)}")
            }
            return body
        } finally {
            connection?.disconnect()
        }
    }

    private fun signedGet(path: String, params: List<Pair<String, String>>, apiKey: String, secret: String): String {
        require(apiKey.isNotBlank() && secret.isNotBlank()) { "مفاتيح Binance غير متاحة" }
        val timestamp = System.currentTimeMillis().toString()
        val payload = (params + listOf("recvWindow" to "10000", "timestamp" to timestamp))
            .joinToString("&") { "${encode(it.first)}=${encode(it.second)}" }
        val signature = hmacSha256(payload, secret)
        return http("GET", path, "$payload&signature=$signature", apiKey)
    }

    /** Returns free USDT available in Spot only. No wallet transfers are performed. */
    fun readSpotFreeUsdt(apiKey: String, secret: String): BigDecimal {
        val json = JSONObject(signedGet("/api/v3/account", emptyList(), apiKey, secret))
        val balances = json.optJSONArray("balances") ?: JSONArray()
        for (i in 0 until balances.length()) {
            val item = balances.optJSONObject(i) ?: continue
            if (item.optString("asset").equals("USDT", ignoreCase = true)) {
                return item.optString("free", "0").toBigDecimalOrNull() ?: BigDecimal.ZERO
            }
        }
        return BigDecimal.ZERO
    }

    fun readLastPrice(symbol: String): BigDecimal {
        val normalized = normalizeSymbol(symbol)
        val json = JSONObject(http("GET", "/api/v3/ticker/price", "symbol=${encode(normalized)}"))
        return json.getString("price").toBigDecimal()
    }

    /**
     * Reads PRICE_FILTER, LOT_SIZE and MIN_NOTIONAL/NOTIONAL from exchangeInfo.
     * Filters are parsed by filterType, not by array position.
     */
    fun readSymbolRules(symbol: String): TradingPreflight.SymbolRules {
        val normalized = normalizeSymbol(symbol)
        val json = JSONObject(http("GET", "/api/v3/exchangeInfo", "symbol=${encode(normalized)}"))
        val symbols = json.optJSONArray("symbols") ?: throw IllegalStateException("لا توجد بيانات للزوج")
        require(symbols.length() == 1) { "زوج Binance غير موجود أو غير فريد" }

        val info = symbols.getJSONObject(0)
        require(info.optString("status") == "TRADING") { "الزوج غير متاح للتداول حالياً" }
        require(info.optString("quoteAsset") == "USDT") { "الزوج ليس مقابل USDT" }

        val filters = info.optJSONArray("filters") ?: JSONArray()
        var minPrice = BigDecimal.ZERO
        var maxPrice = BigDecimal.ZERO
        var tickSize: BigDecimal? = null
        var minQty: BigDecimal? = null
        var maxQty: BigDecimal? = null
        var stepSize: BigDecimal? = null
        var minNotional = BigDecimal.ZERO

        for (i in 0 until filters.length()) {
            val filter = filters.getJSONObject(i)
            when (filter.optString("filterType")) {
                "PRICE_FILTER" -> {
                    minPrice = decimal(filter, "minPrice")
                    maxPrice = decimal(filter, "maxPrice")
                    tickSize = decimal(filter, "tickSize")
                }
                "LOT_SIZE" -> {
                    minQty = decimal(filter, "minQty")
                    maxQty = decimal(filter, "maxQty")
                    stepSize = decimal(filter, "stepSize")
                }
                "MIN_NOTIONAL" -> {
                    minNotional = decimal(filter, "minNotional")
                }
                "NOTIONAL" -> {
                    val candidate = decimal(filter, "minNotional")
                    if (candidate > minNotional) minNotional = candidate
                }
            }
        }

        return TradingPreflight.SymbolRules(
            baseAsset = info.getString("baseAsset"),
            stepSize = stepSize ?: error("فلتر LOT_SIZE غير متاح"),
            minQty = minQty ?: error("minQty غير متاح"),
            maxQty = maxQty ?: error("maxQty غير متاح"),
            tickSize = tickSize ?: error("فلتر PRICE_FILTER غير متاح"),
            minPrice = minPrice,
            maxPrice = maxPrice,
            minNotional = minNotional
        )
    }


    /**
     * Reads the low of the exact signal candle for the selected supported
     * interval, and refuses to use it until Binance reports it as closed.
     */
    fun readClosedCandleLow(
        symbol: String,
        candleOpenTime: Long,
        interval: String
    ): BigDecimal {
        val normalized = normalizeSymbol(symbol)
        val safeInterval = interval.trim().lowercase(Locale.US)
        require(safeInterval in setOf("1h", "2h", "4h")) { "الفريم الزمني غير مدعوم" }
        require(candleOpenTime > 0) { "وقت شمعة الإشارة غير صالح" }
        val json = JSONArray(
            http(
                "GET",
                "/api/v3/klines",
                "symbol=${encode(normalized)}&interval=$safeInterval&startTime=$candleOpenTime&limit=1"
            )
        )
        require(json.length() == 1) { "لم يتم العثور على شمعة الإشارة المطلوبة" }
        val candle = json.getJSONArray(0)
        require(candle.getLong(0) == candleOpenTime) { "بيانات الشمعة لا تطابق الإشارة" }
        val serverTime = JSONObject(http("GET", "/api/v3/time")).getLong("serverTime")
        require(candle.getLong(6) <= serverTime) {
            "شمعة الإشارة لم تغلق بعد؛ انتظر إغلاق ${safeInterval.uppercase(Locale.US)} قبل حساب مستويات المحاكاة"
        }
        return candle.getString(3).toBigDecimal()
    }

    /**
     * Creates a validation preview only. It never submits an order.
     * totalCapitalUsdt should be the latest combined account value already
     * calculated by the native balance reader; spot free is fetched live here.
     */
    fun createPreview(
        symbol: String,
        totalCapitalUsdt: BigDecimal,
        signalClose: BigDecimal,
        signalLow: BigDecimal,
        stopLimitGapPercent: BigDecimal = BigDecimal("0.20"),
        openTradesCount: Int,
        apiKey: String,
        secret: String
    ): Preview {
        require(totalCapitalUsdt.signum() > 0) { "إجمالي رأس المال غير صالح" }
        val normalized = normalizeSymbol(symbol)
        val spotFree = readSpotFreeUsdt(apiKey, secret)
        val price = readLastPrice(normalized)
        val rules = readSymbolRules(normalized)

        val plan = TradingPreflight.buildPlan(
            TradingPreflight.Request(
                symbol = normalized,
                totalCapitalUsdt = totalCapitalUsdt,
                spotFreeUsdt = spotFree,
                currentPrice = price,
                signalClose = signalClose,
                signalLow = signalLow,
                stopLimitGapPercent = stopLimitGapPercent,
                openTradesCount = openTradesCount,
                rules = rules
            )
        )
        return Preview(plan, price, spotFree, totalCapitalUsdt)
    }

    private fun normalizeSymbol(symbol: String): String {
        val normalized = symbol.trim().uppercase(Locale.US)
        require(normalized.matches(Regex("[A-Z0-9]{5,24}")) && normalized.endsWith("USDT")) {
            "يسمح فقط برموز Spot USDT الصحيحة"
        }
        return normalized
    }

    private fun decimal(json: JSONObject, key: String): BigDecimal =
        json.optString(key, "0").toBigDecimalOrNull()
            ?: throw IllegalStateException("قيمة Binance غير صالحة: $key")
}
