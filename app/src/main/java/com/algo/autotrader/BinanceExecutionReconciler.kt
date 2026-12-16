package com.algo.autotrader

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Read-only reconciliation for ambiguous Binance Spot order submissions.
 *
 * This class only queries:
 *   GET /api/v3/order
 *   GET /api/v3/orderList
 *
 * It never places, cancels, amends, or retries an order, and it never changes
 * the locally stored trade state. A human must review the returned findings.
 */
class BinanceExecutionReconciler(
    context: Context,
    private val baseUrl: String = "https://api.binance.com"
) {
    companion object {
        private const val PREFS = "algo_trade_execution"
        private const val STATE_PREFIX = "trade:"
        private const val RECV_WINDOW = 5000L
    }

    data class Inspection(
        val signalId: String,
        val symbol: String,
        val localState: String,
        val remoteKind: String,
        val remoteStatus: String? = null,
        val remoteId: String? = null,
        val details: String
    )

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Inspect every locally unresolved or protected trade.
     * No local state is modified, even when Binance returns a result.
     */
    @Synchronized
    fun inspect(apiKey: String, secret: String): List<Inspection> {
        require(apiKey.isNotBlank() && secret.isNotBlank()) {
            "مفاتيح Binance غير متاحة"
        }

        val entries = prefs.all.entries
            .filter { it.key.startsWith(STATE_PREFIX) }
            .sortedBy { it.key }

        val results = mutableListOf<Inspection>()

        for ((key, raw) in entries) {
            val record = try {
                if (raw !is String) throw IllegalArgumentException("السجل المحلي ليس نصاً")
                JSONObject(raw)
            } catch (_: Exception) {
                results += Inspection(
                    signalId = key.removePrefix(STATE_PREFIX),
                    symbol = "",
                    localState = "CORRUPT_LOCAL_RECORD",
                    remoteKind = "NOT_QUERIED",
                    details = "تعذر قراءة سجل الصفقة المحلي؛ يلزم فحص يدوي."
                )
                continue
            }

            val state = record.optString("state", "")
            val signalId = record.optString("signalId", key.removePrefix(STATE_PREFIX))
            val symbol = record.optString("symbol", "")

            when (state) {
                "BUY_SUBMITTING", "BUY_UNKNOWN" -> {
                    val clientId = record.optString("buyClientOrderId", "")
                    if (symbol.isBlank() || clientId.isBlank()) {
                        results += Inspection(
                            signalId, symbol, state, "MANUAL_REVIEW",
                            details = "لا يوجد رمز أو buyClientOrderId محفوظ. لا يمكن مطابقة أمر الشراء آلياً؛ راجع سجل Binance يدوياً."
                        )
                    } else {
                        results += inspectBuy(
                            signalId, symbol, state, clientId, apiKey, secret
                        )
                    }
                }

                "OCO_SUBMITTING", "OCO_UNKNOWN", "PROTECTED" -> {
                    val listClientId = record.optString("listClientOrderId", "")
                    if (symbol.isBlank() || listClientId.isBlank()) {
                        results += Inspection(
                            signalId, symbol, state, "MANUAL_REVIEW",
                            details = "لا يوجد رمز أو listClientOrderId محفوظ. لا يمكن مطابقة قائمة OCO آلياً."
                        )
                    } else {
                        results += inspectOco(
                            signalId, symbol, state, listClientId, apiKey, secret
                        )
                    }
                }

                "BOUGHT_UNPROTECTED" -> {
                    results += Inspection(
                        signalId, symbol, state, "MANUAL_REVIEW",
                        details = "السجل يشير إلى شراء غير محمي. افحص الرصيد والأوامر المفتوحة في Binance يدوياً فوراً؛ لم ينفذ هذا الفاحص أي إجراء."
                    )
                }

                else -> {
                    results += Inspection(
                        signalId, symbol, state.ifBlank { "UNKNOWN_LOCAL_STATE" },
                        "MANUAL_REVIEW",
                        details = "حالة السجل المحلي غير معروفة لهذا الإصدار. لم يتم إرسال أي طلب إلى Binance؛ يلزم فحص السجل يدوياً."
                    )
                }
            }
        }

        return results
    }

    private fun inspectBuy(
        signalId: String,
        symbol: String,
        localState: String,
        clientId: String,
        apiKey: String,
        secret: String
    ): Inspection {
        return try {
            val order = signedGet(
                "/api/v3/order",
                listOf("symbol" to symbol, "origClientOrderId" to clientId),
                apiKey,
                secret
            )
            Inspection(
                signalId = signalId,
                symbol = symbol,
                localState = localState,
                remoteKind = "BUY_ORDER_FOUND",
                remoteStatus = order.optString("status").takeIf { it.isNotBlank() },
                remoteId = order.optString("orderId").takeIf { it.isNotBlank() },
                details = "تم العثور على أمر الشراء المطابق في Binance. هذه نتيجة قراءة فقط؛ لا تغيّر الحالة المحلية تلقائياً."
            )
        } catch (e: BinanceQueryException) {
            if (e.binanceCode == -2013) {
                Inspection(
                    signalId, symbol, localState, "BUY_ORDER_NOT_FOUND",
                    details = "لم يعثر استعلام Binance على هذا المعرّف. هذا لا يبرر إعادة الإرسال تلقائياً؛ يلزم مراجعة يدوية."
                )
            } else {
                Inspection(
                    signalId, symbol, localState, "QUERY_FAILED",
                    details = "تعذر الاستعلام عن أمر الشراء: ${safe(e.message)}"
                )
            }
        } catch (e: Exception) {
            Inspection(
                signalId, symbol, localState, "QUERY_FAILED",
                details = "تعذر الاستعلام عن أمر الشراء: ${safe(e.message)}"
            )
        }
    }

    private fun inspectOco(
        signalId: String,
        symbol: String,
        localState: String,
        listClientId: String,
        apiKey: String,
        secret: String
    ): Inspection {
        return try {
            val list = signedGet(
                "/api/v3/orderList",
                listOf("origClientOrderId" to listClientId),
                apiKey,
                secret
            )
            val status = list.optString("listOrderStatus").ifBlank { "UNKNOWN" }
            val listId = list.optString("orderListId").takeIf { it.isNotBlank() }
            val kind = when (status) {
                "EXECUTING" -> "OCO_FOUND_ACTIVE"
                "ALL_DONE" -> "OCO_FOUND_FINISHED"
                "REJECT" -> "OCO_FOUND_REJECTED"
                else -> "OCO_FOUND_STATUS_REQUIRES_REVIEW"
            }
            Inspection(
                signalId = signalId,
                symbol = symbol,
                localState = localState,
                remoteKind = kind,
                remoteStatus = status,
                remoteId = listId,
                details = "تم العثور على قائمة OCO في Binance. افحص حالة ساقي الأمر أيضاً قبل تحديث سجل التطبيق؛ هذا الفاحص لا يعدّل أي حالة."
            )
        } catch (e: BinanceQueryException) {
            if (e.binanceCode == -2013) {
                Inspection(
                    signalId, symbol, localState, "OCO_NOT_FOUND",
                    details = "لم يعثر استعلام Binance على قائمة OCO بهذا المعرّف. لا تعاود إرسال OCO تلقائياً؛ افحص أوامر الزوج ورصيد العملة يدوياً."
                )
            } else {
                Inspection(
                    signalId, symbol, localState, "QUERY_FAILED",
                    details = "تعذر الاستعلام عن قائمة OCO: ${safe(e.message)}"
                )
            }
        } catch (e: Exception) {
            Inspection(
                signalId, symbol, localState, "QUERY_FAILED",
                details = "تعذر الاستعلام عن قائمة OCO: ${safe(e.message)}"
            )
        }
    }

    private fun signedGet(
        path: String,
        params: List<Pair<String, String>>,
        apiKey: String,
        secret: String
    ): JSONObject {
        val all = params + listOf(
            "recvWindow" to RECV_WINDOW.toString(),
            "timestamp" to System.currentTimeMillis().toString()
        )
        val query = all.joinToString("&") {
            "${encode(it.first)}=${encode(it.second)}"
        }
        val signature = hmacSha256(query, secret)
        val connection = (URL("$baseUrl$path?$query&signature=$signature")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("X-MBX-APIKEY", apiKey)
            setRequestProperty("Accept", "application/json")
        }

        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream
                else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                throw BinanceQueryException(
                    "Binance HTTP $code: ${json.optString("msg", "query failed")}",
                    json.optInt("code", Int.MIN_VALUE)
                )
            }
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun hmacSha256(value: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
    }

    private fun safe(value: String?): String =
        (value ?: "unknown error").take(220)

    private class BinanceQueryException(
        message: String,
        val binanceCode: Int
    ) : Exception(message)
}
