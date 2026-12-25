package com.meridian.core

import kotlin.math.ln

const val BAR = 2 * 3_600_000L

/**
 * The live safety net, judged on every finished 2 hour candle. A coin is taken out when its price has
 * reversed badly, and let back in if it recovers. "Range" is the average high-to-low of the last week.
 */
object Guard {
    const val CANDLES = 400
    private const val RANGE_CANDLES = 84
    /** Out after falling this many ranges from the best close since entry. */
    private const val TRAIL = 24.0
    /** Out after losing this many ranges from entry while the short trend still runs against it. */
    private const val LOSS = 10.0

    /** peak and entry are log prices times side, so higher is always better for the position. */
    data class State(val side: Int, val peak: Double = Double.NaN, val entry: Double = Double.NaN,
                     val out: Boolean = false, val bar: Long = -1)

    /** candles are finished 2 hour candles, oldest first. */
    fun step(s: State, candles: List<Candle>): State {
        if (candles.size < 12) return s
        val price = s.side * ln(candles.last().close)
        if (s.entry.isNaN()) return s.copy(peak = price, entry = price)
        val range = candles.takeLast(RANGE_CANDLES).map { (it.high - it.low) / it.close }.average()
        fun ema(n: Int) = candles.drop(1).fold(ln(candles.first().close)) { e, c -> e + (ln(c.close) - e) * 2 / (n + 1) }
        val trend = s.side * (ema(12) - ema(48))
        val peak = maxOf(s.peak, price)
        val bad = peak - price > TRAIL * range || (price - s.entry < -LOSS * range && trend < 0)
        return when {
            bad -> s.copy(peak = peak, out = true)
            s.out && peak - price < 0.3 * TRAIL * range && trend > 0 -> s.copy(peak = price, entry = price, out = false)
            else -> s.copy(peak = peak)
        }
    }
}
