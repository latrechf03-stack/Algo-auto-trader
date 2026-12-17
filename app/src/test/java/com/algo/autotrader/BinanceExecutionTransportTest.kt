
package com.algo.autotrader

import android.content.Context
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
class BinanceExecutionTransportTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var engine: BinanceExecutionEngine

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        server = MockWebServer()
        server.start()
        engine = BinanceExecutionEngine(
            context,
            server.url("/").toString().removeSuffix("/")
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun acceptedPostWithMalformedBody_isUnknown_notRejected() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("not-json")
        )

        try {
            engine.signedRequest(
                "POST",
                "/api/v3/order",
                emptyList(),
                "test-key",
                "test-secret"
            )
            fail("Expected an ambiguous execution result")
        } catch (e: BinanceExecutionEngine.UnknownExecutionException) {
            assertTrue(e.message.orEmpty().contains("غير معروفة"))
        }

        assertEquals("Exactly one POST must be sent", 1, server.requestCount)
    }

    @Test
    fun postServerError_isUnknown() {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"code":-1000,"msg":"simulated server error"}""")
        )

        try {
            engine.signedRequest(
                "POST",
                "/api/v3/orderList/oco",
                emptyList(),
                "test-key",
                "test-secret"
            )
            fail("Expected an ambiguous execution result")
        } catch (_: BinanceExecutionEngine.UnknownExecutionException) {
            // A 5xx does not prove that Binance did not accept the order.
        }

        assertEquals("Exactly one POST must be sent", 1, server.requestCount)
    }

    @Test
    fun explicitClientError_isDefiniteRejection() {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"code":-1013,"msg":"Filter failure"}""")
        )

        try {
            engine.signedRequest(
                "POST",
                "/api/v3/order",
                emptyList(),
                "test-key",
                "test-secret"
            )
            fail("Expected a definite rejection")
        } catch (e: BinanceExecutionEngine.UnknownExecutionException) {
            fail("A 4xx response should not be classified as an unknown execution")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("HTTP 400"))
        }

        assertEquals("Exactly one POST must be sent", 1, server.requestCount)
    }

    @Test
    fun validPostResponse_isParsed() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"orderId":123,"status":"FILLED"}""")
        )

        val response = engine.signedRequest(
            "POST",
            "/api/v3/order",
            emptyList(),
            "test-key",
            "test-secret"
        )

        assertEquals(123L, response.getLong("orderId"))
        assertEquals("FILLED", response.getString("status"))
        assertEquals("Exactly one POST must be sent", 1, server.requestCount)
    }

    @Test
    fun disconnectedPost_isUnknown_andIsNeverRetried() {
        server.enqueue(
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        )

        try {
            engine.signedRequest(
                "POST",
                "/api/v3/order",
                emptyList(),
                "test-key",
                "test-secret"
            )
            fail("Expected an ambiguous execution result")
        } catch (_: BinanceExecutionEngine.UnknownExecutionException) {
            // The request may have reached the server before the connection dropped.
        }

        // Critical safety assertion: no automatic second order submission.
        assertEquals(
            "A disconnected POST must never be automatically retried",
            1,
            server.requestCount
        )
    }
}
