package com.algo.autotrader

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.math.BigDecimal
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Native-only live Spot execution bridge.
 * API credentials never enter JavaScript and all order submission is performed
 * by BinanceExecutionEngine, which persists intent before POST and never retries POST.
 */
class LiveTradingBridge(
    private val webView: WebView,
    private val credentials: () -> Pair<String, String>,
    private val engine: BinanceExecutionEngine,
    private val gateway: BinanceSpotGateway,
    private val onExecutionEvent: (JSONObject) -> Unit = {}
) {
    // Shared process executor: a UI/Activity lifecycle change must not cancel
    // an accepted order workflow between BUY and its protective OCO.
    private val executor = BACKGROUND_EXECUTOR

    @JavascriptInterface
    fun enableLiveTrading(): Boolean {
        return try {
            val (savedKey, savedSecret) = credentials()
            require(savedKey.isNotBlank() && savedSecret.isNotBlank()) {
                "احفظ مفاتيح Binance أولاً"
            }
            engine.setLiveTradingEnabled(true)
            deliver(JSONObject().put("type", "setting").put("ok", true)
                .put("enabled", true).put("message", "تم تفعيل التداول الحقيقي"))
            true
        } catch (e: Exception) {
            deliver(JSONObject().put("type", "setting").put("ok", false)
                .put("enabled", false).put("message", e.message ?: "تعذر التفعيل"))
            false
        }
    }

    @JavascriptInterface
    fun disableLiveTrading(): Boolean {
        engine.setLiveTradingEnabled(false)
        deliver(JSONObject().put("type", "setting").put("ok", true)
            .put("enabled", false).put("message", "تم إيقاف قبول إشارات شراء جديدة"))
        return true
    }

    @JavascriptInterface
    fun isLiveTradingEnabled(): Boolean = engine.isLiveTradingEnabled()

    @JavascriptInterface
    fun executeSignal(
        symbol: String,
        interval: String,
        candleOpenTime: String,
        signalClose: String,
        signalLow: String,
        totalCapitalUsdt: String,
        stopLimitGapPercent: String,
        signalCase: Int,
        capitalShares: Int
    ): Boolean {
        val normalizedSymbol = symbol.trim().uppercase(Locale.US)
        val normalizedInterval = interval.trim().lowercase(Locale.US)
        val openTime = candleOpenTime.toLongOrNull()
        val close = signalClose.toBigDecimalOrNull()
        val low = signalLow.toBigDecimalOrNull()
        val capital = totalCapitalUsdt.toBigDecimalOrNull()
        val gap = stopLimitGapPercent.toBigDecimalOrNull() ?: BigDecimal("0.20")

        if (!engine.isLiveTradingEnabled()) {
            deliver(result(false, normalizedSymbol, "LIVE_DISABLED",
                "المراقبة تعمل، لكن التداول الحقيقي غير مفعّل."))
            return false
        }
        if (!normalizedSymbol.matches(Regex("[A-Z0-9]{5,24}")) ||
            !normalizedSymbol.endsWith("USDT") ||
            normalizedInterval !in setOf("5m", "15m", "30m", "1h", "2h", "4h") ||
            openTime == null || openTime <= 0 ||
            close == null || low == null || capital == null ||
            close.signum() <= 0 || low.signum() <= 0 || low >= close ||
            capital.signum() <= 0 || signalCase !in 3..5 || capitalShares !in 1..TradingPreflight.MAX_CAPITAL_SHARES) {
            deliver(result(false, normalizedSymbol, "INVALID_SIGNAL",
                "بيانات الإشارة غير صالحة؛ لم يتم إرسال أي أمر."))
            return false
        }

        // Surface that the signal entered the native execution queue immediately.
        deliver(result(true, normalizedSymbol, "QUEUED", "تم قبول الإشارة في قائمة التنفيذ؛ لم يتأكد BUY بعد."))
        executor.execute {
            val output = try {
                check(engine.isLiveTradingEnabled()) {
                    "تم إيقاف التداول الحقيقي قبل بدء التنفيذ؛ لم يتم إرسال أمر."
                }
                val (key, secret) = credentials()
                val prepared = try {
                    gateway.createExecutionPlan(
                        symbol = normalizedSymbol,
                        totalCapitalUsdt = capital,
                        signalClose = close,
                        signalLow = low,
                        stopLimitGapPercent = gap,
                        openTradesCount = 0,
                        apiKey = key,
                        secret = secret,
                        capitalShares = capitalShares
                    )
                } catch (e: Exception) {
                    throw PreflightRejectedException(
                        e.message ?: "فشل التحقق المسبق؛ لم يتم إرسال أمر."
                    )
                }
                val signalId = "${normalizedSymbol}:${normalizedInterval}:${openTime}"
                val execution = try {
                    engine.execute(
                        BinanceExecutionEngine.ExecutionRequest(signalId, prepared.plan),
                        key,
                        secret
                    )
                } catch (e: Exception) {
                    throw ManualReviewException(
                        "حدث خطأ داخل محرك التنفيذ. لا تفترض أن الشراء لم يحدث؛ افحص سجل Binance والأوامر المفتوحة فوراً. ${e.message ?: ""}"
                    )
                }
                JSONObject().apply {
                    put("ok", execution.state == BinanceExecutionEngine.TradeState.PROTECTED)
                    put("type", "execution")
                    put("symbol", normalizedSymbol)
                    put("signalId", execution.signalId)
                    put("state", execution.state.name)
                    put("message", execution.message)
                    put("buyOrderId", execution.buyOrderId ?: JSONObject.NULL)
                    put("ocoOrderListId", execution.ocoOrderListId ?: JSONObject.NULL)
                    put("executedBaseQty", execution.executedBaseQty ?: JSONObject.NULL)
                    put("averageFillPrice", execution.averageFillPrice ?: JSONObject.NULL)
                    put("quoteBudgetUsdt", prepared.plan.quoteBudgetUsdt.toPlainString())
                    put("targetPrice", prepared.plan.targetPrice.toPlainString())
                    put("stopTriggerPrice", prepared.plan.stopTriggerPrice.toPlainString())
                    put("stopLimitPrice", prepared.plan.stopLimitPrice.toPlainString())
                    put("case", signalCase)
                }
            } catch (e: PreflightRejectedException) {
                result(false, normalizedSymbol, "PREFLIGHT_REJECTED", e.message ?: "فشل التحقق المسبق؛ لم يتم إرسال أمر.")
            } catch (e: ManualReviewException) {
                result(false, normalizedSymbol, "MANUAL_REVIEW", e.message ?: "افحص Binance يدوياً قبل أي إعادة محاولة.")
            } catch (e: Exception) {
                result(false, normalizedSymbol, "MANUAL_REVIEW",
                    "تعذر إكمال معالجة الإشارة. افحص Binance يدوياً قبل أي إعادة محاولة. ${e.message ?: ""}")
            }
            deliver(output)
        }
        return true
    }

    private class PreflightRejectedException(message: String) : Exception(message)
    private class ManualReviewException(message: String) : Exception(message)

    private fun result(ok: Boolean, symbol: String, state: String, message: String) =
        JSONObject().put("ok", ok).put("type", "execution")
            .put("symbol", symbol).put("state", state).put("message", message)

    private fun deliver(value: JSONObject) {
        // Persist/report the native result independently of the hidden WebView UI.
        try { onExecutionEvent(JSONObject(value.toString())) } catch (_: Exception) { }
        val payload = JSONObject.quote(value.toString())
        webView.post {
            webView.evaluateJavascript(
                "if(typeof window.onLiveTradingResult==='function'){window.onLiveTradingResult(JSON.parse($payload));}",
                null
            )
        }
    }

    /**
     * Intentionally does not shut down the process executor. Accepted BUY/OCO
     * workflows must be allowed to finish when the Activity is destroyed.
     */
    fun shutdown() = Unit

    companion object {
        private val BACKGROUND_EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
