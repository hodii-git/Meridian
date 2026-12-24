package com.meridian.core

data class Risk(
    /** Share of the strategy's weights actually used. The rest covers fees and price drift. */
    val scale: Double = 0.95,
    val maxDrawdown: Double = 0.30,
) {
    /** Isolated, no borrowing. */
    val leverage = 1

    /** Reason to halt, or null. */
    fun breach(equity: Double, peak: Double): String? =
        if (equity <= peak * (1 - maxDrawdown)) "Max drawdown hit" else null
}
