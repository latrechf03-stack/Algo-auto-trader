package com.algo.autotrader

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Emulator test for the native signal -> preflight -> BUY MARKET -> OCO path
 * while the display is off. Every Binance endpoint is served by MockWebServer;
 * no real Binance host, credentials, or funds are used.
 *
 * Scope limitation: the signal is injected at the same native bridge entry
 * point called by scanner JavaScript. This test does not prove that the hidden
 * scanner's market-data cycle generated the signal; that requires a separate
 * scanner/WebView trigger test.
 */
@RunWith(AndroidJUnit4::class)
class BackgroundSignalBuyOcoScreenOffTest {

    @Test
    fun validSignalWhileScreenOff_reachesBuyAndProtectedOco_usingMockBinance() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val prefs = context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
        val server = MockWebServer()
        server.start()
        val eventLatch = CountDownLatch(1)
        val event = AtomicReference<JSONObject?>()
        var webView: WebView? = null
        var screenWasTurnedOff = false

        val exchangeInfo = """{"symbols":[{"symbol":"ABCUSDT","status":"TRADING","baseAsset":"ABC","quoteAsset":"USDT","filters":[{"filterType":"PRICE_FILTER","minPrice":"0.01","maxPrice":"1000000","tickSize":"0.01"},{"filterType":"LOT_SIZE","minQty":"0.001","maxQty":"100000","stepSize":"0.001"},{"filterType":"MIN_NOTIONAL","minNotional":"5","applyToMarket":true}]}]}"""

        try {
            enqueueJson(server, """{"balances":[{"asset":"USDT","free":"1000.00000000","locked":"0"}]}""") // gateway account
            enqueueJson(server, """{"symbol":"ABCUSDT","price":"100.00"}""") // gateway ticker
            enqueueJson(server, exchangeInfo) // gateway exchangeInfo
            enqueueJson(server, "[]") // engine openOrderList
            enqueueJson(server, exchangeInfo) // engine exchangeInfo
            enqueueJson(server, """{"symbol":"ABCUSDT","price":"100.00"}""") // engine pre-BUY ticker
            enqueueJson(server, """{"balances":[{"asset":"USDT","free":"1000.00000000","locked":"0"}]}""") // engine account
            enqueueJson(server, """{"symbol":"ABCUSDT","orderId":7001,"status":"FILLED","executedQty":"1.000","fills":[{"price":"100.00","qty":"1.000","commission":"0.001","commissionAsset":"ABC"}]}""") // BUY MARKET
            enqueueJson(server, """{"symbol":"ABCUSDT","price":"100.00"}""") // post-BUY ticker
            enqueueJson(server, """{"orderListId":8001,"contingencyType":"OCO","listStatusType":"EXEC_STARTED","listOrderStatus":"EXECUTING","symbol":"ABCUSDT","orders":[{"orderId":8101,"clientOrderId":"mock-tp"},{"orderId":8102,"clientOrderId":"mock-sl"}]}""") // OCO SELL

            prefs.edit().clear().putBoolean("live_trading_enabled", true).commit()
            val engine = BinanceExecutionEngine(context, server.url("/").toString().removeSuffix("/"))
            val gateway = BinanceSpotGateway(server.url("/").toString().removeSuffix("/"))

            instrumentation.runOnMainSync {
                webView = WebView(context)
            }
            val bridge = LiveTradingBridge(
                webView = webView!!,
                credentials = { "mock-api-key" to "mock-api-secret" },
                engine = engine,
                gateway = gateway,
                onExecutionEvent = { value ->
                    if (value.optString("state") != "QUEUED") {
                        event.set(JSONObject(value.toString()))
                        eventLatch.countDown()
                    }
                }
            )

            // Put the device display to sleep before the scanner's native signal handoff.
            runShell(instrumentation, "input keyevent 223")
            screenWasTurnedOff = waitForScreen(power, false)
            assertTrue("Emulator display did not turn off", screenWasTurnedOff)
            assertFalse("Display unexpectedly woke before signal injection", power.isInteractive)

            val accepted = bridge.executeSignal(
                "ABCUSDT", "4h", "1797897600000", "100", "90", "100", "0.20", 4, 4
            )
            assertTrue("Valid signal was not accepted into native execution queue", accepted)
            assertTrue("No final execution event arrived while screen was off", eventLatch.await(25, TimeUnit.SECONDS))

            val result = event.get()
            assertNotNull("Missing execution result", result)
            assertEquals("Execution did not reach protected OCO: ${result?.optString("message")}", "PROTECTED", result!!.optString("state"))
            assertEquals("ABCUSDT", result.optString("symbol"))
            assertEquals("7001", result.optString("buyOrderId"))
            assertEquals("8001", result.optString("ocoOrderListId"))

            val record = prefs.getString("trade:ABCUSDT:4h:1797897600000", null)
            assertNotNull("Protected trade was not persisted", record)
            assertEquals("PROTECTED", JSONObject(record!!).optString("state"))

            val requests = (0 until server.requestCount).mapNotNull { server.takeRequest(1, TimeUnit.SECONDS) }
            val orderPosts = requests.filter { it.method == "POST" }
            assertEquals("Exactly one BUY and one OCO POST must be sent", 2, orderPosts.size)
            assertTrue(orderPosts.any { it.path?.startsWith("/api/v3/order?") == true })
            assertTrue(orderPosts.any { it.path?.startsWith("/api/v3/orderList/oco?") == true })
            assertTrue("All requests must target the local mock server", requests.all { it.requestUrl?.host == server.url("/").host })
        } finally {
            if (!power.isInteractive) runShell(instrumentation, "input keyevent 224")
            instrumentation.runOnMainSync { webView?.destroy(); webView = null }
            prefs.edit().clear().commit()
            server.shutdown()
        }
    }

    private fun enqueueJson(server: MockWebServer, body: String) {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body))
    }

    private fun waitForScreen(power: PowerManager, interactive: Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        do {
            if (power.isInteractive == interactive) return true
            SystemClock.sleep(100L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun runShell(instrumentation: android.app.Instrumentation, command: String) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
        descriptor.close()
    }
}
