package com.meridian.core

data class Risk(
    /** Size dial. 0.005 is the tested setting (5% of equity per short). It can only be turned down. */
    val riskPerTrade: Double = 0.005,
    /** Isolated margin leverage on each short. */
    val leverage: Int = 10,
    val dailyLossLimit: Double = 0.03,
    val maxDrawdown: Double = 0.15,
) {
    init {
        require(riskPerTrade > 0 && riskPerTrade <= 0.005) { "Position size setting must be above 0 and at most 0.5" }
        require(leverage in 1..20) { "Leverage must be 1x to 20x" }
    }

    /** Margin put into one short as a fraction of equity. */
    val margin get() = 0.05 * riskPerTrade / 0.005

    /** Value of one short as a fraction of equity. */
    val size get() = margin * leverage

    /** Total position value allowed: half of equity as margin, ten full size shorts. */
    val maxExposure get() = 0.5 * leverage

    /** Approximate liquidation price of an isolated short. Binance's maintenance margin differs by coin. */
    fun liquidation(entry: Double) = entry * (1 + 1.0 / leverage) / 1.01

    /** Reason to halt, or null. */
    fun breach(equity: Double, dayStart: Double, peak: Double): String? = when {
        equity <= dayStart * (1 - dailyLossLimit) -> "Daily loss limit hit"
        equity <= peak * (1 - maxDrawdown) -> "Max drawdown hit"
        else -> null
    }
}
