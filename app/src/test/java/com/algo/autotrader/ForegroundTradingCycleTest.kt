
package com.algo.autotrader

import android.content.Context
import android.webkit.WebView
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * End-to-end foreground execution-cycle test.
 * All HTTP traffic is served by MockWebServer.
 * No real Binance host, account, credentials, or orders are used.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ForegroundTradingCycleTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var engine: BinanceExecutionEngine
    private lateinit var webView: WebView
    private lateinit var events: LinkedBlockingQueue<JSONObject>
    private lateinit var bridge: LiveTradingBridge

    private val apiKey = "mock-api-key"
    private val apiSecret = "mock-api-secret"
    private val signalId = "BTCUSDT:4h:1797897600000"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()

        context.getSharedPreferences(
            "algo_trade_execution",
            Context.MODE_PRIVATE
        ).edit().clear().commit()

        server = MockWebServer().also { it.start() }

        val baseUrl = server.url("/").toString().removeSuffix("/")

        engine = BinanceExecutionEngine(context, baseUrl)
        webView = WebView(context)
        events = LinkedBlockingQueue()

        bridge = LiveTradingBridge(
            webView = webView,
            credentials = { apiKey to apiSecret },
            engine = engine,
            gateway = BinanceSpotGateway(baseUrl),
            onExecutionEvent = {
                events.offer(JSONObject(it.toString()))
            }
        )
    }

    @After
    fun tearDown() {
        bridge.shutdown()
        webView.destroy()
        server.shutdown()

        context.getSharedPreferences(
            "algo_trade_execution",
            Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    @Test
    fun validSignalWhileForeground_openUi_completesBuyAndProtectedOco_once() {

        enqueueSuccessfulCycleFixtures()

        assertTrue(
            "Explicit live enable should succeed with mock credentials",
            bridge.enableLiveTrading()
        )

        events.clear()

        assertTrue(
            "Valid case 4 signal should enter native queue",
            submitValidSignal()
        )

        val queued = awaitState("QUEUED")
        assertEquals("BTCUSDT", queued.getString("symbol"))

        val completed = awaitTerminalEvent()

        assertEquals("PROTECTED", completed.getString("state"))
        assertEquals("12345", completed.getString("buyOrderId"))
        assertEquals("67890", completed.getString("ocoOrderListId"))
        assertEquals("1", completed.getString("executedBaseQty"))

        val firstCycleRequests = drainRequests(10)

        assertEquals(
            "Expected gateway preflight + engine checks + BUY + OCO",
            10,
            firstCycleRequests.size
        )

        assertEquals(
            1,
            firstCycleRequests.count {
                it.method == "POST" &&
                    (it.path ?: "").startsWith("/api/v3/order?")
            }
        )

        assertEquals(
            1,
            firstCycleRequests.count {
                it.method == "POST" &&
                    (it.path ?: "").startsWith("/api/v3/orderList/oco?")
            }
        )

        assertTrue(
            firstCycleRequests.any {
                (it.path ?: "").startsWith("/api/v3/openOrderList?")
            }
        )

        // Same candle/signal delivered again:
        // the engine must not submit another BUY or OCO.

        enqueueGatewayOnlyFixtures()

        assertTrue(submitValidSignal())

        val duplicate = awaitTerminalEvent()

        assertEquals("PROTECTED", duplicate.getString("state"))

        val duplicateRequests = drainRequests(3)

        assertEquals(3, duplicateRequests.size)

        assertTrue(
            duplicateRequests.none {
                it.method == "POST"
            }
        )

        assertEquals(
            1,
            firstCycleRequests.count {
                it.method == "POST" &&
                    (it.path ?: "").startsWith("/api/v3/order?")
            }
        )
    }

    @Test
    fun unsupportedStrategyCase_isRejectedBeforeAnyMockExchangeRequest() {

        assertTrue(bridge.enableLiveTrading())

        events.clear()

        val accepted = bridge.executeSignal(
            "BTCUSDT",
            "4h",
            "1797897600000",
            "100",
            "99",
            "700",
            "0.20",
            2,
            7
        )

        assertFalse(accepted)

        val rejected = events.poll(2, TimeUnit.SECONDS)

        assertNotNull(rejected)

        assertEquals(
            "INVALID_SIGNAL",
            rejected!!.getString("state")
        )

        assertEquals(
            "No exchange request is allowed for an unsupported case",
            0,
            server.requestCount
        )
    }

    @Test
    fun buyFilledButOcoRejected_isNeverReportedAsProtected() {

        enqueueGatewayAndEnginePreBuyFixtures()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(buyFilledJson())
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"price":"100.00"}""")
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody(
                    """{"code":-1013,"msg":"simulated OCO filter rejection"}"""
                )
        )

        assertTrue(bridge.enableLiveTrading())

        events.clear()

        assertTrue(submitValidSignal())

        awaitState("QUEUED")

        val completed = awaitTerminalEvent()

        assertEquals(
            "BOUGHT_UNPROTECTED",
            completed.getString("state")
        )

        assertNotEquals(
            "PROTECTED",
            completed.getString("state")
        )

        val requests = drainRequests(10)

        assertEquals(
            1,
            requests.count {
                it.method == "POST" &&
                    (it.path ?: "").startsWith("/api/v3/order?")
            }
        )

        assertEquals(
            1,
            requests.count {
                it.method == "POST" &&
                    (it.path ?: "").startsWith("/api/v3/orderList/oco?")
            }
        )
    }

    private fun submitValidSignal(): Boolean =
        bridge.executeSignal(
            symbol = "BTCUSDT",
            interval = "4h",
            candleOpenTime = "1797897600000",
            signalClose = "100",
            signalLow = "99",
            totalCapitalUsdt = "700",
            stopLimitGapPercent = "0.20",
            signalCase = 4,
            capitalShares = 7
        )

    private fun awaitState(state: String): JSONObject {

        val deadline =
            System.nanoTime() + TimeUnit.SECONDS.toNanos(8)

        while (System.nanoTime() < deadline) {

            val item = events.poll(
                250,
                TimeUnit.MILLISECONDS
            ) ?: continue

            if (item.optString("state") == state) {
                return item
            }
        }

        fail(
            "Timed out waiting for $state event; " +
                "queued events=${events.map { it.toString() }}"
        )

        throw AssertionError("unreachable")
    }

    private fun awaitTerminalEvent(): JSONObject {

        val deadline =
            System.nanoTime() + TimeUnit.SECONDS.toNanos(15)

        while (System.nanoTime() < deadline) {

            val item = events.poll(
                250,
                TimeUnit.MILLISECONDS
            ) ?: continue

            if (
                item.optString("state") !in
                setOf("QUEUED", "setting")
            ) {
                return item
            }
        }

        fail("Timed out waiting for terminal execution event")

        throw AssertionError("unreachable")
    }

    private fun drainRequests(
        expected: Int
    ): List<RecordedRequest> {

        val result = ArrayList<RecordedRequest>()

        repeat(expected) {

            val request = server.takeRequest(
                2,
                TimeUnit.SECONDS
            )

            if (request != null) {
                result += request
            }
        }

        return result
    }

    private fun enqueueSuccessfulCycleFixtures() {

        enqueueGatewayOnlyFixtures()
        enqueueEnginePreBuyFixtures()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(buyFilledJson())
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"price":"100.00"}""")
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(ocoCreatedJson())
        )
    }

    private fun enqueueGatewayAndEnginePreBuyFixtures() {
        enqueueGatewayOnlyFixtures()
        enqueueEnginePreBuyFixtures()
    }

    private fun enqueueGatewayOnlyFixtures() {

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(accountJson())
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"price":"100.00"}""")
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(exchangeInfoJson())
        )
    }

    private fun enqueueEnginePreBuyFixtures() {

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("[]")
        ) // openOrderList

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(exchangeInfoJson())
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"price":"100.00"}""")
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(accountJson())
        )
    }

    private fun accountJson() =
        """{"balances":[{"asset":"USDT","free":"700.00000000","locked":"0"}]}"""

    private fun exchangeInfoJson() =
        """{
          "symbols":[{
            "symbol":"BTCUSDT",
            "status":"TRADING",
            "baseAsset":"BTC",
            "quoteAsset":"USDT",
            "filters":[
              {
                "filterType":"PRICE_FILTER",
                "minPrice":"0.01",
                "maxPrice":"1000000.00",
                "tickSize":"0.01"
              },
              {
                "filterType":"LOT_SIZE",
                "minQty":"0.0001",
                "maxQty":"1000.0000",
                "stepSize":"0.0001"
              },
              {
                "filterType":"MIN_NOTIONAL",
                "minNotional":"5.00",
                "applyToMarket":true
              }
            ]
          }]
        }"""

    private fun buyFilledJson() =
        """{
          "symbol":"BTCUSDT",
          "orderId":12345,
          "status":"FILLED",
          "executedQty":"1.0000",
          "cummulativeQuoteQty":"100.00",
          "fills":[{
            "price":"100.00",
            "qty":"1.0000",
            "commission":"0.0000",
            "commissionAsset":"BTC"
          }]
        }"""

    private fun ocoCreatedJson() =
        """{
          "orderListId":67890,
          "listOrderStatus":"EXECUTING",
          "orders":[
            {"symbol":"BTCUSDT","orderId":67891},
            {"symbol":"BTCUSDT","orderId":67892}
          ]
        }"""
}
