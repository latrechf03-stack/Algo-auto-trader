
package com.algo.autotrader

import android.content.Context
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

/**
 * Full BUY -> OCO lifecycle tests.
 * All HTTP requests target MockWebServer on localhost.
 * No Binance host, API credential, or real order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BinanceExecutionLifecycleSimulationTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var engine: BinanceExecutionEngine

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()

        context.getSharedPreferences(
            "algo_trade_execution",
            Context.MODE_PRIVATE
        ).edit().clear().commit()

        server = MockWebServer()
        server.start()

        engine = BinanceExecutionEngine(
            context,
            server.url("/").toString().removeSuffix("/")
        )

        // Isolated Robolectric preferences only.
        engine.setLiveTradingEnabled(true)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun buyFilledAndOcoAccepted_becomesProtected() {
        enqueuePreBuy()
        server.enqueue(buyFilled())
        server.enqueue(ticker("100"))
        server.enqueue(ocoAccepted())

        val result = execute("life-success-001")

        assertEquals(
            BinanceExecutionEngine.TradeState.PROTECTED,
            result.state
        )

        assertEquals(6, server.requestCount)

        val requests = readRequests(6)

        assertEquals("POST", requests[3].method)
        assertEquals(
            "/api/v3/order",
            requests[3].requestUrl!!.encodedPath
        )
        assertEquals(
            "/api/v3/orderList/oco",
            requests[5].requestUrl!!.encodedPath
        )
    }

    @Test
    fun buyConnectionLostAfterRequest_becomesUnknownAndDoesNotSendOco() {
        enqueuePreBuy()

        server.enqueue(
            MockResponse().setSocketPolicy(
                SocketPolicy.DISCONNECT_AFTER_REQUEST
            )
        )

        val result = execute("life-buy-unknown-01")

        assertEquals(
            BinanceExecutionEngine.TradeState.BUY_UNKNOWN,
            result.state
        )

        // Diagnostic: capture every request received by MockWebServer.
        val count = server.requestCount
        val requests = readRequests(count)

        val details = requests.mapIndexed { index, request ->
            "${index + 1}: ${request.method} " +
                "${request.requestUrl?.encodedPath}"
        }.joinToString("\n")

        // Expected: 4 requests.
        // If this fails, the assertion message reveals the extra request.
        assertEquals(
            "Unexpected HTTP requests received:\n$details",
            4,
            requests.size
        )

        assertEquals(
            "/api/v3/order",
            requests[3].requestUrl!!.encodedPath
        )
    }

    @Test
    fun explicitBuyRejection_doesNotSendOco() {
        enqueuePreBuy()

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"code":-1013,"msg":"Filter failure"}""")
        )

        val result = execute("life-buy-rejected-01")

        assertEquals(
            BinanceExecutionEngine.TradeState.BUY_REJECTED,
            result.state
        )

        assertEquals(4, server.requestCount)
    }

    @Test
    fun ocoExplicitRejection_persistsBoughtUnprotected() {
        enqueuePreBuyAndBuy()

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"code":-1013,"msg":"OCO rejected"}""")
        )

        val result = execute("life-oco-reject-001")

        assertEquals(
            BinanceExecutionEngine.TradeState.BOUGHT_UNPROTECTED,
            result.state
        )

        assertEquals(6, server.requestCount)
    }

    @Test
    fun ocoServerFailure_isUnknownAndNotRetried() {
        enqueuePreBuyAndBuy()

        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"code":-1000,"msg":"server error"}""")
        )

        val first = execute("life-oco-unknown-01")

        assertEquals(
            BinanceExecutionEngine.TradeState.OCO_UNKNOWN,
            first.state
        )

        assertEquals(6, server.requestCount)

        val second = execute("life-oco-unknown-01")

        assertEquals(
            BinanceExecutionEngine.TradeState.OCO_UNKNOWN,
            second.state
        )

        assertEquals(
            "No additional request may be sent for a previously recorded signal",
            6,
            server.requestCount
        )
    }

    @Test
    fun malformedSuccessfulOcoResponse_isUnknownAndNotRetried() {
        enqueuePreBuyAndBuy()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("not-json")
        )

        val first = execute("life-oco-malformed-01")

        assertEquals(
            BinanceExecutionEngine.TradeState.OCO_UNKNOWN,
            first.state
        )

        assertEquals(6, server.requestCount)

        val second = execute("life-oco-malformed-01")

        assertEquals(
            BinanceExecutionEngine.TradeState.OCO_UNKNOWN,
            second.state
        )

        assertEquals(6, server.requestCount)
    }

    /**
     * Reads a fixed number of already received requests.
     * A timeout prevents the test from hanging indefinitely.
     */
    private fun readRequests(count: Int): List<RecordedRequest> {
        val requests = mutableListOf<RecordedRequest>()

        repeat(count) {
            val request = server.takeRequest(2, TimeUnit.SECONDS)

            assertNotNull(
                "Expected request ${it + 1}, but no request arrived",
                request
            )

            requests.add(request!!)
        }

        return requests
    }

    private fun execute(id: String) = engine.execute(
        BinanceExecutionEngine.ExecutionRequest(id, plan()),
        apiKey = "LOCAL_TEST_KEY",
        secret = "LOCAL_TEST_SECRET",
        explicitConfirmation =
            BinanceExecutionEngine.CONFIRMATION_PHRASE
    )

    private fun plan() = TradingPreflight.Plan(
        symbol = "BTCUSDT",
        quoteBudgetUsdt = BigDecimal("100"),
        riskR = BigDecimal("10"),
        entryReference = BigDecimal("100"),
        targetPrice = BigDecimal("120"),
        stopTriggerPrice = BigDecimal("80"),
        stopLimitPrice = BigDecimal("79"),
        estimatedBaseQuantity = BigDecimal("1")
    )

    private fun enqueuePreBuy() {
        server.enqueue(exchangeInfo())
        server.enqueue(ticker("100"))

        server.enqueue(
            MockResponse().setBody(
                """{"balances":[{"asset":"USDT","free":"1000"}]}"""
            )
        )
    }

    private fun enqueuePreBuyAndBuy() {
        enqueuePreBuy()
        server.enqueue(buyFilled())
        server.enqueue(ticker("100"))
    }

    private fun exchangeInfo() = MockResponse().setBody(
        """{
          "symbols":[{
            "symbol":"BTCUSDT",
            "status":"TRADING",
            "baseAsset":"BTC",
            "filters":[
              {
                "filterType":"LOT_SIZE",
                "minQty":"0.001",
                "maxQty":"1000",
                "stepSize":"0.001"
              },
              {
                "filterType":"PRICE_FILTER",
                "minPrice":"0.01",
                "maxPrice":"1000000",
                "tickSize":"0.01"
              },
              {
                "filterType":"MIN_NOTIONAL",
                "minNotional":"5",
                "applyToMarket":true
              }
            ]
          }]
        }"""
    )

    private fun ticker(price: String) = MockResponse().setBody(
        """{"symbol":"BTCUSDT","price":"$price"}"""
    )

    private fun buyFilled() = MockResponse().setBody(
        """{
          "symbol":"BTCUSDT",
          "orderId":12345,
          "executedQty":"1",
          "status":"FILLED",
          "fills":[{
            "price":"100",
            "qty":"1",
            "commission":"0.001",
            "commissionAsset":"BNB"
          }]
        }"""
    )

    private fun ocoAccepted() = MockResponse().setBody(
        """{
          "orderListId":67890,
          "listOrderStatus":"EXECUTING",
          "orders":[
            {"orderId":1},
            {"orderId":2}
          ]
        }"""
    )
}
