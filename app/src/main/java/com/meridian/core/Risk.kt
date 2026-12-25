package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sign

data class Risk(
    /** Share of your own balance in use when every coin has a position. Each coin gets an equal part. */
    val size: Double = 0.75,
    /** Multiplies the position value on top of your own money. */
    val maxLeverage: Double = 1.0,
    val dailyLossLimit: Double = 0.03,
    val maxDrawdown: Double = 0.15,
) {
    init {
        require(size > 0 && size <= 0.95) { "Position size must be above 0 and at most 95" }
        require(maxLeverage >= 1 && maxLeverage <= 20) { "Leverage must be 1x to 20x" }
    }

    /** Target position value as a fraction of equity, negative for short. The strategy picks the direction. */
    fun weight(strength: Double, vol: Double, symbols: Int): Double =
        if (strength == 0.0 || vol <= 0) 0.0 else sign(strength) * size * maxLeverage / max(symbols, 1)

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
