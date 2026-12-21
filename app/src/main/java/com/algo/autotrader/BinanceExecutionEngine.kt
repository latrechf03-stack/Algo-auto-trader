
package com.algo.autotrader

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Binance Spot execution module.
 *
 * SAFETY:
 * - Live trading is OFF by default.
 * - No order can be sent unless both the persisted app setting and
 *   the explicit confirmation phrase are supplied.
 * - POST requests are never automatically retried.
 * - An uncertain BUY or OCO result is persisted and must be reconciled.
 * - No automatic market sell is sent if OCO placement fails.
 *
 * This class is deliberately not connected to the UI in this stage.
 */
class BinanceExecutionEngine(
    context: Context,
    private val baseUrl: String = BASE_URL
) {

    companion object {
        const val CONFIRMATION_PHRASE = "I_ACCEPT_REAL_SPOT_ORDERS"
        private const val BASE_URL = "https://api.binance.com"
        private const val PREFS = "algo_trade_execution"
        private const val STATE_PREFIX = "trade:"
        private const val MAX_OPEN_TRADES = 10
        private const val RECV_WINDOW = 5000L

        private val PROCESS_EXECUTION_LOCK = Any()

        /**
         * One shared client for all engine instances.
         *
         * Critical safety settings:
         * - retryOnConnectionFailure(false): never retry a failed POST.
         * - followRedirects(false): never replay an order through a redirect.
         * - followSslRedirects(false): never replay an order through an SSL redirect.
         */
        private val HTTP_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        private val FORM_MEDIA_TYPE =
            "application/x-www-form-urlencoded".toMediaType()
    }

    enum class TradeState {
        BUY_SUBMITTING,
        BUY_UNKNOWN,
        BUY_REJECTED,
        OCO_SUBMITTING,
        OCO_UNKNOWN,
        BOUGHT_UNPROTECTED,
        PROTECTED,
        CLOSED,
        MANUAL_REVIEW
    }

    data class ExecutionRequest(
        val signalId: String,
        val plan: TradingPreflight.Plan
    )

    data class ExecutionResult(
        val signalId: String,
        val state: TradeState,
        val message: String,
        val buyOrderId: String? = null,
        val ocoOrderListId: String? = null,
        val executedBaseQty: String? = null,
        val averageFillPrice: String? = null
    )

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isLiveTradingEnabled(): Boolean =
        prefs.getBoolean("live_trading_enabled", false)

    fun setLiveTradingEnabled(enabled: Boolean) {
        check(prefs.edit().putBoolean("live_trading_enabled", enabled).commit()) {
            "تعذر حفظ إعداد التداول الحقيقي"
        }
    }

    fun execute(
        request: ExecutionRequest,
        apiKey: String,
        secret: String,
        explicitConfirmation: String
    ): ExecutionResult = synchronized(PROCESS_EXECUTION_LOCK) {

        val signalId = request.signalId.trim()

        require(signalId.matches(Regex("[A-Za-z0-9._:-]{8,160}"))) {
            "معرّف الإشارة غير صالح"
        }

        require(apiKey.isNotBlank() && secret.isNotBlank()) {
            "مفاتيح Binance غير متاحة"
        }

        TradingPreflight.requireLiveTradingAuthorization(
            isLiveTradingEnabled(),
            if (explicitConfirmation == CONFIRMATION_PHRASE)
                TradingPreflight.REQUIRED_CONFIRMATION
            else
                explicitConfirmation
        )

        if (prefs.contains(stateKey(signalId))) {
            val existing = readState(signalId) ?: TradeState.MANUAL_REVIEW
            return@synchronized resultFromStored(signalId, existing)
        }

        // Before reserving another slot, release only OCO positions whose Binance
        // order list is ALL_DONE and whose individual leg is confirmed FILLED.
        reconcileFilledOcoPositions(apiKey, secret)
        val reservedCount = countReservedPositions()

        val selectedMaxOpenTrades = request.plan.maxOpenTrades.coerceIn(1, TradingPreflight.MAX_CAPITAL_SHARES)
        // Read Binance's actual open OCO order lists immediately before any BUY.
        // If Binance cannot confirm this count, signedGetArray throws and execution
        // stops here (fail-closed). The local reservation count remains an extra guard.
        val openOcoCount = readOpenOcoOrderListCount(apiKey, secret)
        check(ExecutionSafetyPolicy.canStartAnotherPosition(
            openOcoCount,
            reservedCount,
            selectedMaxOpenTrades
        )) {
            "تم منع الشراء: أوامر OCO المفتوحة ($openOcoCount) أو الصفقات المحجوزة ($reservedCount) بلغت حد الحصص المختار ($selectedMaxOpenTrades)"
        }

        val symbol = request.plan.symbol.uppercase(Locale.US)

        require(symbol.endsWith("USDT")) {
            "يسمح بأزواج USDT فقط"
        }

        val symbolInfo = fetchSymbolInfo(symbol)

        check(symbolInfo.optString("status") == "TRADING") {
            "الزوج غير متاح للتداول حالياً"
        }

        val filters = parseFilters(symbolInfo)

        validateLimitPrice(request.plan.targetPrice, filters, "سعر الهدف")
        validateLimitPrice(request.plan.stopTriggerPrice, filters, "سعر وقف الخسارة")
        validateLimitPrice(request.plan.stopLimitPrice, filters, "سعر Stop Limit")

        val currentPrice = publicTickerPrice(symbol)

        check(request.plan.targetPrice > currentPrice) {
            "تم إلغاء الإشارة: الهدف لم يعد أعلى من السعر الحالي"
        }

        check(currentPrice > request.plan.stopTriggerPrice) {
            "تم إلغاء الإشارة: السعر الحالي أصبح دون وقف الخسارة"
        }

        val balances = signedGet(
            "/api/v3/account",
            emptyList(),
            apiKey,
            secret
        ).getJSONArray("balances")

        val freeUsdt = findFreeBalance(balances, "USDT")

        val quoteBudget = request.plan.quoteBudgetUsdt
            .min(freeUsdt)
            .setScale(8, RoundingMode.DOWN)

        check(quoteBudget.signum() > 0) {
            "لا يوجد USDT حر كافٍ في Spot"
        }

        check(quoteBudget >= filters.minNotionalMarket) {
            "ميزانية الصفقة أقل من الحد الأدنى الحالي للزوج"
        }

        val persistedBeforeBuy = JSONObject()
            .put("signalId", signalId)
            .put("symbol", symbol)
            .put("state", TradeState.BUY_SUBMITTING.name)
            .put("createdAt", System.currentTimeMillis())
            .put("quoteBudget", quoteBudget.toPlainString())
            .put("targetPrice", request.plan.targetPrice)
            .put("stopTriggerPrice", request.plan.stopTriggerPrice)
            .put("stopLimitPrice", request.plan.stopLimitPrice)

        check(
            prefs.edit()
                .putString(stateKey(signalId), persistedBeforeBuy.toString())
                .commit()
        ) {
            "تعذر حفظ سجل الصفقة قبل الشراء؛ تم إيقاف التنفيذ"
        }

        val buyClientOrderId = clientId("b")

        val buyIntent = readStateObject(signalId)
            ?: JSONObject().put("signalId", signalId)

        buyIntent.put("buyClientOrderId", buyClientOrderId)
            .put("state", TradeState.BUY_SUBMITTING.name)
            .put("buySubmitStartedAt", System.currentTimeMillis())

        check(
            prefs.edit()
                .putString(stateKey(signalId), buyIntent.toString())
                .commit()
        ) {
            "تعذر حفظ معرّف أمر الشراء؛ تم إيقاف الإرسال"
        }

        val buyParams = listOf(
            "symbol" to symbol,
            "side" to "BUY",
            "type" to "MARKET",
            "quoteOrderQty" to decimalText(quoteBudget),
            "newOrderRespType" to "FULL",
            "newClientOrderId" to buyClientOrderId
        )

        val buyResponse = try {
            signedPost("/api/v3/order", buyParams, apiKey, secret)
        } catch (e: UnknownExecutionException) {
            updateState(
                signalId,
                TradeState.BUY_UNKNOWN,
                e.message ?: "حالة الشراء غير معروفة"
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BUY_UNKNOWN,
                "حالة تنفيذ الشراء غير معروفة. لا تعاود المحاولة قبل مراجعة سجل Binance."
            )
        } catch (e: Exception) {
            updateState(
                signalId,
                TradeState.BUY_REJECTED,
                e.message ?: "رفض طلب الشراء"
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BUY_REJECTED,
                "لم يتم تأكيد الشراء: ${safeMessage(e)}"
            )
        }

        val buyOrderId = buyResponse.optString("orderId", "")

        val executedQty = buyResponse.optString("executedQty", "0")
            .toBigDecimalOrNull() ?: BigDecimal.ZERO

        if (executedQty.signum() <= 0) {
            updateState(
                signalId,
                TradeState.BUY_REJECTED,
                "لم تُنفذ أي كمية"
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BUY_REJECTED,
                "لم تُنفذ أي كمية من أمر الشراء.",
                buyOrderId = buyOrderId.ifBlank { null }
            )
        }

        val fills = buyResponse.optJSONArray("fills") ?: JSONArray()

        if (fills.length() == 0) {
            updateState(
                signalId,
                TradeState.BOUGHT_UNPROTECTED,
                "تم تنفيذ شراء لكن لا تتوفر تفاصيل fills للتحقق من صافي الكمية."
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BOUGHT_UNPROTECTED,
                "تم الشراء، لكن تعذر التحقق من صافي الكمية والعمولة. لم يتم إنشاء OCO؛ راجع الحساب فوراً.",
                buyOrderId = buyOrderId,
                executedBaseQty = decimalText(executedQty)
            )
        }

        val fillCommissions =
            mutableListOf<TradingPreflight.FillCommission>()

        var quoteSpent = BigDecimal.ZERO
        var baseFilled = BigDecimal.ZERO

        for (i in 0 until fills.length()) {
            val fill = fills.getJSONObject(i)

            val qty = fill.optString("qty", "0")
                .toBigDecimalOrNull() ?: BigDecimal.ZERO

            val price = fill.optString("price", "0")
                .toBigDecimalOrNull() ?: BigDecimal.ZERO

            val commission = fill.optString("commission", "0")
                .toBigDecimalOrNull() ?: BigDecimal.ZERO

            val commissionAsset = fill.optString("commissionAsset", "")

            baseFilled = baseFilled.add(qty)
            quoteSpent = quoteSpent.add(qty.multiply(price))

            fillCommissions.add(
                TradingPreflight.FillCommission(
                    commission,
                    commissionAsset
                )
            )
        }

        val baseAsset = symbolInfo.getString("baseAsset")

        val netQty = try {
            TradingPreflight.netBaseQuantity(
                baseFilled,
                fillCommissions,
                baseAsset
            )
        } catch (e: Exception) {
            updateState(
                signalId,
                TradeState.BOUGHT_UNPROTECTED,
                "شراء منفذ لكن صافي الكمية غير صالح: ${safeMessage(e)}"
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BOUGHT_UNPROTECTED,
                "تم الشراء لكن لا يمكن تحديد الكمية الصافية للحماية. تدخّل يدوياً.",
                buyOrderId = buyOrderId,
                executedBaseQty = decimalText(baseFilled)
            )
        }

        val avgFill = if (baseFilled.signum() > 0) {
            quoteSpent.divide(baseFilled, 16, RoundingMode.HALF_UP)
        } else {
            BigDecimal.ZERO
        }

        val postBuyPrice = publicTickerPrice(symbol)

        val target = request.plan.targetPrice
        val stop = request.plan.stopTriggerPrice
        val stopLimit = request.plan.stopLimitPrice

        if (!(target > postBuyPrice && postBuyPrice > stop && stopLimit < stop)) {
            updateBoughtState(
                signalId,
                buyOrderId,
                netQty,
                avgFill,
                TradeState.BOUGHT_UNPROTECTED,
                "السعر تحرك بعد الشراء وأصبحت شروط OCO غير صالحة."
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BOUGHT_UNPROTECTED,
                "تم الشراء لكن تغير السعر وأصبحت مستويات OCO غير صالحة. الصفقة غير محمية؛ تدخّل فوراً.",
                buyOrderId = buyOrderId,
                executedBaseQty = decimalText(netQty),
                averageFillPrice = decimalText(avgFill)
            )
        }

        val ocoQty = TradingPreflight.roundDownToStep(
            netQty,
            filters.stepSize
        )

        if (
            ocoQty < filters.minQty ||
            ocoQty > filters.maxQty ||
            ocoQty.multiply(postBuyPrice) < filters.minNotionalLimit
        ) {
            updateBoughtState(
                signalId,
                buyOrderId,
                netQty,
                avgFill,
                TradeState.BOUGHT_UNPROTECTED,
                "صافي الكمية بعد العمولة لا يطابق فلاتر OCO."
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BOUGHT_UNPROTECTED,
                "تم الشراء لكن الكمية الصافية لا تطابق فلاتر OCO. الصفقة غير محمية؛ تدخّل فوراً.",
                buyOrderId = buyOrderId,
                executedBaseQty = decimalText(netQty),
                averageFillPrice = decimalText(avgFill)
            )
        }

        val listClientOrderId = clientId("l")
        val aboveClientOrderId = clientId("t")
        val belowClientOrderId = clientId("s")

        val ocoIntent = readStateObject(signalId)
            ?: JSONObject().put("signalId", signalId)

        ocoIntent.put("state", TradeState.OCO_SUBMITTING.name)
            .put("listClientOrderId", listClientOrderId)
            .put("aboveClientOrderId", aboveClientOrderId)
            .put("belowClientOrderId", belowClientOrderId)
            .put("ocoSubmitStartedAt", System.currentTimeMillis())

        check(
            prefs.edit()
                .putString(stateKey(signalId), ocoIntent.toString())
                .commit()
        ) {
            "تعذر حفظ نية OCO؛ لن يتم إرسال طلب الحماية"
        }

        val ocoParams = listOf(
            "symbol" to symbol,
            "side" to "SELL",
            "quantity" to decimalText(ocoQty),
            "aboveType" to "LIMIT_MAKER",
            "abovePrice" to decimalText(target),
            "belowType" to "STOP_LOSS_LIMIT",
            "belowStopPrice" to decimalText(stop),
            "belowPrice" to decimalText(stopLimit),
            "belowTimeInForce" to "GTC",
            "listClientOrderId" to listClientOrderId,
            "aboveClientOrderId" to aboveClientOrderId,
            "belowClientOrderId" to belowClientOrderId,
            "newOrderRespType" to "RESULT"
        )

        val ocoResponse = try {
            signedPost(
                "/api/v3/orderList/oco",
                ocoParams,
                apiKey,
                secret
            )
        } catch (e: UnknownExecutionException) {
            updateBoughtState(
                signalId,
                buyOrderId,
                netQty,
                avgFill,
                TradeState.OCO_UNKNOWN,
                "نتيجة إرسال OCO غير معروفة: ${safeMessage(e)}. لا تعاود الإرسال قبل الاستعلام عن listClientOrderId=$listClientOrderId"
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.OCO_UNKNOWN,
                "تم الشراء، لكن نتيجة طلب OCO غير معروفة بسبب انقطاع الاتصال. لا تعاود إنشاء OCO؛ تحقق من Binance باستخدام معرّف القائمة المحفوظ.",
                buyOrderId = buyOrderId,
                executedBaseQty = decimalText(netQty),
                averageFillPrice = decimalText(avgFill)
            )
        } catch (e: Exception) {
            updateBoughtState(
                signalId,
                buyOrderId,
                netQty,
                avgFill,
                TradeState.BOUGHT_UNPROTECTED,
                "رفض Binance طلب OCO: ${safeMessage(e)}"
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.BOUGHT_UNPROTECTED,
                "تم الشراء ورفض Binance طلب OCO. الصفقة غير محمية؛ يلزم تدخل يدوي.",
                buyOrderId = buyOrderId,
                executedBaseQty = decimalText(netQty),
                averageFillPrice = decimalText(avgFill)
            )
        }

        val listId = ocoResponse.optLong("orderListId", -1L)
        val orderListStatus = ocoResponse.optString("listOrderStatus", "")
        val orders = ocoResponse.optJSONArray("orders")

        if (
            listId < 0L ||
            orders == null ||
            orders.length() != 2 ||
            orderListStatus != "EXECUTING"
        ) {
            updateBoughtState(
                signalId,
                buyOrderId,
                netQty,
                avgFill,
                TradeState.OCO_UNKNOWN,
                "استجابة OCO غير مكتملة؛ لا تعاود الإرسال قبل الاستعلام عن listClientOrderId=$listClientOrderId"
            )

            return@synchronized ExecutionResult(
                signalId,
                TradeState.OCO_UNKNOWN,
                "الشراء منفذ، لكن تأكيد OCO غير مكتمل. لا تعاود إرسال OCO قبل التحقق من Binance باستخدام معرّف القائمة المحفوظ.",
                buyOrderId = buyOrderId,
                executedBaseQty = decimalText(netQty),
                averageFillPrice = decimalText(avgFill)
            )
        }

        val protectedRecord = readStateObject(signalId)
            ?: JSONObject().put("signalId", signalId)

        protectedRecord.put("state", TradeState.PROTECTED.name)
            .put("buyOrderId", buyOrderId)
            .put("ocoOrderListId", listId)
            .put("executedBaseQty", decimalText(netQty))
            .put("averageFillPrice", decimalText(avgFill))
            .put("ocoQuantity", decimalText(ocoQty))
            .put("protectedAt", System.currentTimeMillis())

        val protectedSaved = prefs.edit()
            .putString(stateKey(signalId), protectedRecord.toString())
            .commit()

        if (!protectedSaved) {
            return@synchronized ExecutionResult(
                signalId,
                TradeState.OCO_UNKNOWN,
                "Binance أعادت تأكيد OCO، لكن تعذر حفظ الحالة محلياً. لا ترسل OCO مرة أخرى؛ راجع قائمة الأوامر في Binance.",
                buyOrderId = buyOrderId,
                ocoOrderListId = listId.toString(),
                executedBaseQty = decimalText(netQty),
                averageFillPrice = decimalText(avgFill)
            )
        }

        ExecutionResult(
            signalId,
            TradeState.PROTECTED,
            "تم الشراء وتم تأكيد إنشاء OCO من Binance.",
            buyOrderId = buyOrderId,
            ocoOrderListId = listId.toString(),
            executedBaseQty = decimalText(netQty),
            averageFillPrice = decimalText(avgFill)
        )
    }

    private data class Filters(
        val minQty: BigDecimal,
        val maxQty: BigDecimal,
        val stepSize: BigDecimal,
        val tickSize: BigDecimal,
        val minPrice: BigDecimal,
        val maxPrice: BigDecimal,
        val minNotionalLimit: BigDecimal,
        val minNotionalMarket: BigDecimal
    )

    private fun parseFilters(info: JSONObject): Filters {
        val array = info.getJSONArray("filters")

        var lot: JSONObject? = null
        var price: JSONObject? = null
        var marketLot: JSONObject? = null

        var minNotionalLimit = BigDecimal.ZERO
        var minNotionalMarket = BigDecimal.ZERO

        for (i in 0 until array.length()) {
            val f = array.getJSONObject(i)

            when (f.optString("filterType")) {
                "LOT_SIZE" -> lot = f
                "PRICE_FILTER" -> price = f
                "MARKET_LOT_SIZE" -> marketLot = f

                "MIN_NOTIONAL" -> {
                    val value = decimal(f, "minNotional")
                    minNotionalLimit = maxOf(minNotionalLimit, value)

                    if (f.optBoolean("applyToMarket", true)) {
                        minNotionalMarket = maxOf(minNotionalMarket, value)
                    }
                }

                "NOTIONAL" -> {
                    val value = decimal(f, "minNotional")
                    minNotionalLimit = maxOf(minNotionalLimit, value)

                    if (f.optBoolean("applyMinToMarket", true)) {
                        minNotionalMarket = maxOf(minNotionalMarket, value)
                    }
                }
            }
        }

        val l = lot ?: throw IllegalStateException("LOT_SIZE غير موجود")
        val p = price ?: throw IllegalStateException("PRICE_FILTER غير موجود")

        marketLot?.let { /* market buy uses quoteOrderQty */ }

        return Filters(
            minQty = decimal(l, "minQty"),
            maxQty = decimal(l, "maxQty"),
            stepSize = decimal(l, "stepSize"),
            tickSize = decimal(p, "tickSize"),
            minPrice = decimal(p, "minPrice"),
            maxPrice = decimal(p, "maxPrice"),
            minNotionalLimit = minNotionalLimit,
            minNotionalMarket = minNotionalMarket
        )
    }

    private fun fetchSymbolInfo(symbol: String): JSONObject {
        val response = publicGet(
            "/api/v3/exchangeInfo?symbol=${enc(symbol)}"
        )

        val symbols = response.getJSONArray("symbols")

        require(symbols.length() == 1) {
            "تعذر العثور على معلومات الزوج"
        }

        return symbols.getJSONObject(0)
    }

    private fun publicTickerPrice(symbol: String): BigDecimal {
        val json = publicGet(
            "/api/v3/ticker/price?symbol=${enc(symbol)}"
        )

        return json.getString("price").toBigDecimal()
    }

    private fun validateLimitPrice(
        value: BigDecimal,
        filters: Filters,
        label: String
    ) {
        require(value.signum() > 0) {
            "$label غير صالح"
        }

        require(filters.minPrice.signum() <= 0 || value >= filters.minPrice) {
            "$label أقل من الحد الأدنى الحالي للزوج"
        }

        require(filters.maxPrice.signum() <= 0 || value <= filters.maxPrice) {
            "$label أعلى من الحد الأقصى الحالي للزوج"
        }

        val offset =
            if (filters.minPrice.signum() > 0)
                value.subtract(filters.minPrice)
            else
                value

        require(
            offset.remainder(filters.tickSize)
                .compareTo(BigDecimal.ZERO) == 0
        ) {
            "$label لا يطابق tickSize الحالي"
        }
    }

    private fun findFreeBalance(
        balances: JSONArray,
        asset: String
    ): BigDecimal {
        for (i in 0 until balances.length()) {
            val item = balances.getJSONObject(i)

            if (item.optString("asset") == asset) {
                return item.optString("free", "0").toBigDecimal()
            }
        }

        return BigDecimal.ZERO
    }

    private fun signedGet(
        path: String,
        params: List<Pair<String, String>>,
        key: String,
        secret: String
    ): JSONObject = signedRequest("GET", path, params, key, secret)

    /** Reads an authenticated Binance endpoint whose response is a JSON array. */
    private fun signedGetArray(
        path: String,
        params: List<Pair<String, String>>,
        key: String,
        secret: String
    ): JSONArray {
        require(key.isNotBlank() && secret.isNotBlank()) { "مفاتيح Binance غير متاحة" }
        val all = params + listOf(
            "recvWindow" to RECV_WINDOW.toString(),
            "timestamp" to System.currentTimeMillis().toString()
        )
        val query = all.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }
        val signature = hmacSha256(query, secret)
        val request = Request.Builder()
            .url("$baseUrl$path?$query&signature=$signature")
            .header("X-MBX-APIKEY", key)
            .header("Accept", "application/json")
            .get()
            .build()

        HTTP_CLIENT.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Binance HTTP ${response.code}: ${body.take(500)}")
            }
            return JSONArray(body)
        }
    }

    /** Number of OCO order lists currently open on this Binance Spot account. */
    private fun readOpenOcoOrderListCount(key: String, secret: String): Int {
        val lists = signedGetArray("/api/v3/openOrderList", emptyList(), key, secret)
        var count = 0
        for (i in 0 until lists.length()) {
            val item = lists.optJSONObject(i) ?: continue
            if (item.optString("listOrderStatus") == "EXECUTING") count++
        }
        return count
    }

    private fun signedPost(
        path: String,
        params: List<Pair<String, String>>,
        key: String,
        secret: String
    ): JSONObject = signedRequest("POST", path, params, key, secret)

    internal fun signedRequest(
        method: String,
        path: String,
        params: List<Pair<String, String>>,
        key: String,
        secret: String
    ): JSONObject {
        require(method == "GET" || method == "POST") {
            "HTTP method غير مدعوم"
        }

        val all = params + listOf(
            "recvWindow" to RECV_WINDOW.toString(),
            "timestamp" to System.currentTimeMillis().toString()
        )

        val query = all.joinToString("&") {
            "${enc(it.first)}=${enc(it.second)}"
        }

        val signature = hmacSha256(query, secret)
        val fullUrl = "$baseUrl$path?$query&signature=$signature"

        val body = if (method == "POST") {
            ByteArray(0).toRequestBody(FORM_MEDIA_TYPE)
        } else {
            null
        }

        val request = Request.Builder()
            .url(fullUrl)
            .header("X-MBX-APIKEY", key)
            .header("Accept", "application/json")
            .apply {
                if (method == "POST") {
                    header(
                        "Content-Type",
                        "application/x-www-form-urlencoded"
                    )
                    post(body!!)
                } else {
                    get()
                }
            }
            .build()

        try {
            HTTP_CLIENT.newCall(request).execute().use { response ->
                val code = response.code
                val responseBody = response.body?.string().orEmpty()

                if (code >= 500) {
                    if (method == "POST") {
                        throw UnknownExecutionException(
                            "Binance HTTP $code: $responseBody"
                        )
                    }

                    throw IllegalStateException(
                        "Binance HTTP $code: $responseBody"
                    )
                }

                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        "Binance HTTP $code: $responseBody"
                    )
                }

                return try {
                    JSONObject(responseBody)
                } catch (e: Exception) {
                    if (method == "POST") {
                        throw UnknownExecutionException(
                            "استجابة Binance بعد إرسال الأمر غير قابلة للتحقق؛ نتيجة التنفيذ غير معروفة"
                        )
                    }

                    throw e
                }
            }
        } catch (e: UnknownExecutionException) {
            throw e
        } catch (e: IOException) {
            if (method == "POST") {
                throw UnknownExecutionException(
                    "انقطع الاتصال أثناء إرسال الأمر؛ حالة تنفيذ الأمر غير معروفة. لم تتم إعادة الإرسال تلقائياً."
                )
            }

            throw e
        }
    }

    private fun publicGet(path: String): JSONObject {
        val request = Request.Builder()
            .url(baseUrl + path)
            .header("Accept", "application/json")
            .get()
            .build()

        HTTP_CLIENT.newCall(request).execute().use { response ->
            val code = response.code
            val body = response.body?.string().orEmpty()

            if (!response.isSuccessful) {
                throw IllegalStateException(
                    "Binance HTTP $code: $body"
                )
            }

            return JSONObject(body)
        }
    }

    private fun updateState(
        signalId: String,
        state: TradeState,
        note: String
    ) {
        val record = readStateObject(signalId)
            ?: JSONObject().put("signalId", signalId)

        record.put("state", state.name)
            .put("note", note)
            .put("updatedAt", System.currentTimeMillis())

        check(
            prefs.edit()
                .putString(stateKey(signalId), record.toString())
                .commit()
        ) {
            "تعذر حفظ حالة الصفقة محلياً"
        }
    }

    private fun updateBoughtState(
        signalId: String,
        buyOrderId: String,
        netQty: BigDecimal,
        avgFill: BigDecimal,
        state: TradeState,
        note: String
    ) {
        val record = readStateObject(signalId)
            ?: JSONObject().put("signalId", signalId)

        record.put("state", state.name)
            .put("buyOrderId", buyOrderId)
            .put("executedBaseQty", decimalText(netQty))
            .put("averageFillPrice", decimalText(avgFill))
            .put("note", note)
            .put("updatedAt", System.currentTimeMillis())

        check(
            prefs.edit()
                .putString(stateKey(signalId), record.toString())
                .commit()
        ) {
            "تعذر حفظ حالة الصفقة بعد التنفيذ؛ راجع Binance قبل أي محاولة جديدة"
        }
    }

    private fun reconcileFilledOcoPositions(apiKey: String, secret: String) {
        val protectedRecords = prefs.all.entries.filter { (key, value) ->
            key.startsWith(STATE_PREFIX) && value is String &&
                try { JSONObject(value).optString("state") == TradeState.PROTECTED.name }
                catch (_: Exception) { false }
        }
        for ((key, raw) in protectedRecords) {
            val record = try { JSONObject(raw as String) } catch (_: Exception) { continue }
            val symbol = record.optString("symbol")
            val listClientId = record.optString("listClientOrderId")
            if (symbol.isBlank() || listClientId.isBlank()) continue
            try {
                val list = signedGet(
                    "/api/v3/orderList",
                    listOf("origClientOrderId" to listClientId),
                    apiKey,
                    secret
                )
                if (list.optString("listOrderStatus") != "ALL_DONE") continue
                val orders = list.optJSONArray("orders") ?: continue
                var filled = false
                for (i in 0 until orders.length()) {
                    val leg = orders.optJSONObject(i) ?: continue
                    val orderId = leg.optLong("orderId", -1L)
                    if (orderId < 0L) continue
                    val order = signedGet(
                        "/api/v3/order",
                        listOf("symbol" to symbol, "orderId" to orderId.toString()),
                        apiKey,
                        secret
                    )
                    if (order.optString("status") == "FILLED" &&
                        (order.optString("executedQty", "0").toBigDecimalOrNull()
                            ?: BigDecimal.ZERO).signum() > 0) {
                        filled = true
                    }
                }
                if (filled) {
                    record.put("state", TradeState.CLOSED.name)
                        .put("note", "أكدت Binance اكتمال OCO وتنفيذ إحدى ساقي البيع؛ تم تحرير حصة الصفقة.")
                        .put("closedAt", System.currentTimeMillis())
                    check(prefs.edit().putString(key, record.toString()).commit()) {
                        "تعذر حفظ إغلاق الصفقة محلياً؛ راجع Binance"
                    }
                } else {
                    // An ALL_DONE list without a verified fill may mean manual cancellation.
                    // Keep the slot reserved and require human review.
                    record.put("state", TradeState.MANUAL_REVIEW.name)
                        .put("note", "اكتملت قائمة OCO دون العثور على ساق FILLED؛ قد تكون ألغيت يدوياً. تحقق من رصيد العملة قبل المتابعة.")
                        .put("updatedAt", System.currentTimeMillis())
                    check(prefs.edit().putString(key, record.toString()).commit()) {
                        "تعذر حفظ حالة المراجعة؛ راجع Binance"
                    }
                }
            } catch (_: Exception) {
                // A transient reconciliation failure must never release a slot.
                continue
            }
        }
    }

    private fun countReservedPositions(): Int {
        return prefs.all.entries.count { (key, value) ->
            key.startsWith(STATE_PREFIX) &&
                ExecutionSafetyPolicy.isReservedRecord(value)
        }
    }

    private fun readState(signalId: String): TradeState? {
        val raw = prefs.all[stateKey(signalId)] as? String ?: return null
        return ExecutionSafetyPolicy.parseState(raw)
    }

    private fun readStateObject(signalId: String): JSONObject? {
        val raw = prefs.all[stateKey(signalId)] as? String ?: return null

        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun resultFromStored(
        signalId: String,
        state: TradeState
    ): ExecutionResult {
        val record = readStateObject(signalId)

        val safeState =
            if (state == TradeState.MANUAL_REVIEW)
                TradeState.MANUAL_REVIEW
            else
                state

        return ExecutionResult(
            signalId = signalId,
            state = safeState,
            message = if (safeState == TradeState.MANUAL_REVIEW) {
                "يوجد سجل سابق تالف أو بحالة غير معروفة لهذه الإشارة؛ تم منع الشراء ويلزم الفحص اليدوي."
            } else {
                record?.optString("note")
                    ?.takeIf { it.isNotBlank() }
                    ?: "تم العثور على سجل سابق لهذه الإشارة؛ منعاً لتكرار الشراء لن يعاد إرسال الأمر."
            },
            buyOrderId = record?.optString("buyOrderId")
                ?.takeIf { it.isNotBlank() },
            ocoOrderListId = record?.optString("ocoOrderListId")
                ?.takeIf { it.isNotBlank() },
            executedBaseQty = record?.optString("executedBaseQty")
                ?.takeIf { it.isNotBlank() },
            averageFillPrice = record?.optString("averageFillPrice")
                ?.takeIf { it.isNotBlank() }
        )
    }

    private fun stateKey(signalId: String) =
        STATE_PREFIX + signalId

    private fun clientId(prefix: String): String =
        (prefix + UUID.randomUUID().toString().replace("-", "")).take(32)

    private fun decimal(
        obj: JSONObject,
        key: String
    ): BigDecimal =
        obj.optString(key, "0").toBigDecimalOrNull() ?: BigDecimal.ZERO

    private fun decimalText(value: BigDecimal): String =
        value.stripTrailingZeros().toPlainString()

    private fun enc(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun hmacSha256(
        value: String,
        secret: String
    ): String {
        val mac = Mac.getInstance("HmacSHA256")

        mac.init(
            SecretKeySpec(
                secret.toByteArray(Charsets.UTF_8),
                "HmacSHA256"
            )
        )

        return mac.doFinal(value.toByteArray(Charsets.UTF_8))
            .joinToString("") {
                "%02x".format(Locale.US, it.toInt() and 0xff)
            }
    }

    private fun safeMessage(e: Exception): String =
        (e.message ?: e.javaClass.simpleName).take(350)

    internal class UnknownExecutionException(
        message: String
    ) : Exception(message)
}


/** Pure fail-closed policy shared by the engine and its unit tests. */
internal object ExecutionSafetyPolicy {

    /** Both exchange OCO lists and local unresolved reservations must be below the cap. */
    fun canStartAnotherPosition(
        openOcoOrderLists: Int,
        reservedPositions: Int,
        selectedShareLimit: Int
    ): Boolean = selectedShareLimit > 0 &&
        openOcoOrderLists >= 0 && reservedPositions >= 0 &&
        openOcoOrderLists < selectedShareLimit &&
        reservedPositions < selectedShareLimit

    fun parseState(
        raw: String
    ): BinanceExecutionEngine.TradeState? = try {
        val name = JSONObject(raw).optString("state", "")
        BinanceExecutionEngine.TradeState.valueOf(name)
    } catch (_: Exception) {
        null
    }

    /** Corrupt, non-string, and unknown-state records reserve capacity. */
    fun isReservedRecord(value: Any?): Boolean {
        if (value !is String) return true

        return try {
            val name = JSONObject(value).optString("state", "")
            name !in setOf("CLOSED", "BUY_REJECTED")
        } catch (_: Exception) {
            true
        }
    }
}
