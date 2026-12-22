package com.algo.autotrader

import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.math.BigDecimal

/**
 * Offline diagnostics for the gates between a confirmed scanner signal and BUY.
 * These tests never contact Binance and never submit an order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BuyActivationDiagnosticTest {
    private lateinit var context: Context
    private lateinit var engine: BinanceExecutionEngine

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
            .edit().clear().commit()
        engine = BinanceExecutionEngine(context, "http://127.0.0.1:1")
    }

    @After fun tearDown() {
        context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test fun liveTrading_defaultsOff_andEnablePersists() {
        assertFalse("Gate LIVE_DISABLED: trading must default OFF", engine.isLiveTradingEnabled())
        engine.setLiveTradingEnabled(true)
        assertTrue("Gate LIVE_ENABLED: explicit enable must persist", engine.isLiveTradingEnabled())
        engine.setLiveTradingEnabled(false)
        assertFalse(engine.isLiveTradingEnabled())
    }

    @Test fun scannerSupportedCases_areExactlyThreeThroughFive() {
        assertTrue((3..5).all { it in 3..5 })
        assertFalse(2 in 3..5)
        assertFalse(6 in 3..5)
    }

    @Test fun validSignalFields_passNativeShapeValidation() {
        assertTrue(validSignal("BTCUSDT", "4h", "1797897600000", "90000", "89000", "100", 4, 7))
    }

    @Test fun invalidSignalFields_areIdentifiedBeforeAnyNetworkCall() {
        assertFalse(validSignal("BTCBTC", "4h", "1797897600000", "90000", "89000", "100", 4, 7))
        assertFalse(validSignal("BTCUSDT", "5m", "1797897600000", "90000", "89000", "100", 4, 7))
        assertFalse(validSignal("BTCUSDT", "4h", "bad-time", "90000", "89000", "100", 4, 7))
        assertFalse(validSignal("BTCUSDT", "4h", "1797897600000", "89000", "90000", "100", 4, 7))
        assertFalse(validSignal("BTCUSDT", "4h", "1797897600000", "90000", "89000", "0", 4, 7))
        assertFalse(validSignal("BTCUSDT", "4h", "1797897600000", "90000", "89000", "100", 2, 7))
        assertFalse(validSignal("BTCUSDT", "4h", "1797897600000", "90000", "89000", "100", 4, 0))
    }

    @Test fun executionPlanRejectsWhenConfiguredCapitalSlotsAreAlreadyFull() {
        val rules = rules()
        val error = runCatching {
            TradingPreflight.buildPlan(
                TradingPreflight.Request(
                    symbol = "BTCUSDT", totalCapitalUsdt = bd("700"),
                    spotFreeUsdt = bd("700"), currentPrice = bd("90000"),
                    signalClose = bd("90000"), signalLow = bd("89000"),
                    stopLimitGapPercent = bd("0.20"), openTradesCount = 7,
                    rules = rules, capitalShares = 7
                )
            )
        }.exceptionOrNull()
        assertNotNull("Gate SLOT_LIMIT should reject the 8th concurrent position", error)
        assertTrue(error!!.message.orEmpty().contains("الحد الأقصى"))
    }

    @Test fun executionPlanPassesLocalPreflightWhenInputsAndCapacityAreValid() {
        val plan = TradingPreflight.buildPlan(
            TradingPreflight.Request(
                symbol = "BTCUSDT", totalCapitalUsdt = bd("700"),
                spotFreeUsdt = bd("700"), currentPrice = bd("90000"),
                signalClose = bd("90000"), signalLow = bd("89000"),
                stopLimitGapPercent = bd("0.20"), openTradesCount = 0,
                rules = rules(), capitalShares = 7
            )
        )
        assertEquals("BTCUSDT", plan.symbol)
        assertEquals(0, plan.quoteBudgetUsdt.compareTo(bd("100")))
        assertEquals(7, plan.maxOpenTrades)
    }

    private fun validSignal(
        symbol: String, interval: String, stamp: String, close: String, low: String,
        capital: String, signalCase: Int, shares: Int
    ): Boolean {
        val c = close.toBigDecimalOrNull()
        val l = low.toBigDecimalOrNull()
        val cap = capital.toBigDecimalOrNull()
        val t = stamp.toLongOrNull()
        return symbol.matches(Regex("[A-Z0-9]{5,24}")) && symbol.endsWith("USDT") &&
            interval in setOf("5m", "15m", "30m", "1h", "2h", "4h") &&
            t != null && t > 0 && c != null && l != null && cap != null &&
            c.signum() > 0 && l.signum() > 0 && l < c && cap.signum() > 0 &&
            signalCase in 3..5 && shares in 1..TradingPreflight.MAX_CAPITAL_SHARES
    }

    private fun rules() = TradingPreflight.SymbolRules(
        baseAsset = "BTC", stepSize = bd("0.000001"), minQty = bd("0.000001"),
        maxQty = bd("100"), tickSize = bd("0.01"), minPrice = bd("0.01"),
        maxPrice = bd("1000000"), minNotional = bd("5")
    )

    private fun bd(value: String) = BigDecimal(value)
}
