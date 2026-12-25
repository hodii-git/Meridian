package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

data class Risk(
    /** Size dial. 0.005 is the tested setting; 0.01 doubles every position, and roughly the drawdown. */
    val riskPerTrade: Double = 0.005,
    val maxLeverage: Double = 2.0,
    val dailyLossLimit: Double = 0.03,
    val maxDrawdown: Double = 0.15,
) {
    init {
        require(riskPerTrade > 0 && riskPerTrade <= 0.01) { "Position size setting must be above 0 and at most 1" }
        require(maxLeverage >= 1 && maxLeverage <= 3) { "Leverage must be 1x to 3x" }
    }

    /** Target position value as a fraction of equity, negative for short. Never more than 15% in one coin. */
    fun weight(strength: Double, vol: Double, symbols: Int): Double {
        if (strength == 0.0 || vol <= 0) return 0.0
        val scale = riskPerTrade / 0.005
        return sign(strength) * min(abs(strength) * scale * 0.30 / max(symbols, 10) / vol, 0.15 * scale)
    }

    /** Skip tiny adjustments so fees do not eat the edge. Entries and full exits always go through. */
    fun worthTrading(current: Double, target: Double) =
        if (current == 0.0 || target == 0.0 || current * target < 0) current != target else abs(target - current) > 0.2 * target

    /** Reason to halt, or null. */
    fun breach(equity: Double, dayStart: Double, peak: Double): String? = when {
        equity <= dayStart * (1 - dailyLossLimit) -> "Daily loss limit hit"
        equity <= peak * (1 - maxDrawdown) -> "Max drawdown hit"
        else -> null
    }
}
