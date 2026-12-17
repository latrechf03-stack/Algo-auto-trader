package com.algo.autotrader

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.math.BigDecimal
import java.util.concurrent.Executors

/**
 * Read-only market/account data + local lifecycle simulation.
 * No order endpoint is called from this bridge.
 */
class TradeSimulationBridge(
    private val webView: WebView,
    private val credentials: () -> Pair<String, String>
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val gateway = BinanceSpotGateway()

    @JavascriptInterface
    fun simulateTrade(
        symbol: String,
        totalCapitalUsdt: String,
        candleOpenTime: String,
        stopLimitGapPercent: String,
        openTradesCount: Int,
        interval: String
    ): Boolean {
        val total = totalCapitalUsdt.toBigDecimalOrNull()
        val openTime = candleOpenTime.toLongOrNull()
        val gap = stopLimitGapPercent.toBigDecimalOrNull() ?: BigDecimal("0.20")
        val normalizedInterval = interval.trim().lowercase(java.util.Locale.US)
        if (symbol.isBlank() || total == null || openTime == null || normalizedInterval !in setOf("1h", "2h", "4h")) {
            deliver(error("بيانات المحاكاة غير صالحة"))
            return false
        }

        executor.execute {
            try {
                val (key, secret) = credentials()
                val spotFree = gateway.readSpotFreeUsdt(key, secret)
                val assumedFill = gateway.readLastPrice(symbol)
                val closedLow = gateway.readClosedCandleLow(symbol, openTime, normalizedInterval)
                val rules = gateway.readSymbolRules(symbol)

                val result = TradeLifecycleSimulator.simulate(
                    TradeLifecycleSimulator.Request(
                        symbol = symbol,
                        totalCapitalUsdt = total,
                        spotFreeUsdt = spotFree,
                        simulatedBuyPrice = assumedFill,
                        closedSignalCandleLow = closedLow,
                        stopLimitGapPercent = gap,
                        openTradesCount = openTradesCount,
                        rules = rules
                    )
                )

                deliver(JSONObject().apply {
                    put("ok", true)
                    put("mode", "LOCAL_SIMULATION_ONLY")
                    put("symbol", result.symbol)
                    put("interval", normalizedInterval)
                    put("stages", result.stages.joinToString(" → ") { it.name })
                    put("totalCapitalUsdt", total.toPlainString())
                    put("spotFreeUsdt", spotFree.toPlainString())
                    put("quoteBudgetUsdt", result.quoteBudgetUsdt.toPlainString())
                    put("simulatedBuyPrice", result.simulatedBuyPrice.toPlainString())
                    put("closedCandleLow", result.candleLow.toPlainString())
                    put("riskR", result.riskR.toPlainString())
                    put("takeProfitPrice", result.takeProfitPrice.toPlainString())
                    put("stopTriggerPrice", result.stopTriggerPrice.toPlainString())
                    put("stopLimitPrice", result.stopLimitPrice.toPlainString())
                    put("simulatedQuantity", result.simulatedQuantity.toPlainString())
                    put("message", result.notice)
                })
            } catch (e: Exception) {
                deliver(error(e.message ?: "تعذرت محاكاة الصفقة"))
            }
        }
        return true
    }

    private fun error(message: String) = JSONObject().apply {
        put("ok", false)
        put("mode", "LOCAL_SIMULATION_ONLY")
        put("message", message)
    }

    private fun deliver(result: JSONObject) {
        val safe = JSONObject.quote(result.toString())
        webView.post {
            webView.evaluateJavascript(
                "if(typeof window.onTradeSimulationResult==='function'){window.onTradeSimulationResult(JSON.parse($safe));}",
                null
            )
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
