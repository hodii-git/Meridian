package com.meridian.core

import kotlin.math.abs
import kotlin.math.min

data class Risk(
    val riskPerTrade: Double = 0.005,
    val maxLeverage: Double = 2.0,
    val dailyLossLimit: Double = 0.03,
    val maxDrawdown: Double = 0.15,
    val maxPositions: Int = 2,
) {
    init {
        require(riskPerTrade > 0 && riskPerTrade <= 0.02) { "Risk per trade must be above 0 and at most 2%" }
        require(maxLeverage >= 1 && maxLeverage <= 3) { "Leverage must be 1x to 3x" }
    }

    /**
     * Quantity such that hitting the stop loses about riskPerTrade of equity.
     * Total exposure across positions is capped at equity * maxLeverage.
     */
    fun size(equity: Double, entry: Double, stop: Double, openNotional: Double = 0.0): Double {
        val dist = abs(entry - stop)
        if (equity <= 0 || entry <= 0 || dist <= 0) return 0.0
        val room = (equity * maxLeverage - openNotional).coerceAtLeast(0.0)
        return min(equity * riskPerTrade / dist, room / entry)
    }

    /** Reason to halt, or null. */
    fun breach(equity: Double, dayStart: Double, peak: Double): String? = when {
        equity <= dayStart * (1 - dailyLossLimit) -> "Daily loss limit hit"
        equity <= peak * (1 - maxDrawdown) -> "Max drawdown hit"
        else -> null
    }
}
