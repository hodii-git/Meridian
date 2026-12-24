package com.meridian.core

data class Risk(
    /** Size dial. 0.005 is the tested setting (5% of equity per short). It can only be turned down. */
    val riskPerTrade: Double = 0.005,
    /** Total position value allowed, as a multiple of equity. */
    val maxLeverage: Double = 1.0,
    val dailyLossLimit: Double = 0.03,
    val maxDrawdown: Double = 0.15,
) {
    init {
        require(riskPerTrade > 0 && riskPerTrade <= 0.005) { "Position size setting must be above 0 and at most 0.5" }
        require(maxLeverage >= 1 && maxLeverage <= 2) { "Leverage must be 1x to 2x" }
    }

    /** Value of one short as a fraction of equity. */
    val size get() = 0.05 * riskPerTrade / 0.005

    /** Reason to halt, or null. */
    fun breach(equity: Double, dayStart: Double, peak: Double): String? = when {
        equity <= dayStart * (1 - dailyLossLimit) -> "Daily loss limit hit"
        equity <= peak * (1 - maxDrawdown) -> "Max drawdown hit"
        else -> null
    }
}
