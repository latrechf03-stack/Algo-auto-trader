package com.algo.autotrader

import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class TradeLifecycleSimulatorTest {
    private fun d(value: String) = BigDecimal(value)

    private fun rules() = TradingPreflight.SymbolRules(
        baseAsset = "BTC",
        stepSize = d("0.001"),
        minQty = d("0.001"),
        maxQty = d("1000"),
        tickSize = d("0.01"),
        minPrice = d("0.01"),
        maxPrice = d("1000000"),
        minNotional = d("5")
    )

    private fun request(
        capital: String = "1000",
        spot: String = "1000",
        buy: String = "100",
        low: String = "90",
        open: Int = 0,
        gap: String = "0.20"
    ) = TradeLifecycleSimulator.Request(
        symbol = "BTCUSDT",
        totalCapitalUsdt = d(capital),
        spotFreeUsdt = d(spot),
        simulatedBuyPrice = d(buy),
        closedSignalCandleLow = d(low),
        stopLimitGapPercent = d(gap),
        openTradesCount = open,
        rules = rules()
    )

    @Test
    fun computesApprovedOcoFromSimulatedFillAndClosedCandleLow() {
        val result = TradeLifecycleSimulator.simulate(request())
        assertEquals(0, result.riskR.compareTo(d("10")))
        assertEquals(d("112"), result.takeProfitPrice)
        assertEquals(d("87"), result.stopTriggerPrice)
        assertEquals(d("86.82"), result.stopLimitPrice)
        assertEquals(d("1"), result.simulatedQuantity)
        assertEquals(
            listOf(
                TradeLifecycleSimulator.Stage.SIGNAL_VALIDATED,
                TradeLifecycleSimulator.Stage.BUY_SIMULATED,
                TradeLifecycleSimulator.Stage.OCO_SIMULATED,
                TradeLifecycleSimulator.Stage.PROTECTED
            ),
            result.stages
        )
    }

    @Test
    fun allocationIsTenPercentAndCappedByFreeSpotBalance() {
        assertEquals(0, TradeLifecycleSimulator.simulate(request()).quoteBudgetUsdt.compareTo(d("100")))
        assertEquals(
            0,
            TradeLifecycleSimulator.simulate(request(capital = "1000", spot = "40")).quoteBudgetUsdt.compareTo(d("40"))
        )
    }

    @Test
    fun rejectsCandleLowAtOrAboveBuyPrice() {
        listOf("100", "101").forEach { low ->
            try {
                TradeLifecycleSimulator.simulate(request(low = low))
                fail("Expected invalid R to be rejected")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun rejectsStopAtOrBelowZero() {
        try {
            TradeLifecycleSimulator.simulate(request(buy = "10", low = "2"))
            fail("Expected non-positive stop to be rejected")
        } catch (_: IllegalArgumentException) { }
    }

    @Test
    fun rejectsEleventhOpenSlot() {
        try {
            TradeLifecycleSimulator.simulate(request(open = 10))
            fail("Expected full capacity to be rejected")
        } catch (_: IllegalArgumentException) { }
    }

    @Test
    fun rejectsBudgetBelowMinNotional() {
        try {
            TradeLifecycleSimulator.simulate(request(capital = "20", spot = "2"))
            fail("Expected insufficient budget to be rejected")
        } catch (_: IllegalArgumentException) { }
    }

    @Test
    fun rejectsInvalidStopLimitGap() {
        try {
            TradeLifecycleSimulator.simulate(request(gap = "0"))
            fail("Expected invalid gap to be rejected")
        } catch (_: IllegalArgumentException) { }
    }
}
