package com.meridian.core

data class Risk(
    /** Share of the strategy's weights actually used. The rest covers fees and price drift. */
    val scale: Double = 0.95,
    val maxDrawdown: Double = 0.30,
    /** Isolated margin leverage. Position sizes stay the same; higher only moves liquidation closer. */
    val leverage: Int = 1,
) {
    init {
        require(scale > 0 && scale <= 0.95) { "Position size must be above 0 and at most 95" }
        require(leverage in 1..20) { "Leverage must be 1 to 20" }
    }

    /** Reason to halt, or null. */
    fun breach(equity: Double, peak: Double): String? =
        if (equity <= peak * (1 - maxDrawdown)) "Max drawdown hit" else null
}
