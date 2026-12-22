package com.algo.autotrader

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Read-only bridge for inspecting ambiguous/protected execution records.
 * It never invokes BinanceExecutionEngine and never submits/cancels orders.
 */
class BinanceReconciliationBridge(
    private val webView: WebView,
    private val credentials: () -> Pair<String, String>,
    private val reconciler: BinanceExecutionReconciler
) {
    private val executor = Executors.newSingleThreadExecutor()

    @JavascriptInterface
    fun inspectExecutionReconciliation(): Boolean {
        executor.execute {
            val result = try {
                val (apiKey, secret) = credentials()
                val inspections = reconciler.inspect(apiKey, secret)
                val array = JSONArray()
                inspections.forEach { item ->
                    array.put(JSONObject().apply {
                        put("signalId", item.signalId)
                        put("symbol", item.symbol)
                        put("localState", item.localState)
                        put("remoteKind", item.remoteKind)
                        put("remoteStatus", item.remoteStatus ?: JSONObject.NULL)
                        put("remoteId", item.remoteId ?: JSONObject.NULL)
                        put("details", item.details)
                    })
                }
                JSONObject().apply {
                    put("ok", true)
                    put("count", inspections.size)
                    put("items", array)
                    put("message", if (inspections.isEmpty())
                        "لا توجد سجلات تحتاج إلى فحص المصالحة حالياً."
                    else "اكتمل الاستعلام للقراءة فقط. راجع النتائج ولا تعاود إرسال أي أمر تلقائياً.")
                }
            } catch (e: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("count", 0)
                    put("items", JSONArray())
                    put("message", e.message ?: "تعذر تنفيذ فحص المصالحة")
                }
            }
            val payload = JSONObject.quote(result.toString())
            webView.post {
                webView.evaluateJavascript(
                    "if(typeof window.onExecutionReconciliationResult==='function'){window.onExecutionReconciliationResult(JSON.parse($payload));}",
                    null
                )
            }
        }
        return true
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
