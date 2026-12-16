package com.algo.autotrader

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * Local-only lifecycle simulation. This class has no networking and cannot
 * submit, cancel, or amend Binance orders.
 */
object TradeLifecycleSimulator {
    private val tenPercent = BigDecimal("0.10")
    private val targetMultiple = BigDecimal("1.20")
    private val stopMultiple = BigDecimal("1.30")

    enum class Stage {
        SIGNAL_VALIDATED,
        BUY_SIMULATED,
        OCO_SIMULATED,
        PROTECTED
    }

    data class Request(
        val symbol: String,
        val totalCapitalUsdt: BigDecimal,
        val spotFreeUsdt: BigDecimal,
        /** Assumed simulated average fill price; not an exchange fill. */
        val simulatedBuyPrice: BigDecimal,
        /** Low of the exact signal candle after that candle has closed. */
        val closedSignalCandleLow: BigDecimal,
        val stopLimitGapPercent: BigDecimal = BigDecimal("0.20"),
        val openTradesCount: Int = 0,
        val rules: TradingPreflight.SymbolRules
    )

    data class Result(
        val symbol: String,
        val stages: List<Stage>,
        val quoteBudgetUsdt: BigDecimal,
        val simulatedBuyPrice: BigDecimal,
        val candleLow: BigDecimal,
        val riskR: BigDecimal,
        val takeProfitPrice: BigDecimal,
        val stopTriggerPrice: BigDecimal,
        val stopLimitPrice: BigDecimal,
        val simulatedQuantity: BigDecimal,
        val stopLimitGapPercent: BigDecimal,
        val notice: String = "محاكاة محلية فقط: لم يتم إرسال أي أمر إلى Binance."
    )

    fun simulate(request: Request): Result {
        val symbol = request.symbol.trim().uppercase(Locale.US)
        require(symbol.matches(Regex("[A-Z0-9]{5,24}")) && symbol.endsWith("USDT")) {
            "يسمح فقط بأزواج Binance Spot USDT"
        }
        require(request.totalCapitalUsdt.signum() > 0) { "إجمالي رأس المال غير صالح" }
        require(request.spotFreeUsdt.signum() > 0) { "لا يوجد USDT حر في Spot" }
        require(request.simulatedBuyPrice.signum() > 0) { "سعر الشراء الافتراضي غير صالح" }
        require(request.closedSignalCandleLow.signum() > 0 &&
            request.closedSignalCandleLow < request.simulatedBuyPrice) {
            "أدنى الشمعة المغلقة يجب أن يكون أقل من سعر الشراء الافتراضي"
        }
        require(request.openTradesCount in 0 until TradingPreflight.MAX_OPEN_TRADES) {
            "تم بلوغ الحد الأقصى للحصص العشر"
        }
        require(request.stopLimitGapPercent >= BigDecimal("0.01") &&
            request.stopLimitGapPercent <= BigDecimal("5.00")) {
            "هامش Stop Limit يجب أن يكون بين 0.01% و5%"
        }

        val rules = request.rules
        require(rules.stepSize.signum() > 0 && rules.tickSize.signum() > 0) {
            "فلاتر الكمية أو السعر غير صالحة"
        }

        val risk = request.simulatedBuyPrice.subtract(request.closedSignalCandleLow)
        require(risk.signum() > 0) { "قيمة R يجب أن تكون موجبة" }

        val target = roundDown(
            request.simulatedBuyPrice.add(risk.multiply(targetMultiple)),
            rules.tickSize
        )
        val stop = roundDown(
            request.simulatedBuyPrice.subtract(risk.multiply(stopMultiple)),
            rules.tickSize
        )
        require(stop.signum() > 0) { "وقف الخسارة الناتج يساوي صفراً أو أقل" }

        val gapFactor = BigDecimal.ONE.subtract(
            request.stopLimitGapPercent.divide(
                BigDecimal("100"), 12, RoundingMode.HALF_UP
            )
        )
        val stopLimit = roundDown(stop.multiply(gapFactor), rules.tickSize)
        require(target > request.simulatedBuyPrice) { "الهدف غير أعلى من سعر الشراء" }
        require(request.simulatedBuyPrice > stop) { "وقف الخسارة غير أدنى من سعر الشراء" }
        require(stopLimit > BigDecimal.ZERO && stopLimit < stop) {
            "سعر Stop Limit غير صالح"
        }

        validatePrice(target, rules, "الهدف")
        validatePrice(stop, rules, "وقف الخسارة")
        validatePrice(stopLimit, rules, "Stop Limit")

        val desiredBudget = request.totalCapitalUsdt.multiply(tenPercent)
        val budget = desiredBudget.min(request.spotFreeUsdt)
        require(budget.signum() > 0) { "ميزانية المحاكاة تساوي صفراً" }
        require(budget >= rules.minNotional) { "الميزانية أقل من الحد الأدنى للزوج" }

        val quantity = roundDown(
            budget.divide(request.simulatedBuyPrice, 18, RoundingMode.DOWN),
            rules.stepSize
        )
        require(quantity >= rules.minQty) { "الكمية أقل من الحد الأدنى للزوج" }
        require(quantity <= rules.maxQty) { "الكمية تتجاوز الحد الأقصى للزوج" }
        require(quantity.multiply(request.simulatedBuyPrice) >= rules.minNotional) {
            "القيمة الاسمية للكمية أقل من الحد الأدنى للزوج"
        }

        return Result(
            symbol = symbol,
            stages = listOf(
                Stage.SIGNAL_VALIDATED,
                Stage.BUY_SIMULATED,
                Stage.OCO_SIMULATED,
                Stage.PROTECTED
            ),
            quoteBudgetUsdt = budget.stripTrailingZeros(),
            simulatedBuyPrice = request.simulatedBuyPrice.stripTrailingZeros(),
            candleLow = request.closedSignalCandleLow.stripTrailingZeros(),
            riskR = risk.stripTrailingZeros(),
            takeProfitPrice = target.stripTrailingZeros(),
            stopTriggerPrice = stop.stripTrailingZeros(),
            stopLimitPrice = stopLimit.stripTrailingZeros(),
            simulatedQuantity = quantity.stripTrailingZeros(),
            stopLimitGapPercent = request.stopLimitGapPercent.stripTrailingZeros()
        )
    }

    private fun roundDown(value: BigDecimal, step: BigDecimal): BigDecimal =
        value.divide(step, 0, RoundingMode.DOWN).multiply(step)

    private fun validatePrice(
        price: BigDecimal,
        rules: TradingPreflight.SymbolRules,
        label: String
    ) {
        require(price.signum() > 0) { "$label يجب أن يكون أكبر من صفر" }
        require(rules.minPrice.signum() <= 0 || price >= rules.minPrice) {
            "$label أقل من الحد الأدنى للسعر"
        }
        require(rules.maxPrice.signum() <= 0 || price <= rules.maxPrice) {
            "$label أعلى من الحد الأقصى للسعر"
        }
        require(price.remainder(rules.tickSize).compareTo(BigDecimal.ZERO) == 0) {
            "$label لا يطابق tickSize"
        }
    }
}
