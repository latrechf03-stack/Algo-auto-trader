package com.algo.autotrader

import android.content.Context
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BinanceExecutionReconcilerTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private val requests = mutableListOf<Pair<String, String>>()
    private var responseMode = "found"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
            .edit().clear().commit()

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val method = request.method.orEmpty()
                val path = request.requestUrl?.encodedPath.orEmpty()
                val query = request.requestUrl?.encodedQuery.orEmpty()
                synchronized(requests) { requests += method to path }

                // Verify that the reconciler sends signed GET queries, without storing credentials.
                assertTrue("signed timestamp missing", query.contains("timestamp="))
                assertTrue("signature missing", query.contains("signature="))
                assertEquals("GET", method)

                val (code, body) = when {
                    responseMode == "server_error" ->
                        500 to """{"code":-1000,"msg":"simulated server error"}"""
                    responseMode == "not_found" ->
                        400 to """{"code":-2013,"msg":"Order does not exist"}"""
                    path == "/api/v3/order" ->
                        200 to """{"symbol":"BTCUSDT","orderId":12345,"status":"FILLED"}"""
                    path == "/api/v3/orderList" ->
                        200 to """{"orderListId":67890,"listOrderStatus":"EXECUTING"}"""
                    else -> 404 to """{"code":-1,"msg":"unexpected path"}"""
                }
                return MockResponse()
                    .setResponseCode(code)
                    .setHeader("Content-Type", "application/json")
                    .setBody(body)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun foundBuyAndActiveOco_areClassified_readOnly_andLocalRecordsStayUnchanged() {
        seed(
            "trade:signal-buy",
            """{"signalId":"signal-buy","symbol":"BTCUSDT","state":"BUY_UNKNOWN","buyClientOrderId":"buy-client-1"}"""
        )
        seed(
            "trade:signal-oco",
            """{"signalId":"signal-oco","symbol":"BTCUSDT","state":"OCO_UNKNOWN","listClientOrderId":"oco-client-1"}"""
        )
        val before = snapshot()

        val result = reconciler().inspect("test-api-key", "test-secret")

        assertEquals(2, result.size)
        assertEquals("BUY_ORDER_FOUND", result.first { it.signalId == "signal-buy" }.remoteKind)
        assertEquals("FILLED", result.first { it.signalId == "signal-buy" }.remoteStatus)
        assertEquals("OCO_FOUND_ACTIVE", result.first { it.signalId == "signal-oco" }.remoteKind)
        assertEquals("EXECUTING", result.first { it.signalId == "signal-oco" }.remoteStatus)
        assertEquals(before, snapshot())
        assertTrue(requests.all { it.first == "GET" })
        assertEquals(2, requests.size)
    }

    @Test
    fun binanceNotFound_isReportedWithoutRetryOrLocalMutation() {
        responseMode = "not_found"
        seed(
            "trade:signal-buy",
            """{"signalId":"signal-buy","symbol":"BTCUSDT","state":"BUY_SUBMITTING","buyClientOrderId":"buy-client-2"}"""
        )
        seed(
            "trade:signal-oco",
            """{"signalId":"signal-oco","symbol":"BTCUSDT","state":"OCO_SUBMITTING","listClientOrderId":"oco-client-2"}"""
        )
        val before = snapshot()

        val result = reconciler().inspect("test-api-key", "test-secret")

        assertEquals(setOf("BUY_ORDER_NOT_FOUND", "OCO_NOT_FOUND"), result.map { it.remoteKind }.toSet())
        assertEquals(before, snapshot())
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.first == "GET" })
    }

    @Test
    fun serverFailure_isQueryFailed_andDoesNotChangeLocalRecord() {
        responseMode = "server_error"
        seed(
            "trade:signal-buy",
            """{"signalId":"signal-buy","symbol":"BTCUSDT","state":"BUY_UNKNOWN","buyClientOrderId":"buy-client-3"}"""
        )
        val before = snapshot()

        val result = reconciler().inspect("test-api-key", "test-secret")

        assertEquals(1, result.size)
        assertEquals("QUERY_FAILED", result.single().remoteKind)
        assertEquals(before, snapshot())
        assertEquals(listOf("GET"), requests.map { it.first })
    }

    @Test
    fun missingClientId_isManualReview_andDoesNotCallServer() {
        seed(
            "trade:signal-missing",
            """{"signalId":"signal-missing","symbol":"BTCUSDT","state":"BUY_UNKNOWN"}"""
        )
        val before = snapshot()

        val result = reconciler().inspect("test-api-key", "test-secret")

        assertEquals("MANUAL_REVIEW", result.single().remoteKind)
        assertTrue(requests.isEmpty())
        assertEquals(before, snapshot())
    }

    private fun reconciler() = BinanceExecutionReconciler(
        context,
        server.url("/").toString().removeSuffix("/")
    )

    private fun seed(key: String, json: String) {
        context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
            .edit().putString(key, json).commit()
    }

    private fun snapshot(): Map<String, *> =
        context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE).all.toMap()
}
