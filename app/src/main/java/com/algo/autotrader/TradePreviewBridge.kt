package com.algo.autotrader

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.math.BigDecimal
import java.util.concurrent.Executors

/**
 * JavaScript bridge for creating a read-only Binance trade preview.
 *
 * No order endpoint is called. This bridge only fetches current account/
 * market metadata and asks TradingPreflight to validate a proposed setup.
 *
 * Register from MainActivity after creating the WebView:
 *
 * web.addJavascriptInterface(
 *     TradePreviewBridge(
 *         webView = web,
 *         credentials = {
 *             val encryptedKey = prefs.getString("key", null)
 *                 ?: error("احفظ مفاتيح API أولاً")
 *             val encryptedSecret = prefs.getString("secret", null)
 *                 ?: error("احفظ مفاتيح API أولاً")
 *             decrypt(encryptedKey) to decrypt(encryptedSecret)
 *         }
 *     ),
 *     "TradePreviewNative"
 * )
 *
 * The credentials lambda executes on the bridge worker thread. Keep decrypt()
 * and the encrypted preferences private inside MainActivity.
 *
 * JavaScript call:
 * TradePreviewNative.previewTrade(
 *   symbol, totalCapitalUsdt, signalClose, signalLow, gapPercent, openTradesCount
 * )
 *
 * Optional JavaScript callback:
 * window.onTradePreviewResult = function(result) { ... };
 */
class TradePreviewBridge(
    private val webView: WebView,
    private val credentials: () -> Pair<String, String>
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val gateway = BinanceSpotGateway()

    @JavascriptInterface
    fun previewTrade(
        symbol: String,
        totalCapitalUsdt: String,
        signalClose: String,
        signalLow: String,
        gapPercent: String,
        openTradesCount: Int
    ): Boolean {
        val normalizedSymbol = symbol.trim()
        val total = totalCapitalUsdt.toBigDecimalOrNull()
        val close = signalClose.toBigDecimalOrNull()
        val low = signalLow.toBigDecimalOrNull()
        val gap = gapPercent.toBigDecimalOrNull() ?: BigDecimal("0.20")

        if (normalizedSymbol.isBlank() || total == null || close == null || low == null) {
            deliver(errorResult("بيانات الإشارة أو رأس المال غير صالحة"))
            return false
        }

        executor.execute {
            try {
                val (apiKey, secret) = credentials()
                val preview = gateway.createPreview(
                    symbol = normalizedSymbol,
                    totalCapitalUsdt = total,
                    signalClose = close,
                    signalLow = low,
                    stopLimitGapPercent = gap,
                    openTradesCount = openTradesCount,
                    apiKey = apiKey,
                    secret = secret
                )

                val plan = preview.plan
                val result = JSONObject().apply {
                    put("ok", true)
                    put("mode", "PREVIEW_ONLY")
                    put("symbol", plan.symbol)
                    put("currentPrice", preview.currentPrice.toPlainString())
                    put("totalCapitalUsdt", preview.totalCapitalUsdt.toPlainString())
                    put("spotFreeUsdt", preview.spotFreeUsdt.toPlainString())
                    put("quoteBudgetUsdt", plan.quoteBudgetUsdt.toPlainString())
                    put("riskR", plan.riskR.toPlainString())
                    put("entryReference", plan.entryReference.toPlainString())
                    put("targetPrice", plan.targetPrice.toPlainString())
                    put("stopTriggerPrice", plan.stopTriggerPrice.toPlainString())
                    put("stopLimitPrice", plan.stopLimitPrice.toPlainString())
                    put("estimatedBaseQuantity", plan.estimatedBaseQuantity.toPlainString())
                    put("message", "نجح التحقق المسبق. لم يتم إرسال أي أمر.")
                }
                deliver(result)
            } catch (e: Exception) {
                deliver(errorResult(e.message ?: "تعذر إنشاء معاينة الصفقة"))
            }
        }
        return true
    }

    private fun errorResult(message: String) = JSONObject().apply {
        put("ok", false)
        put("mode", "PREVIEW_ONLY")
        put("message", message)
    }

    private fun deliver(result: JSONObject) {
        val safe = JSONObject.quote(result.toString())
        webView.post {
            webView.evaluateJavascript(
                "if(typeof window.onTradePreviewResult==='function'){window.onTradePreviewResult(JSON.parse($safe));}",
                null
            )
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
