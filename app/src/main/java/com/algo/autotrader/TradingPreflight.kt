package com.algo.autotrader

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * مرحلة التحقق المسبق للصفقات.
 *
 * هذه الوحدة لا تتصل بالإنترنت ولا ترسل أوامر إلى Binance.
 * الغرض منها حساب الخطة والتحقق من فلاتر الزوج قبل دمج محرك التنفيذ الحقيقي.
 */
object TradingPreflight {

    // إعدادات الاستراتيجية المعتمدة.
    private val targetR = BigDecimal("1.20")
    private val stopR = BigDecimal("1.30")

    // يبقى التداول الحقيقي مغلقاً افتراضياً.
    const val REAL_TRADING_DEFAULT_ENABLED = false
    const val MAX_OPEN_TRADES = 10
    const val MAX_CAPITAL_SHARES = 30
    const val REQUIRED_CONFIRMATION = "CONFIRM_REAL_TRADING"

    data class SymbolRules(
        val baseAsset: String,
        val stepSize: BigDecimal,
        val minQty: BigDecimal,
        val maxQty: BigDecimal,
        val tickSize: BigDecimal,
        val minPrice: BigDecimal,
        val maxPrice: BigDecimal,
        val minNotional: BigDecimal
    )

    data class Request(
        val symbol: String,
        val totalCapitalUsdt: BigDecimal,
        val spotFreeUsdt: BigDecimal,
        val currentPrice: BigDecimal,
        val signalClose: BigDecimal,
        val signalLow: BigDecimal,
        val stopLimitGapPercent: BigDecimal,
        val openTradesCount: Int,
        val rules: SymbolRules,
        val capitalShares: Int = MAX_OPEN_TRADES
    )

    data class Plan(
        val symbol: String,
        val quoteBudgetUsdt: BigDecimal,
        val riskR: BigDecimal,
        val entryReference: BigDecimal,
        val targetPrice: BigDecimal,
        val stopTriggerPrice: BigDecimal,
        val stopLimitPrice: BigDecimal,
        val estimatedBaseQuantity: BigDecimal,
        val maxOpenTrades: Int = MAX_OPEN_TRADES
    )

    /**
     * ينشئ خطة فقط. لا ينفذ شراء ولا يرسل OCO.
     *
     * مستويات الهدف والوقف محسوبة من إغلاق شمعة الإشارة،
     * وفق تعريف R الذي اعتمده المستخدم.
     */
    fun buildPlan(request: Request): Plan {
        val symbol = request.symbol.trim().uppercase(Locale.US)
        require(symbol.endsWith("USDT") && symbol.length > 4) {
            "يُسمح فقط بأزواج Spot المنتهية بـ USDT"
        }

        require(request.totalCapitalUsdt.signum() > 0) {
            "إجمالي رأس المال يجب أن يكون أكبر من صفر"
        }
        require(request.spotFreeUsdt.signum() > 0) {
            "لا يوجد USDT حر في محفظة Spot"
        }
        require(request.currentPrice.signum() > 0) {
            "السعر الحالي غير صالح"
        }
        require(request.signalClose.signum() > 0) {
            "إغلاق شمعة الإشارة غير صالح"
        }
        require(request.signalLow.signum() > 0 &&
                request.signalLow < request.signalClose) {
            "أدنى الشمعة يجب أن يكون أقل من إغلاقها"
        }
        require(request.capitalShares in 1..MAX_CAPITAL_SHARES) {
            "عدد حصص رأس المال يجب أن يكون بين 1 و30"
        }
        require(request.openTradesCount in 0 until request.capitalShares) {
            "تم بلوغ الحد الأقصى: ${request.capitalShares} صفقات"
        }
        require(request.stopLimitGapPercent >= BigDecimal("0.01") &&
                request.stopLimitGapPercent <= BigDecimal("5.00")) {
            "هامش Stop Limit يجب أن يكون بين 0.01% و5%"
        }

        val rules = request.rules
        require(rules.stepSize.signum() > 0 && rules.tickSize.signum() > 0) {
            "فلاتر الكمية أو السعر من Binance غير صالحة"
        }

        // R = إغلاق شمعة الإشارة - أدنى سعر في الشمعة نفسها.
        val risk = request.signalClose.subtract(request.signalLow)
        require(risk.signum() > 0) { "قيمة R يجب أن تكون موجبة" }

        val targetRaw = request.signalClose.add(risk.multiply(targetR))
        val stopRaw = request.signalClose.subtract(risk.multiply(stopR))
        require(stopRaw.signum() > 0) {
            "سعر وقف الخسارة الناتج يساوي صفراً أو أقل"
        }

        val target = roundDownToStep(targetRaw, rules.tickSize)
        val stop = roundDownToStep(stopRaw, rules.tickSize)

        val gapFactor = BigDecimal.ONE.subtract(
            request.stopLimitGapPercent.divide(
                BigDecimal("100"),
                12,
                RoundingMode.HALF_UP
            )
        )
        val stopLimit = roundDownToStep(
            stop.multiply(gapFactor),
            rules.tickSize
        )

        // شروط OCO للبيع: الهدف > السعر الحالي > وقف الخسارة.
        require(target > request.currentPrice) {
            "لا يمكن إنشاء OCO: الهدف ليس أعلى من السعر الحالي"
        }
        require(request.currentPrice > stop) {
            "لا يمكن إنشاء OCO: السعر الحالي ليس أعلى من وقف الخسارة"
        }
        require(stopLimit < stop) {
            "سعر Stop Limit يجب أن يكون أدنى من سعر التفعيل"
        }

        validatePrice(target, rules, "الهدف")
        validatePrice(stop, rules, "وقف الخسارة")
        validatePrice(stopLimit, rules, "Stop Limit")

        // تُقسّم قيمة رأس المال بالتساوي على عدد الحصص الذي اختاره المستخدم.
        // لا تتجاوز الصفقة الرصيد الحر المتاح في Spot، ولا توجد تحويلات من Funding أو Earn.
        val desiredBudget = request.totalCapitalUsdt.divide(
            BigDecimal(request.capitalShares), 16, RoundingMode.DOWN
        )
        val budget = desiredBudget.min(request.spotFreeUsdt)
        require(budget.signum() > 0) { "ميزانية الصفقة تساوي صفراً" }
        require(budget >= rules.minNotional) {
            "ميزانية الصفقة أقل من الحد الأدنى المسموح به لهذا الزوج"
        }

        // كمية تقديرية للفحص فقط؛ الكمية النهائية لـ OCO يجب أن تعتمد
        // على صافي الكمية المنفذة فعلياً بعد خصم عمولة العملة الأساسية.
        val estimatedQty = roundDownToStep(
            budget.divide(request.currentPrice, 16, RoundingMode.DOWN),
            rules.stepSize
        )

        require(estimatedQty >= rules.minQty) {
            "الكمية التقديرية أقل من الحد الأدنى للزوج"
        }
        require(estimatedQty <= rules.maxQty) {
            "الكمية التقديرية تتجاوز الحد الأقصى للزوج"
        }
        require(estimatedQty.multiply(request.currentPrice) >= rules.minNotional) {
            "القيمة الاسمية التقديرية أقل من الحد الأدنى للزوج"
        }

        return Plan(
            symbol = symbol,
            quoteBudgetUsdt = budget.stripTrailingZeros(),
            riskR = risk.stripTrailingZeros(),
            entryReference = request.signalClose.stripTrailingZeros(),
            targetPrice = target.stripTrailingZeros(),
            stopTriggerPrice = stop.stripTrailingZeros(),
            stopLimitPrice = stopLimit.stripTrailingZeros(),
            estimatedBaseQuantity = estimatedQty.stripTrailingZeros(),
            maxOpenTrades = request.capitalShares
        )
    }

    /**
     * حاجز أمان مستقل. لا يكفي وجود مفتاح API لتفعيل التداول.
     * يجب أن يكون التفعيل محفوظاً صراحةً وأن تصل عبارة التأكيد.
     */
    fun requireLiveTradingAuthorization(
        tradingEnabled: Boolean,
        confirmation: String
    ) {
        check(tradingEnabled) {
            "التداول الحقيقي معطّل. فعّله صراحةً من إعدادات التطبيق أولاً."
        }
        check(confirmation == REQUIRED_CONFIRMATION) {
            "تأكيد التداول الحقيقي غير صحيح"
        }
    }

    /**
     * يحسب صافي كمية العملة الأساسية بعد خصم عمولات التنفيذ
     * التي دُفعت بنفس العملة الأساسية.
     *
     * كل عنصر في fills يجب أن يحتوي commission وcommissionAsset.
     */
    fun netBaseQuantity(
        executedQuantity: BigDecimal,
        fills: List<FillCommission>,
        baseAsset: String
    ): BigDecimal {
        require(executedQuantity.signum() > 0) {
            "Binance لم تُرجع كمية منفذة موجبة"
        }

        val base = baseAsset.uppercase(Locale.US)
        val baseFees = fills
            .filter { it.commissionAsset.uppercase(Locale.US) == base }
            .fold(BigDecimal.ZERO) { total, fill ->
                total.add(fill.commission)
            }

        val net = executedQuantity.subtract(baseFees)
        require(net.signum() > 0) {
            "صافي الكمية بعد العمولة غير صالح"
        }
        return net.stripTrailingZeros()
    }

    data class FillCommission(
        val commission: BigDecimal,
        val commissionAsset: String
    )

    fun roundDownToStep(value: BigDecimal, step: BigDecimal): BigDecimal {
        require(step.signum() > 0) { "خطوة التقريب غير صالحة" }
        return value.divide(step, 0, RoundingMode.DOWN).multiply(step)
    }

    private fun validatePrice(
        price: BigDecimal,
        rules: SymbolRules,
        label: String
    ) {
        require(price.signum() > 0) { "$label يجب أن يكون أكبر من صفر" }
        require(rules.minPrice.signum() <= 0 || price >= rules.minPrice) {
            "$label أقل من PRICE_FILTER minPrice"
        }
        require(rules.maxPrice.signum() <= 0 || price <= rules.maxPrice) {
            "$label أعلى من PRICE_FILTER maxPrice"
        }
        val remainder = price.remainder(rules.tickSize)
        require(remainder.compareTo(BigDecimal.ZERO) == 0) {
            "$label لا يطابق PRICE_FILTER tickSize"
        }
    }
}
