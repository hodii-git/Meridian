package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class Candle(val openTime: Long, val open: Double, val high: Double, val low: Double, val close: Double, val closeTime: Long)

enum class Side(val sign: Int) { LONG(1), SHORT(-1) }

/**
 * Daily trend-following ensemble, long only. Six breakout systems (5 to 90 days) each hold or stand
 * aside: in on a close above the prior N-day high, out on a close below a rising mid-channel line.
 * Position size is the share of systems that are in, scaled down for volatile coins.
 * The rules are fixed. Nothing is re-tuned to make a backtest look better.
 * Shared by live trading and backtest. Day i uses only data up to i.
 */
class Trend(val candles: List<Candle>) {
    /** Share of the systems that are long, 0 to 1. */
    val strength = DoubleArray(candles.size)
    /** Protective stop for the exchange: one ATR under the loosest active exit line. 0 when flat. */
    val stop = DoubleArray(candles.size)
    /** Annualised volatility. */
    val vol = DoubleArray(candles.size)
    /** Highest close needed to add a new system, or 0 when all are in. */
    val trigger = DoubleArray(candles.size)

    init {
        val exit = DoubleArray(LOOKBACKS.size)
        val long = BooleanArray(LOOKBACKS.size)
        var variance = 0.0
        var atr = 0.0
        for (i in candles.indices) {
            val c = candles[i]
            val prev = if (i == 0) c.close else candles[i - 1].close
            val tr = max(c.high - c.low, max(abs(c.high - prev), abs(c.low - prev)))
            atr += (tr - atr) / min(i + 1, 20)
            val ret = c.close / prev - 1
            variance += (ret * ret - variance) * max(2.0 / 31, 1.0 / (i + 1))
            vol[i] = sqrt(variance * 365)
            var lowest = Double.MAX_VALUE
            var next = Double.MAX_VALUE
            for ((k, n) in LOOKBACKS.withIndex()) {
                if (i >= n) {
                    var hi = -Double.MAX_VALUE
                    var lo = Double.MAX_VALUE
                    for (j in i - n until i) { hi = max(hi, candles[j].high); lo = min(lo, candles[j].low) }
                    val mid = (hi + lo) / 2
                    if (!long[k]) {
                        if (c.close > hi) { long[k] = true; exit[k] = mid }
                    } else {
                        exit[k] = max(exit[k], mid)
                        if (c.close < exit[k]) long[k] = false
                    }
                }
                if (long[k]) lowest = min(lowest, exit[k])
                else if (i + 1 >= n) next = min(next, (i + 1 - n..i).maxOf { candles[it].high })
            }
            val active = long.count { it }
            strength[i] = active.toDouble() / LOOKBACKS.size
            stop[i] = if (active == 0) 0.0 else max(lowest - atr, c.close * 0.5)
            trigger[i] = if (next == Double.MAX_VALUE) 0.0 else next
        }
    }

    companion object {
        val LOOKBACKS = intArrayOf(5, 10, 20, 30, 60, 90)
        /** Days of history needed before the slowest system means anything. */
        const val WARMUP = 100
        const val DAY = 86_400_000L
    }
}
