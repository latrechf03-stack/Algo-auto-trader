package com.algo.autotrader

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.util.concurrent.Executors

/** Native bridge dedicated to the service-owned scanner WebView. */
class ServiceAlgoNativeBridge(
    private val webView: WebView,
    private val service: MonitoringForegroundService,
    private val accounts: NativeAccountRepository
) {
    private val executor = EXECUTOR

    @JavascriptInterface
    fun getSavedBackgroundCsvSymbols(): String =
        webView.context.getSharedPreferences("monitoring_state", android.content.Context.MODE_PRIVATE)
            .getString("csv_symbols", "") ?: ""

    @JavascriptInterface
    fun startBackgroundMonitoring(): Boolean = service.ensureScannerRunning()

    @JavascriptInterface
    fun updateBackgroundMonitoringStats(statsJson: String): Boolean {
        if (statsJson.isBlank() || statsJson.length > 4096) return false
        service.updateNotificationStats(statsJson)
        return true
    }

    @JavascriptInterface
    fun stopBackgroundMonitoring(): Boolean {
        service.stopMonitoringFromBridge()
        return true
    }

    @JavascriptInterface
    fun refreshUsdtBalance(): Boolean {
        executor.execute {
            val result = try {
                val b = accounts.readBalances()
                JSONObject().apply {
                    put("ok", true)
                    put("total", fmt(b.total))
                    put("spot", fmt(b.spot))
                    put("funding", fmt(b.funding))
                    put("earn", fmt(b.earn))
                    put("spotFree", fmt(b.spotFree))
                    put("status", "تمت قراءة المحافظ الثلاث ورصيد Spot الحر بنجاح")
                }
            } catch (e: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("total", "--"); put("spot", "--"); put("funding", "--")
                    put("earn", "--"); put("spotFree", "--")
                    put("status", "تعذرت قراءة الأرصدة: ${e.message ?: "خطأ غير معروف"}")
                }
            }
            deliver("window.onServiceBalanceResult", result)
        }
        return true
    }

    @JavascriptInterface
    fun refreshOpenOcoCount(): Boolean {
        executor.execute {
            val result = try {
                val count = accounts.readOpenOcoCount()
                // Update the foreground notification directly from the authoritative
                // Binance response, independently of the asynchronous WebView callback.
                service.updateOpenOcoCount(count)
                JSONObject().put("ok", true).put("count", count)
                    .put("message", "تم تحديث عدد أوامر OCO المفتوحة")
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("count", 0)
                    .put("message", e.message ?: "تعذر قراءة أوامر OCO")
            }
            deliver("window.onOpenOcoCountResult", result)
        }
        return true
    }

    private fun deliver(callback: String, result: JSONObject) {
        val quoted = JSONObject.quote(result.toString())
        webView.post {
            webView.evaluateJavascript(
                "if(typeof $callback==='function'){$callback(JSON.parse($quoted));}", null
            )
        }
    }

    private fun fmt(value: Double): String =
        java.math.BigDecimal.valueOf(value).setScale(8, java.math.RoundingMode.DOWN)
            .stripTrailingZeros().toPlainString().ifEmpty { "0" }

    companion object {
        private val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
